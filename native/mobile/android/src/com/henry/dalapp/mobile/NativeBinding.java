package com.henry.dalapp.mobile;

import java.io.File;
import java.nio.charset.StandardCharsets;

/** Package-local: no Activity, Binder, WebView, intent extra or peer may own a handle. */
final class NativeBinding {
    static { System.loadLibrary("dalapp_mobile"); }
    private NativeBinding() {}

    static final class Failure extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        final String code;
        public Failure(String code) { super(code); this.code = code; }
    }

    static byte[] path(File file) {
        return file.getAbsolutePath().getBytes(StandardCharsets.UTF_8);
    }

    static native long start(byte[] home, byte[] owner, boolean create, ServiceConnections connections);
    static native byte[] upgrade37(byte[] home, byte[] owner, byte[] databases, byte[] files,
            ServiceConnections connections, ServiceConnections.Writer writer);
    static native byte[] repair37(byte[] home, byte[] owner, byte[] databases, byte[] files,
            ServiceConnections.Editable resources, ServiceConnections unlock);
    static native long startWith(byte[] home, byte[] owner, boolean create, ServiceConnections connections,
            ServiceConnections resources, HttpChannel httpChannel);
    static native long startBound(byte[] home, byte[] owner, ModelBinding binding);
    static native void provisionService(byte[] home, byte[] owner, byte[] expectedHome, byte[] definition);
    static native void configureService(byte[] home, byte[] owner, byte[] setting,
            ServiceConnections connections, ServiceConnections.Writer writer);
    static native void editService(long handle, byte[] setting, ServiceConnections.Writer writer, HttpChannel channel);
    static native byte[] portraits(long handle, byte[] request, byte[] image);
    static native byte[] toolSettings(long handle, byte[] request, ServiceConnections.Editable vault);
    static native byte[] previewTool(long handle, byte[] request, ServiceConnections vault, HttpChannel channel);
    static native byte[] browser(long handle, byte[] request, byte[] data, ServiceConnections.Editable vault);
    static native byte[] speech(long handle, byte[] request, byte[] audio, ServiceConnections.Editable vault, HttpChannel http);
    interface YamlCodec { byte[] decode(byte[] source); }
    static native byte[] networkSettings(long handle, byte[] request, ServiceConnections.Editable vault,
        HttpChannel channel, YamlCodec codec);
    static native void retireService(long handle, byte[] home, byte[] service, long revision);
    static native void removeService(byte[] home, byte[] owner, byte[] service, long revision);
    static native byte[] configureResource(byte[] home, byte[] owner, byte[] setting, ServiceConnections.Writer vault);
    static native void removeResource(byte[] home, byte[] owner, byte[] id, long revision);
    static native byte[] discoverModels(byte[] connection, HttpChannel httpChannel);
    static native byte[] exchange(long handle, byte[] request);
    static native long issueForwarder(long handle, byte[] target, Object token);
    static native byte[] forward(long handle, long origin, Object token, byte[] message);
    static native void destroyForwarder(long handle, long origin, Object token);
    static native byte[] importDocument(long handle, byte[] choice, byte[] data);
    static native byte[] documentPreview(byte[] data);
    static native byte[] releaseInfo(byte[] installed, byte[] location);
    static native byte[] workspaceDocument(long handle, byte[] read);
    static native void close(long handle);
    static native void wake(long handle);
    static native void readable(long handle, byte[] newDirectory);
    static native byte[] sample(long handle, byte[] newDirectory);
}
