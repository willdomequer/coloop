package com.coloop.llm.provider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.coloop.common.AbortedException;
import com.coloop.common.AuthException;
import com.coloop.common.ContextOverflowException;
import com.coloop.common.RetryableException;
import com.coloop.llm.model.ChatRequest;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.model.LlmStream;

import lombok.Getter;

/** Primary + fallback chain: retries transient errors with backoff (never mid-stream), then falls back. */
public class ModelRouter implements LlmStream {
    @Getter
    private final Map.Entry<String, Provider> primary;
    @Getter
    private final List<Map.Entry<String, Provider>> fallback;
    @Getter
    private final int maxRetries;
    @Getter
    private final double backoffBase;
    @Getter
    private volatile String lastUsed;

    public ModelRouter(String spec, Provider provider) {
        this(Map.entry(spec, provider), List.of(), 2, 0.5);
    }

    public ModelRouter(Map.Entry<String, Provider> primary, List<Map.Entry<String, Provider>> fallback,
                       int maxRetries, double backoffBase) {
        this.primary = primary;
        this.fallback = List.copyOf(fallback);
        this.maxRetries = maxRetries;
        this.backoffBase = backoffBase;
    }

    public void clearLastUsed() {
        lastUsed = null;
    }

    @Override
    public void stream(ChatRequest request, Consumer<LlmEvent> sink) {
        List<Map.Entry<String, Provider>> chain = new ArrayList<>();
        chain.add(primary);
        chain.addAll(fallback);
        RetryableException last = null;
        for (var entry : chain) {
            int attempt = 0;
            while (true) {
                boolean[] sent = {false};
                try {
                    entry.getValue().stream(request, ev -> {
                        sent[0] = true;
                        sink.accept(ev);
                    });
                    lastUsed = entry.getKey();
                    return;
                } catch (RetryableException e) {
                    last = e;
                    if (sent[0] || attempt >= maxRetries) {
                        break;
                    }
                    attempt++;
                    if (backoffBase > 0) {
                        try {
                            Thread.sleep((long) (backoffBase * 1000 * Math.pow(2, attempt - 1)));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new AbortedException();
                        }
                    }
                } catch (AuthException | ContextOverflowException e) {
                    throw e;
                }
            }
        }
        throw last != null ? last : new RetryableException("no provider available");
    }
}
