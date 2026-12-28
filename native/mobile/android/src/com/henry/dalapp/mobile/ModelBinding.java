package com.henry.dalapp.mobile;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Explicit trusted app assembly, never deserialized from an owner intent or exposed across IPC. */
public final class ModelBinding {
    public enum Protocol {
        CHAT_COMPLETIONS("chat_completions"), RESPONSES("responses"),
        MESSAGES("messages"), GENERATE_CONTENT("generate_content");

        private final String wire;
        Protocol(String wire) { this.wire = wire; }
    }

    @FunctionalInterface public interface Transport {
        /**
         * Handle one operation only. `model` is non-null only for a model-addressed protocol.
         * Return owned raw protocol frames (do not mutate the result), not an interpreted answer.
         * No retries, resident reentry or waiting on the app worker. Respect interruption and
         * release resources.
         */
        byte[] send(String operation, String model, byte[] body) throws Exception;
    }

    private static final ThreadLocal<Boolean> CALLBACK = new ThreadLocal<>();
    private static final AtomicReference<Call> ACTIVE = new AtomicReference<>();
    // One running callback across the process, not one per reopen. If one ignores interrupt,
    // the occupied slot rejects other requests instead of adding threads or queueing effects.
    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), work -> {
                Thread thread = new Thread(work, "dalapp-model-transport");
                thread.setDaemon(true);
                return thread;
            });
    static { EXECUTOR.allowCoreThreadTimeOut(true); }

    // JNI reads immutable metadata from the same object that owns the callback.
    private final byte[] home;
    private final byte[] service;
    private final long revision;
    private final byte[] protocol;
    private final Transport transport;

    public ModelBinding(String home, String service, long revision, Protocol protocol, Transport transport) {
        this.home = Objects.requireNonNull(home).getBytes(StandardCharsets.UTF_8);
        this.service = Objects.requireNonNull(service).getBytes(StandardCharsets.UTF_8);
        this.revision = revision;
        this.protocol = Objects.requireNonNull(protocol).wire.getBytes(StandardCharsets.UTF_8);
        this.transport = Objects.requireNonNull(transport);
    }

    static boolean inCallback() { return CALLBACK.get() != null; }

    private static final class Call extends FutureTask<byte[]> {
        Call(Transport transport, byte[] operation, byte[] model, byte[] body) {
            super(() -> {
                CALLBACK.set(true);
                try {
                    return transport.send(new String(operation, StandardCharsets.UTF_8),
                            model == null ? null : new String(model, StandardCharsets.UTF_8), body);
                } finally {
                    CALLBACK.remove();
                }
            });
        }

        @Override public void run() {
            try { super.run(); } finally { ACTIVE.compareAndSet(this, null); }
        }

        @SuppressWarnings("unused") // JNI polls the worker cancellation signal between waits.
        private boolean ready(long milliseconds) throws Exception {
            try {
                get(milliseconds, TimeUnit.MILLISECONDS);
                return true;
            } catch (TimeoutException e) {
                return false;
            }
        }

        @SuppressWarnings("unused")
        private void release() {
            if (!cancel(true) && !isCancelled()) {
                // Completed means the callback returned. An interrupted invocation keeps
                // its slot until actual exit, even after the Resident has stopped.
                ACTIVE.compareAndSet(this, null);
            }
        }
    }

    @SuppressWarnings("unused") // Invoked from the private JNI bridge.
    private Call begin(byte[] operation, byte[] model, byte[] body) {
        Call call = new Call(transport, operation, model, body);
        if (!ACTIVE.compareAndSet(null, call)) throw new IllegalStateException("transport_busy");
        try {
            EXECUTOR.execute(call);
        } catch (RuntimeException | Error e) {
            ACTIVE.compareAndSet(call, null);
            throw e;
        }
        return call;
    }
}
