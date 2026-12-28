package com.henry.dalapp.mobile;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The candidate's only resident owner; Activity teardown never calls close(). */
public final class MobileApplication extends Application implements Application.ActivityLifecycleCallbacks {
    private static final int MAX_REQUEST = 1 << 20;
    private final AtomicInteger visible = new AtomicInteger();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), task -> new Thread(task, "dalapp-mobile"));
    private final ResidentSession session = new ResidentSession();
    final ForegroundBrowser browser = new ForegroundBrowser();
    final ForwardArrivals arrivals = new ForwardArrivals();
    private boolean inlineEnabled;
    private NotificationReply.Card card;
    private File base;
    private OwnerVault vault;
    private ConnectionVault connections;
    private ConnectionVault resources;
    private volatile HttpChannel httpChannel;

    @Override public void onCreate() {
        super.onCreate();
        base = new File(Objects.requireNonNull(getNoBackupFilesDir()), "dalapp-mobile");
        vault = new OwnerVault(base);
        connections = new ConnectionVault(base);
        resources = new ConnectionVault(base, "resources", "dalapp.mobile.resources.v1");
        registerActivityLifecycleCallbacks(this);
    }

    /**
     * Authorized product/test assembly only: install a streaming HTTP channel (A1)
     * before opening the home. Isolated no-INTERNET builds leave this null.
     */
    public void setHttpChannel(HttpChannel channel) {
        this.httpChannel = channel;
    }

    private static <T> CompletableFuture<T> refused(RuntimeException error) {
        CompletableFuture<T> result = new CompletableFuture<>();
        result.completeExceptionally(error);
        return result;
    }

    private <T> CompletableFuture<T> submit(Callable<T> task) {
        return submit(task, null);
    }

    private <T> CompletableFuture<T> submit(Callable<T> task, Consumer<T> unobserved) {
        if (ModelBinding.inCallback()) return refused(new IllegalStateException("transport_reentry"));
        CompletableFuture<T> result = new CompletableFuture<>();
        try {
            worker.execute(() -> {
                try {
                    // Cancelling observation must not retry or roll back an operation.
                    T value = task.call();
                    if (!result.complete(value) && unobserved != null) unobserved.accept(value);
                } catch (Exception | LinkageError e) {
                    result.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException e) {
            result.completeExceptionally(e);
        }
        return result;
    }

    private File existingHome() throws IOException {
        File home = new File(base, "home");
        OwnerVault.requireDirectory(home);
        return home;
    }

    private void start(boolean create, ModelBinding binding) throws Exception {
        if (session.isOpen()) {
            if (create || binding != null) throw new IllegalStateException("already_open");
            return;
        }
        File home = create ? new File(base, "home") : existingHome();
        byte[] owner = create ? vault.create() : vault.open();
        try {
            if (binding == null) session.startWith(home, owner, create, connections, resources, httpChannel);
            else session.startBound(home, owner, binding);
        } finally {
            Arrays.fill(owner, (byte) 0);
        }
    }

    CompletableFuture<Void> openFromPanel(boolean create, java.util.function.BooleanSupplier active) {
        return submit(() -> {
            if (!active.getAsBoolean() || !NotificationReply.unlocked(this)) throw new AccessExpired();
            start(create, null);
            return null;
        });
    }

    CompletableFuture<Boolean> needsCreation() { return submit(() -> OwnerVault.absent(base)); }

    CompletableFuture<Boolean> wakeEnabled() { return submit(() -> MobileWakeJob.registered(this, null)); }

    CompletableFuture<Boolean> quickRepliesEnabled() { return submit(() -> inlineEnabled); }

    /** Explicit first initialization only; never called by jobs or by a failed reopen. */
    public CompletableFuture<Void> createHome() {
        return submit(() -> { start(true, null); return null; });
    }

    public CompletableFuture<Void> openHome() {
        return submit(() -> { start(false, null); return null; });
    }

    /** Trusted application setup only. A running/default session cannot be silently rebound. */
    public CompletableFuture<Void> openHomeWithModel(ModelBinding binding) {
        Objects.requireNonNull(binding);
        return submit(() -> { start(false, binding); return null; });
    }

    /** Administrative metadata only; does not install a transport or turn one on at startup. */
    public CompletableFuture<Void> provisionModelService(String expectedHome, byte[] definition) {
        Objects.requireNonNull(expectedHome);
        Objects.requireNonNull(definition);
        if (expectedHome.length() != 32 || definition.length == 0 || definition.length > 256 << 10) {
            return refused(new IllegalArgumentException("model_metadata"));
        }
        byte[] identity = expectedHome.getBytes(StandardCharsets.UTF_8);
        byte[] copy = definition.clone();
        return submit(() -> {
            if (session.isOpen()) throw new IllegalStateException("already_open");
            File home = existingHome();
            byte[] owner = vault.open();
            try {
                session.provisionService(home, owner, identity, copy);
            } finally {
                Arrays.fill(owner, (byte) 0);
            }
            return null;
        });
    }

    // JNI invokes save only for the inactive slot inside the metadata transaction.
    // A refused edit must not leave even a newly staged credential behind.
    private static final class Stage implements ServiceConnections.Writer, AutoCloseable {
        private final ConnectionVault store;
        private byte[] slot;

        Stage(ConnectionVault store) { this.store = store; }
        @Override public void save(byte[] slot, byte[] value) throws Exception {
            this.slot = slot;
            try { store.save(slot, value); }
            finally { Arrays.fill(value, (byte) 0); }
        }
        void committed() { slot = null; }
        @Override public void close() throws IOException, java.security.GeneralSecurityException {
            if (slot != null) store.discard(slot);
        }
    }

    private JSONObject connection(String service, long revision) throws JSONException {
        String slot = service + (revision % 2 == 0 ? "\0even" : "");
        byte[] bytes = connections.load(slot.getBytes(StandardCharsets.UTF_8));
        if (bytes == null || bytes.length == 0) return null;
        try {
            JSONObject saved = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            return saved.getString("service").equals(service) && saved.getLong("revision") == revision ? saved : null;
        } finally { Arrays.fill(bytes, (byte) 0); }
    }

    CompletableFuture<JSONObject> connectionForPanel(String service, long revision,
            java.util.function.BooleanSupplier active) {
        return submit(() -> {
            if (!active.getAsBoolean() || !NotificationReply.unlocked(this)) throw new AccessExpired();
            JSONObject saved = connection(service, revision);
            if (saved != null) {
                saved.put("has_key", !saved.getString("credential").isEmpty());
                saved.remove("credential");
            }
            return saved;
        });
    }

    // A stored key may only be reused with the same route and authentication.
    private byte[] withSavedKey(byte[] setting, long revision) throws JSONException {
        if (revision == 0) return setting;
        JSONObject edit = new JSONObject(new String(setting, StandardCharsets.UTF_8));
        JSONObject saved = connection(edit.getString("service"), revision);
        if (saved == null) throw new AccessExpired();
        for (String field : new String[]{"protocol", "address", "proxy", "auth"}) {
            String before = saved.isNull(field) ? "" : saved.getString(field);
            String after = edit.isNull(field) ? "" : edit.getString(field);
            if (!before.equals(after)) throw new AccessExpired();
        }
        edit.put("credential", saved.getString("credential"));
        return edit.toString().getBytes(StandardCharsets.UTF_8);
    }

    CompletableFuture<Void> saveFromPanel(byte[] setting, long reuse, java.util.function.BooleanSupplier active) {
        return submit(() -> {
            try {
                if (!active.getAsBoolean() || !NotificationReply.unlocked(this)) throw new AccessExpired();
                byte[] edit = withSavedKey(setting, reuse);
                try (Stage stage = new Stage(connections)) {
                    session.editService(edit, stage, httpChannel);
                    stage.committed();
                } finally { Arrays.fill(edit, (byte) 0); }
                arrivals.changed();
            } finally { Arrays.fill(setting, (byte) 0); }
            return null;
        });
    }

    CompletableFuture<Void> retireFromPanel(String home, String service, long revision,
            java.util.function.BooleanSupplier active) {
        return submit(() -> {
            if (!active.getAsBoolean() || !NotificationReply.unlocked(this)) throw new AccessExpired();
            byte[] id = service.getBytes(StandardCharsets.UTF_8);
            session.retireService(home.getBytes(StandardCharsets.UTF_8), id, revision);
            connections.forgetBoth(service);
            arrivals.changed();
            return null;
        });
    }

    /**
     * Owner's service settings JSON: home, service, revision, models, protocol, address,
     * credential, proxy. The home must be stopped; the next ordinary open installs it.
     */
    public CompletableFuture<Void> configureService(byte[] setting) {
        Objects.requireNonNull(setting);
        if (setting.length == 0 || setting.length > 64 << 10) {
            return refused(new IllegalArgumentException("service_setting"));
        }
        byte[] copy = setting.clone();
        Arrays.fill(setting, (byte) 0);
        return submit(() -> {
            if (session.isOpen()) throw new IllegalStateException("already_open");
            File home = existingHome();
            byte[] owner = vault.open();
            try (Stage stage = new Stage(connections)) {
                session.configureService(home, owner, copy, connections, stage);
                stage.committed();
            } finally {
                Arrays.fill(owner, (byte) 0);
                Arrays.fill(copy, (byte) 0);
            }
            return null;
        });
    }

    /** Retire a service; its saved connection is erased afterwards. Home must be stopped. */
    public CompletableFuture<Void> removeService(String service, long revision) {
        Objects.requireNonNull(service);
        byte[] id = service.getBytes(StandardCharsets.UTF_8);
        return submit(() -> {
            if (session.isOpen()) throw new IllegalStateException("already_open");
            File home = existingHome();
            byte[] owner = vault.open();
            try {
                session.removeService(home, owner, id, revision);
            } finally {
                Arrays.fill(owner, (byte) 0);
            }
            connections.forgetBoth(service);
            return null;
        });
    }

    /** Configure or update an external/local service resource while stopped (S2). */
    public CompletableFuture<JSONObject> configureResource(byte[] setting) {
        Objects.requireNonNull(setting);
        if (setting.length == 0 || setting.length > 1 << 20) {
            return refused(new IllegalArgumentException("resource_setting"));
        }
        byte[] copy = setting.clone();
        Arrays.fill(setting, (byte) 0);
        return submit(() -> {
            if (session.isOpen()) throw new IllegalStateException("already_open");
            File home = existingHome();
            byte[] owner = vault.open();
            try (Stage stage = new Stage(resources)) {
                byte[] reply = session.configureResource(home, owner, copy, stage);
                stage.committed();
                return new JSONObject(new String(reply, StandardCharsets.UTF_8));
            } finally {
                Arrays.fill(owner, (byte) 0);
                Arrays.fill(copy, (byte) 0);
            }
        });
    }

    /** Remove a resource while stopped and erase its vault entry afterwards (S2). */
    public CompletableFuture<Void> removeResource(String resourceId, long revision) {
        Objects.requireNonNull(resourceId);
        byte[] id = resourceId.getBytes(StandardCharsets.UTF_8);
        return submit(() -> {
            if (session.isOpen()) throw new IllegalStateException("already_open");
            File home = existingHome();
            byte[] owner = vault.open();
            try {
                session.removeResource(home, owner, id, revision);
            } finally {
                Arrays.fill(owner, (byte) 0);
            }
            resources.forgetBoth(resourceId);
            return null;
        });
    }

    // Discovery has no resident handle. A slow provider must not block stop,
    // a review decision or another chat on the single owner queue.
    private final ThreadPoolExecutor lookup = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), task -> new Thread(task, "dalapp-model-list"));
    private final java.util.concurrent.atomic.AtomicReference<Discovery> finding =
            new java.util.concurrent.atomic.AtomicReference<>();

    private static final class Discovery implements HttpChannel {
        private final HttpChannel transport;
        private final java.util.function.BooleanSupplier active;
        private Request current;
        private boolean cancelled;

        Discovery(HttpChannel transport, java.util.function.BooleanSupplier active) {
            this.transport = transport;
            this.active = active;
        }
        @Override public boolean supports(byte[] url) { return transport.supports(url); }
        @Override public synchronized Request prepare(byte[] method, byte[] url, byte[] headers, byte[] body, byte[] proxy) {
            if (cancelled || !active.getAsBoolean()) throw new AccessExpired();
            current = transport.prepare(method, url, headers, body, proxy);
            return current;
        }
        @Override public Stream open(byte[] method, byte[] url, byte[] headers, byte[] body, byte[] proxy) throws Exception {
            return transport.open(method, url, headers, body, proxy);
        }
        void cancel() {
            Request request;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                request = current;
            }
            if (request != null) request.cancel();
        }
    }

    public CompletableFuture<JSONArray> discoverModels(byte[] connection) {
        return discoverModels(connection, 0, () -> true);
    }

    CompletableFuture<JSONArray> discoverModels(byte[] connection, long reuse,
            java.util.function.BooleanSupplier active) {
        Objects.requireNonNull(connection);
        if (connection.length == 0 || connection.length > 64 << 10 || ModelBinding.inCallback()) {
            Arrays.fill(connection, (byte) 0);
            return refused(new IllegalArgumentException("connection"));
        }
        Discovery request = new Discovery(httpChannel, active);
        if (!finding.compareAndSet(null, request)) {
            Arrays.fill(connection, (byte) 0);
            return refused(new IllegalStateException("discovery_busy"));
        }
        byte[] copy = connection.clone();
        Arrays.fill(connection, (byte) 0);
        CompletableFuture<JSONArray> result = new CompletableFuture<>();
        result.whenComplete((ignored, error) -> { if (result.isCancelled()) request.cancel(); });
        try {
            lookup.execute(() -> {
                try {
                    if (!active.getAsBoolean() || !NotificationReply.unlocked(this)) throw new AccessExpired();
                    byte[] edit = withSavedKey(copy, reuse);
                    try {
                        byte[] reply = session.discoverModels(edit, request.transport == null ? null : request);
                        JSONArray models = new JSONArray(new String(reply, StandardCharsets.UTF_8));
                        finding.compareAndSet(request, null);
                        result.complete(models);
                    } finally { Arrays.fill(edit, (byte) 0); }
                } catch (Exception | LinkageError error) {
                    result.completeExceptionally(error);
                } finally {
                    Arrays.fill(copy, (byte) 0);
                    finding.compareAndSet(request, null);
                }
            });
        } catch (RejectedExecutionException error) {
            finding.compareAndSet(request, null);
            Arrays.fill(copy, (byte) 0);
            result.completeExceptionally(error);
        }
        return result;
    }

    /** Trusted in-process assembly only. Never hand this capability to an Android component, JS or a view. */
    public CompletableFuture<Forwarder> issueForwarder(String home, String assistant) {
        Objects.requireNonNull(home);
        Objects.requireNonNull(assistant);
        if (home.length() > MAX_REQUEST || assistant.length() > MAX_REQUEST) {
            return refused(new IllegalArgumentException("budget"));
        }
        try {
            JSONObject target = new JSONObject().put("home", home).put("assistant", assistant);
            byte[] json = target.toString().getBytes(StandardCharsets.UTF_8);
            if (json.length > MAX_REQUEST) return refused(new IllegalArgumentException("budget"));
            return submit(() -> new Forwarder(target, session.issueForwarder(json)),
                    abandoned -> session.destroyForwarder(abandoned.binding));
        } catch (JSONException e) {
            return refused(new IllegalArgumentException("invalid"));
        }
    }

    /** Only sends text to the original target; contains no key, run lookup, or owner endpoint. */
    public final class Forwarder {
        private final JSONObject target;
        private final ResidentSession.Forwarder binding;

        private Forwarder(JSONObject target, ResidentSession.Forwarder binding) {
            this.target = target;
            this.binding = binding;
        }

        /** Non-secret id for the owner to look up or revoke in the original chat. */
        public long origin() { return binding.origin; }

        public CompletableFuture<byte[]> forward(String request, String text) {
            Objects.requireNonNull(request);
            Objects.requireNonNull(text);
            if (request.length() > MAX_REQUEST || text.length() > MAX_REQUEST) return overBudget();
            try {
                byte[] message = new JSONObject().put("protocol", 1).put("target", target)
                        .put("request", request).put("text", text).toString().getBytes(StandardCharsets.UTF_8);
                if (message.length > MAX_REQUEST) return overBudget();
                return submit(() -> {
                    byte[] result = session.forward(binding, message);
                    arrivals.changed();
                    return result;
                });
            } catch (JSONException e) {
                return refused(new IllegalArgumentException("invalid"));
            }
        }

        /** Retire this local capability without changing any previously accepted work. */
        public CompletableFuture<Void> destroy() {
            return submit(() -> { session.destroyForwarder(binding); return null; });
        }
    }

    private static CompletableFuture<byte[]> overBudget() {
        return CompletableFuture.completedFuture("{\"error\":\"budget\"}".getBytes(StandardCharsets.UTF_8));
    }

    /** Owner-only app code. Do not expose this to exported components, JS bridges, or peers. */
    public CompletableFuture<byte[]> exchange(byte[] intent) {
        Objects.requireNonNull(intent);
        if (intent.length > MAX_REQUEST) {
            return refused(new IllegalArgumentException("budget"));
        }
        byte[] copy = intent.clone();
        return submit(() -> session.exchange(copy));
    }

    CompletableFuture<byte[]> fromView(byte[] request, java.util.function.BooleanSupplier active) {
        if (request.length > MAX_REQUEST) return refused(new IllegalArgumentException("budget"));
        byte[] copy = request.clone();
        return submit(() -> {
            if (!active.getAsBoolean() || !NotificationReply.unlocked(this)) throw new AccessExpired();
            return session.exchange(copy);
        });
    }

    CompletableFuture<byte[]> importDocument(byte[] choice, byte[] data, java.util.function.BooleanSupplier allowed) {
        return submit(() -> {
            if (!allowed.getAsBoolean() || !NotificationReply.unlocked(this)) throw new AccessExpired();
            return session.importDocument(choice, data);
        });
    }

    /** Explicit resident stop also disables scheduled reopens. */
    public CompletableFuture<Void> stop() {
        Discovery request = finding.get();
        if (request != null) request.cancel();
        return submit(() -> {
            try { disableJobs(); } finally { session.close(); }
            return null;
        });
    }

    private File exportTarget() throws IOException {
        File exports = new File(base, "exports");
        if (OwnerVault.absent(exports) && !exports.mkdir()) throw new IOException("export_directory");
        OwnerVault.requireDirectory(exports);
        return new File(exports, UUID.randomUUID().toString());
    }

    public CompletableFuture<File> exportReadable() {
        return submit(() -> {
            if (!session.isOpen()) throw new IllegalStateException("not_open");
            File dir = exportTarget();
            session.readable(dir);
            return dir;
        });
    }

    public static final class RecoverySample {
        public final File directory;
        /** Keep this trusted receipt separate from the sample. Neither is a live backup. */
        public final byte[] seal;
        private RecoverySample(File directory, byte[] seal) { this.directory = directory; this.seal = seal; }
    }

    public CompletableFuture<RecoverySample> exportRecoverySample() {
        return submit(() -> {
            if (!session.isOpen()) throw new IllegalStateException("not_open");
            File dir = exportTarget();
            return new RecoverySample(dir, session.sample(dir));
        });
    }

    /** Opt-in from trusted app settings. No job is scheduled on startup or first creation. */
    CompletableFuture<Void> enableBackgroundWake(java.util.function.BooleanSupplier active) {
        return submit(() -> {
            if (!active.getAsBoolean() || !NotificationReply.unlocked(this) || !MobileWakeJob.canNotify(this)) {
                throw new AccessExpired();
            }
            if (!session.isOpen()) throw new IllegalStateException("not_open");
            MobileWakeJob.enable(this);
            return null;
        });
    }

    public CompletableFuture<Void> disableBackgroundWake() {
        return submit(() -> { disableJobs(); return null; });
    }

    /** Per-process opt-in. Closing, disabling jobs or revoking it invalidates posted actions. */
    CompletableFuture<Void> enableQuickReplies(boolean enabled, java.util.function.BooleanSupplier active) {
        return submit(() -> {
            if (enabled) {
                if (!session.isOpen() || !MobileWakeJob.registered(this, null)) throw new IllegalStateException("not_open");
                if (!active.getAsBoolean() || !NotificationReply.unlocked(this) || !MobileWakeJob.canNotify(this)) {
                    throw new AccessExpired();
                }
            }
            inlineEnabled = enabled;
            if (!enabled && card != null) {
                revokeCard();
                MobileWakeJob.clearNotification(this);
            }
            return null;
        });
    }

    private void revokeCard() {
        NotificationReply.Card previous = card;
        card = null;
        if (previous != null) previous.sender.cancel();
    }

    private void disableJobs() throws Exception {
        inlineEnabled = false;
        revokeCard();
        try { MobileWakeJob.disable(this); } finally { MobileWakeJob.clearNotification(this); }
    }

    CompletableFuture<Void> reply(String token, String text, long until) {
        return submit(() -> {
            if (!NotificationReply.active(this, token)) return null;
            NotificationReply.Card claimed = card;
            if (claimed != null && !claimed.token.equals(token)) return null;
            revokeCard();
            int status = R.string.mobile_reply_expired;
            try {
                if (claimed == null || !inlineEnabled || !session.isOpen() || text == null
                        || text.trim().isEmpty() || text.getBytes(StandardCharsets.UTF_8).length > 65536
                        || !MobileWakeJob.canNotify(this) || !NotificationReply.unlocked(this)
                        || !MobileWakeJob.registered(this, null)) return null;
                JSONObject target = claimed.notice.getJSONObject("kind").getJSONObject("Answer").getJSONObject("target");
                JSONObject request = new JSONObject().put("protocol", 1).put("home", target.getString("home"))
                        .put("intent", new JSONObject().put("action", "reply_to_notice")
                                .put("notice", claimed.notice).put("text", text));
                if (!NotificationReply.active(this, token) || !NotificationReply.unlocked(this)
                        || android.os.SystemClock.elapsedRealtime() >= until) return null;
                status = R.string.mobile_reply_check;
                JSONObject response = new JSONObject(new String(session.exchange(
                        request.toString().getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8));
                JSONObject ok = response.optJSONObject("ok");
                if (ok != null && ok.getJSONObject("Admitted").getLong("run") > 0) {
                    status = R.string.mobile_reply_received;
                } else {
                    switch (response.optString("error")) {
                        case "denied": case "missing": case "stale": case "busy": case "invalid":
                            status = R.string.mobile_reply_expired;
                            break;
                        default: break; // Cannot exclude an admission; never resubmit.
                    }
                }
            } finally {
                if (MobileWakeJob.canNotify(this) && NotificationReply.active(this, token)) {
                    MobileWakeJob.post(this, MobileWakeJob.notification(this).setContentText(getText(status)));
                }
            }
            return null;
        });
    }

    private boolean mayNotify(java.util.function.BooleanSupplier tick) {
        return tick.getAsBoolean() && visible.get() == 0 && MobileWakeJob.canNotify(this);
    }

    private JSONObject ask(JSONObject request) throws Exception {
        JSONObject response = new JSONObject(new String(session.exchange(
                request.toString().getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8));
        if (!response.has("ok")) throw new IllegalStateException(response.getString("error"));
        return response;
    }

    private JSONObject notices(JSONObject identity, String action, JSONArray handled) throws Exception {
        JSONObject intent = new JSONObject().put("action", action).put("foreground", false);
        if (handled != null) intent.put("handled", handled);
        return ask(new JSONObject().put("protocol", identity.getInt("protocol"))
                .put("home", identity.getString("home")).put("intent", intent));
    }

    CompletableFuture<Void> systemWake(UUID registration, java.util.function.BooleanSupplier tick) {
        Objects.requireNonNull(registration);
        return submit(() -> {
            if (!tick.getAsBoolean() || !MobileWakeJob.registered(this, registration) || !tick.getAsBoolean()) return null;
            start(false, null);
            if (!tick.getAsBoolean()) return null;
            session.wake();
            if (!mayNotify(tick)) return null;
            JSONObject identify = ask(new JSONObject().put("protocol", 1)
                    .put("intent", new JSONObject().put("action", "identify"))).getJSONObject("ok");
            if (!mayNotify(tick)) return null;
            JSONArray entries = notices(identify, "notices", null).getJSONArray("ok");
            if (entries.length() == 0 || !mayNotify(tick)) return null;
            // The OS sees at most a name after explicit opt-in. Keep the actual target,
            // history revision and receipt in process. Never reply to a mixed batch.
            revokeCard();
            android.app.Notification.Builder builder = MobileWakeJob.notification(this);
            JSONObject first = entries.getJSONObject(0);
            JSONObject answer = first.getJSONObject("kind").optJSONObject("Answer");
            if (inlineEnabled && entries.length() == 1 && first.getBoolean("system")
                    && answer != null && answer.getBoolean("can_reply")) {
                card = new NotificationReply.Card(this, first, builder);
            }
            boolean accepted = false;
            try {
                if (!mayNotify(tick)) return null;
                MobileWakeJob.post(this, builder);
                // A successful post is not a guarantee of display. A cancelled job,
                // failed post or stale batch cannot authorize a later inline action.
                if (mayNotify(tick)) {
                    accepted = notices(identify, "acknowledge_notices", entries).getInt("ok") == entries.length();
                }
            } finally {
                if (!accepted) {
                    revokeCard();
                    MobileWakeJob.clearNotification(this);
                }
            }
            return null;
        });
    }

    @Override public void onActivityStarted(Activity a) { visible.incrementAndGet(); }
    @Override public void onActivityStopped(Activity a) { visible.decrementAndGet(); }
    @Override public void onActivityCreated(Activity a, Bundle state) {}
    @Override public void onActivityResumed(Activity a) {}
    @Override public void onActivityPaused(Activity a) {}
    @Override public void onActivitySaveInstanceState(Activity a, Bundle state) {}
    @Override public void onActivityDestroyed(Activity a) {}
}
