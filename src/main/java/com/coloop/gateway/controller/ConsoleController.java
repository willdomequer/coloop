package com.coloop.gateway.controller;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import com.coloop.gateway.service.ConsoleService;

import lombok.RequiredArgsConstructor;

/** Serves the Vue console's index.html for every history-mode route (assets are static resources). */
@Controller
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "coloop.mode", havingValue = "gateway")
@RequiredArgsConstructor
public class ConsoleController {
    private final ConsoleService console;

    @GetMapping({"/", "/chat", "/chat/**", "/sessions", "/memory", "/skills", "/cron", "/settings"})
    public ResponseEntity<String> index() {
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).cacheControl(CacheControl.noCache())
                .body(console.indexHtml());
    }
}
