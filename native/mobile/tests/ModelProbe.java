package com.henry.dalapp.mobile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.henry.dalapp.mobile.JvmProbe.*;

/** Offline wire fixture; this source and its callbacks are not in the Android package. */
final class ModelProbe {
    private static final ServiceConnections NONE = service -> null;
    private static final String SERVICE = "local-probe";
    private static final String MODEL = "test-wire";
    private static final long REVISION = 3;

    private static byte[] definition(long revision, String extra) {
        return utf8("{\"id\":\"" + SERVICE + "\",\"revision\":" + revision
                + ",\"models\":[{\"name\":\"" + MODEL + "\",\"window\":65536,\"reserve\":256,"
                + "\"tools\":false,\"reasoning\":false}]" + extra + "}");
    }

    private static final class Hold {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        byte[] bytes() {
            entered.countDown();
            for (;;) {
                try { release.await(); return null; }
                catch (InterruptedException e) { interrupted.countDown(); }
            }
        }
    }

    private static final class Lane {
        private final ResidentSession session;
        private final String home;
        private final String target;

        Lane(ResidentSession session, String home, String name) {
            this.session = session;
            this.home = home;
            String assistant = field(text(session.exchange(intent(home, "create", ",\"name\":\"" + name + "\""))), "assistant");
            target = "{\"home\":\"" + home + "\",\"assistant\":\"" + assistant + "\"}";
        }

        String choose(String extra) {
            return ask("choose", ",\"expected\":0,\"service\":\"" + SERVICE + "\",\"model\":\"" + MODEL + "\"" + extra);
        }

        String ask(String action, String params) { return text(session.exchange(intent(home, action, ",\"target\":" + target + params))); }

        String send(String request, String question) {
            String models = ask("models", "");
            // Top-level fields follow "available":[...], whose service objects also carry "revision".
            String lastRev = null;
            Matcher rev = Pattern.compile("\"revision\":([0-9]+)").matcher(models);
            while (rev.find()) lastRev = rev.group(1);
            Matcher pol = Pattern.compile("\"policy\":([0-9]+)").matcher(models);
            Matcher his = Pattern.compile("\"history_epoch\":([0-9]+)").matcher(models);
            check(lastRev != null && pol.find() && his.find(), "missing_preconditions:" + models);
            return ask("send", ",\"request\":\"" + request + "\",\"selection\":" + lastRev
                    + ",\"policy\":" + pol.group(1) + ",\"history\":" + his.group(1)
                    + ",\"text\":\"" + question + "\"");
        }

        String run(String id) { return ask("run", ",\"run\":" + id); }

        String phase(String id, String phase) throws InterruptedException {
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(16);
            String response;
            do {
                response = run(id);
                if (field(response, "phase").equals(phase)) return response;
                Thread.sleep(20);
            } while (System.nanoTime() < limit);
            throw new AssertionError("expected_phase:" + phase + " actual:" + response);
        }
    }

    private static String admitted(String response) {
        Matcher match = Pattern.compile("\"Admitted\":\\{\"run\":([0-9]+)").matcher(response);
        check(match.find(), "not_admitted:" + response);
        return match.group(1);
    }

    private static void expectUnknown(String response) {
        check(field(response, "phase").equals("Unconfirmed")
                && response.contains("\"outcome\":\"Unknown\"")
                && response.contains("\"receipt\":null"), "unsettled_receipt:" + response);
    }

    static void verify(Path root, byte[] owner, byte[] wrong) throws Exception {
        File homePath = root.resolve("model-home").toFile();
        ResidentSession session = new ResidentSession();
        session.start(homePath, owner, true, NONE);
        String home;
        Lane good, failed, truncated, timeout, ownerStop, hostClose, busy;
        try {
            home = field(text(session.exchange(IDENTIFY)), "home");
            good = new Lane(session, home, "success");
            failed = new Lane(session, home, "exception");
            truncated = new Lane(session, home, "truncated");
            timeout = new Lane(session, home, "timeout");
            ownerStop = new Lane(session, home, "owner-stop");
            hostClose = new Lane(session, home, "host-close");
            busy = new Lane(session, home, "busy");
            fails("locked", () -> NativeBinding.provisionService(NativeBinding.path(homePath), owner, utf8(home), definition(REVISION, "")));
        } finally {
            session.close();
        }

        byte[] expected = utf8(home);
        ModelBinding.Transport never = (operation, model, body) -> { throw new AssertionError("unexpected_dispatch"); };
        ModelBinding correct = new ModelBinding(home, SERVICE, REVISION, ModelBinding.Protocol.CHAT_COMPLETIONS, never);
        fails("stale", () -> session.startBound(homePath, owner, correct));
        fails("denied", () -> session.provisionService(homePath, wrong, expected, definition(REVISION, "")));
        byte[] foreign = utf8("0".equals(home.substring(0, 1)) ? "1" + home.substring(1) : "0" + home.substring(1));
        fails("denied", () -> session.provisionService(homePath, owner, foreign, definition(REVISION, "")));
        fails("invalid", () -> session.provisionService(homePath, owner, expected, definition(REVISION, ",\"endpoint\":\"forbidden\"")));
        session.provisionService(homePath, owner, expected, definition(REVISION, ""));
        fails("stale", () -> session.provisionService(homePath, owner, expected, definition(REVISION - 1, "")));
        ModelBinding stale = new ModelBinding(home, SERVICE, REVISION + 1, ModelBinding.Protocol.CHAT_COMPLETIONS, never);
        fails("stale", () -> session.startBound(homePath, owner, stale));
        ModelBinding other = new ModelBinding(text(foreign), SERVICE, REVISION, ModelBinding.Protocol.CHAT_COMPLETIONS, never);
        fails("denied", () -> session.startBound(homePath, owner, other));

        session.start(homePath, owner, false, NONE);
        ResidentSession.Forwarder shutdownGrant;
        try {
            check(good.ask("models", "").contains("\"available\":[]"), "provisioning_enabled_transport");
            check(good.choose("").equals("{\"error\":\"missing\"}"), "unbound_choose_allowed");
            ResidentSession.Forwarder destroyed = session.issueForwarder(utf8(good.target));
            shutdownGrant = session.issueForwarder(utf8(failed.target));
            String activeGrant = "{\"ok\":[" + shutdownGrant.origin + "]}";
            check(good.ask("forwarders", "").equals("{\"ok\":[" + destroyed.origin + "]}"), "forwarder_missing");
            session.destroyForwarder(destroyed);
            session.destroyForwarder(destroyed);
            check(good.ask("forwarders", "").equals("{\"ok\":[]}"), "destroy_left_active_grant");
            byte[] destroyedMessage = utf8("{\"protocol\":1,\"target\":" + good.target
                    + ",\"request\":\"destroyed\",\"text\":\"not sent\"}");
            check(text(session.forward(destroyed, destroyedMessage)).equals("{\"error\":\"denied\"}"), "destroyed_handle_used");
            check(text(session.exchange(intent(text(foreign), "shutdown", ""))).equals("{\"error\":\"denied\"}"), "foreign_shutdown_accepted");
            check(failed.ask("forwarders", "").equals(activeGrant), "unrelated_grant_retired");
            check(text(session.exchange(intent(home, "shutdown", ""))).equals("{\"ok\":null}"), "shutdown_rejected");
        } finally {
            session.close();
        }

        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean reentryRejected = new AtomicBoolean();
        Set<String> operations = ConcurrentHashMap.newKeySet();
        Hold deadline = new Hold();
        Hold stopping = new Hold();
        Hold closing = new Hold();
        String nonce = UUID.randomUUID().toString();
        String answer = "evidence-" + nonce;
        ModelBinding binding = new ModelBinding(home, SERVICE, REVISION, ModelBinding.Protocol.CHAT_COMPLETIONS,
                (operation, model, body) -> {
                    calls.incrementAndGet();
                    check(operations.add(operation), "operation_replayed");
                    String json = text(body);
                    check(model == null && json.contains("\"model\":\"" + MODEL + "\"") && json.contains(nonce), "bad_wire_request");
                    if (json.contains("question-exception-")) throw new IOException("fixture callback failed after invocation");
                    if (json.contains("question-timeout-")) return deadline.bytes();
                    if (json.contains("question-owner-stop-")) return stopping.bytes();
                    if (json.contains("question-host-close-")) return closing.bytes();
                    boolean partial = json.contains("question-partial-");
                    if (!partial) {
                        try { session.close(); }
                        catch (IllegalStateException e) { reentryRejected.set("transport_reentry".equals(e.getMessage())); }
                    }
                    String frame = "data: {\"id\":\"receipt-" + operation + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\""
                            + (partial ? "not-a-final-answer" : answer) + "\"},\"finish_reason\":" + (partial ? "null" : "\"stop\"") + "}]}\n\n";
                    return utf8(frame + (partial ? "" : "data: [DONE]\n\n"));
                });

        String once = "success-" + nonce, lost = "lost-" + nonce;
        String goodRun, partialRun;
        ResidentSession.Forwarder closeGrant;
        session.startBound(homePath, owner, binding);
        try {
            check(failed.ask("forwarders", "").equals("{\"ok\":[]}"), "shutdown_left_active_grant");
            check(text(session.forward(shutdownGrant, utf8("{}"))).equals("{\"error\":\"stale\"}"), "shutdown_handle_survived_reopen");
            closeGrant = session.issueForwarder(utf8(ownerStop.target));
            session.destroyForwarder(shutdownGrant);
            check(ownerStop.ask("forwarders", "").equals("{\"ok\":[" + closeGrant.origin + "]}"), "stale_destroy_retired_other_grant");
            check(good.ask("models", "").contains("\"available\":[{"), "bound_service_not_published");
            check(good.choose(",\"endpoint\":\"intent-is-not-admin\"").equals("{\"error\":\"invalid\"}"), "intent_endpoint_accepted");
            for (Lane lane : new Lane[] {good, failed, truncated, timeout, ownerStop, hostClose, busy}) {
                check(lane.choose("").equals("{\"ok\":1}"), "choose_failed");
            }
            goodRun = admitted(good.send(once, "question-good-" + nonce));
            String done = good.phase(goodRun, "Answered");
            check(done.contains("\"outcome\":\"Confirmed\"") && field(done, "receipt").startsWith("receipt-")
                    && good.ask("history", ",\"limit\":20").contains(answer), "missing_confirmed_answer");
            check(reentryRejected.get() && calls.get() == 1, "reentry_or_call_count");
            byte[] poll = intent(home, "notices", ",\"foreground\":false");
            String notices = text(session.exchange(poll));
            check(notices.startsWith("{\"ok\":[{") && notices.endsWith("}]}") && !notices.contains(answer)
                    && notices.contains("\"can_reply\":true") && notices.equals(text(session.exchange(poll))), "notice_read_consumed");
            String card = notices.substring("{\"ok\":[".length(), notices.length() - 2);
            byte[] reply = intent(home, "reply_to_notice", ",\"notice\":" + card + ",\"text\":\"shorten\"");
            check(text(session.exchange(reply)).equals("{\"error\":\"stale\"}"), "unposted_reply");
            byte[] ack = intent(home, "acknowledge_notices", ",\"foreground\":false,\"handled\":[" + card + "]");
            check(text(session.exchange(ack)).equals("{\"ok\":1}") && text(session.exchange(poll)).equals("{\"ok\":[]}"), "not_acknowledged");
            String next = admitted(text(session.exchange(reply)));
            good.phase(next, "Answered");
            check(next.equals(admitted(text(session.exchange(reply)))) && calls.get() == 2, "inline_reply_replayed");
            String threw = admitted(failed.send("exception-" + nonce, "question-exception-" + nonce));
            expectUnknown(failed.phase(threw, "Unconfirmed"));
            partialRun = admitted(truncated.send(lost, "question-partial-" + nonce));
            expectUnknown(truncated.phase(partialRun, "Unconfirmed"));
            check(!truncated.ask("history", ",\"limit\":20").contains("not-a-final-answer"), "partial_reply_committed");
            check(calls.get() == 4, "ambiguous_effect_retried");
            // Use the existing deadline run to cover the real JNI forward lane without adding a dispatch.
            String request = "timeout-" + nonce;
            ResidentSession.Forwarder forwarder = session.issueForwarder(utf8(timeout.target));
            byte[] message = utf8("{\"protocol\":1,\"target\":" + timeout.target
                    + ",\"request\":\"" + request + "\",\"text\":\"question-timeout-" + nonce + "\"}");
            check(text(session.forward(forwarder, message)).equals("{\"ok\":null}"), "forward_not_accepted");
            String origin = ",\"origin\":" + forwarder.origin;
            String lookup = timeout.ask("lookup", origin + ",\"request\":\"" + request + "\"");
            Matcher tracked = Pattern.compile("\\{\"ok\":([1-9][0-9]*)\\}").matcher(lookup);
            check(tracked.matches(), "owner_lookup_missing");
            String timed = tracked.group(1);
            check(timeout.ask("revoke_forwarder", origin).equals("{\"ok\":null}"), "forwarder_not_revoked");
            check(text(session.forward(forwarder, message)).equals("{\"error\":\"denied\"}"), "revoked_forward_accepted");
            check(deadline.entered.await(5, TimeUnit.SECONDS), "deadline_callback_not_entered");
            expectUnknown(timeout.phase(timed, "Unconfirmed"));
            check(deadline.interrupted.await(2, TimeUnit.SECONDS), "timeout_did_not_interrupt_callback");
        } finally {
            try { session.close(); } finally { deadline.release.countDown(); }
        }

        session.start(homePath, owner, false, NONE);
        try {
            check(ownerStop.ask("forwarders", "").equals("{\"ok\":[]}"), "close_left_active_grant");
            check(text(session.forward(closeGrant, utf8("{}"))).equals("{\"error\":\"stale\"}"), "close_handle_survived_reopen");
            expectUnknown(truncated.run(partialRun));
            check(good.ask("models", "").contains("\"available\":[]"), "transport_persisted");
            check(good.send("unbound-" + nonce, "new question " + nonce).equals("{\"error\":\"missing\"}"), "default_reopen_dispatched");
        } finally {
            session.close();
        }

        session.startBound(homePath, owner, binding);
        try {
            check(admitted(good.send(once, "question-good-" + nonce)).equals(goodRun), "confirmed_duplicate_changed_run");
            check(admitted(truncated.send(lost, "question-partial-" + nonce)).equals(partialRun), "unknown_duplicate_changed_run");
            expectUnknown(truncated.run(partialRun));
            check(good.ask("history", ",\"limit\":20").contains(answer) && calls.get() == 5, "reopen_lost_data_or_replayed");

            String stopRun = admitted(ownerStop.send("stop-" + nonce, "question-owner-stop-" + nonce));
            check(stopping.entered.await(5, TimeUnit.SECONDS), "stop_callback_not_entered");
            check(ownerStop.ask("stop", ",\"run\":" + stopRun).equals("{\"ok\":\"Stopping\"}"), "stop_not_recorded");
            check(stopping.interrupted.await(3, TimeUnit.SECONDS), "stop_waited_for_transport_deadline");
            expectUnknown(ownerStop.phase(stopRun, "Unconfirmed"));
            stopping.release.countDown();
        } finally {
            try { session.close(); } finally { stopping.release.countDown(); }
        }

        session.startBound(homePath, owner, binding);
        try {
            String closeRun = admitted(hostClose.send("close-" + nonce, "question-host-close-" + nonce));
            check(closing.entered.await(5, TimeUnit.SECONDS), "close_callback_not_entered");
            long start = System.nanoTime();
            session.close();
            check(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(4), "close_waited_for_transport_deadline");
            check(closing.interrupted.await(2, TimeUnit.SECONDS), "close_did_not_interrupt_callback");
            // The old callback deliberately ignores the interruption. Another resident
            // cannot overlap it while its effects are still unknown.
            session.startBound(homePath, owner, binding);
            expectUnknown(hostClose.run(closeRun));
            String busyRun = admitted(busy.send("busy-" + nonce, "question-busy-" + nonce));
            expectUnknown(busy.phase(busyRun, "Unconfirmed"));
            check(calls.get() == 7, "hung_callback_overlapped");
        } finally {
            try { session.close(); } finally { closing.release.countDown(); }
        }
        System.out.println("JVM model probe passed: home/revision, SSE receipt, submit-only JNI/revoke, exception/short/deadline unknown, stop/close interrupt, no overlap/replay");
    }
}
