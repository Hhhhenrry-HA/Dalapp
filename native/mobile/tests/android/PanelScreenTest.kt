package com.henry.dalapp.mobile

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import org.jsoup.Jsoup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.descendants
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.WorkManagerInitializer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowTextToSpeech
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.time.Duration
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The cached UI runtime exposes its semantics tree. Locate actions by identity, not
 * translated copy, then inject touch events into the sandbox view, not the desktop. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h915dp-mdpi", application = MobileApplication::class,
    shadows = [DisposableOwner::class, DisposableConnections::class],
    instrumentedPackages = ["com.henry.dalapp.mobile.OwnerVault", "com.henry.dalapp.mobile.ConnectionVault"])
class PanelScreenTest {
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var root: ViewRootForTest

    @org.junit.After fun drainDetachedRoot() {
        // Compose shares its main dispatcher across tests. Drain the last frame
        // before Robolectric replaces the clock, including on a failed assertion.
        main.idleFor(Duration.ofMillis(64))
        ShadowChoreographer.setPaused(false)
    }

    private fun SemanticsNode.nodes(): Sequence<SemanticsNode> = sequence {
        yield(this@nodes)
        for (child in children) yieldAll(child.nodes())
    }
    // The rendering clock is virtual, but the JNI queue, model and SQLite worker
    // use real time. Do not exhaust a frame count while they are still running.
    private fun <T : Any> awaitFrame(probe: () -> T?): T? = runBlocking {
        withTimeoutOrNull(6_400) {
            var result: T?
            do {
                main.idleFor(Duration.ofMillis(16))
                result = probe()
                if (result == null) delay(16)
            } while (result == null)
            result
        }
    }
    private fun awaitNode(label: String, match: (SemanticsNode) -> Boolean): SemanticsNode {
        awaitFrame {
            // Robolectric does not draw every invalidated frame. Flush Compose placement
            // before trusting a node's clipped bounds as a physical hit target.
            root.measureAndLayoutForTest()
            root.semanticsOwner.rootSemanticsNode.nodes().singleOrNull(match)?.takeUnless { it.boundsInRoot.isEmpty }
        }?.let { return it }
        val actions = root.semanticsOwner.rootSemanticsNode.nodes().mapNotNull { node ->
            node.config.getOrNull(SemanticsProperties.TestTag)?.let { tag ->
                "$tag ${node.boundsInRoot} disabled=${SemanticsProperties.Disabled in node.config}"
            }
        }
        error("Missing $label in ${root.view.width}x${root.view.height}; actions: ${actions.toList()}")
    }
    private fun button(action: PanelAction, enabled: Boolean = true) = awaitNode(action.name) {
        it.config.getOrNull(SemanticsProperties.TestTag) == action.name &&
            (SemanticsProperties.Disabled !in it.config) == enabled
    }
    private fun tap(action: PanelAction) {
        val point = button(action).boundsInRoot.center
        val down = SystemClock.uptimeMillis()
        for (kind in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), kind, point.x, point.y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(action.name, root.view.dispatchTouchEvent(event)) } finally { event.recycle() }
            main.idleFor(Duration.ofMillis(32))
        }
    }

    @Test fun fromEmptyChatSaveServiceWithoutChoosingOnTheOwnersBehalf() {
        val app = ApplicationProvider.getApplicationContext<MobileApplication>()
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setIsDeviceLocked(false)
        lock.setKeyguardLocked(false)
        if (!WorkManager.isInitialized()) WorkManagerInitializer().create(app)
        try {
            val who = Robolectric.buildActivity(PanelActivity::class.java).create().start().resume().use { setup ->
                runBlocking {
                    val phone = Phone.open(setup.get(), true)
                    phone.request("create") { put("name", "小林") }
                    phone.contacts("").single()
                }
            }
            Robolectric.buildActivity(PanelActivity::class.java).setup().windowFocusChanged(true).use { screen ->
                val page = screen.get()
                val phone = Phone(page, who.home)
                root = page.findViewById<ViewGroup>(android.R.id.content).descendants.filterIsInstance<ViewRootForTest>().single()
                tap(PanelAction.OPEN)
                tap(PanelAction.CONTACT)
                tap(PanelAction.SERVICES)
                fun fill(id: PanelAction, value: String) {
                    assertTrue(button(id).config[SemanticsActions.SetText].action!!(AnnotatedString(value)))
                }
                fill(PanelAction.SERVICE_NAME, "周报服务")
                fill(PanelAction.SERVICE_ADDRESS, "https://weekly.invalid/v1")
                tap(PanelAction.DISCOVER_MODELS)
                fill(PanelAction.SERVICE_MODELS, "alpha\nbeta")
                button(PanelAction.SAVE_SERVICE)
                tap(PanelAction.SAVE_SERVICE)
                button(PanelAction.SERVICES)
                runBlocking {
                    val state = phone.models(who)
                    assertNull(state.chosen)
                    assertTrue(state.available.isEmpty())
                    assertEquals("周报服务", state.services.single().name)
                    assertEquals(R.string.service_offline, state.services.single().problem)
                    assertTrue(phone.history(who).turns.isEmpty())
                }
            }
        } finally { app.stop().get(10, TimeUnit.SECONDS) }
    }

    @Test fun cameraReturnsToTheChosenProjectForOneExplicitSave() {
        val app = ApplicationProvider.getApplicationContext<MobileApplication>()
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setIsDeviceLocked(false)
        lock.setKeyguardLocked(false)
        if (!WorkManager.isInitialized()) WorkManagerInitializer().create(app)
        val name = "看板.jpg"
        val jpeg = ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(1600, 800, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(0xff286045.toInt())
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
            bitmap.recycle()
            output.toByteArray()
        }
        val preview = photoPreview(jpeg)
        assertTrue(preview.width in 1..768)
        assertEquals(preview.height * 2, preview.width)
        val seen = mutableSetOf<Uri>()
        try {
            val (who, project) = Robolectric.buildActivity(PanelActivity::class.java).create().start().resume().use { setup ->
                runBlocking {
                    val phone = Phone.open(setup.get(), true)
                    phone.request("create") { put("name", "小林") }
                    val who = phone.contacts("").single()
                    who to (phone.request("project", who) { put("name", "会议") } as JSONObject).getString("id")
                }
            }
            Robolectric.buildActivity(PanelActivity::class.java).setup().windowFocusChanged(true).use { screen ->
                val page = screen.get()
                val phone = Phone(page, who.home)
                fun head() = runBlocking { phone.request("file_head") { put("project", project); put("name", name) } }
                root = page.findViewById<ViewGroup>(android.R.id.content).descendants.filterIsInstance<ViewRootForTest>().single()
                tap(PanelAction.OPEN)
                tap(PanelAction.CONTACT)
                tap(PanelAction.WORK_FILES)
                tap(PanelAction.PROJECT)
                val field = button(PanelAction.FILE_NAME)
                assertTrue(field.config[SemanticsActions.SetText].action!!(AnnotatedString("看板")))
                // Let the window attach first. During the external activity, the
                // progress indicator must not run unbounded auto-vsync in idleFor.
                ShadowChoreographer.setPaused(true)
                ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
                val activity = shadowOf(page)
                fun startCamera(): Intent {
                    tap(PanelAction.CAMERA)
                    val request = requireNotNull(awaitFrame { activity.nextStartedActivityForResult }).intent
                    assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, request.action)
                    val output = request.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java)!!
                    assertTrue(seen.add(output))
                    assertEquals(output, request.clipData!!.getItemAt(0).uri)
                    assertEquals("${app.packageName}.camera", output.authority)
                    assertEquals(Intent.FLAG_GRANT_WRITE_URI_PERMISSION, request.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
                    screen.windowFocusChanged(false).pause().stop()
                    assertFalse(page.isFinishing)
                    return request
                }
                fun shoot(bytes: ByteArray?, result: Int = Activity.RESULT_OK) {
                    val request = startCamera()
                    val output = request.clipData!!.getItemAt(0).uri!!
                    val resolver = page.contentResolver
                    assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(output, "r") }
                    assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(output.buildUpon().appendPath("other").build(), "w") }
                    if (bytes != null) {
                        ParcelFileDescriptor.AutoCloseOutputStream(requireNotNull(resolver.openFileDescriptor(output, "w"))).use { it.write(bytes) }
                        assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(output, "w") }
                    }
                    screen.restart().start()
                    // Neither the returned URI nor any target extras can replace the original output and choice.
                    activity.receiveResult(request, result, Intent().setData(Uri.parse("content://other/foreign"))
                        .putExtra("project", "foreign").putExtra(MediaStore.EXTRA_OUTPUT, Uri.parse("content://other/replacement")))
                    screen.resume().windowFocusChanged(true)
                }
                shoot(jpeg, Activity.RESULT_CANCELED)
                button(PanelAction.CAMERA)
                assertSame(JSONObject.NULL, head())
                shoot(null) // RESULT_OK plus an unrelated URI is not a snapshot
                button(PanelAction.CAMERA)
                assertSame(JSONObject.NULL, head())
                shoot(jpeg.copyOf(jpeg.size - 2))
                button(PanelAction.CAMERA)
                assertSame(JSONObject.NULL, head())
                shoot(jpeg)
                button(PanelAction.PHOTO_PREVIEW)
                tap(PanelAction.DISCARD_COPY)
                assertSame(JSONObject.NULL, head())
                shoot(jpeg)
                button(PanelAction.PHOTO_PREVIEW)
                button(PanelAction.SAVE_COPY)
                screen.pause().resume().windowFocusChanged(true)
                button(PanelAction.CAMERA)
                assertSame(JSONObject.NULL, head())
                shoot(jpeg)
                button(PanelAction.PHOTO_PREVIEW)
                awaitNode("snapshot destination") { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == name }
                screen.windowFocusChanged(false)
                button(PanelAction.SAVE_COPY, enabled = false)
                assertSame(JSONObject.NULL, head())
                screen.windowFocusChanged(true)
                tap(PanelAction.SAVE_COPY)
                awaitNode("saved copy") { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == name }
                val saved = head() as JSONObject
                assertEquals(1L, saved.getLong("revision"))
                assertEquals(project, saved.getString("project"))
                assertEquals(jpeg.size, saved.getInt("size"))
                val digest = MessageDigest.getInstance("SHA-256").digest(jpeg)
                assertEquals(digest.joinToString("") { "%02x".format(it) }, saved.getString("digest"))
                assertTrue(runBlocking { phone.history(who) }.turns.isEmpty())
                // The panel has already reached onStop behind the camera. Even a
                // still-unused write grant must not become usable again on unlock.
                assertTrue(button(PanelAction.FILE_NAME).config[SemanticsActions.SetText].action!!(AnnotatedString("草图")))
                startCamera()
                lock.setIsDeviceLocked(true)
                app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
                assertEquals(true, awaitFrame { page.isFinishing.takeIf { it } })
                lock.setIsDeviceLocked(false)
                for (old in seen) assertThrows(FileNotFoundException::class.java) { page.contentResolver.openFileDescriptor(old, "w") }
            }
        } finally { app.stop().get(10, TimeUnit.SECONDS) }
    }

    private fun prepareWrite(app: MobileApplication, calls: AtomicInteger, path: String, content: String,
        answer: String, deliver: Boolean = false): Pair<Contact, String> =
        Robolectric.buildActivity(PanelActivity::class.java).create().start().resume().use { setup ->
            runBlocking {
                val phone = Phone.open(setup.get(), true)
                phone.request("create") { put("name", "小林") }
                val who = phone.contacts("").single()
                val project = (phone.request("project", who) { put("name", "会议") } as JSONObject).getString("id")
                app.stop().await()
                val service = """{"id":"fixture","revision":1,"models":[{"name":"local","window":65536,"reserve":256,"tools":true,"reasoning":false}]}"""
                app.provisionModelService(phone.home, service.toByteArray()).await()
                val dest = JSONObject().put("project", project).put("path", path)
                val args = JSONObject.quote(JSONObject().put("destination", dest).put("text", content).toString())
                val binding = ModelBinding(phone.home, "fixture", 1, ModelBinding.Protocol.CHAT_COMPLETIONS) { op, _, body ->
                    val call = calls.incrementAndGet()
                    val frame = when {
                        call == 1 -> """data: {"id":"$op","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"save","type":"function","function":{"name":"file_write","arguments":$args}}]},"finish_reason":"tool_calls"}]}"""
                        deliver && call == 2 -> deliveryFrame(op, body)
                        call == (if (deliver) 3 else 2) -> """data: {"id":"$op","choices":[{"index":0,"delta":{"content":"$answer"},"finish_reason":"stop"}]}"""
                        else -> error("Unexpected repeat")
                    }
                    "$frame\n\ndata: [DONE]\n\n".toByteArray()
                }
                app.openHomeWithModel(binding).await()
                phone.request("choose", who) { put("service", "fixture"); put("model", "local"); put("expected", 0) }
                who to project
            }
        }

    @Test fun saveOnlyWritesTheDeliveredBytesAfterThePickerReturnsToAFocusedChat() {
        val app = ApplicationProvider.getApplicationContext<MobileApplication>()
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setIsDeviceLocked(false)
        lock.setKeyguardLocked(false)
        if (!WorkManager.isInitialized()) WorkManagerInitializer().create(app)
        val calls = AtomicInteger()
        val text = "第一行\r\n第二行 📝"
        try {
            prepareWrite(app, calls, "纪要.txt", text, "已发到私聊", deliver = true)
            Robolectric.buildActivity(PanelActivity::class.java).setup().windowFocusChanged(true).use { screen ->
                val page = screen.get()
                root = page.findViewById<ViewGroup>(android.R.id.content).descendants.filterIsInstance<ViewRootForTest>().single()
                tap(PanelAction.OPEN)
                tap(PanelAction.CONTACT)
                val field = awaitNode("editor") { SemanticsActions.SetText in it.config }
                assertTrue(field.config[SemanticsActions.SetText].action!!(AnnotatedString("整理并发来")))
                tap(PanelAction.SEND)
                tap(PanelAction.REVIEW)
                tap(PanelAction.APPROVE_WRITE)
                tap(PanelAction.REVIEW)
                tap(PanelAction.APPROVE_REPLY)
                tap(PanelAction.OPEN_REPLY)
                button(PanelAction.SAVE_REPLY)
                ShadowChoreographer.setPaused(true)
                ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
                val activity = shadowOf(page)
                val provider = ComponentName(app, "TestDocuments")
                val packages = shadowOf(page.packageManager)
                packages.addProviderIfNotPresent(provider).authority = "local"
                packages.addIntentFilterForProvider(provider, IntentFilter(DocumentsContract.PROVIDER_INTERFACE))
                val uri = DocumentsContract.buildDocumentUri("local", "report")
                assertTrue(DocumentsContract.isDocumentUri(page, uri))
                val opens = AtomicInteger()
                var output = ByteArrayOutputStream()
                shadowOf(page.contentResolver).registerOutputStreamSupplier(uri) { opens.incrementAndGet(); output }
                fun saveNotice() = root.semanticsOwner.rootSemanticsNode.nodes().singleOrNull {
                    SemanticsProperties.LiveRegion in it.config
                }
                fun choose(result: Int, flags: Int) {
                    tap(PanelAction.SAVE_REPLY)
                    val request = requireNotNull(awaitFrame { activity.nextStartedActivityForResult }).intent
                    assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.action)
                    screen.windowFocusChanged(false).pause().stop()
                    assertFalse(page.isFinishing)
                    screen.restart().start()
                    val before = opens.get()
                    activity.receiveResult(request, result, Intent().setData(uri).addFlags(flags))
                    screen.resume()
                    main.idleFor(Duration.ofMillis(64))
                    assertEquals(before, opens.get())
                    screen.windowFocusChanged(true)
                    button(PanelAction.SAVE_REPLY)
                }
                choose(Activity.RESULT_CANCELED, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                assertNull(saveNotice())
                choose(Activity.RESULT_OK, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                assertTrue(SemanticsProperties.Error in requireNotNull(saveNotice()).config)
                assertEquals(0, opens.get())
                output = object : ByteArrayOutputStream() {
                    override fun write(bytes: ByteArray, off: Int, len: Int) {
                        super.write(bytes, off, 1)
                        throw IOException()
                    }
                }
                choose(Activity.RESULT_OK, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                assertTrue(SemanticsProperties.Error in requireNotNull(saveNotice()).config)
                assertEquals(1, opens.get())
                assertEquals(1, output.size())
                output = ByteArrayOutputStream()
                choose(Activity.RESULT_OK, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                assertFalse(SemanticsProperties.Error in requireNotNull(saveNotice()).config)
                assertEquals(2, opens.get())
                assertArrayEquals(text.toByteArray(), output.toByteArray())
                assertEquals(3, calls.get())
            }
        } finally { app.stop().get(10, TimeUnit.SECONDS) }
    }

    private fun assertNoAction(action: PanelAction) {
        assertFalse(action.name, root.semanticsOwner.rootSemanticsNode.nodes().any {
            it.config.getOrNull(SemanticsProperties.TestTag) == action.name
        })
    }

    private fun assertOffline(view: WebView) {
        val rendered = shadowOf(view)
        assertNull(rendered.lastEvaluatedJavascript)
        assertTrue(rendered.createdPorts.isEmpty())
        val load = requireNotNull(rendered.lastLoadDataWithBaseURL)
        assertNull(load.baseUrl)
        assertNull(load.historyUrl)
        val document = Jsoup.parse(load.data)
        assertEquals("进展", document.select("h1").text())
        assertTrue(document.select("img,script,[onclick],a,form").isEmpty())
        with(view.settings) {
            assertFalse(javaScriptEnabled || javaScriptCanOpenWindowsAutomatically || supportMultipleWindows())
            assertTrue(blockNetworkLoads)
            assertFalse(allowContentAccess || allowFileAccess || domStorageEnabled || loadsImagesAutomatically)
            assertEquals(WebSettings.LOAD_NO_CACHE, cacheMode)
        }
        val client = rendered.webViewClient
        for (url in listOf("https://example.invalid/file", "content://other/page", "file:///private", "intent:other")) {
            val request = object : WebResourceRequest {
                override fun getUrl() = Uri.parse(url)
                override fun getMethod() = "GET"
                override fun getRequestHeaders() = emptyMap<String, String>()
                override fun hasGesture() = true
                override fun isRedirect() = false
                override fun isForMainFrame() = true
            }
            assertTrue(client.shouldOverrideUrlLoading(view, request))
            val response = requireNotNull(client.shouldInterceptRequest(view, request))
            assertEquals(403, response.statusCode)
            assertEquals(-1, response.data.read())
        }
    }

    private enum class HtmlOutcome { APPROVED, AMBIGUOUS, STOPPED }
    @Test fun htmlReviewIsDisplayOnlyAndReturnsToTheSameWorkAfterHandoff() = htmlReview(HtmlOutcome.APPROVED)
    @Test fun htmlReviewRechecksTheVisibleDestinationWhenReturningToSource() = htmlReview(HtmlOutcome.AMBIGUOUS)
    @Test fun htmlReviewEndsWhenAnotherWindowStopsTheWork() = htmlReview(HtmlOutcome.STOPPED)

    private fun htmlReview(outcome: HtmlOutcome) {
        val app = ApplicationProvider.getApplicationContext<MobileApplication>()
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setIsDeviceLocked(false)
        lock.setKeyguardLocked(false)
        if (!WorkManager.isInitialized()) WorkManagerInitializer().create(app)
        val calls = AtomicInteger()
        val path = "纪要.HTML"
        val source = """<h1 onclick="go()">进展</h1><script>go()</script><img src="file:///x"><a href="content://other">附件</a>"""
        try {
            val (who, project) = prepareWrite(app, calls, path, source, "已保存")
            Robolectric.buildActivity(PanelActivity::class.java).setup().windowFocusChanged(true).use { screen ->
                val page = screen.get()
                val phone = Phone(page, who.home)
                val tree = page.findViewById<ViewGroup>(android.R.id.content)
                root = tree.descendants.filterIsInstance<ViewRootForTest>().single()
                fun head() = runBlocking { phone.request("file_head") { put("project", project); put("name", path) } }
                fun openPreview(): WebView {
                    tap(PanelAction.PREVIEW_HTML)
                    button(PanelAction.CLOSE_PREVIEW)
                    val web = requireNotNull(awaitFrame { tree.descendants.filterIsInstance<WebView>().singleOrNull() })
                    assertNoAction(PanelAction.APPROVE_WRITE)
                    assertNoAction(PanelAction.DECLINE)
                    return web
                }
                tap(PanelAction.OPEN)
                button(PanelAction.CONTACT)
                ShadowChoreographer.setPaused(true)
                ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
                // The directory still has no last run. Submit from another owner view.
                val request = runBlocking {
                    val m = phone.models(who)
                    val sent = phone.request("send", who) { put("selection", m.revision); put("policy", m.policy); put("history", m.historyEpoch); put("request", "report"); put("text", "整理") } as JSONObject
                    val id = sent.getJSONObject("Admitted").getLong("run")
                    kotlinx.coroutines.withTimeout(6000) {
                        var status = phone.status(who, id)
                        while (status.waiting == null) { delay(16); status = phone.status(who, id) }
                        requireNotNull(status.waiting)
                    }
                }
                tap(PanelAction.CONTACT)
                tap(PanelAction.REVIEW)
                val first = openPreview()
                assertOffline(first)
                assertSame(JSONObject.NULL, head())
                val prior = requireNotNull(page.preview)
                runBlocking {
                    val review = PanelReview.open(phone, request)
                    try { review.decide(true); fail("approval while previewing") } catch (_: AccessExpired) { }
                    assertEquals(request, phone.status(who, request.run).waiting)
                }
                if (outcome == HtmlOutcome.STOPPED) {
                    runBlocking { phone.request("stop", who) { put("run", request.run) } }
                    button(PanelAction.SEND, enabled = false)
                    assertNull(page.preview)
                    assertTrue(shadowOf(first).wasDestroyCalled())
                    assertNoAction(PanelAction.REVIEW)
                    assertNoAction(PanelAction.APPROVE_WRITE)
                    assertNull(runBlocking { phone.status(who, request.run) }.waiting)
                    assertSame(JSONObject.NULL, head())
                    assertEquals(1, calls.get())
                    return@use
                }
                if (outcome == HtmlOutcome.AMBIGUOUS) {
                    runBlocking { phone.request("project", who) { put("name", "会议") } }
                    tap(PanelAction.CLOSE_PREVIEW)
                    button(PanelAction.DECLINE)
                    assertTrue(shadowOf(first).wasDestroyCalled())
                    assertNoAction(PanelAction.APPROVE_WRITE)
                    assertNoAction(PanelAction.PREVIEW_HTML)
                    tap(PanelAction.DECLINE)
                    button(PanelAction.SEND, enabled = false)
                    assertSame(JSONObject.NULL, head())
                    assertEquals(1, calls.get())
                    return@use
                }
                screen.windowFocusChanged(false)
                assertTrue(shadowOf(first).wasDestroyCalled())
                assertNull(page.preview)
                button(PanelAction.APPROVE_WRITE, enabled = false)
                screen.windowFocusChanged(true)
                val second = openPreview()
                page.closePreview(prior)
                assertFalse(shadowOf(second).wasDestroyCalled())
                screen.pause().resume().windowFocusChanged(true)
                button(PanelAction.REVIEW)
                assertTrue(shadowOf(second).wasDestroyCalled())
                assertNull(page.preview)
                page.onBackPressedDispatcher.onBackPressed()
                tap(PanelAction.REVIEW_NEEDED)
                button(PanelAction.REVIEW)
                assertNoAction(PanelAction.APPROVE_WRITE)
                tap(PanelAction.REVIEW)
                val third = openPreview()
                page.onBackPressedDispatcher.onBackPressed()
                button(PanelAction.APPROVE_WRITE)
                assertTrue(shadowOf(third).wasDestroyCalled())
                val last = openPreview()
                tap(PanelAction.CLOSE_PREVIEW)
                awaitNode("original HTML") { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == source }
                assertTrue(shadowOf(last).wasDestroyCalled())
                assertSame(JSONObject.NULL, head())
                assertEquals(1, calls.get())
                assertEquals(request, runBlocking { phone.status(who, request.run) }.waiting)
                tap(PanelAction.APPROVE_WRITE)
                button(PanelAction.READ)
                val saved = head() as JSONObject
                assertEquals(1L, saved.getLong("revision"))
                val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray())
                assertEquals(digest.joinToString("") { "%02x".format(it) }, saved.getString("digest"))
                assertEquals(2, calls.get())
            }
        } finally { app.stop().get(10, TimeUnit.SECONDS) }
    }

    private enum class PageCase { RETURN, REVOKE, STOP, TIMEOUT }
    @Test fun browserNeedsOriginalChatAndExplicitVisibleReturn() = foregroundPage(PageCase.RETURN)
    @Test fun browserExpiresOnWithdrawalWithoutPublishingAnything() = foregroundPage(PageCase.REVOKE)
    @Test fun browserClosesWhenTheOriginalWorkIsStopped() = foregroundPage(PageCase.STOP)
    @Test fun browserCannotReturnAnUncommittedPage() = foregroundPage(PageCase.TIMEOUT)

    /** Keep a single local operation in flight. The trusted foreground port is
     * exercised separately, not called by, or re-entered from, the transport. */
    private fun foregroundPage(case: PageCase) {
        val app = ApplicationProvider.getApplicationContext<MobileApplication>()
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setIsDeviceLocked(false)
        lock.setKeyguardLocked(false)
        if (!WorkManager.isInitialized()) WorkManagerInitializer().create(app)
        val calls = AtomicInteger()
        val active = java.util.concurrent.CompletableFuture<String>()
        val release = java.util.concurrent.CountDownLatch(1)
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val source = """<h1 onclick="go()">进展</h1><script>go()</script><img src="file:///x">"""
        try {
            Robolectric.buildActivity(PanelActivity::class.java).setup().windowFocusChanged(true).use { screen ->
                val page = screen.get()
                val tree = page.findViewById<ViewGroup>(android.R.id.content)
                root = tree.descendants.filterIsInstance<ViewRootForTest>().single()
                val phone = runBlocking { Phone.open(page, true) }
                val who = runBlocking {
                    phone.request("create") { put("name", "小林") }
                    val original = phone.contacts("").single()
                    app.stop().await()
                    val service = """{"id":"fixture","revision":1,"models":[{"name":"local","window":65536,"reserve":256,"tools":true,"reasoning":false}]}"""
                    app.provisionModelService(phone.home, service.toByteArray()).await()
                    app.openHomeWithModel(ModelBinding(phone.home, "fixture", 1, ModelBinding.Protocol.CHAT_COMPLETIONS) { op, _, _ ->
                        calls.incrementAndGet()
                        active.complete(op)
                        check(release.await(10, TimeUnit.SECONDS))
                        val frame = """data: {"id":"$op","choices":[{"index":0,"delta":{"content":"完成"},"finish_reason":"stop"}]}"""
                        "$frame\n\ndata: [DONE]\n\n".toByteArray()
                    }).await()
                    phone.request("choose", original) { put("service", "fixture"); put("model", "local"); put("expected", 0) }
                    original
                }
                // Rebuild the launcher so it observes the prepared home, not the initial absent home.
                screen.recreate().windowFocusChanged(true)
                val current = screen.get()
                val panel = Phone(current, phone.home)
                val layout = current.findViewById<ViewGroup>(android.R.id.content)
                root = layout.descendants.filterIsInstance<ViewRootForTest>().single()
                tap(PanelAction.OPEN)
                button(PanelAction.CONTACT)
                ShadowChoreographer.setPaused(true)
                ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
                val run = runBlocking {
                    val m = panel.models(who)
                    val sent = panel.request("send", who) { put("selection", m.revision); put("policy", m.policy); put("history", m.historyEpoch); put("request", "one"); put("text", "查看进展") } as JSONObject
                    sent.getJSONObject("Admitted").getLong("run")
                }
                val step = PrivateStep(phone.home, who.id, run, active.get(3, TimeUnit.SECONDS))
                fun request(id: PrivateStep = step, html: String = source) = scope.async { app.browser.present(id, html) }
                fun result(call: Deferred<PageExit>): PageExit {
                    assertEquals(true, awaitFrame { call.isCompleted.takeIf { it } })
                    return runBlocking { call.await() }
                }
                fun web() = layout.descendants.filterIsInstance<WebView>().singleOrNull()
                fun open(): Pair<Deferred<PageExit>, WebView> {
                    val call = request()
                    button(PanelAction.OPEN_PAGE)
                    assertNull(web())
                    assertNull(current.preview)
                    tap(PanelAction.OPEN_PAGE)
                    button(PanelAction.RETURN_PAGE, enabled = false)
                    assertNoAction(PanelAction.APPROVE_WRITE)
                    assertNoAction(PanelAction.DECLINE)
                    val view = requireNotNull(awaitFrame { web() })
                    assertFalse(call.isCompleted)
                    return call to view
                }
                fun commit(view: WebView) {
                    shadowOf(view).webViewClient.onPageCommitVisible(view, "about:blank")
                    button(PanelAction.RETURN_PAGE)
                    // The sandbox Compose flush does not drive native child layout. Give
                    // the WebView real bounds inside its measured AndroidView slot.
                    val compose = root.view
                    val frame = view.parent as ViewGroup
                    val slot = frame.parent as ViewGroup
                    val nativeLayer = slot.parent as ViewGroup
                    if (nativeLayer.width == 0 || nativeLayer.height == 0) {
                        nativeLayer.layout(0, 0, compose.width, compose.height)
                    }
                    if (slot.width == 0 || slot.height == 0) {
                        slot.layout(slot.left, slot.top, slot.left + slot.measuredWidth, slot.top + slot.measuredHeight)
                    }
                    if (view.width == 0 || view.height == 0) {
                        assertTrue("No measured page viewport", frame.width > 0 && frame.height > 0)
                        // ShadowWebView's provider does not implement WebView's setFrame
                        // delegate. Apply the parent's assigned edges to the actual View.
                        view.left = 0
                        view.top = 0
                        view.right = frame.width
                        view.bottom = frame.height
                    }
                    assertTrue("WebView not in focused window", view.isAttachedToWindow && view.hasWindowFocus() &&
                        view.isShown && view.windowVisibility == android.view.View.VISIBLE)
                    assertTrue("WebView ${view.width}x${view.height} has no visible bounds",
                        view.getGlobalVisibleRect(android.graphics.Rect()))
                }
                assertEquals(PageExit.NEEDS_CHAT, result(request()))
                tap(PanelAction.CONTACT)
                button(PanelAction.STOP_WORK)
                assertNoAction(PanelAction.OPEN_PAGE)
                if (case == PageCase.RETURN) {
                    val other = runBlocking { panel.request("create") { put("name", who.name) } as JSONObject }
                    for (wrong in listOf(step.copy(home = "other"), step.copy(assistant = other.getString("assistant")), step.copy(run = run + 1))) {
                        assertEquals(PageExit.NEEDS_CHAT, result(request(wrong)))
                    }
                    assertEquals(PageExit.EXPIRED, result(request(step.copy(operation = "other"))))
                    assertEquals(PageExit.UNAVAILABLE, result(request(html = "<script>go()</script>")))
                    assertNull(web())
                    val decline = request()
                    tap(PanelAction.SKIP_PAGE)
                    assertEquals(PageExit.CLOSED, result(decline))
                    assertNull(web())
                    val (first, previous) = open()
                    assertOffline(previous)
                    assertEquals(PageExit.BUSY, result(request()))
                    screen.windowFocusChanged(false)
                    assertTrue(shadowOf(previous).wasDestroyCalled())
                    assertEquals(PageExit.NEEDS_CHAT, result(first))
                    assertEquals(PageExit.NEEDS_CHAT, result(request()))
                    screen.windowFocusChanged(true)
                    button(PanelAction.STOP_WORK)
                    val (second, closed) = open()
                    shadowOf(previous).webViewClient.onPageCommitVisible(previous, "about:blank")
                    button(PanelAction.RETURN_PAGE, enabled = false)
                    commit(closed)
                    tap(PanelAction.CLOSE_PAGE)
                    assertEquals(PageExit.CLOSED, result(second))
                    assertTrue(shadowOf(closed).wasDestroyCalled())
                }
                val (call, view) = open()
                when (case) {
                    PageCase.RETURN -> {
                        commit(view)
                        assertFalse(call.isCompleted)
                        tap(PanelAction.RETURN_PAGE)
                        assertEquals(PageExit.RETURNED, result(call))
                    }
                    PageCase.REVOKE -> {
                        commit(view)
                        runBlocking { panel.request("withdraw", who) { put("run", run) } }
                        tap(PanelAction.RETURN_PAGE)
                        assertEquals(PageExit.EXPIRED, result(call))
                    }
                    PageCase.STOP -> {
                        runBlocking { panel.request("stop", who) { put("run", run) } }
                        assertTrue(result(call) in setOf(PageExit.EXPIRED, PageExit.NEEDS_CHAT))
                    }
                    PageCase.TIMEOUT -> {
                        main.idleFor(Duration.ofSeconds(11))
                        assertEquals(PageExit.UNAVAILABLE, result(call))
                    }
                }
                assertTrue(shadowOf(view).wasDestroyCalled())
                assertNull(web())
                assertNull(runBlocking { panel.history(who) }.turns.single().answer)
                release.countDown()
                if (case == PageCase.RETURN || case == PageCase.TIMEOUT) {
                    button(PanelAction.READ)
                    assertEquals("完成", runBlocking { panel.history(who) }.turns.single().answer)
                }
                assertEquals(1, calls.get())
            }
        } finally {
            scope.cancel()
            release.countDown()
            app.stop().get(10, TimeUnit.SECONDS)
        }
    }

    @Test fun dictateEditSendReviewAndReadThroughTheFocusedConversation() {
        val app = ApplicationProvider.getApplicationContext<MobileApplication>()
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setIsDeviceLocked(false)
        lock.setKeyguardLocked(false)
        if (!WorkManager.isInitialized()) WorkManagerInitializer().create(app)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        val calls = AtomicInteger()
        val path = "纪要.txt"
        val content = "仅在同意后写入"
        val answer = "已保存纪要"
        try {
            val (who, project) = prepareWrite(app, calls, path, content, answer)
            Robolectric.buildActivity(PanelActivity::class.java).setup().windowFocusChanged(true).use { screen ->
                val page = screen.get()
                val phone = Phone(page, who.home)
                fun head() = runBlocking { phone.request("file_head") { put("project", project); put("name", path) } }
                root = page.findViewById<ViewGroup>(android.R.id.content).descendants.filterIsInstance<ViewRootForTest>().single()
                tap(PanelAction.OPEN)
                tap(PanelAction.CONTACT)
                val field = awaitNode("editor") { SemanticsActions.SetText in it.config }
                assertTrue(field.config[SemanticsActions.SetText].action!!(AnnotatedString("原稿")))
                button(PanelAction.SEND)
                tap(PanelAction.DICTATE)
                button(PanelAction.SEND, enabled = false)
                val capture = shadowOf(requireNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
                capture.triggerOnReadyForSpeech(Bundle())
                capture.triggerOnResults(Bundle().apply {
                    putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("补充"))
                })
                val editor = awaitNode("dictated draft") { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "原稿\n补充" }
                assertEquals(0, calls.get())
                assertTrue(runBlocking { phone.history(who) }.turns.isEmpty())
                assertTrue(editor.config[SemanticsActions.SetText].action!!(AnnotatedString("原稿\n补充并修改")))
                tap(PanelAction.SEND)
                tap(PanelAction.REVIEW)
                for (value in listOf(path, content)) {
                    awaitNode("write preview") { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == value }
                }
                button(PanelAction.APPROVE_WRITE)
                screen.windowFocusChanged(false)
                button(PanelAction.APPROVE_WRITE, enabled = false)
                assertEquals(1, calls.get())
                assertSame(JSONObject.NULL, head())
                screen.windowFocusChanged(true)
                tap(PanelAction.APPROVE_WRITE)
                tap(PanelAction.READ)
                val tts = requireNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance())
                tts.setVoice(Voice("local", Locale.CHINA, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet()))
                shadowOf(tts).onInitListener.onInit(TextToSpeech.SUCCESS)
                main.idle()
                assertEquals(listOf(answer), shadowOf(tts).spokenTextList)
                val saved = head() as JSONObject
                assertEquals(1L, saved.getLong("revision"))
                val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray())
                assertEquals(digest.joinToString("") { "%02x".format(it) }, saved.getString("digest"))
                val turn = runBlocking { phone.history(who) }.turns.single()
                assertEquals("原稿\n补充并修改", turn.question)
                assertEquals(answer, turn.answer)
                assertEquals(2, calls.get())
            }
        } finally { app.stop().get(10, TimeUnit.SECONDS) }
    }
}
