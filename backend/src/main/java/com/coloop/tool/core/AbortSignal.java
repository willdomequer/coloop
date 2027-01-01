package com.coloop.tool.core;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 单次运行的协作式取消。{@link #set()} 会中断当前通过 {@link #enter()} 注册的所有线程
 * （模型流、工具线程），并通知监听器（审批等待）。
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

    /** 注册当前线程；可中断区段结束时关闭返回的句柄。 */
    public AutoCloseable enter() {
        Thread t = Thread.currentThread();
        threads.add(t);
        if (set) {
            t.interrupt();
        }
        return () -> {
            threads.remove(t);
            Thread.interrupted(); // 迟到的中断不能泄漏到无关的工作中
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
