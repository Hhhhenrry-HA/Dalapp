package com.henry.dalapp.desktop

import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import java.awt.*
import java.awt.datatransfer.DataFlavor
import java.awt.event.*
import java.io.File
import java.nio.file.Path
import javax.swing.*
import javax.swing.border.EmptyBorder
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import kotlin.math.roundToInt

internal fun javax.swing.text.JTextComponent.onChange(task: () -> Unit) = document.addDocumentListener(object : DocumentListener {
    override fun changedUpdate(e: DocumentEvent) = task()
    override fun insertUpdate(e: DocumentEvent) = task()
    override fun removeUpdate(e: DocumentEvent) = task()
})

/** One editor, rebound by chat identity; service grants are always from that chat's own host. */
internal class Composer(
    private val scope: CoroutineScope, private val draftChanged: () -> Unit, private val modelChanged: (String) -> Unit,
) : JPanel(BorderLayout()) {
    private var chat: Conversation? = null
    private var services: DesktopServices? = null
    private var paintedPaths = emptyList<Path>()
    private var ink = Ink(false)
    private var metrics = DeskSize(1280, 800)
    private val changing = mutableSetOf<Conversation>()
    private val modelIssue = java.util.WeakHashMap<Conversation, String>()
    private val confirmed = java.util.WeakHashMap<Conversation, HostAssistant>()
    private var usageKey: HostRequest? = null
    private var meter: Job? = null
    private var reported: HostContext? = null
    private val status = label(size = 13, muted = true).apply { border = EmptyBorder(4, 5, 8, 5) }
    private val input = JTextArea().apply {
        lineWrap = true; wrapStyleWord = true; font = face(15); isOpaque = false
        border = EmptyBorder(0, 6, 0, 6); accessibleContext.accessibleName = "消息"
        onChange {
            chat?.let { state -> state.draft = text; enableActions(); draftChanged() }
            this@Composer.revalidate()
        }
        addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) = this@Composer.repaint()
            override fun focusLost(e: FocusEvent) = this@Composer.repaint()
        })
        // Plain Enter is also the IME candidate confirmation. Never treat it as send.
        bind("ctrl ENTER", true) { sendDraft() }
    }
    private val pick = tool(Glyph.PLUS, "添加附件", 20) { chooseFiles() }
    private val policy = tool(Glyph.BOLT, "权限与工作位置", 19) { permissions() }
    private val usage = tool(Glyph.USAGE, "查看上下文用量", 21) { context() }
    private val model = tool(Glyph.MODEL, "当前模型", 20) { models() }
    private val submit: DeskButton = tool(Glyph.SEND, "发送") { send() }
    private val chips = panel(GridLayout(0, 2, 4, 3))
    private val approve = panel()
    private var shownApproval: HostRun? = null
    private val controls = panel()
    private val left = panel(FlowLayout(FlowLayout.LEFT, 0, 0))
    private val right = panel(FlowLayout(FlowLayout.RIGHT, 0, 0))
    private val editor = object : JPanel(BorderLayout()) {
        override fun paintComponent(g: Graphics) = g.smooth {
            color = ink.card; fillRoundRect(0, 0, width - 1, height - 1, 38, 38)
            color = if (input.isFocusOwner) ink.text.alpha(74) else ink.edge
            drawRoundRect(0, 0, width - 1, height - 1, 38, 38)
        }
    }
    val drop = object : TransferHandler() {
        override fun canImport(support: TransferSupport) = chat?.canAttach == true && support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
        override fun importData(support: TransferSupport): Boolean {
            if (!canImport(support)) return false
            return try {
                val list = support.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<*>
                attach(list.map { (it as File).toPath() }); true
            } catch (_: Exception) { notice(this@Composer, ink, "添加附件", "请拖入本地文件。"); false }
        }
    }
    init {
        isOpaque = false; editor.isOpaque = false
        controls.border = EmptyBorder(6, 0, 0, 0)
        listOf(pick, policy, usage, model, submit).forEach { it.radius = 18 }
        for (control in listOf(policy, model, submit, usage)) control.putClientProperty("sub", false)
        policy.putClientProperty("tone", "round"); model.putClientProperty("tone", "round"); submit.putClientProperty("tone", "send")
        left.add(pick); left.add(policy); right.add(usage); right.add(model); right.add(submit)
        controls.add(left, BorderLayout.WEST); controls.add(right, BorderLayout.EAST)
        editor.add(chips, BorderLayout.NORTH); editor.add(scroll(input)); editor.add(controls, BorderLayout.SOUTH)
        editor.addMouseListener(object : MouseAdapter() { override fun mousePressed(e: MouseEvent) { input.requestFocusInWindow() } })
        add(panel().apply { add(approve); add(status, BorderLayout.SOUTH) }, BorderLayout.NORTH)
        add(editor)
        transferHandler = drop; editor.transferHandler = drop
        acceptFiles(input)
        resizeFor(metrics)
    }
    /** Preserve native text selection and clipboard operations alongside Explorer drops. */
    fun acceptFiles(component: JComponent) {
        val standard = component.transferHandler
        component.transferHandler = object : TransferHandler() {
            override fun canImport(s: TransferSupport) = drop.canImport(s) || standard.canImport(s)
            override fun importData(s: TransferSupport) = if (drop.canImport(s)) drop.importData(s) else standard.importData(s)
            override fun importData(c: JComponent, t: java.awt.datatransfer.Transferable) = standard.importData(c, t)
            override fun exportToClipboard(c: JComponent, clip: java.awt.datatransfer.Clipboard, action: Int) = standard.exportToClipboard(c, clip, action)
            override fun getSourceActions(c: JComponent) = standard.getSourceActions(c)
        }
    }
    fun focusEditor() { if (isShowing) input.requestFocusInWindow() }
    fun resizeFor(size: DeskSize) {
        metrics = size
        val n = if (size.wide) 32 else 30
        val gap = if (size.wide) 8 else 7
        for (part in listOf(pick, policy, usage, model, submit)) part.preferredSize = Dimension(n, n)
        for (group in listOf(left, right)) {
            (group.layout as FlowLayout).hgap = gap
            group.border = EmptyBorder(0, -gap, 0, -gap)
        }
        input.font = face((size.w / 100.0).roundToInt().coerceIn(15, 17))
        val padding = if (size.w <= 440) 9 else 10
        editor.border = EmptyBorder(if (size.w <= 440) 11 else 13, padding + 1, padding + 1, padding + 1)
        revalidate()
    }
    private val minText get() = if (metrics.low) 27 else (metrics.h * .04).roundToInt().coerceIn(32, 44)
    override fun getPreferredSize(): Dimension {
        val minHeight = minText
        val textHeight = input.preferredSize.height.coerceIn(minHeight, 110)
        val header = if (status.isVisible) status.preferredSize.height else 0
        val extra = editor.insets.top + editor.insets.bottom + controls.preferredSize.height + if (chips.isVisible) chips.preferredSize.height else 0
        return Dimension(1, 8 + approve.preferredSize.height + header + extra + textHeight + metrics.dock)
    }
    override fun doLayout() {
        val inset = metrics.inset(width)
        if (insets.left != inset || insets.bottom != metrics.dock) border = EmptyBorder(8, inset, metrics.dock, inset)
        super.doLayout()
    }
    override fun paintComponent(g: Graphics) {
        if (editor.width <= 0) return
        g.smooth {
            for (i in 1..7) {
                color = Color(54, 37, 16, if (i <= 2) 4 else 1)
                fillRoundRect(editor.x - i, editor.y + 2 - i, editor.width + 2 * i, editor.height + 2 * i, 38 + 2 * i, 38 + 2 * i)
            }
        }
    }
    private fun sendDraft() {
        if (chat?.active == null && chat?.canRetry == false && submit.isEnabled) send()
    }
    private fun send() {
        val current = chat ?: return
        if (current in changing || current in confirmed) return
        modelIssue.remove(current)
        val run = current.active
        when {
            current.canRetry -> current.retry()
            run != null -> current.stop(run)
            else -> services?.let(current::send)
        }
    }
    private fun currentModel() = services?.models?.singleOrNull { it.id == chat?.pages?.head?.assistant?.modelId }
    private fun permissions() {
        val current = chat ?: return
        val owner = current.pages.head?.assistant ?: return
        val rights = current.rights
        val actions = listOfNotNull("阅读私聊", "发送".takeIf { rights.send }, "仅文字聊天".takeIf { rights.textOnly },
            "审批".takeIf { rights.approve }, "停止".takeIf { rights.stop },
            (if (rights.textOnly) "取回成品" else "文件").takeIf { rights.files }).joinToString("、")
        DesktopSheet(this, "权限与工作位置", ink).apply {
            profile(current.address.tag, owner.name, current.home.device)
            note("工作位置：${current.home.device} · ${owner.name}的工作区")
            note("${owner.mode.labelZh}：${owner.mode.descZh}")
            if (!current.home.owned) note("这台电脑已获准：$actions。")
            gap(); note("如需调整权限，请在管理手机上操作。")
            show()
        }
    }
    private fun models() {
        val current = chat ?: return
        val owner = current.pages.head?.assistant ?: return
        val options = services?.models.orEmpty()
        val selected = currentModel()
        DesktopSheet(this, "当前模型", ink).apply {
            profile(current.address.tag, owner.name, current.home.device)
            when {
                !current.home.owned -> note(selected?.toString() ?: "这位好友暂时没有可用模型。")
                options.isEmpty() -> note("还没有可用模型。请在手机上配置聊天模型，连接后再试。")
                !current.actionable || current.active != null || !current.rights.canSend -> {
                    note(selected?.toString() ?: "未选择模型"); note("对话空闲且已连接后可以更换模型。")
                }
                else -> {
                    note("只更换这段私聊的模型，不会自动发送。发送消息后可能产生服务费用。")
                    gap()
                    options.forEach { option ->
                        entry(Glyph.MODEL, option.toString(), option == selected) {
                            if (option != selected) chooseModel(current, owner, option)
                        }
                    }
                }
            }
            show()
        }
    }
    private fun chooseModel(current: Conversation, owner: HostAssistant, option: DesktopModel) {
        if (current !== chat || !current.home.owned || !current.rights.canSend || current in changing) return
        if (!current.actionable || current.active != null || current.pages.head?.assistant?.revision != owner.revision || option !in services?.models.orEmpty()) {
            notice(this, ink, "当前模型", "对话或模型已变动，请重新选择。")
            return
        }
        changing.add(current); modelIssue.remove(current); render(current, services, ink)
        scope.launch {
            try {
                val saved = current.home.call(DesktopModels.select(owner, option)).assistants.single()
                check(saved.id == owner.id && saved.modelId == option.id)
                check(if (current.home.phone) saved.revision > owner.revision else saved.revision == owner.revision + 1)
                current.modelConfirmed()
                confirmed[current] = saved
            } catch (e: Exception) {
                ensureActive()
                modelIssue[current] = when {
                    e !is Rejected -> "未确认更换结果，请核对当前模型。"
                    e.code == "MODEL_UNAVAILABLE" -> "这个模型已不可用，请重新选择。"
                    else -> failureHint(e, current.home.device)
                }
            } finally {
                changing.remove(current)
                // Ignore an earlier, still in-flight read. A lost reply is followed by a read, never a second write.
                if (isActive && current === chat) {
                    if (current.watching) current.watch() else render(current, current.home.services, ink)
                }
            }
        }
    }
    private fun contextRequest(): HostRequest? {
        val current = chat?.takeIf { it.home.local } ?: return null
        val owner = current.pages.head?.assistant ?: return null
        val shared = currentModel() ?: return null
        return HostRequest(HOST_CONTEXT_ACTION, assistantId = owner.id, modelId = owner.modelId,
            modelGrant = shared.grant, revision = owner.revision, userGrant = services?.userGrant)
    }
    private fun context() {
        val current = chat ?: return
        val request = contextRequest() ?: return
        val tail = current.pages.last
        scope.launch {
            val value = try { checkNotNull(current.home.call(request).context) } catch (e: Exception) {
                ensureActive()
                if (chat === current && isShowing) notice(this@Composer, ink, "上下文用量", failureHint(e, current.home.device))
                return@launch
            }
            if (chat !== current || !isShowing || contextRequest() != request) return@launch
            if (current.pages.last == tail) { usageKey = request; reported = value; usageTail = tail; drawUsage() }
            DesktopSheet(this@Composer, "上下文用量", ink).apply {
                note("${current.pages.head?.assistant?.name.orEmpty()} · ${current.home.device}")
                note("聊天模型：${currentModel()}")
                val count = value.estimate
                note(if (count == null) "暂时无法计算用量。" else "${if (value.reported) "上次输入" else "估计输入"}：$count / ${value.limit} tokens")
                value.trigger?.let { note("自动压缩阈值：$it tokens") }
                show()
            }
        }
    }
    private var usageTail = 0L
    private fun drawUsage() {
        val value = reported
        val fraction = if (value?.estimate != null && value.limit > 0) value.estimate?.toDouble()?.div(value.limit) else null
        usage.icon = LineIcon(Glyph.USAGE, 21, fraction); usage.disabledIcon = usage.icon
        usage.describe(if (fraction == null) "查看上下文用量" else "上下文用量 · ${(100 * fraction).roundToInt()}%")
    }
    private fun chooseFiles() {
        val current = chat ?: return
        val picker = FileDialog(SwingUtilities.getWindowAncestor(this) as Frame, "添加附件", FileDialog.LOAD)
        try {
            picker.isMultipleMode = true; picker.isVisible = true
            if (chat === current) attach(picker.files.map(File::toPath))
        } finally { picker.dispose() }
    }
    private fun attach(paths: List<Path>) {
        val current = chat?.takeIf { it.canAttach } ?: return
        val next = (current.paths + paths).distinct()
        if (next.size > HostUpload.MAX_FILES) { notice(this, ink, "添加附件", "一次最多添加 ${HostUpload.MAX_FILES} 个文件。"); return }
        current.paths = next; paintPaths(current); enableActions(); focusEditor(); draftChanged()
    }
    private fun paintPaths(current: Conversation) {
        if (paintedPaths != current.paths) {
            paintedPaths = current.paths
            chips.removeAll()
            current.paths.forEach { path ->
                chips.add(button(path.fileName.toString()) {
                    if (current === chat && current.editable) {
                        current.paths = current.paths - listOf(path); paintPaths(current); enableActions(); draftChanged()
                    }
                }.apply {
                    describe("移除附件 · ${path.fileName}"); icon = LineIcon(Glyph.CLOSE, 14)
                    border = EmptyBorder(4, 7, 4, 7); putClientProperty("tone", "pill"); font = face(12)
                    horizontalAlignment = SwingConstants.LEFT
                })
            }
            tint(chips, ink); chips.revalidate(); chips.repaint()
        }
        chips.isVisible = current.paths.isNotEmpty()
        chips.components.forEach { it.isEnabled = current.editable }
    }
    private fun enableActions() {
        val state = chat ?: return
        val active = state.active
        val ready = currentModel() != null
        input.isEditable = state.editable && state.rights.canSend
        pick.isVisible = state.rights.canUpload; pick.isEnabled = state.canAttach
        usage.isVisible = state.home.local; usage.isEnabled = state.home.local && ready && state.verified && state !in changing
        policy.isEnabled = state.pages.head != null
        model.isVisible = state.rights.canSend || ready
        model.isEnabled = state.pages.head != null && state !in changing && state !in confirmed && (ready || state.home.owned)
        model.describe("当前模型 · ${currentModel() ?: "未选择"}" + if (state.home.owned) " · 点击更换" else "")
        submit.isVisible = state.canRetry || if (active == null) state.rights.canSend else state.canStop
        val (symbol, title) = when {
            state.canRetry -> Glyph.RETRY to "重试原操作"
            active != null -> Glyph.STOP to "停止"
            else -> Glyph.SEND to "发送 · Ctrl + Enter，Enter 换行"
        }
        submit.icon = LineIcon(symbol); submit.disabledIcon = submit.icon; submit.describe(title)
        submit.isEnabled = when {
            state in changing || state in confirmed -> false
            state.canRetry -> state.verified && !state.writing
            active != null -> state.canStop && state.actionable
            else -> state.rights.canSend && ready && state.actionable && (state.draft.isNotBlank() || state.paths.isNotEmpty())
        }
    }
    fun render(current: Conversation?, shared: DesktopServices?, palette: Ink) {
        val recolor = ink != palette
        ink = palette
        val previous = chat
        if (previous !== current) {
            previous?.selection = input.selectionStart to input.selectionEnd
            chat = null; input.text = current?.draft.orEmpty()
            current?.selection?.let { input.select(it.first, it.second) }
            chips.removeAll(); paintedPaths = emptyList()
            shownApproval = null; approve.removeAll()
        } else if (current != null && current.draft != input.text) {
            chat = null; input.text = current.draft; draftChanged()
        }
        chat = current; services = shared; isVisible = current != null
        val query = contextRequest()
        if (previous !== current || usageKey != query || usageTail != current?.pages?.last) {
            meter?.cancel(); reported = null; usageKey = null; drawUsage()
        }
        if (current == null) return
        val run = current.active
        val saved = confirmed[current]
        val latest = current.pages.head?.assistant
        if (saved != null && current.verified && latest != null && latest.id == saved.id && latest.revision >= saved.revision) {
            confirmed.remove(current)
            if (latest.modelId != saved.modelId) modelIssue[current] = "模型已在别处更改，请核对当前模型。"
            else currentModel()?.let { modelChanged("${latest.name}将使用 ${it.displayName}") }
        }
        if (isShowing && query != null && usageKey == null && current.verified && run == null && current !in changing && current !in confirmed) {
            usageKey = query; usageTail = current.pages.last
            meter = scope.launch {
                val value = try { current.home.call(query).context } catch (e: Exception) {
                    ensureActive()
                    usage.describe("暂时无法获取用量，点击重试")
                    return@launch
                }
                if (chat === current && usageKey == query && reported == null) { reported = value; drawUsage() }
            }
        }
        val request = run?.takeIf { current.rights.approve && current.actionable && it.status == "APPROVAL" && it.approvalId.isNotEmpty() && it.groupId.isEmpty() }
        if (request != shownApproval || recolor) {
            shownApproval = request; approve.removeAll()
            if (request != null) {
                val phoneOnly = request.approvalCall == null || runCatching { request.phoneProposal() != null }.getOrDefault(true)
                if (phoneOnly) approve.add(label("请在手机上查看这项请求。"))
                else {
                    val approval = DesktopApproval(request, current.home)
                    approve.add(approval.card(ink, current.home.label) { decline ->
                        val owner = current.pages.head?.assistant?.name
                        if (owner != null && current === chat && request == current.active) {
                            val decision = approval.review(this, owner, ink, decline)
                            if (decision != null && current === chat) current.decide(request, decision)
                        }
                    })
                }
            }
            tint(approve, ink); approve.revalidate(); approve.repaint()
        }
        status.text = when {
            current.home.state == HomeState.OFFLINE -> "原设备离线，正在重连…"
            current in changing -> "正在更换模型…"
            current.verified && current in confirmed -> "正在核对新模型…"
            current.verified && !current.writing && current in modelIssue -> modelIssue.getValue(current)
            current.hint.isNotBlank() -> current.hint
            !current.verified -> "正在核对对话…"
            run != null && run.groupId.isNotEmpty() -> "正在参与群聊，请在手机上查看。"
            run?.status == "APPROVAL" && request == null -> "请在管理手机上处理这次请求。"
            request != null -> ""
            run != null -> run.taskTitle.ifBlank { "正在处理…" }
            !current.rights.canSend -> "这台电脑没有发送权限，可在管理手机上调整。"
            currentModel() == null && current.home.owned -> if (shared?.models.isNullOrEmpty()) "请先在手机上配置聊天模型。" else "请点击发送旁的模型图标，选择聊天模型。"
            currentModel() == null -> "请在管理手机上核对这位好友的模型。"
            current.rights.textOnly -> "仅文字聊天，不使用工具"
            else -> ""
        }
        status.isVisible = status.text.isNotBlank(); status.toolTipText = status.text
        paintPaths(current); enableActions(); revalidate()
    }
}
