package com.henry.dalapp.feature.chat.browser

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.ReadByteBudget
import com.henry.dalapp.media.WorkspaceImageSnapshot
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files

private val captureFileBudget = ReadByteBudget(MessageAttachment.MAX_BYTES)

/** Each phone turn targets its originating chat. Tool closures never retain a WebView. */
internal class BrowserTools(
    private val owner: String,
    private val run: String,
    private val snapshots: WorkspaceImageSnapshot,
    groupId: String? = null,
) {
    private val chat = if (groupId == null) BrowserChat.Private(owner) else BrowserChat.Group(groupId)

    fun tools(): List<AgentTool> = BrowserOp.entries.map { op -> object : AgentTool {
        override val definition = op.definition()
        // ACT classifies the actual action at preparation, including in automatic approval mode.
        override fun requiresApproval(mode: ApprovalMode, arguments: JsonObject?) = op == BrowserOp.FILES && mode == ApprovalMode.ASK

        override suspend fun parallelAdmission(arguments: JsonObject) = browserParallelAdmission(op, arguments) {
            BrowserAccess.resolve(owner, arguments, BrowserHost.loginSaved, BrowserProfiles.grants::contains)
        }

        override suspend fun prepare(arguments: JsonObject) = prepareBrowser(arguments, parallel = false)
        override suspend fun prepareParallel(arguments: JsonObject) = prepareBrowser(arguments, parallel = true)

        private suspend fun prepareBrowser(arguments: JsonObject, parallel: Boolean): PreparedTool =
            withContext(Dispatchers.Main.immediate) { browserStage("${op.tool}.prepare") { prepareOnMain(arguments, parallel) } }

        private fun prepareOnMain(arguments: JsonObject, parallel: Boolean): PreparedTool {
            val id = arguments.str("page")
            val existing = id?.let { BrowserHost.page(owner, run, it) }
            if (id != null) require(listOf("url", "source", "mode", "privateNetwork").none { it in arguments })
            val access = if (id == null && op in setOf(BrowserOp.OPEN, BrowserOp.READ, BrowserOp.CAPTURE)) {
                BrowserAccess.resolve(owner, arguments, BrowserHost.loginSaved, BrowserProfiles.grants::contains)
            } else null
            if (parallel) requireBrowserParallelAccess(access)
            val generation = BrowserProfiles.generation
            val consent = op.requiresConsent(arguments, access)
            val manual = op == BrowserOp.ACT && arguments.str("action") == "handoff" ||
                op == BrowserOp.FILES && arguments.str("action") == "upload"
            val approval = existing?.takeIf { consent || manual }?.let { it.target.approval(it.view.url) }
            val preview = buildJsonObject {
                put("address", existing?.address() ?: browserDisplayAddress(arguments.str("url")?.let { browserHttpUrl(it).toString() }))
                if (access?.mode?.native == true) {
                    put("interactive", true)
                    access.restrictedOrigin?.let { put("sharedOrigin", it) }
                    put("privateNetwork", access.privateNetwork)
                    access.grant?.takeUnless { access.remembered }?.let {
                        put("rememberOrigin", it.origin)
                        put("generation", generation)
                    }
                }
            }
            return PreparedTool(preview, consent) {
                withContext(Dispatchers.Main.immediate) {
                    browserStage(op.tool) {
                        withTimeoutOrNull(if (manual) 300_000L else BROWSER_DEADLINE) {
                            if (id == null) {
                                if (access?.mode?.native == true) check(generation == BrowserProfiles.generation) { BrowserCopy.changedAccess }
                                withoutPage(op, arguments, access)
                            } else {
                                val page = BrowserHost.page(owner, run, id)
                                BrowserHost.awaitControl(page.view)
                                if (op == BrowserOp.CLOSE) operate(op, page, arguments)
                                else if (manual) {
                                    page.checkOrigin()
                                    checkNotNull(approval).checkCurrent(page.target.approval(page.view.url))
                                    val returned = BrowserHost.handoff(page.view)
                                    ok(returned.receipt(page.describe()))
                                } else BrowserHost.controlled(page.view) {
                                    page.ready()
                                    page.checkOrigin()
                                    val address = page.view.url
                                    if (consent) checkNotNull(approval).checkCurrent(page.target.approval(address))
                                    // A same-document route may change in the renderer before WebView reports it.
                                    val approvedUrl = if (consent && op == BrowserOp.ACT && page.access.mode != BrowserMode.OFFLINE)
                                        checkNotNull(address) { BrowserCopy.staleApproval } else null
                                    operate(op, page, arguments, approvedUrl).also { page.checkOrigin() }
                                }
                            }
                        } ?: error("Browser wait expired. Check page state before retrying an action.")
                    }
                }
            }
        }
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult = error("Prepare a browser operation before execution")
    } }

    private suspend fun withoutPage(op: BrowserOp, args: JsonObject, access: BrowserAccess?): ToolExecutionResult {
        if (op == BrowserOp.FILES && args.str("action") == "download") {
            val network = BrowserNetwork(BrowserAccess(BrowserMode.STATIC), BrowserHost.applicationContext(chat))
            val (name, mime, bytes) = try { network.download(requireNotNull(args.str("url"))) }
                finally { network.close() }
            return withContext(Dispatchers.IO) { delivered(snapshots.saveDocument(name, mime, bytes)) }
        }
        requireNotNull(access) { "Missing page" }
        val page = browserStage("${op.tool}.create") {
            BrowserHost.create(owner, run, chat, args.side("width", DEFAULT_WIDTH), args.side("height", DEFAULT_HEIGHT), access)
        }
        return useBrowserPage(op, { BrowserHost.close(page.view) }) {
            BrowserHost.controlled(page.view) {
                browserStage("${op.tool}.load") { page.load(args) }
                page.checkOrigin()
                when (op) {
                    BrowserOp.OPEN -> ok(page.describe())
                    BrowserOp.READ -> read(page, args)
                    BrowserOp.CAPTURE -> capture(page, args)
                    else -> error("Unexpected operation")
                }.also { page.checkOrigin() }
            }
        }
    }

    private suspend fun read(page: RenderedPage, args: JsonObject) =
        ok(if (args.str("kind") == "diagnostics") page.diagnostics() else readDom(page.view, args))

    private suspend fun operate(op: BrowserOp, page: RenderedPage, args: JsonObject, approvedUrl: String? = null): ToolExecutionResult = when (op) {
        BrowserOp.READ -> read(page, args)
        BrowserOp.ACT -> {
            val action = requireNotNull(args.str("action"))
            ok(if (action in setOf("back", "forward", "reload")) page.navigate(action) else actDom(page.view, args, approvedUrl))
        }
        BrowserOp.CAPTURE -> capture(page, args)
        BrowserOp.EVALUATE -> ok(evaluateDom(page.view, args))
        BrowserOp.CLOSE -> {
            BrowserHost.close(page.view)
            ok(buildJsonObject { put("closed", page.id) })
        }
        else -> error("Unexpected page argument")
    }

    private suspend fun capture(page: RenderedPage, args: JsonObject): ToolExecutionResult {
        val format = captureOptions(args).format
        val output = File.createTempFile("capture-", ".part", page.view.context.cacheDir)
        val revision = page.revision
        try {
            capturePage(page.view, args, output)
            page.checkOrigin()
            check(revision == page.revision) { "Page changed during capture" }
            return withContext(Dispatchers.IO) {
                val length = output.length()
                require(length in 1L..MessageAttachment.MAX_BYTES) { "Capture exceeds attachment limit; choose a smaller region" }
                captureFileBudget.withBytes(length) {
                    val bytes = output.readBytes()
                    delivered(when (format) {
                        CaptureFormat.PNG -> snapshots.saveGeneratedImage("page.png", "image/png", bytes)
                        CaptureFormat.PDF -> snapshots.saveDocument("page.pdf", "application/pdf", bytes)
                    })
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                releaseBrowserResource("capture file") { Files.deleteIfExists(output.toPath()) }
            }
        }
    }

    private fun delivered(file: MessageAttachment) = ok(buildJsonObject {
        put("name", file.name); put("mime", file.mimeType); put("bytes", file.sizeBytes)
    }, listOf(file))

    private fun ok(data: JsonObject, files: List<MessageAttachment> = emptyList()) =
        ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, data.toString(), attachments = files)
}

internal fun Exit.Returned.receipt(page: JsonObject) = buildJsonObject {
    page.forEach { (key, value) -> put(key, value) }
    put("controlReturned", true)
    put("crossSiteNavigationBlocked", crossSiteNavigationBlocked)
    if (crossSiteNavigationBlocked) put("message", BrowserCopy.changedSite)
}

/** Only a successful explicit open transfers the page to subsequent tool calls. */
internal inline fun <T> useBrowserPage(op: BrowserOp, close: () -> Unit, block: () -> T): T {
    var keep = false
    try {
        val result = block()
        keep = op == BrowserOp.OPEN
        return result
    } finally {
        if (!keep) releaseBrowserResource("page", close)
    }
}
