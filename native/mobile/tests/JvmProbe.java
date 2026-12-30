package com.henry.dalapp.mobile;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Runs real SQLite and JNI; no Android runtime or model stand-in. */
public final class JvmProbe {
    private static final ServiceConnections NONE = service -> null;
    static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    static String text(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
    static final byte[] IDENTIFY = utf8("{\"protocol\":1,\"intent\":{\"action\":\"identify\"}}");

    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    static void fails(String code, Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("expected_failure:" + code);
        } catch (NativeBinding.Failure e) {
            check(code.equals(e.code), "expected:" + code + " actual:" + e.code);
        }
    }

    static String field(String response, String key) {
        Matcher match = Pattern.compile("\"" + key + "\":\"([^\"\\\\]+)\"").matcher(response);
        check(match.find(), "missing_field:" + key);
        return match.group(1);
    }

    static byte[] intent(String home, String action, String args) {
        return utf8("{\"protocol\":1,\"home\":\"" + home + "\",\"intent\":{\"action\":\"" + action + "\"" + args + "}}");
    }

    // A view has no handles and owns no shutdown path, just like a trusted app caller.
    private static final class View implements AutoCloseable {
        private ResidentSession app;
        View(ResidentSession app) { this.app = app; }
        String exchange(byte[] request) { return text(app.exchange(request)); }
        @Override public void close() { app = null; }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(2 * bytes.length);
        for (byte b : bytes) result.append(String.format("%02x", b & 0xff));
        return result.toString();
    }

    private static void sample(Path root, byte[] owner, byte[] wrong) throws Exception {
        File homeDir = root.resolve("隔离家 🐇").toFile();
        byte[] path = NativeBinding.path(homeDir);
        fails("storage", () -> NativeBinding.start(path, owner, false, NONE));
        check(!homeDir.exists(), "reopen_created_home");
        fails("invalid", () -> NativeBinding.start(path, new byte[31], true, NONE));
        check(!homeDir.exists(), "invalid_key_created_home");

        ResidentSession session = new ResidentSession();
        session.start(homeDir, owner, true, NONE);
        String home;
        String assistant;
        String name = "隔离-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            fails("locked", () -> NativeBinding.start(path, owner, false, NONE));
            try (View first = new View(session)) {
                home = field(first.exchange(IDENTIFY), "home");
                assistant = field(first.exchange(intent(home, "create", ",\"name\":\"" + name + "\"")), "assistant");
            }
            try (View second = new View(session)) {
                String contacts = second.exchange(intent(home, "contacts", ",\"limit\":20"));
                check(contacts.contains(assistant) && contacts.contains(name), "new_view_did_not_see_contact");
            }
            session.wake();
            String target = ",\"target\":{\"home\":\"" + home + "\",\"assistant\":\"" + assistant + "\"}";
            check(text(session.exchange(intent(home, "models", target))).contains("\"available\":[]"), "unexpected_models");
            String request = UUID.randomUUID().toString();
            check(text(session.exchange(intent(home, "send", target + ",\"request\":\"" + request + "\",\"selection\":0,\"policy\":1,\"history\":0,\"text\":\"临时输入\"")))
                    .equals("{\"error\":\"missing\"}"), "no_model_must_reject");
            check(!text(session.exchange(intent(home, "history", target + ",\"limit\":20"))).contains("临时输入"), "orphan_turn");
            check(text(session.exchange(intent(UUID.randomUUID().toString(), "contacts", ",\"limit\":20")))
                    .equals("{\"error\":\"denied\"}"), "wrong_home");
            check(text(session.exchange(new byte[(1 << 20) + 1])).equals("{\"error\":\"budget\"}"), "exchange_budget");

            String project = field(text(session.exchange(intent(home, "project", target + ",\"name\":\"notes\""))), "id");
            String destination = ",\"project\":\"" + project + "\",\"name\":\"会议记录.bin\"";
            String prepared = text(session.exchange(intent(home, "prepare_import", target + destination)));
            check(prepared.startsWith("{\"ok\":{"), "missing_import_scope");
            byte[] choice = utf8(prepared.substring(6, prepared.length() - 1));
            // Owner imports use the attachment limit, not the smaller tool-write limit.
            final int maxImport = 20 << 20;
            fails("budget", () -> session.importDocument(choice, new byte[maxImport + 1]));
            byte[] document = new byte[maxImport];
            new SecureRandom().nextBytes(document);
            String version = text(session.importDocument(choice, document));
            check(field(version, "digest").equals(hex(MessageDigest.getInstance("SHA-256").digest(document))), "wrong_import_bytes");
            fails("stale", () -> session.importDocument(choice, document));
            check(field(text(session.exchange(intent(home, "file_head", destination))), "id").equals(field(version, "id")), "wrong_import_version");
            String listing = text(session.exchange(intent(home, "project_files", target + ",\"project\":\"" + project + "\",\"query\":\"会议\"")));
            check(listing.contains("\"writable\":true") && field(listing, "id").equals(field(version, "id")), "import_not_in_project");
            Path readable = root.resolve("readable");
            session.readable(readable.toFile());
            check(text(Files.readAllBytes(readable.resolve("history.txt"))).contains(name), "readable_missing_contact");
            Path sample = root.resolve("sample");
            String seal = text(session.sample(sample.toFile()));
            check(field(seal, "source_home").equals(home), "wrong_seal_home");
            String manifestHash = hex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(sample.resolve("manifest.json"))));
            check(field(seal, "manifest_sha256").equals(manifestHash), "wrong_seal_digest");
        } finally {
            session.close();
        }
        fails("storage", () -> NativeBinding.start(path, owner, true, NONE));
        fails("denied", () -> NativeBinding.start(path, wrong, false, NONE));
        session.start(homeDir, owner, false, NONE);
        try {
            check(field(text(session.exchange(IDENTIFY)), "home").equals(home), "identity_reset");
            check(text(session.exchange(intent(home, "contacts", ",\"limit\":20"))).contains(assistant), "contact_reset");
        } finally {
            session.close();
        }

        ExecutorService parallel = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch launch = new CountDownLatch(1);
            Callable<Long> start = () -> {
                launch.await();
                try { return NativeBinding.start(path, owner, false, NONE); }
                catch (NativeBinding.Failure e) { check("locked".equals(e.getMessage()), "parallel_start_error"); return 0L; }
            };
            Future<Long> a = parallel.submit(start);
            Future<Long> b = parallel.submit(start);
            launch.countDown();
            long h1 = a.get(), h2 = b.get();
            check((h1 == 0) != (h2 == 0), "more_than_one_live_handle");
            long old = h1 | h2;
            CountDownLatch closing = new CountDownLatch(1);
            Callable<Boolean> close = () -> {
                closing.await();
                try { NativeBinding.close(old); return true; }
                catch (NativeBinding.Failure e) { check("stale".equals(e.getMessage()), "parallel_close_error"); return false; }
            };
            Future<Boolean> ca = parallel.submit(close);
            Future<Boolean> cb = parallel.submit(close);
            closing.countDown();
            check(ca.get() != cb.get(), "more_than_one_close");
            long live = NativeBinding.start(path, owner, false, NONE);
            try {
                check(live != old, "reused_handle");
                fails("stale", () -> NativeBinding.exchange(old, IDENTIFY));
                fails("stale", () -> NativeBinding.close(old));
                fails("stale", () -> NativeBinding.wake(0));
                fails("invalid", () -> NativeBinding.exchange(live, null));
                check(field(text(NativeBinding.exchange(live, IDENTIFY)), "home").equals(home), "stale_handle_affected_live");
            } finally {
                NativeBinding.close(live);
            }
        } finally {
            parallel.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        Path parent = Paths.get(args[0]).toRealPath();
        Path root = Files.createTempDirectory(parent, "mobile-jvm-");
        byte[] owner = new byte[32], wrong = new byte[32];
        new SecureRandom().nextBytes(owner);
        System.arraycopy(owner, 0, wrong, 0, owner.length);
        wrong[0] ^= 1;
        try {
            sample(root, owner, wrong);
            ModelProbe.verify(root, owner, wrong);
        } finally {
            Arrays.fill(owner, (byte) 0);
            Arrays.fill(wrong, (byte) 0);
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                    Files.delete(path);
                }
            }
        }
        System.out.println("JVM JNI probe passed: view lifetime, work admission, exports, reopen, wrong key, serialized handles");
    }
}
