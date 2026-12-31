package com.coloop.tool.core;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Cooperative cancellation for one run. {@link #set()} interrupts every thread currently registered with
 * {@link #enter()} (model streams, tool threads), and notifies listeners (approval waits).
 */
public final class AbortSignal {
    private volatile boolean set;
    private final List<Thread> threads = new CopyOnWriteArrayList<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public boolean isSet() {
        return set;
    }

    public void set() {
        if (set) {
            return;
        }
        set = true;
        threads.forEach(Thread::interrupt);
        listeners.forEach(Runnable::run);
    }

    /** Register the current thread; close the returned handle when the interruptible section ends. */
    public AutoCloseable enter() {
        Thread t = Thread.currentThread();
        threads.add(t);
        if (set) {
            t.interrupt();
        }
        return () -> {
            threads.remove(t);
            Thread.interrupted(); // a late interrupt must not leak into unrelated work
        };
    }

    public void onAbort(Runnable r) {
        listeners.add(r);
        if (set) {
            r.run();
        }
    }

    public void removeListener(Runnable r) {
        listeners.remove(r);
    }
}
