package dalapp.probe;

import java.io.File;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Probe only. On Android pass a private cache directory from a worker thread. */
public final class NativeProbe {
    static { System.loadLibrary("dalapp_embedded_probe"); }
    private static native boolean exercise(String root, NativeProbe listener, boolean forwarded);
    private static native void unsubscribe(long id);
    private static native void stop(long id);
    private static native byte[] readChunk(long id, int offset);
    static native void restart(String root, int point, boolean verify);

    private final boolean cancel;
    private long session;
    private int notifications;
    private int chunks;

    private NativeProbe(boolean cancel) { this.cancel = cancel; }

    private void onChange(long id) {
        if (++notifications != 1) throw new AssertionError("subscription outlived release");
        session = id;
        unsubscribe(id);
        if (cancel) stop(id);
    }

    private void onResult(long id, int length, String expected) throws NoSuchAlgorithmException {
        if (cancel || id != session) throw new AssertionError("wrong recipient");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        int offset = 0;
        while (offset < length) {
            byte[] data = readChunk(id, offset);
            if (data.length == 0 || data.length > 65536) throw new AssertionError("chunk bound");
            digest.update(data);
            offset += data.length;
            chunks++;
        }
        StringBuilder actual = new StringBuilder();
        for (byte b : digest.digest()) {
            actual.append(Character.forDigit((b & 255) >>> 4, 16));
            actual.append(Character.forDigit(b & 15, 16));
        }
        if (offset != length || !expected.contentEquals(actual)) throw new AssertionError("wrong version");
    }

    public static void verify(File directory) {
        for (boolean cancel : new boolean[]{false, true}) {
            NativeProbe callback = new NativeProbe(cancel);
            boolean delivered = exercise(directory.getAbsolutePath(), callback, cancel);
            if (delivered == cancel || callback.notifications != 1 || callback.chunks != (cancel ? 0 : 2)) {
                throw new AssertionError("unexpected result");
            }
            try {
                readChunk(callback.session, 0);
                throw new AssertionError("closed handle remained readable");
            } catch (IllegalStateException expected) {
                // The native session is gone when the original call returns.
            }
        }
    }

    public static void main(String[] args) {
        verify(new File(args[0]));
        System.out.println("JNI: direct + relay, unsubscribe, cancel, two chunks, expired handles OK");
    }
}
