package com.henry.dalapp.mobile;

import java.io.File;

/** Only the application's serial worker uses this; views are request producers. */
final class ResidentSession {
    private long handle;

    boolean isOpen() { return handle != 0; }

    private static void requireOutsideCallback() {
        if (ModelBinding.inCallback()) throw new IllegalStateException("transport_reentry");
    }

    void start(File home, byte[] owner, boolean create, ServiceConnections connections) {
        requireOutsideCallback();
        if (isOpen()) throw new IllegalStateException("already_open");
        handle = NativeBinding.start(NativeBinding.path(home), owner, create, connections);
    }

    void startWith(File home, byte[] owner, boolean create, ServiceConnections connections,
            ServiceConnections resources, HttpChannel httpChannel) {
        requireOutsideCallback();
        if (isOpen()) throw new IllegalStateException("already_open");
        handle = NativeBinding.startWith(NativeBinding.path(home), owner, create, connections, resources, httpChannel);
    }

    void startBound(File home, byte[] owner, ModelBinding binding) {
        requireOutsideCallback();
        if (isOpen()) throw new IllegalStateException("already_open");
        handle = NativeBinding.startBound(NativeBinding.path(home), owner, binding);
    }

    void provisionService(File home, byte[] owner, byte[] expectedHome, byte[] definition) {
        requireOutsideCallback();
        if (isOpen()) throw new IllegalStateException("already_open");
        NativeBinding.provisionService(NativeBinding.path(home), owner, expectedHome, definition);
    }

    void configureService(File home, byte[] owner, byte[] setting, ServiceConnections connections,
            ServiceConnections.Writer writer) {
        requireOutsideCallback();
        if (isOpen()) throw new IllegalStateException("already_open");
        NativeBinding.configureService(NativeBinding.path(home), owner, setting, connections, writer);
    }

    void editService(byte[] setting, ServiceConnections.Writer writer, HttpChannel channel) {
        NativeBinding.editService(current(), setting, writer, channel);
    }

    void retireService(byte[] home, byte[] service, long revision) {
        NativeBinding.retireService(current(), home, service, revision);
    }

    byte[] portraits(byte[] request, byte[] image) {
        return NativeBinding.portraits(current(), request, image);
    }

    byte[] toolSettings(byte[] request, ServiceConnections.Editable vault) {
        return NativeBinding.toolSettings(current(), request, vault);
    }

    byte[] previewTool(byte[] request, ServiceConnections vault, HttpChannel channel) {
        return NativeBinding.previewTool(current(), request, vault, channel);
    }

    byte[] networkSettings(byte[] request, ServiceConnections.Editable vault, HttpChannel channel,
            NativeBinding.YamlCodec codec) {
        return NativeBinding.networkSettings(current(), request, vault, channel, codec);
    }

    void removeService(File home, byte[] owner, byte[] service, long revision) {
        requireOutsideCallback();
        if (isOpen()) throw new IllegalStateException("already_open");
        NativeBinding.removeService(NativeBinding.path(home), owner, service, revision);
    }

    byte[] configureResource(File home, byte[] owner, byte[] setting, ServiceConnections.Writer vault) {
        java.util.Objects.requireNonNull(vault);
        requireOutsideCallback();
        if (isOpen()) throw new IllegalStateException("already_open");
        return NativeBinding.configureResource(NativeBinding.path(home), owner, setting, vault);
    }

    void removeResource(File home, byte[] owner, byte[] id, long revision) {
        requireOutsideCallback();
        if (isOpen()) throw new IllegalStateException("already_open");
        NativeBinding.removeResource(NativeBinding.path(home), owner, id, revision);
    }

    byte[] discoverModels(byte[] connection, HttpChannel httpChannel) {
        requireOutsideCallback();
        return NativeBinding.discoverModels(connection, httpChannel);
    }

    private long current() {
        requireOutsideCallback();
        if (!isOpen()) throw new IllegalStateException("not_open");
        return handle;
    }

    static final class Forwarder {
        private final long handle;
        private final Object token;
        final long origin;

        private Forwarder(long handle, Object token, long origin) {
            this.handle = handle;
            this.token = token;
            this.origin = origin;
        }
    }

    Forwarder issueForwarder(byte[] target) {
        long handle = current();
        Object token = new Object();
        return new Forwarder(handle, token, NativeBinding.issueForwarder(handle, target, token));
    }

    byte[] forward(Forwarder binding, byte[] message) {
        requireOutsideCallback();
        return NativeBinding.forward(binding.handle, binding.origin, binding.token, message);
    }

    void destroyForwarder(Forwarder binding) {
        requireOutsideCallback();
        NativeBinding.destroyForwarder(binding.handle, binding.origin, binding.token);
    }

    byte[] exchange(byte[] request) { return NativeBinding.exchange(current(), request); }
    byte[] speech(byte[] request, byte[] audio, ServiceConnections.Editable vault, HttpChannel http, byte[][] failure) {
        return NativeBinding.speech(current(), request, audio, vault, http, failure);
    }
    byte[] browser(byte[] request, byte[] bytes, ServiceConnections.Editable vault) {
        return NativeBinding.browser(current(), request, bytes, vault);
    }
    byte[] importDocument(byte[] choice, byte[] data) { return NativeBinding.importDocument(current(), choice, data); }
    byte[] workspaceDocument(byte[] read) { return NativeBinding.workspaceDocument(current(), read); }
    void wake() { NativeBinding.wake(current()); }
    void readable(File dir) { NativeBinding.readable(current(), NativeBinding.path(dir)); }
    byte[] sample(File dir) { return NativeBinding.sample(current(), NativeBinding.path(dir)); }

    void close() {
        requireOutsideCallback();
        if (!isOpen()) return;
        long closing = handle;
        handle = 0;
        NativeBinding.close(closing);
    }
}
