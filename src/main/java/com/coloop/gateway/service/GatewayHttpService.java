package com.coloop.gateway.service;

import java.util.Map;

import org.springframework.stereotype.Service;

import com.coloop.app.GatewayRuntime;
import com.coloop.channel.webhook.WebhookChannel;
import com.coloop.gateway.protocol.Protocol;

import lombok.RequiredArgsConstructor;

/** Logic behind the gateway's HTTP endpoints. */
@Service
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "coloop.mode", havingValue = "gateway")
@RequiredArgsConstructor
public class GatewayHttpService {
    public record Result(int status, Map<String, Object> body) {
    }

    private final GatewayRuntime runtime;

    public Map<String, Object> health() {
        return Map.of("ok", true, "protocol", Protocol.VERSION, "draining", runtime.getGateway().isDraining());
    }

    public Result webhook(byte[] body, String signature) {
        var router = runtime.getChannels();
        if (router == null || !(router.getAdapters().get("webhook") instanceof WebhookChannel ch)) {
            return new Result(404, Map.of("error", "webhook channel disabled"));
        }
        WebhookChannel.HttpResult r = ch.handleHttp(body, signature);
        return new Result(r.status(), r.body());
    }
}
