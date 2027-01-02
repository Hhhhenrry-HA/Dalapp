package com.henry.dalapp.mobile;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Pattern;

/** Verifies immutable APK asset bytes; never writes, launches, or contacts a host. */
public final class LinuxPackageAssets {
    private static final String PREFIX = "dalapp-host-linux/";
    static final String MANIFEST = PREFIX + "manifest.json";
    private static final long MAX_MANIFEST = 4096;
    private static final long MAX_BINARY = 128L << 20;
    private static final int BUFFER_SIZE = 32 << 10;
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");

    public enum Code { UNAVAILABLE, PLATFORM, MANIFEST_PIN, MANIFEST_CONTENT, PAYLOAD_CONTENT, RESOURCE_IO }

    public static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        public final Code code;
        private Failure(Code code) { super(code.name()); this.code = code; }
    }

    /** Evidence of selection and verification, not permission to deploy. No extracted file. */
    public static final class Receipt {
        public final String architecture;
        public final long size;
        public final String sha256;
        private Receipt(String architecture, Stamp payload) {
            this.architecture = architecture;
            this.size = payload.size;
            this.sha256 = payload.sha256;
        }
    }

    @FunctionalInterface interface Source { InputStream open(String fixedResource) throws IOException; }

    static final class Stamp {
        private final long size;
        private final String sha256;
        Stamp(long size, String sha256) {
            this.size = size;
            this.sha256 = sha256;
        }
        boolean valid(long limit) {
            return size > 0 && size <= limit && canonicalDigest(sha256);
        }
    }

    /** Emitted only from the pinned, Python-validated canonical manifest at build time. */
    static final class Index {
        private final Stamp manifest;
        private final Stamp amd64;
        private final Stamp arm64;
        Index(Stamp manifest, Stamp amd64, Stamp arm64) {
            this.manifest = manifest;
            this.amd64 = amd64;
            this.arm64 = arm64;
        }
        String pin() { return manifest.sha256; }
    }

    enum Target {
        AMD64("amd64"), ARM64("arm64");
        final String name;
        Target(String name) { this.name = name; }

        static Target select(String os, String machine) throws Failure {
            if ("Linux".equals(os)) {
                if ("x86_64".equals(machine) || "amd64".equals(machine)) return AMD64;
                if ("aarch64".equals(machine) || "arm64".equals(machine)) return ARM64;
            }
            throw new Failure(Code.PLATFORM);
        }

        String resource() { return PREFIX + "dalapp-host-linux-" + name; }
    }

    private LinuxPackageAssets() {}

    /** The native SSH bootstrap needs only the small pinned index on cache hits. */
    static byte[] catalog(Source source, Index index) throws IOException {
        if (index == null || index.manifest == null || !index.manifest.valid(MAX_MANIFEST))
            throw new Failure(Code.UNAVAILABLE);
        byte[] buffer = new byte[(int) index.manifest.size];
        try (InputStream stream = source.open(MANIFEST)) {
            if (stream == null) throw new Failure(Code.RESOURCE_IO);
            new java.io.DataInputStream(stream).readFully(buffer);
            if (stream.read() != -1 || !hex(sha256().digest(buffer)).equals(index.pin()))
                throw new Failure(Code.MANIFEST_CONTENT);
        }
        return buffer;
    }

    static Receipt verify(Source source, Index index, String trustedPin, String os, String machine) throws Failure {
        if (index == null) throw new Failure(Code.UNAVAILABLE);
        Target target = Target.select(os, machine);
        if (index.manifest == null || !index.manifest.valid(MAX_MANIFEST) || !canonicalDigest(trustedPin)
                || !index.manifest.sha256.equals(trustedPin)) throw new Failure(Code.MANIFEST_PIN);
        Stamp payload = target == Target.AMD64 ? index.amd64 : index.arm64;
        if (payload == null || !payload.valid(MAX_BINARY)) throw new Failure(Code.PAYLOAD_CONTENT);
        verifyBytes(source, MANIFEST, index.manifest, Code.MANIFEST_CONTENT);
        verifyBytes(source, target.resource(), payload, Code.PAYLOAD_CONTENT);
        return new Receipt(target.name, payload);
    }

    private static boolean canonicalDigest(String value) { return value != null && DIGEST.matcher(value).matches(); }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(2 * bytes.length);
        for (byte value : bytes) {
            result.append(Character.forDigit((value >>> 4) & 15, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }

    private static void verifyBytes(Source source, String resource, Stamp expected, Code invalid) throws Failure {
        MessageDigest digest = sha256();
        byte[] buffer = new byte[BUFFER_SIZE];
        try (InputStream stream = source.open(resource)) {
            if (stream == null) throw new Failure(Code.RESOURCE_IO);
            long remaining = expected.size;
            while (remaining != 0) {
                int limit = (int) Math.min(remaining, buffer.length);
                int read = stream.read(buffer, 0, limit);
                if (read == -1) throw new Failure(invalid);
                if (read <= 0 || read > limit) throw new Failure(Code.RESOURCE_IO);
                digest.update(buffer, 0, read);
                remaining -= read;
            }
            if (stream.read() != -1 || !expected.sha256.equals(hex(digest.digest()))) {
                throw new Failure(invalid);
            }
        } catch (Failure e) {
            throw e;
        } catch (IOException e) {
            throw new Failure(Code.RESOURCE_IO);
        }
    }
}
