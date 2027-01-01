package com.coloop.gateway.service;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

import com.coloop.common.ColoopHome;
import com.coloop.common.Json;
import com.coloop.config.ColoopConfig;
import com.coloop.config.ConfigService;

/**
 * 作为操作系统进程的 gateway：其 token、让 CLI 找到运行中 gateway 的 pid 文件（{@code <home>/gateway.json}）、
 * 优雅停止（SIGTERM → Spring 排空正在执行的轮次），以及绑定地址安全检查。
 */
public final class GatewayProcess {
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Running(long pid, String host, int port) {
    }

    private GatewayProcess() {
    }

    public static String newToken() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** 仅生成一次 gateway token 并存入 coloop.toml（权限 0600）。 */
    public static String ensureToken(ColoopConfig cfg) {
        if (cfg.getGateway().getToken() == null || cfg.getGateway().getToken().isBlank()) {
            cfg.getGateway().setToken(newToken());
            ColoopConfig disk = ConfigService.load();
            disk.getGateway().setToken(cfg.getGateway().getToken());
            ConfigService.save(disk);
        }
        return cfg.getGateway().getToken();
    }

    public static boolean isLoopback(String host) {
        if ("localhost".equals(host)) {
            return true;
        }
        try {
            // 只接受字面量地址：此处绝不解析主机名
            return host.matches("[0-9.:a-fA-F]+") && InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    public static String dashboardUrl(String host, int port, String token) {
        String h = "0.0.0.0".equals(host) || "::".equals(host) ? "127.0.0.1" : host;
        return "http://" + h + ":" + port + "/#token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
    }

    public static Path pidPath() {
        return ColoopHome.path().resolve("gateway.json");
    }

    /** 运行中的 gateway（前提是其 pid 文件存在且进程存活）。 */
    public static Optional<Running> readRunning() {
        try {
            Map<String, Object> d = Json.readMap(Files.readString(pidPath()));
            long pid = ((Number) d.get("pid")).longValue();
            if (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                return Optional.of(new Running(pid, String.valueOf(d.get("host")), ((Number) d.get("port")).intValue()));
            }
        } catch (IOException | RuntimeException ignored) {
            // 没有（有效的）pid 文件
        }
        return Optional.empty();
    }

    public static void writePid(String host, int port) throws IOException {
        Files.createDirectories(pidPath().getParent());
        Files.writeString(pidPath(), Json.write(Map.of("pid", ProcessHandle.current().pid(), "host", host, "port", port)));
    }

    /** 若 pid 文件属于本进程则删除。 */
    public static void removePid() {
        try {
            Map<String, Object> d = Json.readMap(Files.readString(pidPath()));
            if (((Number) d.get("pid")).longValue() == ProcessHandle.current().pid()) {
                Files.deleteIfExists(pidPath());
            }
        } catch (IOException | RuntimeException ignored) {
            // 已不存在
        }
    }

    /** 向运行中的 gateway 发送 SIGTERM 并等待其退出。 */
    public static boolean stopRunning(double timeoutS) {
        Optional<Running> info = readRunning();
        if (info.isEmpty()) {
            return false;
        }
        Optional<ProcessHandle> ph = ProcessHandle.of(info.get().pid());
        if (ph.isEmpty()) {
            return true;
        }
        ph.get().destroy();
        try {
            ph.get().onExit().get((long) (timeoutS * 1000), java.util.concurrent.TimeUnit.MILLISECONDS);
            return true;
        } catch (Exception e) {
            return !ph.get().isAlive();
        }
    }
}
