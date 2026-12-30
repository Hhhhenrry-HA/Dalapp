package com.henry.dalapp.mobile;

import static com.henry.dalapp.mobile.JvmProbe.*;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * End-to-end JNI regression probe for the streaming HttpChannel / startWith path:
 * R1 required preconditions, R2 preset max_output + usage persistence, R6 atomic
 * resource validation without orphan records, and R7 prompt cancellation on blocked
 * first-byte reads (both explicit stop and session close, plus concurrent lane).
 */
final class StreamingProbe {
    private static final ServiceConnections EMPTY = id -> null;

    private static String sendChecked(ResidentSession app, String home, String target, String req, String text) {
        String models = text(app.exchange(intent(home, "models", target)));
        String lastRev = null;
        Matcher rev = Pattern.compile("\"revision\":([0-9]+)").matcher(models);
        while (rev.find()) lastRev = rev.group(1);
        Matcher pol = Pattern.compile("\"policy\":([0-9]+)").matcher(models);
        Matcher his = Pattern.compile("\"history_epoch\":([0-9]+)").matcher(models);
        check(lastRev != null && pol.find() && his.find(), "missing_preconditions:" + models);
        return text(app.exchange(intent(home, "send", target
                + ",\"selection\":" + lastRev
                + ",\"policy\":" + pol.group(1)
                + ",\"history\":" + his.group(1)
                + ",\"request\":\"" + req + "\",\"text\":\"" + text + "\"")));
    }

    private static String waitPhase(ResidentSession app, String home, String target, String run, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        String detail;
        do {
            detail = text(app.exchange(intent(home, "run", target + ",\"run\":" + run)));
            if (field(detail, "phase").equals(expected)) return detail;
            Thread.sleep(15);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("expected_phase:" + expected + " actual:" + detail);
    }

    static void verify(Path root, byte[] owner) throws Exception {
        File dir = root.resolve("stream-home").toFile();
        ResidentSession app = new ResidentSession();
        String home, a1, a2, who1, who2, target1, target2;
        app.startWith(dir, owner, true, EMPTY, EMPTY, null);
        try {
            home = field(text(app.exchange(IDENTIFY)), "home");
            a1 = field(text(app.exchange(intent(home, "create", ",\"name\":\"lane-one\""))), "assistant");
            a2 = field(text(app.exchange(intent(home, "create", ",\"name\":\"lane-two\""))), "assistant");
            who1 = "{\"home\":\"" + home + "\",\"assistant\":\"" + a1 + "\"}";
            who2 = "{\"home\":\"" + home + "\",\"assistant\":\"" + a2 + "\"}";
            target1 = ",\"target\":" + who1;
            target2 = ",\"target\":" + who2;
        } finally {
            app.close();
        }

        // R6: invalid resource configs must fail BEFORE mutating the home, leaving 0 orphans.
        String[] badResources = {
                "{\"home\":\"" + home + "\",\"owner\":" + who1 + ",\"kind\":\"web\",\"name\":\"bad-url\",\"config\":{\"type\":\"web_search\",\"endpoint\":\"ftp://bad.invalid\",\"credential\":\"k\"}}",
                "{\"home\":\"" + home + "\",\"owner\":" + who1 + ",\"kind\":\"mcp\",\"name\":\"mismatch\",\"config\":{\"type\":\"web_fetch\"}}",
                "{\"home\":\"" + home + "\",\"owner\":" + who1 + ",\"kind\":\"web\",\"name\":\"empty-key\",\"config\":{\"type\":\"web_search\",\"endpoint\":\"https://ok.invalid\",\"credential\":\"\"}}",
                "{\"home\":\"" + home + "\",\"owner\":" + who1 + ",\"kind\":\"web\",\"name\":\"bad-grant\",\"grant\":[{\"home\":\"" + home + "\",\"assistant\":\"missing-id\"}],\"config\":{\"type\":\"web_fetch\"}}"
        };
        java.util.Map<String,byte[]> tools = new java.util.HashMap<>();
        ServiceConnections.Writer write = (id, value) -> tools.put(text(id), value);
        for (String bad : badResources) {
            boolean failed = false;
            try {
                app.configureResource(dir, owner, utf8(bad), write);
            } catch (NativeBinding.Failure e) {
                failed = true;
            }
            check(failed, "invalid_resource_accepted:" + bad);
        }

        // R6: valid mobile resources across all 5 types succeed offline without needing live network.
        String[][] goodResources = {
                {"web", "web_fetch", ""},
                {"web", "web_search", ",\"endpoint\":\"https://web.invalid/search\",\"credential\":\"test\""},
                {"mcp", "mcp", ",\"endpoint\":\"https://mock.invalid/rpc\""},
                {"image", "media_gen", ",\"endpoint\":\"https://mock.invalid/generate\",\"model\":\"fake\",\"credential\":\"\""},
                {"retrieval", "retrieval", ",\"documents\":[{\"source\":\"test\",\"text\":\"hello\"}]"}
        };
        for (String[] row : goodResources) {
            String value = "{\"home\":\"" + home + "\",\"owner\":" + who1 + ",\"kind\":\"" + row[0]
                    + "\",\"name\":\"" + row[1] + "\",\"config\":{\"type\":\"" + row[1] + "\"" + row[2] + "}}";
            byte[] item = app.configureResource(dir, owner, utf8(value), write);
            String id = field(text(item), "id");
            check(tools.containsKey(id), "missing_binding:" + row[1]);
            if (row[1].equals("web_fetch")) {
                String update = value.substring(0, value.length()-1).replace("\"name\":\"web_fetch\"", "\"name\":\"updated\"")
                        + ",\"id\":\"" + id + "\",\"revision\":1,\"grant\":[";
                fails("denied", () -> app.configureResource(dir, owner, utf8(update + who2 + "]}"), write));
                ServiceConnections.Writer broken = (slot, data) -> {
                    write.save(slot, data);
                    throw new java.io.IOException("after_stage");
                };
                fails("storage", () -> app.configureResource(dir, owner, utf8(update + who1 + "]}"), broken));
                fails("storage", () -> app.configureResource(dir, owner, utf8(value), broken));
                app.startWith(dir, owner, false, EMPTY, key -> tools.get(text(key)), null);
                try {
                    String query = ",\"kind\":\"web\",\"query\":\"\"";
                    String original = text(app.exchange(intent(home, "resources", target1 + query)));
                    check(original.contains("\"name\":\"web_fetch\"") && original.contains("\"revision\":1")
                            && countMatches(original, "\"revision\":") == 1, "resource_changed_on_error:" + original);
                    check(text(app.exchange(intent(home, "resources", target2 + query))).equals("{\"ok\":[]}"), "grant_leaked");
                    check(text(tools.get(id)).contains("\"revision\":1"), "original_binding_overwritten");
                } finally { app.close(); }
                String updated = text(app.configureResource(dir, owner, utf8(update + who1 + "]}"), write));
                check(updated.contains("\"revision\":2") && updated.contains("\"updated\""), "valid_edit_failed");
            }
        }

        // R2: unknown field max_output_tokens must be rejected; canonical max_output succeeds.
        String badCfg = "{\"home\":\"" + home + "\",\"service\":\"test\",\"revision\":1,\"models\":[{\"name\":\"alpha\",\"window\":65536,\"reserve\":256,\"tools\":false,\"reasoning\":false,\"max_output_tokens\":77}],\"protocol\":\"chat_completions\",\"address\":\"https://fake.invalid/v1\",\"credential\":\"\",\"proxy\":null}";
        fails("invalid", () -> app.configureService(dir, owner, utf8(badCfg), EMPTY, write));
        String goodCfg = badCfg.replace("max_output_tokens", "max_output");
        java.util.Map<String, byte[]> services = new java.util.HashMap<>();
        ServiceConnections vault = id -> services.get(text(id));
        ServiceConnections.Writer save = (id,data) -> services.put(text(id), data);
        app.configureService(dir, owner, utf8(goodCfg), vault, save);
        ServiceConnections.Writer reject = (id,data) -> { throw new java.io.IOException(); };
        app.configureService(dir, owner, utf8(goodCfg), vault, reject);
        fails("storage", () -> app.configureService(dir, owner, utf8(goodCfg.replace("\"revision\":1", "\"revision\":2")), vault, reject));

        AtomicBoolean sawMaxTokens77 = new AtomicBoolean(false);
        AtomicInteger httpCalls = new AtomicInteger(0);
        CountDownLatch blockEntered = new CountDownLatch(1);
        CountDownLatch blockCancelled = new CountDownLatch(1);
        CountDownLatch blockClosed = new CountDownLatch(1);
        CountDownLatch closeBlockEntered = new CountDownLatch(1);
        CountDownLatch closeBlockCancelled = new CountDownLatch(1);
        CountDownLatch correctionStarted = new CountDownLatch(1);
        CountDownLatch correctionCancelled = new CountDownLatch(1);
        AtomicBoolean corrected = new AtomicBoolean();

        CountDownLatch[] entered = new CountDownLatch[4];
        CountDownLatch[] aborted = new CountDownLatch[4];
        CountDownLatch[] released = new CountDownLatch[4];
        Arrays.setAll(entered, i -> new CountDownLatch(1));
        Arrays.setAll(aborted, i -> new CountDownLatch(1));
        Arrays.setAll(released, i -> new CountDownLatch(1));
        HttpChannel stub = new HttpChannel() {
            @Override
            public boolean supports(byte[] url) {
                return true;
            }

            @Override
            public Stream open(byte[] method, byte[] url, byte[] headers, byte[] body, byte[] proxy) throws Exception {
                httpCalls.incrementAndGet();
                String payload = text(body);
                if (payload.contains("\"max_tokens\":77")) {
                    sawMaxTokens77.set(true);
                }
                int phase = payload.contains("WAIT_OPEN") ? 0 : payload.contains("WAIT_STATUS") ? 1
                        : payload.contains("WAIT_PARTIAL") ? 2 : payload.contains("WAIT_CLOSE") ? 3 : -1;
                if (phase == 0 || phase == 3) {
                    entered[phase].countDown();
                    try { new CountDownLatch(1).await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException cancelled) {
                        aborted[phase].countDown();
                        throw cancelled;
                    }
                    throw new AssertionError("open timed out");
                }
                boolean holdForStop = payload.contains("HOLD_STOP");
                boolean holdForClose = payload.contains("HOLD_CLOSE");
                boolean beforeCorrection = payload.contains("FIRST_INSTRUCTION") && !payload.contains("CHANGE_DATE");
                if (payload.contains("FIRST_INSTRUCTION") && payload.contains("CHANGE_DATE")) corrected.set(true);
                return new Stream() {
                    private final CountDownLatch gate = new CountDownLatch(1);
                    private boolean sent;

                    @Override
                    public int status() {
                        if (phase == 1) {
                            entered[phase].countDown();
                            try { gate.await(5, TimeUnit.SECONDS); }
                            catch (InterruptedException e) { throw new IllegalStateException(e); }
                        }
                        return 200;
                    }

                    @Override
                    public byte[] read(int maxBytes) throws Exception {
                        if (beforeCorrection) {
                            correctionStarted.countDown();
                            gate.await(5, TimeUnit.SECONDS);
                            return null;
                        }
                        if (phase == 2) {
                            if (!sent) {
                                sent = true;
                                return utf8("data: {\"id\":\"part\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"half\"}}]}\n\n");
                            }
                            entered[phase].countDown();
                            gate.await(5, TimeUnit.SECONDS);
                            return null;
                        }
                        if (holdForStop) {
                            blockEntered.countDown();
                            gate.await(5, TimeUnit.SECONDS);
                            return null;
                        }
                        if (holdForClose) {
                            closeBlockEntered.countDown();
                            gate.await(5, TimeUnit.SECONDS);
                            return null;
                        }
                        if (sent) return null;
                        sent = true;
                        return utf8("data: {\"id\":\"rec-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":99,\"completion_tokens\":7}}\n\ndata: [DONE]\n\n");
                    }

                    @Override
                    public void cancel() {
                        if (beforeCorrection) correctionCancelled.countDown();
                        if (phase >= 0) aborted[phase].countDown();
                        if (holdForStop) blockCancelled.countDown();
                        if (holdForClose) closeBlockCancelled.countDown();
                        gate.countDown();
                    }

                    @Override
                    public void close() {
                        if (phase >= 0) released[phase].countDown();
                        if (holdForStop) blockClosed.countDown();
                    }
                };
            }
        };

        app.startWith(dir, owner, false, vault, EMPTY, stub);
        String run1;
        try {
            // R6 verification: exact counts (2 web, 1 mcp, 1 image, 1 retrieval — zero orphans from the 4 rejected configs).
            check(countMatches(text(app.exchange(intent(home, "resources", target1 + ",\"kind\":\"web\",\"query\":\"\""))), "\"revision\":") == 2, "web_count");
            check(countMatches(text(app.exchange(intent(home, "resources", target1 + ",\"kind\":\"mcp\",\"query\":\"\""))), "\"revision\":") == 1, "mcp_count");
            check(countMatches(text(app.exchange(intent(home, "resources", target1 + ",\"kind\":\"image\",\"query\":\"\""))), "\"revision\":") == 1, "image_count");
            check(countMatches(text(app.exchange(intent(home, "resources", target1 + ",\"kind\":\"retrieval\",\"query\":\"\""))), "\"revision\":") == 1, "retrieval_count");

            check(text(app.exchange(intent(home, "choose", target1 + ",\"expected\":0,\"service\":\"test\",\"model\":\"alpha\""))).equals("{\"ok\":1}"), "choose1");
            check(text(app.exchange(intent(home, "choose", target2 + ",\"expected\":0,\"service\":\"test\",\"model\":\"alpha\""))).equals("{\"ok\":1}"), "choose2");

            String update = goodCfg.replace("\"revision\":1", "\"revision\":2");
            fails("storage", () -> app.editService(utf8(update), (id, data) -> { throw new java.io.IOException(); }, stub));
            check(text(app.exchange(intent(home, "models", target1))).contains("\"selected\":{"), "save_changed_selection");
            fails("stale", () -> app.editService(utf8(goodCfg), write, stub));

            // R1: omitting policy/history is rejected with invalid; stale history is rejected with stale.
            String missingPre = text(app.exchange(intent(home, "send", target1 + ",\"selection\":1,\"request\":\"bad-pre\",\"text\":\"no\"")));
            check(missingPre.equals("{\"error\":\"invalid\"}"), "missing_preconditions_allowed:" + missingPre);
            String stalePre = text(app.exchange(intent(home, "send", target1 + ",\"selection\":1,\"policy\":1,\"history\":999,\"request\":\"stale-pre\",\"text\":\"no\"")));
            check(stalePre.equals("{\"error\":\"stale\"}"), "stale_preconditions_allowed:" + stalePre);
            check(httpCalls.get() == 0, "rejected_send_dispatched_http");

            // R2: control send verifies max_tokens=77 + reported usage + service/model on run & history.
            String sent1 = sendChecked(app, home, target1, "r2-ok", "hello");
            run1 = sent1.replaceAll("[^0-9]", "");
            String detail = waitPhase(app, home, target1, run1, "Answered");
            check(sawMaxTokens77.get(), "missing_max_tokens_77");
            check(detail.contains("\"usage\":{\"input\":99,\"output\":7,\"source\":\"reported\"}"), "missing_usage:" + detail);
            check(detail.contains("\"service\":\"test\"") && detail.contains("\"model\":\"alpha\""), "missing_model_meta:" + detail);

            // An explicit correction ends exactly this blocked read. The replacement
            // has both messages, no replay of the original request and a fresh signal.
            int beforeCorrection = httpCalls.get();
            String correctedRun = sendChecked(app, home, target1, "original", "FIRST_INSTRUCTION").replaceAll("[^0-9]", "");
            check(correctionStarted.await(3,TimeUnit.SECONDS), "first_byte_not_waiting");
            String token = field(waitPhase(app, home, target1, correctedRun, "Requesting"), "input_token");
            String offer = text(app.exchange(intent(home, "offer_input", target1 + ",\"run\":" + correctedRun
                    + ",\"token\":\"" + token + "\",\"input\":{\"request\":\"correction\",\"text\":\"CHANGE_DATE\",\"later\":false}")));
            check(offer.equals("{\"ok\":null}"), "correction_rejected:" + offer);
            check(correctionCancelled.await(700,TimeUnit.MILLISECONDS), "first_byte_not_interrupted");
            String receipt = waitPhase(app, home, target1, correctedRun, "Answered");
            check(receipt.contains("\"outcome\":\"Superseded\"") && corrected.get()
                    && httpCalls.get()==beforeCorrection+2, "wrong_interruption_receipt:" + receipt);
            String[] waits = {"WAIT_OPEN", "WAIT_STATUS", "WAIT_PARTIAL", "WAIT_CLOSE"};
            for (int i = 0; i < waits.length; i++) {
                String lane = field(text(app.exchange(intent(home, "create", ",\"name\":\"" + waits[i] + "\""))), "assistant");
                String target = ",\"target\":{\"home\":\"" + home + "\",\"assistant\":\"" + lane + "\"}";
                app.exchange(intent(home, "choose", target + ",\"expected\":0,\"service\":\"test\",\"model\":\"alpha\""));
                int before = httpCalls.get();
                String run = sendChecked(app, home, target, waits[i], waits[i]).replaceAll("[^0-9]", "");
                check(entered[i].await(3, TimeUnit.SECONDS), "never entered " + waits[i]);
                if (i == 3) {
                    app.close();
                    app.startWith(dir, owner, false, vault, EMPTY, stub);
                } else {
                    app.exchange(intent(home, "stop", target + ",\"run\":" + run));
                }
                check(aborted[i].await(1, TimeUnit.SECONDS), "did not abort " + waits[i]);
                waitPhase(app, home, target, run, "Unconfirmed");
                if (i == 1 || i == 2) check(released[i].await(1, TimeUnit.SECONDS), "not closed");
                check(httpCalls.get() == before + 1, "redispatched " + waits[i]);
            }

            // R7: blocked first-byte read on assistant 1 does not stall assistant 2, and stop cancels promptly.
            String sentBlock = sendChecked(app, home, target1, "r7-stop", "HOLD_STOP");
            String runBlock = sentBlock.replaceAll("[^0-9]", "");
            check(blockEntered.await(3, TimeUnit.SECONDS), "blocked_stream_never_entered");

            String sentOther = sendChecked(app, home, target2, "r7-other", "fast-lane");
            String runOther = sentOther.replaceAll("[^0-9]", "");
            waitPhase(app, home, target2, runOther, "Answered");

            String stopResp = text(app.exchange(intent(home, "stop", target1 + ",\"run\":" + runBlock)));
            check(stopResp.contains("\"Stopping\"") || stopResp.contains("\"Stopped\""), "unexpected_stop:" + stopResp);
            check(blockCancelled.await(700, TimeUnit.MILLISECONDS), "cancel_not_invoked_while_blocked");
            waitPhase(app, home, target1, runBlock, "Unconfirmed");
            check(blockClosed.await(700, TimeUnit.MILLISECONDS), "close_not_invoked");
            int callsAfterStop = httpCalls.get();

            // R7: closing the session directly while another first-byte read is blocked cancels and returns promptly.
            sendChecked(app, home, target2, "r7-close", "HOLD_CLOSE");
            check(closeBlockEntered.await(3, TimeUnit.SECONDS), "close_stream_never_entered");
            long closeStart = System.nanoTime();
            app.close();
            long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart);
            check(closeBlockCancelled.await(500, TimeUnit.MILLISECONDS), "close_did_not_cancel_blocked_stream");
            check(closeMs < 2000, "close_took_too_long_ms:" + closeMs);
            check(httpCalls.get() == callsAfterStop + 1, "unknown_stream_retried");
        } catch (Throwable t) {
            try { app.close(); } catch (Throwable ignored) {}
            throw t;
        }

        // R2 reopen persistence check: service, model, and usage survive close + reopen.
        app.startWith(dir, owner, false, vault, EMPTY, stub);
        try {
            String reopenedRun = text(app.exchange(intent(home, "run", target1 + ",\"run\":" + run1)));
            check(reopenedRun.contains("\"usage\":{\"input\":99,\"output\":7,\"source\":\"reported\"}"), "usage_lost_after_reopen:" + reopenedRun);
            check(reopenedRun.contains("\"service\":\"test\"") && reopenedRun.contains("\"model\":\"alpha\""), "model_lost_after_reopen:" + reopenedRun);
            String reopenedHist = text(app.exchange(intent(home, "history", target1 + ",\"limit\":10")));
            check(reopenedHist.contains("\"usage\":{\"input\":99,\"output\":7,\"source\":\"reported\"}"), "history_usage_lost:" + reopenedHist);
        } finally {
            app.close();
        }
        System.out.println("JVM streaming probe passed: R1 preconditions, R2 max_output/usage/reopen, R6 rejected grant and vault failure, R7 open/status/first-byte/partial stop and close");
    }

    private static int countMatches(String text, String needle) {
        int count = 0, idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    public static void main(String[] args) throws Exception {
        Path parent = Paths.get(args[0]).toRealPath();
        Path root = Files.createTempDirectory(parent, "mobile-stream-");
        byte[] owner = new byte[32];
        new SecureRandom().nextBytes(owner);
        try {
            verify(root, owner);
        } finally {
            Arrays.fill(owner, (byte) 0);
            try (Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                    Files.delete(path);
                }
            }
        }
    }
}
