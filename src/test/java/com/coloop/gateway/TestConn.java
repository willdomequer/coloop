package com.coloop.gateway;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.coloop.gateway.protocol.Connection;

/** In-process connection that records frames; optional reaction to each frame. */
public class TestConn implements Connection {
    public final List<Map<String, Object>> frames = new CopyOnWriteArrayList<>();
    private final String id;
    public volatile Consumer<Map<String, Object>> onFrame = f -> { };

    public TestConn(String id) {
        this.id = id;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public void send(Map<String, Object> frame) {
        frames.add(frame);
        onFrame.accept(frame);
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> events(String event) {
        return frames.stream().filter(f -> event.equals(f.get("event"))).map(f -> (Map<String, Object>) f.get("payload")).toList();
    }

    public List<Map<String, Object>> agent(Predicate<Map<String, Object>> filter) {
        return events("agent").stream().filter(filter).toList();
    }

    public static void until(java.util.function.BooleanSupplier cond, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > end) {
                throw new AssertionError("condition not met in " + ms + "ms");
            }
            Thread.sleep(10);
        }
    }
}
