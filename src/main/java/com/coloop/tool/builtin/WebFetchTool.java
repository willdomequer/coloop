package com.coloop.tool.builtin;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.regex.Pattern;

import com.coloop.tool.core.Capability;
import com.coloop.tool.core.Param;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

import lombok.Data;

/** web_fetch: public URLs only (SSRF guard incl. redirects), HTML reduced to text. */
public final class WebFetchTool implements Tool<WebFetchTool.Args> {
    static final int MAX_TEXT = 12_000;
    private static final Pattern SKIP = Pattern.compile("(?is)<(script|style|noscript|svg)\\b.*?</\\1\\s*>");
    private static final Pattern BLOCK = Pattern.compile("(?i)</?(p|br|div|li|h[1-6]|tr|section|article)\\b[^>]*>");
    private static final Pattern TAG = Pattern.compile("(?s)<[^>]+>");
    private final HttpClient http;

    public WebFetchTool() {
        this(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build());
    }

    WebFetchTool(HttpClient http) {
        this.http = http;
    }

    @Data
    public static class Args {
        @Param(required = true)
        private String url;
        @com.fasterxml.jackson.annotation.JsonProperty("max_chars")
        private int maxChars = MAX_TEXT;
    }

    public ToolSpec spec() {
        return ToolSpec.builder().name("web_fetch").argsType(Args.class).capability(Capability.NETWORK)
                .description("Fetch a public URL and return its text content (HTML is stripped).").build();
    }

    /** True if the URL targets localhost / private / link-local networks or a non-http scheme. */
    public static boolean isPrivateUrl(String url) {
        URI u;
        try {
            u = URI.create(url);
        } catch (IllegalArgumentException e) {
            return true;
        }
        if (!Set.of("http", "https").contains(String.valueOf(u.getScheme()).toLowerCase())) {
            return true;
        }
        String host = u.getHost();
        if (host == null || host.isEmpty() || Set.of("localhost", "localhost.localdomain").contains(host.toLowerCase())) {
            return true;
        }
        try {
            for (InetAddress a : InetAddress.getAllByName(host)) {
                if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                        || a.isMulticastAddress() || isUniqueLocal(a) || isCarrierNat(a)) {
                    return true;
                }
            }
        } catch (UnknownHostException e) {
            return false; // unresolvable: let the request fail normally
        }
        return false;
    }

    private static boolean isUniqueLocal(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 16 && (b[0] & 0xfe) == 0xfc;
    }

    private static boolean isCarrierNat(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;
    }

    public static String extract(String html) {
        String t = SKIP.matcher(html).replaceAll(" ");
        t = BLOCK.matcher(t).replaceAll("\n");
        t = TAG.matcher(t).replaceAll("");
        t = t.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'");
        StringBuilder sb = new StringBuilder();
        for (String line : t.split("\n")) {
            String l = line.replaceAll("[ \\t\\r\\f\\u000B]+", " ").strip();
            if (!l.isEmpty()) {
                sb.append(sb.isEmpty() ? "" : "\n").append(l);
            }
        }
        return sb.toString();
    }

    public String call(ToolContext ctx, Args a) throws Exception {
        if (isPrivateUrl(a.getUrl())) {
            return "error: blocked: private or local address not allowed: " + a.getUrl();
        }
        String url = a.getUrl();
        HttpResponse<byte[]> resp = null;
        for (int hop = 0; hop <= 3; hop++) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                    .header("user-agent", "coloop/0.1 (+https://coloop.local)")
                    .header("accept", "text/html,text/plain,*/*").GET().build();
            try {
                resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            } catch (java.net.http.HttpTimeoutException e) {
                return "error: timeout fetching " + a.getUrl();
            } catch (java.io.IOException e) {
                return "error: fetch failed: " + e.getMessage();
            }
            int code = resp.statusCode();
            if (code >= 300 && code < 400 && resp.headers().firstValue("location").isPresent() && hop < 3) {
                String target = URI.create(url).resolve(resp.headers().firstValue("location").get()).toString();
                if (isPrivateUrl(target)) {
                    return "error: fetch failed: redirect to private address blocked: " + target;
                }
                url = target;
                continue;
            }
            break;
        }
        if (resp.statusCode() >= 400) {
            return "error: HTTP " + resp.statusCode() + " for " + a.getUrl();
        }
        byte[] body = resp.body();
        String text = new String(body, 0, Math.min(body.length, 2_000_000), StandardCharsets.UTF_8);
        String ctype = resp.headers().firstValue("content-type").orElse("");
        if (ctype.contains("html") || text.stripLeading().toLowerCase().startsWith("<!doctype html")) {
            text = extract(text);
        } else {
            text = text.strip();
        }
        return text.length() > a.getMaxChars() ? text.substring(0, a.getMaxChars()) + "\n… [truncated]" : text;
    }
}
