package com.coloop.config;

import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

import com.coloop.app.AgentRuntime;
import com.coloop.app.GatewayRuntime;
import com.coloop.audit.service.AuditService;
import com.coloop.cron.service.CronService;
import com.coloop.gateway.ws.GatewaySocketHandler;
import com.coloop.session.service.SessionService;

import lombok.extern.slf4j.Slf4j;

/** Beans of gateway mode ({@code coloop.mode=gateway}): runtime, WebSocket endpoint, lifecycle. */
@Slf4j
@Configuration
@ConditionalOnProperty(name = "coloop.mode", havingValue = "gateway")
public class GatewayConfiguration {
    private GatewayRuntime runtime;

    @Bean
    @org.springframework.context.annotation.DependsOn("schemaService")
    public GatewayRuntime gatewayRuntime(ColoopConfig cfg, SessionService sessions, AuditService audit, CronService cron,
                                         @Value("${coloop.workspace:.}") String workspace,
                                         @Value("${coloop.model:}") String model) {
        Path ws = Path.of(workspace).toAbsolutePath().normalize();
        AgentRuntime agent = AgentRuntime.builder().config(cfg).workspace(ws).model(model).sessions(sessions).audit(audit)
                .cron(cron).build();
        runtime = new GatewayRuntime(agent, ws, cron, GatewayRuntime.configuredChannels(cfg, w -> log.warn(w)));
        return runtime;
    }

    /** Scheduler and channels start once the web server is up. */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void startServices() {
        if (runtime != null) {
            runtime.start();
        }
    }

    @Bean
    public ServletServerContainerFactoryBean webSocketContainer() {
        ServletServerContainerFactoryBean c = new ServletServerContainerFactoryBean();
        c.setMaxTextMessageBufferSize(4 * 1024 * 1024);
        c.setMaxSessionIdleTimeout(0L);
        return c;
    }

    @Configuration
    @EnableWebSocket
    @ConditionalOnProperty(name = "coloop.mode", havingValue = "gateway")
    static class GatewaySocketRegistrar implements WebSocketConfigurer {
        private final GatewayRuntime runtime;
        private final ColoopConfig cfg;

        GatewaySocketRegistrar(GatewayRuntime runtime, ColoopConfig cfg) {
            this.runtime = runtime;
            this.cfg = cfg;
        }

        @Override
        public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
            registry.addHandler(new GatewaySocketHandler(runtime.getGateway(), runtime.getDispatcher(),
                    cfg.getGateway().getToken()), "/ws").setAllowedOriginPatterns("*");
        }
    }

    @jakarta.annotation.PreDestroy
    public void drain() {
        if (runtime != null) {
            runtime.stop(10.0); // drain on SIGTERM / Ctrl+C
        }
    }
}
