package com.henry.dalapp.desktop

import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import java.awt.*
import java.awt.datatransfer.DataFlavor
import java.awt.event.*
import java.io.File
import java.nio.file.Path
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

internal fun javax.swing.text.JTextComponent.onChange(task: () -> Unit) = document.addDocumentListener(object : DocumentListener {
    override fun changedUpdate(e: DocumentEvent) = task()
    override fun insertUpdate(e: DocumentEvent) = task()
    override fun removeUpdate(e: DocumentEvent) = task()
})

/** The draft belongs to a chat, never to the currently highlighted position in the roster. */
internal class Composer(private val scope: CoroutineScope) : JPanel(BorderLayout(0, 5)) {
    private var chat: Conversation? = null
    private var services: DesktopServices? = null
    private var paintedPaths = emptyList<Path>()
    private var ink = Ink(false)
    private val status = label(size = 12, muted = true)
    private val input = JTextArea(3, 12).apply {
        lineWrap = true; wrapStyleWord = true; font = face(15)
        border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        accessibleContext.accessibleName = "消息"
        onChange { chat?.draft = text; enableActions() }
        // Plain Enter, including IME candidate confirmation, is never a send command.
        inputMap.put(KeyStroke.getKeyStroke("ctrl ENTER"), "sendDraft")
        actionMap.put("sendDraft", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) { if (chat?.active == null) services?.let { chat?.send(it) } }
        })
    }
    private val controls = panel()
    private val pick = button("＋") { chooseFiles() }.apply { toolTipText = "添加附件" }
    private val policy = button("") {
        val current = chat ?: return@button
        val mode = current.pages.head?.assistant?.mode ?: return@button
        val rights = current.rights
        val actions = listOfNotNull("阅读私聊", "发送".takeIf { rights.send }, "仅文字聊天".takeIf { rights.textOnly },
            "审批".takeIf { rights.approve }, "停止".takeIf { rights.stop },
            (if (rights.textOnly) "取回成品" else "文件").takeIf { rights.files }).joinToString("、")
        val location = "工作位置：${current.home.device} · 好友的工作区"
        val scope = if (current.home.local) "" else "\n这台电脑已获准：$actions。"
        JOptionPane.showMessageDialog(this, "$location\n${mode.descZh}。$scope\n如需调整权限，请在管理手机上操作。", mode.labelZh, JOptionPane.INFORMATION_MESSAGE)
    }
    private val usage = button("用量") { context() }
    private val model = button("") {
        val current = currentModel() ?: return@button
        JOptionPane.showMessageDialog(this, label("$current  ·  请在手机上更改模型"), "当前模型", JOptionPane.PLAIN_MESSAGE)
    }
    private val submit = button("发送") {
        val current = chat ?: return@button
        val run = current.active
        when {
            current.canRetry -> current.retry()
            run != null -> current.stop(run)
            else -> services?.let(current::send)
        }
    }.apply { putClientProperty("tone", "accent") }
    private val chips = panel(GridLayout(0, 2, 4, 3))
    private val approve = panel()
    private var shownApproval: HostRun? = null
    private val right = row(usage, model, submit)
    val drop = object : TransferHandler() {
        override fun canImport(support: TransferSupport) = chat?.canAttach == true && support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
        override fun importData(support: TransferSupport): Boolean {
            if (!canImport(support)) return false
            return try {
                val list = support.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<*>
                attach(list.map { (it as File).toPath() })
                true
            } catch (_: Exception) { status.text = "请拖入本地文件。"; false }
        }
    }

    init {
        border = BorderFactory.createEmptyBorder(13, 22, 19, 22)
        val info = panel().apply { add(status, BorderLayout.NORTH); add(approve); add(chips, BorderLayout.SOUTH) }
        add(info, BorderLayout.NORTH)
        add(scroll(input))
        controls.add(row(pick, policy), BorderLayout.WEST)
        controls.add(right, BorderLayout.EAST)
        add(controls, BorderLayout.SOUTH)
        transferHandler = drop
        // Preserve text copy/paste in addition to native Explorer file drops.
        val standard = input.transferHandler
        input.transferHandler = object : TransferHandler() {
            override fun canImport(s: TransferSupport) = drop.canImport(s) || standard.canImport(s)
            override fun importData(s: TransferSupport) = if (drop.canImport(s)) drop.importData(s) else standard.importData(s)
            override fun importData(c: JComponent, t: java.awt.datatransfer.Transferable) = standard.importData(c, t)
            override fun exportToClipboard(c: JComponent, clip: java.awt.datatransfer.Clipboard, action: Int) = standard.exportToClipboard(c, clip, action)
            override fun getSourceActions(c: JComponent) = standard.getSourceActions(c)
        }
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = fit()
        })
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val line = g.create() as Graphics2D
        try {
            line.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            line.color = if (input.isFocusOwner) ink.soft else ink.line
            line.drawRoundRect(12, 5, width - 25, height - 18, 28, 28)
        } finally { line.dispose() }
    }

    private fun currentModel() = services?.models?.singleOrNull { it.id == chat?.pages?.head?.assistant?.modelId }
    private fun fit() {
        val owner = chat?.pages?.head?.assistant
        val name = currentModel()?.displayName ?: "未授权"
        policy.text = if (width < 470) "权限" else owner?.mode?.labelZh ?: "权限"
        val limit = ((width - 313) / 14).coerceIn(2, 23)
        model.text = if (name.length > limit) name.take(limit) + "…" else name
        usage.toolTipText = "查看实际上下文用量"
    }
    private fun context() {
        val current = chat ?: return
        val owner = current.pages.head?.assistant ?: return
        val shared = currentModel() ?: return
        if (!current.home.local) return
        val request = HostRequest(HOST_CONTEXT_ACTION, assistantId = owner.id, modelId = owner.modelId,
            modelGrant = shared.grant, revision = owner.revision, userGrant = services?.userGrant)
        scope.launch {
            val message = try {
                val value = checkNotNull(current.home.call(request).context)
                val count = value.estimate
                if (count == null) "暂时无法计算用量。" else "${if (value.reported) "上次输入" else "估计输入"}：$count / ${value.limit} tokens"
            } catch (e: Exception) { ensureActive(); failureHint(e) }
            if (chat === current && isShowing) JOptionPane.showMessageDialog(this@Composer, message, "上下文", JOptionPane.INFORMATION_MESSAGE)
        }
    }
    private fun chooseFiles() {
        val current = chat ?: return
        val picker = FileDialog(SwingUtilities.getWindowAncestor(this) as Frame, "添加附件", FileDialog.LOAD)
        try {
            picker.isMultipleMode = true
            picker.isVisible = true
            if (chat === current) attach(picker.files.map(File::toPath))
        } finally { picker.dispose() }
    }
    private fun attach(paths: List<Path>) {
        val current = chat?.takeIf { it.canAttach } ?: return
        val next = (current.paths + paths).distinct()
        if (next.size > HostUpload.MAX_FILES) { status.text = "一次最多添加 ${HostUpload.MAX_FILES} 个文件。"; return }
        current.paths = next
        paintPaths(current)
        enableActions()
        input.requestFocusInWindow()
    }
    private fun paintPaths(current: Conversation) {
        if (paintedPaths != current.paths) {
            paintedPaths = current.paths
            chips.removeAll()
            current.paths.forEach { path -> chips.add(button("×  ${path.fileName}") {
                if (current.editable) { current.paths = current.paths - listOf(path); paintPaths(current); enableActions() }
            }) }
            tint(chips, ink)
            chips.revalidate(); chips.repaint()
        }
        chips.components.forEach { it.isEnabled = current.editable }
    }
    private fun enableActions() {
        val state = chat ?: return
        val active = state.active
        val ready = currentModel() != null
        input.isEditable = state.editable && state.rights.canSend
        pick.isVisible = state.rights.canUpload
        pick.isEnabled = state.canAttach
        usage.isVisible = state.home.local
        usage.isEnabled = state.home.local && ready && state.verified
        policy.isEnabled = state.pages.head != null
        model.isVisible = state.rights.canSend
        model.isEnabled = ready
        submit.isVisible = state.canRetry || if (active == null) state.rights.canSend else state.canStop
        submit.text = when { state.canRetry -> "重试"; active != null -> "停止"; else -> "发送" }
        submit.toolTipText = if (active == null && !state.canRetry) "Ctrl + Enter 发送" else null
        submit.isEnabled = when {
            state.canRetry -> state.verified && !state.writing
            active != null -> state.canStop && state.actionable
            else -> state.rights.canSend && ready && state.actionable && (state.draft.isNotBlank() || state.paths.isNotEmpty())
        }
    }

    fun render(current: Conversation?, shared: DesktopServices?, palette: Ink) {
        ink = palette
        val previous = chat
        if (previous !== current) {
            previous?.selection = input.selectionStart to input.selectionEnd
            chat = null
            input.text = current?.draft.orEmpty()
            current?.selection?.let { input.select(it.first, it.second) }
            // A file chip captures its owning chat, even if two drafts contain the same path.
            chips.removeAll(); paintedPaths = emptyList()
            shownApproval = null; approve.removeAll()
        } else if (current != null && current.draft != input.text) {
            chat = null
            input.text = current.draft
        }
        chat = current
        services = shared
        isVisible = current != null
        if (current == null) return
        val run = current.active
        val request = run?.takeIf { current.rights.approve && current.actionable && it.status == "APPROVAL" && it.approvalId.isNotEmpty() && it.groupId.isEmpty() }
        if (request != shownApproval) {
            shownApproval = request
            approve.removeAll()
            if (request != null) {
                val call = request.approvalCall
                val phoneOnly = call == null || runCatching { request.phoneProposal() != null }.getOrDefault(true)
                if (phoneOnly) approve.add(label("请在手机上查看这项请求。"))
                else {
                    val approval = DesktopApproval(request, current.home)
                    approve.add(button("${approval.action}  ·  查看请求") {
                        val owner = current.pages.head?.assistant?.name ?: return@button
                        val decision = approval.review(this, owner, ink) ?: return@button
                        if (current === chat) current.decide(request, decision)
                    })
                }
            }
            tint(approve, ink)
            approve.revalidate(); approve.repaint()
        }
        status.text = current.hint.ifBlank { when {
            current.home.state == HomeState.OFFLINE -> "原设备离线，正在重连…"
            !current.verified -> "正在核对对话…"
            run != null && run.groupId.isNotEmpty() -> "正在参与群聊，请在手机上查看。"
            run?.status == "APPROVAL" && request == null -> "请在管理手机上处理这次请求。"
            run?.status == "APPROVAL" -> "等待你的确认"
            run != null -> run.taskTitle.ifBlank { "正在处理…" }
            !current.rights.canSend -> "这台电脑没有发送权限，可在管理手机上调整。"
            currentModel() == null -> "请在手机上检查这位好友的模型授权。"
            current.rights.textOnly -> "仅文字聊天，不使用工具  ·  Ctrl + Enter 发送"
            !current.rights.files -> "Ctrl + Enter 发送"
            else -> "拖入文件  ·  Ctrl + Enter 发送"
        } }
        paintPaths(current)
        enableActions()
        fit()
    }
}
