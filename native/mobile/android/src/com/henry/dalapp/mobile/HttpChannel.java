package com.henry.dalapp.mobile;

/**
 * Streaming, multi-slot, per-request cancellable HTTP channel interface (A1).
 * The isolated candidate APK does not hold INTERNET permission and passes null;
 * authorized product builds and offline tests inject an implementation here.
 */
public interface HttpChannel {
    default byte[] webSystem(byte[] url) { return null; }
    default byte[] deviceAddresses() { return null; }
    /**
     * Thrown by {@link #open} ONLY when guaranteed that no network bytes were
     * dispatched to the upstream server (safe for caller-side retry or rejection).
     * Any other failure maps to Dispatch::Unknown and must never be auto-retried.
     */
    final class NotSentException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public NotSentException(String message) { super(message); }
    }

    /** Per-request incremental response stream; safe to cancel concurrently while blocked. */
    interface Stream {
        /** HTTP status code (100..599). */
        int status();
        /** Public web response metadata only, never cookies or authentication. */
        default byte[] webMetadata() { return null; }
        default byte[] mcpSession() { return null; }
        /**
         * Read up to {@code maxBytes} bytes from the live response stream.
         * Returns {@code null} on clean EOF. May block until the next chunk arrives.
         */
        byte[] read(int maxBytes) throws Exception;
        /** Immediately abort/close the underlying request or socket. */
        void cancel();
        /** Release resources after completion or error. */
        void close();
    }

    /**
     * A request registered before any blocking work. Transports must make open
     * interruptible or override prepare and cancel the underlying call directly.
     * Only an explicit pre-dispatch refusal can return false from connect.
     */
    interface Request extends Stream {
        /** Finish local setup, without sending this request. Rust checks the route again afterwards. */
        default boolean ready() throws Exception { return true; }
        boolean connect() throws Exception;
        default boolean connectWeb() throws Exception { return connect(); }
    }

    default Request prepare(byte[] method, byte[] url, byte[] headers, byte[] body, byte[] proxy) {
        return new Request() {
            private Thread opening;
            private Stream live;
            private boolean cancelled;

            public boolean connect() throws Exception {
                synchronized (this) {
                    if (cancelled) return false;
                    opening = Thread.currentThread();
                }
                Stream stream;
                try {
                    stream = open(method, url, headers, body, proxy);
                } catch (NotSentException refused) {
                    return false;
                } finally {
                    synchronized (this) {
                        opening = null;
                        if (cancelled) Thread.interrupted();
                    }
                }
                synchronized (this) {
                    live = java.util.Objects.requireNonNull(stream);
                    if (!cancelled) return true;
                }
                stream.cancel();
                throw new InterruptedException();
            }

            public int status() { return live.status(); }
            public byte[] webMetadata() { return live.webMetadata(); }
            public byte[] mcpSession() { return live.mcpSession(); }
            public byte[] read(int maxBytes) throws Exception { return live.read(maxBytes); }
            public void cancel() {
                Stream stream;
                synchronized (this) {
                    if (cancelled) return;
                    cancelled = true;
                    if (opening != null) opening.interrupt();
                    stream = live;
                }
                if (stream != null) stream.cancel();
            }
            public void close() {
                if (live != null) live.close();
            }
        };
    }

    /** Whether this channel is willing to dispatch requests to {@code url}. */
    boolean supports(byte[] url);

    /**
     * Open one streaming HTTP request. Each call returns an independent stream so
     * multiple assistants run concurrently without sharing a process-wide single slot.
     *
     * @param method      UTF-8 HTTP method ("POST" or "GET")
     * @param url         UTF-8 target URL
     * @param headersJson UTF-8 JSON array of [name, value] pairs
     * @param body        request body bytes (empty for GET)
     * @param proxy       optional UTF-8 proxy address, or null
     */
    Stream open(byte[] method, byte[] url, byte[] headersJson, byte[] body, byte[] proxy) throws Exception;
}
