package com.coloop.gateway.controller;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.coloop.gateway.service.GatewayHttpService;

import lombok.RequiredArgsConstructor;

/** HTTP surface of the gateway. Controllers only translate HTTP ↔ service calls. */
@RestController
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "coloop.mode", havingValue = "gateway")
@RequiredArgsConstructor
public class GatewayController {
    private final GatewayHttpService http;

    @GetMapping("/api/health")
    public Map<String, Object> health() {
        return http.health();
    }

    @PostMapping("/api/channels/webhook")
    public ResponseEntity<Map<String, Object>> webhook(@RequestBody(required = false) byte[] body,
                                                       @RequestHeader(value = "X-Coloop-Signature", required = false) String signature) {
        GatewayHttpService.Result r = http.webhook(body == null ? new byte[0] : body, signature);
        return ResponseEntity.status(r.status()).body(r.body());
    }
}
