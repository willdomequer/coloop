package com.coloop.llm.provider;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.function.Consumer;

import com.coloop.common.ColoopException;
import com.coloop.llm.model.ChatRequest;
import com.coloop.llm.model.LlmEvent;

import lombok.Getter;

/**
 * Deterministic scripted provider for tests and offline runs. Each step is a list of items: a String becomes a
 * TextDelta, an LlmEvent is emitted as-is; StreamEnd is appended unless the step has one.
 */
public class FakeProvider implements Provider {
    private final LinkedList<List<Object>> script = new LinkedList<>();
    @Getter
    private final List<ChatRequest> calls = new ArrayList<>();
    private final long delayMillis;

    public FakeProvider(List<List<Object>> steps) {
        this(steps, 0);
    }

    public FakeProvider(List<List<Object>> steps, long delayMillis) {
        steps.forEach(s -> script.add(new ArrayList<>(s)));
        this.delayMillis = delayMillis;
    }

    @SafeVarargs
    public static FakeProvider of(List<Object>... steps) {
        return new FakeProvider(Arrays.asList(steps));
    }

    public synchronized void add(List<Object> step) {
        script.add(new ArrayList<>(step));
    }

    @Override
    public void stream(ChatRequest request, Consumer<LlmEvent> sink) {
        List<Object> step;
        synchronized (this) {
            calls.add(request);
            if (script.isEmpty()) {
                throw new ColoopException("FakeProvider script exhausted");
            }
            step = script.removeFirst();
        }
        boolean sawEnd = false;
        for (Object item : step) {
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new com.coloop.common.AbortedException();
                }
            }
            if (item instanceof String s) {
                sink.accept(new LlmEvent.TextDelta(s));
            } else if (item instanceof LlmEvent ev) {
                sawEnd |= ev instanceof LlmEvent.StreamEnd;
                sink.accept(ev);
            }
        }
        if (!sawEnd) {
            sink.accept(new LlmEvent.StreamEnd("stop"));
        }
    }
}
