package com.henry.dalapp.mobile

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.WorkManagerInitializer
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Only the AndroidKeyStore boundary is replaced. No persistent key or test path in the APK. */
@Implements(OwnerVault::class, isInAndroidSdk = false)
class DisposableOwner {
    private val owner = ByteArray(32).also(SecureRandom()::nextBytes)
    private lateinit var directory: File
    @Implementation fun __constructor__(base: File) { directory = base }
    @Implementation fun create(): ByteArray {
        check(directory.mkdir())
        return owner.clone()
    }
    @Implementation fun open(): ByteArray {
        check(directory.isDirectory)
        return owner.clone()
    }
}

@Implements(ConnectionVault::class, isInAndroidSdk = false)
class DisposableConnections {
    private val entries = mutableMapOf<String, ByteArray>()
    @Implementation fun load(slot: ByteArray): ByteArray? = entries[slot.decodeToString()]?.clone()
    @Implementation fun save(slot: ByteArray, data: ByteArray) { entries[slot.decodeToString()] = data.clone() }
    @Implementation fun discard(slot: ByteArray) { entries.remove(slot.decodeToString()) }
    @Implementation fun forgetBoth(service: String) {
        entries.remove(service)
        entries.remove(service + "\u0000even")
    }
}

internal fun deliveryFrame(op: String, body: ByteArray): String {
    val messages = JSONObject(body.decodeToString()).getJSONArray("messages")
    val version = JSONObject(messages.getJSONObject(messages.length() - 1).getString("content")).getJSONObject("version")
    val parts = JSONArray().put(JSONObject().put("text", "纪要如下"))
        .put(JSONObject().put("file", version)).put(JSONObject().put("text", "请查收"))
    val args = JSONObject.quote(JSONObject().put("parts", parts).toString())
    return """data: {"id":"$op","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"deliver","type":"function","function":{"name":"release_reply","arguments":$args}}]},"finish_reason":"tool_calls"}]}"""
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MobileApplication::class, shadows = [DisposableOwner::class, DisposableConnections::class],
    instrumentedPackages = ["com.henry.dalapp.mobile.OwnerVault", "com.henry.dalapp.mobile.ConnectionVault"])
class PanelJourneyTest {
    private suspend fun Phone.answered(who: Contact, id: Long) = withTimeout(10000) {
        while ((request("run", who) { put("run", id) } as JSONObject).getString("phase") != "Answered") delay(20)
        history(who)
    }

    @Test fun savedServiceDiscoversModelsAndDeliversTheReportFromTheSameChat() {
        val app = ApplicationProvider.getApplicationContext<MobileApplication>()
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setIsDeviceLocked(false)
        lock.setKeyguardLocked(false)
        if (!WorkManager.isInitialized()) WorkManagerInitializer().create(app)
        val page = Robolectric.buildActivity(PanelActivity::class.java).setup().windowFocusChanged(true)
        val calls = AtomicInteger()
        val report = "周".repeat(21845) + "报：预收款不计入回款。\n按区域分表。"
        var project = ""
        app.setHttpChannel(object : HttpChannel {
            override fun supports(url: ByteArray) = url.decodeToString().startsWith("https://weekly.invalid/")
            override fun open(method: ByteArray, url: ByteArray, headers: ByteArray, body: ByteArray, proxy: ByteArray?): HttpChannel.Stream {
                val answer = if (method.decodeToString() == "GET") {
                    check(url.decodeToString().endsWith("/models"))
                    """{"data":[{"id":"alpha"},{"id":"beta"}]}"""
                } else {
                    check(headers.decodeToString().contains("Bearer sample"))
                    check(JSONObject(body.decodeToString()).getString("model") == "beta")
                    val frame = when (calls.incrementAndGet()) {
                        1 -> {
                            val dest = JSONObject().put("project", project).put("path", "周报.txt")
                            val args = JSONObject.quote(JSONObject().put("destination", dest).put("text", report).toString())
                            """data: {"id":"w","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"w1","type":"function","function":{"name":"file_write","arguments":$args}}]},"finish_reason":"tool_calls"}]}"""
                        }
                        2 -> deliveryFrame("d", body)
                        3 -> """data: {"id":"r","choices":[{"index":0,"delta":{"content":"已交付"},"finish_reason":"stop"}]}"""
                        else -> error("duplicate dispatch")
                    }
                    "$frame\n\ndata: [DONE]\n\n"
                }
                return object : HttpChannel.Stream {
                    val bytes = answer.toByteArray()
                    var offset = 0
                    override fun status() = 200
                    override fun read(maxBytes: Int): ByteArray? {
                        if (offset == bytes.size) return null
                        val end = minOf(bytes.size, offset + maxBytes)
                        return bytes.copyOfRange(offset, end).also { offset = end }
                    }
                    override fun cancel() = Unit
                    override fun close() = Unit
                }
            }
        })
        try {
            runBlocking {
                val phone = Phone.open(page.get(), true)
                phone.request("create") { put("name", "小林") }
                val who = phone.contacts("").single()
                val draft = ServiceDraft().apply { name = "周报服务"; address = "https://weekly.invalid/v1"; credential = "sample" }
                val found = draft.discover(phone)
                assertEquals(listOf("alpha", "beta"), found)
                draft.names = found.joinToString("\n")
                draft.window = "262144"
                draft.save(phone)
                val models = phone.models(who)
                assertNull(models.chosen)
                assertEquals(found, models.available.map { it.name })
                phone.request("choose", who) { put("expected", models.revision); put("service", draft.name); put("model", "beta") }
                val updated = ServiceDraft(models.services.single()).apply { load(phone) }
                assertTrue(updated.keepKey)
                assertEquals("", updated.credential)
                updated.address = "https://changed.invalid"
                assertFalse(updated.canSave)
                updated.address = draft.address
                updated.vision = true
                updated.save(phone)
                assertEquals(Model(draft.name, "beta"), phone.models(who).chosen)
                assertEquals(2L, phone.models(who).services.single().revision)
                try { updated.save(phone); fail("stale service edit") }
                catch (e: NativeBinding.Failure) { assertEquals("stale", e.code) }
                project = (phone.request("project", who) { put("name", "本周") } as JSONObject).getString("id")
                suspend fun office() = (phone.request("enable_office", who) { put("name", "报表") } as JSONObject).getString("id")
                val tool = office()
                phone.request("revoke_resource", who) { put("id", tool) }
                assertEquals(tool, office())
                val m = phone.models(who)
                val sent = phone.request("send", who) {
                    put("selection", m.revision); put("policy", m.policy); put("history", m.historyEpoch)
                    put("request", "weekly"); put("text", "按区域整理周报。预收款不计入回款。")
                } as JSONObject
                val run = sent.getJSONObject("Admitted").getLong("run")
                suspend fun next(previous: ReviewRef? = null) = withTimeout(10000) {
                    var status = phone.status(who, run)
                    while (status.waiting == null || status.waiting == previous) {
                        check(status.phase in listOf("Accepted", "Requesting", "AwaitingApproval")) { status.phase }
                        delay(20)
                        status = phone.status(who, run)
                    }
                    PanelReview.open(phone, requireNotNull(status.waiting))
                }
                val write = next()
                assertFalse(write.complete)
                assertTrue(runCatching { write.decide(true) }.exceptionOrNull() is AccessExpired)
                write.loadContents()
                assertEquals(report, (write.contents.single() as ReviewContent.Plain).text)
                write.decide(true)
                val delivery = next(write.ref)
                assertFalse(delivery.complete)
                assertTrue(runCatching { delivery.decide(true) }.exceptionOrNull() is AccessExpired)
                delivery.loadContents()
                assertEquals(listOf("纪要如下", report, "请查收"), delivery.contents.map { (it as ReviewContent.Plain).text })
                assertFalse(phone.history(who).turns.single().hasReply)
                delivery.decide(true)
                assertTrue(phone.answered(who, run).turns.single().hasReply)
                app.stop().await()
                val reopened = Phone.open(page.get(), false)
                assertEquals(Model(draft.name, "beta"), reopened.models(who).chosen)
                val delivered = reopened.privateReply(who, run)
                assertArrayEquals(report.toByteArray(), delivered.download(reopened, delivered.parts[1] as ReplyPart.Attachment))
                val scheduled = reopened.request("schedule", who) {
                    put("spec", JSONObject("""{"instruction":"出周报","kind":"Work","mode":"Ask","notice":"All",
                        "timing":{"start":"2051-04-10T15:00","zone":"UTC","repeat":"once"}}"""))
                } as JSONObject
                val id = scheduled.getLong("id")
                val other = ServiceDraft().apply { name = "另一家"; address = draft.address; names = "alpha" }
                other.save(reopened)
                val expected = reopened.models(who).revision
                reopened.request("choose", who) { put("expected", expected); put("service", other.name); put("model", "alpha") }
                suspend fun Phone.plan() = request("plan") { put("id", id) } as JSONObject
                assertEquals("beta", reopened.plan().getString("model"))
                assertFalse(reopened.plan().getBoolean("paused"))
                app.retireFromPanel(who.home, draft.name, 2, page.get().ticket()::get).await()
                app.stop().await()
                val again = Phone.open(page.get(), false)
                val paused = again.plan()
                assertTrue(paused.getBoolean("paused"))
                val revision = paused.getLong("revision")
                try {
                    again.request("resume_plan") { put("id", id); put("revision", revision) }
                    fail("the plan followed the chat model")
                } catch (e: Rejected) { assertEquals("missing", e.code) }
                assertTrue(again.plan().getBoolean("paused"))
                again.request("resume_plan_with_model") {
                    put("id", id); put("revision", revision); put("service", other.name); put("model", "alpha")
                    put("service_revision", 1)
                }
                draft.save(again)
                assertEquals(3L, again.models(who).services.single { it.name == draft.name }.revision)
                assertEquals(Model(other.name, "alpha"), again.models(who).chosen)
                app.stop().await()
                val last = Phone.open(page.get(), false)
                assertFalse(last.plan().getBoolean("paused"))
                assertEquals("alpha", last.plan().getString("model"))
                assertEquals(3, calls.get())
            }
        } finally {
            page.pause().stop().destroy()
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(64))
            app.stop().get(10, TimeUnit.SECONDS)
        }
    }

    @Test fun fileReviewStaysInTheOriginalChatAcrossPauseAndCannotBeApprovedTwice() {
        val app = ApplicationProvider.getApplicationContext<MobileApplication>()
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setIsDeviceLocked(false)
        lock.setKeyguardLocked(false)
        if (!WorkManager.isInitialized()) WorkManagerInitializer().create(app)
        val page = Robolectric.buildActivity(PanelActivity::class.java).setup().windowFocusChanged(true)
        val calls = AtomicInteger()
        try {
            runBlocking {
                val initial = Phone.open(page.get(), true)
                initial.request("create") { put("name", "小林") }
                val who = initial.contacts("").single()
                val project = (initial.request("project", who) { put("name", "会议") } as JSONObject).getString("id")
                val path = "纪要.txt"
                val choice = initial.request("prepare_import", who) { put("project", project); put("name", path) }
                val base = JSONObject(app.importDocument(choice.toString().toByteArray(), "原记录".toByteArray(),
                    page.get().ticket()::get).await().decodeToString())
                app.stop().await()
                val definition = """{"id":"fixture","revision":1,"models":[{"name":"local","window":65536,"reserve":256,"tools":true,"reasoning":false}]}"""
                app.provisionModelService(initial.home, definition.toByteArray()).await()
                val binding = ModelBinding(initial.home, "fixture", 1, ModelBinding.Protocol.CHAT_COMPLETIONS) { op, _, body ->
                    val n = calls.incrementAndGet()
                    if (n == 6) {
                        val fragment = """data: {"id":"$op","choices":[{"index":0,"delta":{"content":"只收到半句"},"finish_reason":null}]}"""
                        return@ModelBinding "$fragment\n\n".toByteArray()
                    }
                    val frame = if (n == 3) {
                        deliveryFrame(op, body)
                    } else if (n == 4) {
                        """data: {"id":"$op","choices":[{"index":0,"delta":{"content":"已记录"},"finish_reason":"stop"}]}"""
                    } else {
                        val dest = JSONObject().put("project", project)
                        if (n <= 2) dest.put("path", path).put("base", base.getString("id"))
                        else dest.put("path", "新建.txt")
                        val input = JSONObject().put("destination", dest).put("text", "记录 $n\n下一行")
                        val args = JSONObject.quote(input.toString())
                        """data: {"id":"$op","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"write-$n","type":"function","function":{"name":"file_write","arguments":$args}}]},"finish_reason":"tool_calls"}]}"""
                    }
                    "$frame\n\ndata: [DONE]\n\n".toByteArray()
                }
                app.openHomeWithModel(binding).await()
                val phone = Phone.open(page.get(), false)
                phone.request("choose", who) { put("service", "fixture"); put("model", "local"); put("expected", 0) }
                suspend fun propose(forwarder: MobileApplication.Forwarder? = null): ReviewRef {
                    val requestId = UUID.randomUUID().toString()
                    val id = if (forwarder == null) {
                        val m = phone.models(who)
                        val sent = phone.request("send", who) { put("selection", m.revision); put("policy", m.policy); put("history", m.historyEpoch);
                            put("request", requestId); put("text", "更新纪要")
                        } as JSONObject
                        val run = sent.getJSONObject("Admitted").getLong("run")
                        assertEquals(run, phone.lookup(who, requestId))
                        run
                    } else {
                        val receipt = JSONObject(forwarder.forward(requestId, "更新纪要").await().decodeToString())
                        assertTrue(receipt.length() == 1 && receipt.has("ok") && receipt.isNull("ok"))
                        phone.lookup(who, requestId, forwarder.origin())
                    }
                    return withTimeout(10000) {
                        var status = phone.status(who, id)
                        while (status.waiting == null) {
                            check(status.phase in listOf("Accepted", "Requesting")) { status.phase }
                            delay(15)
                            status = phone.status(who, id)
                        }
                        requireNotNull(status.waiting)
                    }
                }
                suspend fun version() = phone.request("file_head") { put("project", project); put("name", path) } as JSONObject
                val first = propose()
                val old = PanelReview.open(phone, first)
                assertEquals(FileEdit("会议", false, path, PreviousText(1, "原记录"), "记录 1\n下一行"), old.file)
                page.windowFocusChanged(false)
                try { old.decide(true); fail("unfocused approval") } catch (_: AccessExpired) { }
                page.pause().resume().windowFocusChanged(true)
                try { old.decide(true); fail("old preview crossed windows") } catch (_: AccessExpired) { }
                assertEquals(first, phone.status(who, first.run).waiting)
                val declined = PanelReview.open(phone, first)
                declined.decide(false)
                withTimeout(10000) { while (phone.status(who, first.run).phase != "Changed") delay(15) }
                assertEquals(base.getString("id"), version().getString("id"))
                val source = app.issueForwarder(who.home, who.id).await()
                val second = propose(source)
                val arrived = phone.history(who)
                assertEquals(source.origin(), arrived.turns.first().forwardedBy)
                assertEquals(setOf(source.origin()), arrived.revocable)
                phone.revokeForwarder(who, source.origin())
                assertTrue(phone.history(who).revocable.isEmpty())
                val denied = JSONObject(source.forward("later", "不能再接").await().decodeToString())
                assertEquals("denied", denied.getString("error"))
                try { declined.decide(true); fail("late approval consumed the next request") }
                catch (e: Rejected) { assertEquals("stale", e.code) }
                val current = PanelReview.open(phone, second)
                assertEquals("记录 2\n下一行", current.file?.after)
                current.decide(true)
                try { current.decide(true); fail("repeated approval") }
                catch (e: Rejected) { assertEquals("stale", e.code) }
                val release = withTimeout(10000) {
                    var next = phone.status(who, second.run)
                    while (next.waiting == null || next.waiting == second) {
                        check(next.phase == "Requesting") { next.phase }
                        delay(15)
                        next = phone.status(who, second.run)
                    }
                    requireNotNull(next.waiting)
                }
                assertFalse(phone.history(who).turns.first().hasReply)
                try { phone.privateReply(who, second.run); fail("unapproved release was readable") }
                catch (e: Rejected) { assertEquals("denied", e.code) }
                val delivery = PanelReview.open(phone, release)
                assertNull(delivery.file)
                assertEquals(listOf("纪要如下", current.file?.after, "请查收"), delivery.reply?.map { it.text })
                assertEquals(version().getString("id"), delivery.reply?.get(1)?.file?.metadata?.getString("id"))
                try {
                    phone.request("approve_write", who) { put("run", second.run); put("operation", release.operation) }
                    fail("writing permission substituted for delivery")
                } catch (e: Rejected) { assertEquals("stale", e.code) }
                delivery.decide(true)
                val answer = phone.answered(who, second.run)
                assertTrue(answer.turns.first().hasReply)
                val delivered = phone.privateReply(who, second.run)
                assertEquals(ReplyPart.Note("纪要如下"), delivered.parts.first())
                assertEquals(ReplyPart.Note("请查收"), delivered.parts.last())
                val attachment = delivered.parts[1] as ReplyPart.Attachment
                assertEquals(current.file?.after, delivered.download(phone, attachment).decodeToString())
                assertNull(phone.status(who, second.run).waiting)
                val saved = version()
                assertEquals(2L, saved.getLong("revision"))
                assertEquals(base.getString("id"), saved.getString("source"))
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest("记录 2\n下一行".toByteArray())
                assertEquals(digest.joinToString("") { "%02x".format(it) }, saved.getString("digest"))
                assertEquals("更新纪要", current.forwardedQuestion)
                val written = phone.writtenFiles(who, second.run).single()
                assertEquals(saved.getString("id"), written.metadata.getString("id"))
                assertEquals(current.file?.after, phone.writtenText(who, written))
                assertTrue(phone.history(who).turns.first().wroteFiles)
                assertEquals(4, calls.get())

                // The name on screen was unique when read, not when approved.
                val third = propose()
                val newFile = PanelReview.open(phone, third)
                assertEquals(FileEdit("会议", false, "新建.txt", null, "记录 5\n下一行"), newFile.file)
                phone.request("project", who) { put("name", "会议") }
                try { newFile.decide(true); fail("ambiguous project was approved") }
                catch (e: Rejected) { assertEquals("stale", e.code) }
                val blocked = PanelReview.open(phone, third)
                assertNull(blocked.file)
                try { blocked.decide(true); fail("missing preview authorized a write") } catch (_: AccessExpired) { }
                blocked.decide(false)
                withTimeout(10000) { while (phone.status(who, third.run).phase != "Changed") delay(15) }
                val m2 = phone.models(who)
                val lost = (phone.request("send", who) { put("selection", m2.revision); put("policy", m2.policy); put("history", m2.historyEpoch); put("request", "check-once"); put("text", "还有什么？") } as JSONObject)
                    .getJSONObject("Admitted").getLong("run")
                withTimeout(10000) {
                    var state = phone.status(who, lost)
                    while (state.phase != "Unconfirmed") {
                        check(state.phase == "Accepted" || state.phase == "Requesting") { state.phase }
                        delay(15)
                        state = phone.status(who, lost)
                    }
                }
                val previous = page.get().ticket()
                app.stop().await()
                page.pause().resume().windowFocusChanged(true)
                val reopened = Phone.open(page.get(), false)
                assertEquals(lost, reopened.lookup(who, "check-once"))
                val check = requireNotNull(reopened.status(who, lost).recovery)
                assertEquals(Recovery.Kind.MODEL_RECEIPT, check.kind)
                try { check.confirm(reopened, previous, "read-outside"); fail("expired window confirmed a receipt") }
                catch (_: AccessExpired) { }
                check.confirm(reopened, page.get().ticket(), "read-outside")
                assertTrue(reopened.status(who, lost).reconciled)
                assertNull(reopened.history(who).turns.first().answer)
                assertEquals(saved.getString("id"), version().getString("id"))
                assertSame(JSONObject.NULL, phone.request("file_head") { put("project", project); put("name", "新建.txt") })
                assertEquals(current.file?.after, delivered.download(reopened, attachment).decodeToString())
                reopened.request("withdraw", who) { put("run", second.run) }
                try { delivered.download(reopened, attachment); fail("withdrawn receipt still allowed a download") }
                catch (e: Rejected) { assertEquals("denied", e.code) }
                assertFalse(reopened.history(who).turns.single { it.version == second.run }.hasReply)
                assertEquals(6, calls.get())
            }
        } finally {
            page.pause().stop().destroy()
            // This journey attaches a Compose root to exercise window focus. Finish
            // its pending dispatch before Robolectric replaces the frame clock.
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(64))
            app.stop().get(10, TimeUnit.SECONDS)
        }
    }

    @Test fun originalChatSurvivesWindowHandoffAndAQuickReplyIsAdmittedOnce() {
        val app = ApplicationProvider.getApplicationContext<MobileApplication>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setIsDeviceLocked(false)
        lock.setKeyguardLocked(false)
        if (!WorkManager.isInitialized()) WorkManagerInitializer().create(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        val work = WorkManager.getInstance(app)
        val calls = AtomicInteger()
        val first = Robolectric.buildActivity(PanelActivity::class.java).create().start().resume()
        try {
            runBlocking {
                val original = Phone.open(first.get(), true)
                assertTrue(original.contacts("").isEmpty())
                original.request("create") { put("name", "小林") }
                val who = original.contacts("").single()
                assertNull(who.last)
                assertTrue(original.models(who).available.isEmpty())
                val project = original.request("project", who) { put("name", "周报") } as JSONObject
                val file = "纪要.txt"
                val pick = original.request("prepare_import", who) {
                    put("project", project.getString("id")); put("name", file)
                } as JSONObject
                val oldWindow = first.get().ticket()
                first.pause().resume()
                val bytes = "会议记录".toByteArray()
                val choice = pick.toString().toByteArray()
                try {
                    app.importDocument(choice, bytes, oldWindow::get).await()
                    fail("expired window wrote a copy")
                } catch (_: AccessExpired) { /* new window can still use the unconsumed destination */ }
                val active = first.get().ticket()
                val saved = JSONObject(app.importDocument(choice, bytes, active::get).await().decodeToString())
                assertEquals(1L, saved.getLong("revision"))
                assertEquals(bytes.size, saved.getInt("size"))
                app.stop().await()
                val definition = """{"id":"fixture","revision":1,"models":[{"name":"local","window":65536,"reserve":256,"tools":false,"reasoning":false}]}"""
                app.provisionModelService(original.home, definition.toByteArray()).await()
                val binding = ModelBinding(original.home, "fixture", 1, ModelBinding.Protocol.CHAT_COMPLETIONS) { op, _, _ ->
                    val n = calls.incrementAndGet()
                    val frame = """data: {"id":"receipt-$op","choices":[{"index":0,"delta":{"content":"答复$n"},"finish_reason":"stop"}]}"""
                    "$frame\n\ndata: [DONE]\n\n".toByteArray()
                }
                app.openHomeWithModel(binding).await()
                val phone = Phone.open(first.get(), false)
                assertEquals(original.home, phone.home)
                assertEquals(who, phone.contacts("").single())
                val listing = phone.request("project_files", who) {
                    put("project", project.getString("id")); put("query", "纪要")
                } as JSONObject
                assertTrue(listing.getBoolean("writable"))
                assertEquals(saved.getString("id"), listing.getJSONArray("files").getJSONObject(0).getString("id"))
                val options = phone.models(who)
                val pickModel = options.available.single()
                phone.request("choose", who) {
                    put("service", pickModel.service); put("model", pickModel.name); put("expected", options.revision)
                }
                assertEquals(pickModel, phone.models(who).chosen)
                app.enableBackgroundWake(active::get).await()
                app.enableQuickReplies(true, active::get).await()
                val job = work.getWorkInfosByTag(MobileWakeJob::class.java.name).get(5, TimeUnit.SECONDS)
                    .single { !it.state.isFinished }.id
                fun pending() = manager.activeNotifications
                suspend fun batch() = phone.request("notices") { put("foreground", true) } as JSONArray
                suspend fun send(text: String): Long {
                    val m = phone.models(who)
                    val response = phone.request("send", who) { put("selection", m.revision); put("policy", m.policy); put("history", m.historyEpoch); put("request", UUID.randomUUID().toString()); put("text", text) } as JSONObject
                    return response.getJSONObject("Admitted").getLong("run")
                }
                val id = send("第一份")
                val page = phone.answered(who, id)
                assertEquals(id, page.turns.single().version)
                assertEquals("答复1", page.turns.single().answer)
                phone.viewed(who, id, page.revision - 1)
                assertEquals(1, batch().length())
                phone.viewed(who, id, page.revision)
                assertEquals(0, batch().length())
                val second = send("第二份")
                phone.answered(who, second)
                app.systemWake(job) { true }.await()
                assertTrue(pending().isEmpty())
                first.pause().stop().destroy()
                app.systemWake(UUID.randomUUID()) { true }.await()
                app.systemWake(job) { false }.await()
                assertTrue(pending().isEmpty())
                app.systemWake(job) { true }.await()
                val reply = pending().single().notification.actions.single()
                val token = shadowOf(reply.actionIntent).savedIntent.data!!.schemeSpecificPart
                repeat(2) { app.reply(token, "只改开头", SystemClock.elapsedRealtime() + 7000).await() }
                val next = Robolectric.buildActivity(PanelActivity::class.java).create().start().resume()
                try {
                    val reopened = Phone.open(next.get(), false)
                    val same = reopened.contacts("").single()
                    assertEquals(who.id, same.id)
                    val final = reopened.answered(same, requireNotNull(same.last))
                    assertEquals(listOf("只改开头", "第二份", "第一份"), final.turns.map { it.question })
                    assertEquals(3, calls.get())
                    assertTrue(app.exportReadable().await().isDirectory)
                    assertTrue(app.exportRecoverySample().await().seal.isNotEmpty())
                    app.stop().await()
                    app.systemWake(job) { true }.await()
                    assertFalse(app.wakeEnabled().await())
                    assertTrue(pending().isEmpty())
                    assertTrue(Phone.open(next.get(), false).models(same).available.isEmpty())
                    assertEquals(3, calls.get())
                } finally { next.pause().stop().destroy() }
            }
        } finally { app.stop().get(10, TimeUnit.SECONDS) }
    }
}
