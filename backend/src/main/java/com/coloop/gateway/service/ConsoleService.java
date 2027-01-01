package com.coloop.gateway.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

/** 构建好的控制台（classpath:static/index.html），每次请求都重新读取，重新构建后无需重启即可生效。 */
@Service
public class ConsoleService {
    static final String NO_DIST = """
            <!doctype html><meta charset="utf-8"><title>Coloop Gateway</title>
            <body style="font-family:system-ui;background:#0f1419;color:#d7dde4;padding:40px">
            <h2>Coloop Gateway is running</h2>
            <p>The web console has not been built yet. Run:</p>
            <pre style="background:#1a2129;padding:12px;border-radius:6px">cd frontend &amp;&amp; npm install &amp;&amp; npm run build</pre>
            <p>WebSocket endpoint: <code>/ws</code></p></body>""";

    public String indexHtml() {
        ClassPathResource index = new ClassPathResource("static/index.html");
        if (!index.exists()) {
            return NO_DIST;
        }
        try {
            return index.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            return NO_DIST;
        }
    }
}
