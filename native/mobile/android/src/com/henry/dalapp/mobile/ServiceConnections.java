package com.henry.dalapp.mobile;

/**
 * Saved service connections (address, protocol, credential, proxy), read by the
 * native assembly on every start. Process-local; never handed to a view or IPC.
 */
interface ServiceConnections {
    /** Saved bytes, null when absent, or an empty array when present but unreadable. */
    byte[] load(byte[] service);

    interface Writer {
        void save(byte[] slot, byte[] value) throws Exception;
    }

    interface Editable extends ServiceConnections, Writer {
        default boolean cancelled() { return Thread.currentThread().isInterrupted(); }
        void forgetBoth(String service) throws Exception;
    }
}
