package com.henry.dalapp.mobile;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Plain JVM; in-memory blobs are deliberately not ELF, never packaged or executed. */
public final class LinuxPackageProbe {
    private static final String PREFIX = "dalapp-host-linux/";
    private static final String MANIFEST = PREFIX + "manifest.json";
    private static final String AMD64 = PREFIX + "dalapp-host-linux-amd64";
    private static final String ARM64 = PREFIX + "dalapp-host-linux-arm64";

    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }

    private static String hash(byte[] bytes) throws Exception {
        StringBuilder hex = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) {
            hex.append(String.format("%02x", value & 255));
        }
        return hex.toString();
    }

    private static byte[] blob(Random random, int size) {
        byte[] bytes = new byte[size];
        random.nextBytes(bytes);
        bytes[0] = 'T';
        return bytes;
    }

    private static final class Assets implements LinuxPackageAssets.Source {
        final Map<String, byte[]> entries = new HashMap<>();
        final List<String> reads = new ArrayList<>();
        int closed, longest;

        Assets(byte[] manifest, byte[] amd64, byte[] arm64) {
            entries.put(MANIFEST, manifest);
            entries.put(AMD64, amd64);
            entries.put(ARM64, arm64);
        }

        @Override public InputStream open(String fixedResource) throws IOException {
            reads.add(fixedResource);
            byte[] bytes = entries.get(fixedResource);
            if (bytes == null) throw new FileNotFoundException(fixedResource);
            return new ByteArrayInputStream(bytes) {
                @Override public synchronized int read(byte[] destination, int start, int length) {
                    longest = Math.max(length, longest);
                    return super.read(destination, start, Math.min(length, 4093));
                }
                @Override public void close() { closed++; }
            };
        }
    }

    private static void fails(LinuxPackageAssets.Code code, Assets assets, LinuxPackageAssets.Index index,
                              String pin, String os, String machine) throws Exception {
        try {
            LinuxPackageAssets.verify(assets, index, pin, os, machine);
            throw new AssertionError("expected:" + code);
        } catch (LinuxPackageAssets.Failure e) {
            check(e.code == code, "expected:" + code + " actual:" + e.code);
        }
    }

    private static String entry(String name, byte[] bytes) throws Exception {
        return "{\"file\":\"" + name.substring(PREFIX.length()) + "\",\"sha256\":\"" + hash(bytes)
                + "\",\"size\":" + bytes.length + "}";
    }

    public static void main(String[] args) throws Exception {
        Random random = new Random(818253);
        byte[] amd64 = blob(random, 70001), arm64 = blob(random, 96007);
        byte[] manifest = ("{\"os\":\"linux\",\"program\":\"dalapp-host\",\"schema\":1,\"targets\":{\"amd64\":"
                + entry(AMD64, amd64) + ",\"arm64\":" + entry(ARM64, arm64) + "}}\n").getBytes(StandardCharsets.US_ASCII);
        String pin = hash(manifest);
        LinuxPackageAssets.Stamp manifestStamp = new LinuxPackageAssets.Stamp(manifest.length, pin);
        LinuxPackageAssets.Stamp amdStamp = new LinuxPackageAssets.Stamp(amd64.length, hash(amd64));
        LinuxPackageAssets.Stamp armStamp = new LinuxPackageAssets.Stamp(arm64.length, hash(arm64));
        LinuxPackageAssets.Index index = new LinuxPackageAssets.Index(manifestStamp, amdStamp, armStamp);

        for (String selector : new String[] {"amd64", "x86_64", "arm64", "aarch64"}) {
            Assets assets = new Assets(manifest, amd64, arm64);
            boolean arm = selector.startsWith("a") && !selector.equals("amd64");
            LinuxPackageAssets.Receipt receipt = LinuxPackageAssets.verify(assets, index, pin, "Linux", selector);
            check(receipt.architecture.equals(arm ? "arm64" : "amd64"), "target_selection");
            check(receipt.size == (arm ? arm64.length : amd64.length) && receipt.sha256.equals(hash(arm ? arm64 : amd64)), "receipt");
            check(assets.reads.equals(Arrays.asList(MANIFEST, arm ? ARM64 : AMD64)), "read_unselected_asset");
            check(assets.closed == 2 && assets.longest <= 32768, "unbounded_or_unclosed_stream");
        }

        Assets preflight = new Assets(manifest, amd64, arm64);
        fails(LinuxPackageAssets.Code.UNAVAILABLE, preflight, null, null, "Linux", "x86_64");
        fails(LinuxPackageAssets.Code.PLATFORM, preflight, index, pin, "Android", "aarch64");
        fails(LinuxPackageAssets.Code.PLATFORM, preflight, index, pin, "Linux", "../../arm64");
        fails(LinuxPackageAssets.Code.MANIFEST_PIN, preflight, index, hash(amd64), "Linux", "x86_64");
        fails(LinuxPackageAssets.Code.MANIFEST_PIN, preflight, index, pin.toUpperCase(java.util.Locale.ROOT), "Linux", "x86_64");
        LinuxPackageAssets.Index tooLarge = new LinuxPackageAssets.Index(manifestStamp,
                new LinuxPackageAssets.Stamp((128L << 20) + 1, hash(amd64)), armStamp);
        fails(LinuxPackageAssets.Code.PAYLOAD_CONTENT, preflight, tooLarge, pin, "Linux", "x86_64");
        check(preflight.reads.isEmpty(), "untrusted_selection_opened_assets");

        byte[] changed = manifest.clone();
        changed[10] ^= 1;
        Assets badManifest = new Assets(changed, amd64, arm64);
        fails(LinuxPackageAssets.Code.MANIFEST_CONTENT, badManifest, index, pin, "Linux", "aarch64");
        check(badManifest.reads.equals(Arrays.asList(MANIFEST)) && badManifest.closed == 1, "bad_manifest_opened_binary");
        Assets paddedManifest = new Assets(Arrays.copyOf(manifest, manifest.length + 1), amd64, arm64);
        fails(LinuxPackageAssets.Code.MANIFEST_CONTENT, paddedManifest, index, pin, "Linux", "aarch64");

        byte[] substituted = amd64.clone();
        substituted[16384] ^= 1;
        for (byte[] input : new byte[][] {substituted, Arrays.copyOf(amd64, amd64.length - 1),
                Arrays.copyOf(amd64, amd64.length + 1), arm64}) {
            Assets payload = new Assets(manifest, input, arm64);
            fails(LinuxPackageAssets.Code.PAYLOAD_CONTENT, payload, index, pin, "Linux", "x86_64");
            check(payload.closed == 2 && payload.reads.equals(Arrays.asList(MANIFEST, AMD64)), "failure_fell_back_or_leaked");
        }
        fails(LinuxPackageAssets.Code.RESOURCE_IO, new Assets(manifest, null, arm64), index, pin, "Linux", "amd64");
        System.out.println("Linux package JVM probe passed: pinned manifest, architecture aliases, bounded selected stream, absence and tamper rejection");
    }
}
