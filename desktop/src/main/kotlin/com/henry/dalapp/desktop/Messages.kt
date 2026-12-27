package com.henry.dalapp.desktop

import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.identityMarker
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import java.awt.*
import java.awt.event.ActionEvent
import java.util.UUID
import javax.swing.*

/** Only presents the authenticated host roster. No access to SQLite, SSH or phone credentials. */
internal class Messages(
    private val scope: CoroutineScope, rpc: DesktopRpc, dark: Boolean,
    private val saveTheme: (Boolean) -> Unit, private val tray: (() -> Unit)?,
    localId: String = "local", private val keys: com.henry.dalapp.server.WindowsClientKeys? = null,
    private val pairLocal: (() -> Unit)? = null,
    private val update: UpdateOffer? = null,
) : JPanel(CardLayout()) {
    private var ink = Ink(dark)
    private val local = DesktopHome(localId, LOCAL_DEVICE, rpc)
    private val familyEmpty = "请在家庭互联里核对连接和好友授权"
    private val homes = mutableListOf(local)
    private val conversations = mutableMapOf<ChatAddress, Conversation>()
    private var selected: Conversation? = null
    private var roster = emptyList<DesktopFriend>()
    private val services get() = local.services
    private var autoSelect = true
    private var creating: String? = null
    private var preview: Job? = null
    /** What the reading pane shows: a [DesktopDelivery] or a [ToolActivity]. */
    private var opened: Any? = null
    /** Live output of the open group's commands; memory only, polled from this computer's host while shown. */
    private var tails = emptyMap<String, com.henry.dalapp.env.CommandTail>()
    private var following = emptySet<String>()
    private var tailJob: Job? = null
    private var settingsShown = false
    private val cards get() = layout as CardLayout
    private val filter = JTextField().apply {
        font = face(); accessibleContext.accessibleName = "搜索好友"
        border = BorderFactory.createEmptyBorder(7, 9, 7, 9)
        onChange { paintList() }
    }
    private val summary = label("正在连接…", 12, muted = true)
    private val rows = panel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val add = button("＋ 好友") { create() }
    private val title = label(size = 17, bold = true)
    private val deviceLabel = label("这台电脑", 12, muted = true)
    private val back = button("‹ 消息") { showRoster() }
    private val layoutButton = button("布局") { layouts() }
    private val earlier = button("查看更早消息") { selected?.loadEarlier() }
    private val transcript = Transcript(::open, ::openSteps)
    private val composer = Composer(scope)
    private val family = keys?.let { FamilyPage(scope, localId, it, ::attach, ::forget, ::returnToChat, pairLocal) { ink } }
    private val empty = label(size = 15, muted = true).apply { horizontalAlignment = SwingConstants.CENTER }
    private val fileBody = panel(tone = "paper")
    private val fileTitle = label("成品", 15, true)
    private val received = JTextArea().apply { isEditable = false; lineWrap = true; wrapStyleWord = true; font = face(15) }
    private val desk: ReadingDesk
    private val chatBody = panel(tone = "paper")

    init {
        val nav = panel(tone = "side", x = 11, y = 12).apply {
            add(panel(BorderLayout(0, 10), y = 6).apply {
                add(panel().apply { add(label("消息", 21, true)); add(add, BorderLayout.EAST) }, BorderLayout.NORTH)
                add(panel(BorderLayout(7, 0)).apply { add(label("搜索", 13, muted = true), BorderLayout.WEST); add(filter) })
                add(summary, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(scroll(rows))
            add(row(button("设置") { settings() }).apply {
                if (tray != null) add(button("收起到托盘", tray))
                update?.let { add(it.banner) }
            }, BorderLayout.SOUTH)
        }
        val header = panel(BorderLayout(5, 0), "paper", 21, 11).apply {
            add(back, BorderLayout.WEST)
            add(panel().apply { add(title); add(deviceLabel, BorderLayout.SOUTH) })
            add(row(layoutButton, button("更多") { more(itSource = this) }), BorderLayout.EAST)
        }
        val chat = panel(tone = "paper").apply {
            add(panel().apply {
                add(header)
                add(panel(tone = "line").apply { preferredSize = Dimension(1, 1) }, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(chatBody)
            add(composer, BorderLayout.SOUTH)
            transferHandler = composer.drop
        }
        transcript.pane.viewport.view.let { (it as JComponent).transferHandler = composer.drop }
        val file = panel(tone = "paper", x = 8, y = 10).apply {
            add(panel().apply {
                add(fileTitle)
                add(row(button("复位") { deskReset() }, button("关闭预览") { closeFile() }), BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(fileBody)
        }
        desk = ReadingDesk(nav, chat, file).apply { onResize = { headerControls() } }
        add(desk, "messages")
        add(settingsPage(), "settings")
        family?.let { add(it, "family") }
        bind("ctrl COMMA") { settings() }
        bind("ctrl K") { showRoster(); filter.requestFocusInWindow(); filter.selectAll() }
        bind("alt 1") { mode(ReadingMode.CHAT) }
        bind("alt 2") { mode(ReadingMode.SIDE_BY_SIDE) }
        bind("alt 3") { mode(ReadingMode.WORK) }
        bind("ESCAPE") { when { settingsShown -> returnToChat(); desk.mode != ReadingMode.CHAT -> closeFile(); else -> showRoster() } }
        tint(this, ink)
        showChatBody()
        paintList()
        render()
    }

    fun start() {
        add.isEnabled = false
        if (pairLocal == null) watch(local) else showFamily()
        family?.restore()
        update?.start()
        scope.coroutineContext.job.invokeOnCompletion { homes.forEach { it.close() } }
    }

    fun paired() {
        family?.paired()
        watch(local)
    }

    internal fun attach(home: DesktopHome) {
        require(!home.local)
        val existing = homes.firstOrNull { it.serverId == home.serverId }
        require(existing == null || existing === home)
        if (existing == null) {
            homes.add(home)
            // A new VPS key cannot log in until the manager has forwarded and confirmed the request.
            if (home.state == HomeState.WAITING) return
        }
        watch(home)
    }

    private fun watch(home: DesktopHome) {
        home.watch(scope) {
            if (home.local) paintServices() else family?.refresh()
            updateRoster()
        }
    }

    internal fun forget(home: DesktopHome) {
        if (home.local || !homes.remove(home)) return
        home.close()
        updateRoster()
    }

    private fun updateRoster() {
        roster = homes.flatMap { it.friends }.sortedByDescending { it.owner.preview?.createdAt ?: 0 }
        val addresses = roster.mapTo(mutableSetOf()) { it.address }
        conversations.keys.filterNot { it in addresses }.forEach { conversations.remove(it)?.discard() }
        val online = homes.count { it.state == HomeState.ONLINE }
        summary.text = if (homes.size == 1 && pairLocal == null) {
            if (online > 0) "$LOCAL_DEVICE  ·  ${roster.size} 位好友" else "这台电脑离线，正在重连…"
        } else "${roster.size} 位好友  ·  $online 台设备在线"
        val target = roster.firstOrNull { it.address.home.local && it.owner.id == creating }
        if (target != null) creating = null
        add.isEnabled = creating == null && local.state == HomeState.ONLINE
        val current = selected
        when {
            target != null -> select(target)
            current != null && current.address !in addresses -> select(null)
            current == null && autoSelect && roster.isNotEmpty() -> select(roster.first(), open = !desk.narrow)
            else -> {
                if (current != null) {
                    if (current.home.state != HomeState.ONLINE) current.pause()
                    else if (!current.watching) current.watch()
                }
                paintList(); render()
            }
        }
    }

    private fun name(friend: DesktopFriend): String {
        val base = friend.owner.name
        val peers = roster.filter { it.owner.name == base }.map { it.address.tag }
        return identityMarker(friend.address.tag, peers)?.let { "$base · $it" } ?: base
    }

    private fun paintList() {
        val query = filter.text.trim()
        val list = roster.filter { name(it).contains(query, true) || it.address.home.device.contains(query, true) }
        rows.removeAll()
        for (friend in list) {
            val owner = friend.owner
            val home = friend.address.home
            val active = owner.active
            val note = when {
                home.state != HomeState.ONLINE -> "离线"
                active?.status == "APPROVAL" -> "等待确认"
                active != null -> active.taskTitle.ifBlank { "正在处理…" }
                else -> owner.preview?.text?.replace('\n', ' ')?.ifBlank { "附件" } ?: "开始聊天"
            }
            val entry = button("") { select(friend) }.apply {
                accessibleContext.accessibleName = "${name(friend)} · ${home.device}"
                layout = BorderLayout(10, 0)
                putClientProperty("tone", if (selected?.address == friend.address) "selected" else "side")
                add(avatar(owner.name), BorderLayout.WEST)
                add(panel(GridLayout(2, 1)).apply {
                    add(label(name(friend), 15, true))
                    add(label("${home.label}  ·  $note", 12, muted = true))
                })
                preferredSize = Dimension(175, 69)
                maximumSize = Dimension(Int.MAX_VALUE, 69)
                alignmentX = Component.LEFT_ALIGNMENT
            }
            rows.add(entry)
        }
        if (list.isEmpty()) rows.add(label(when {
            filter.text.isNotEmpty() -> "没有匹配的好友"
            homes.any { !it.local } -> familyEmpty
            local.state == HomeState.CONNECTING && pairLocal != null -> "在设置里连接其他设备"
            services?.models.isNullOrEmpty() -> "请先在手机上分享模型服务"
            else -> "点「＋ 好友」开始"
        }, 13, muted = true))
        tint(rows, ink)
        rows.revalidate(); rows.repaint()
    }

    private fun select(friend: DesktopFriend?, open: Boolean = true) {
        if (friend != null && roster.none { it.address == friend.address }) return
        autoSelect = false
        if (selected?.address != friend?.address) {
            selected?.pause()
            preview?.cancel(); opened = null; fileBody.removeAll(); fileTitle.text = "成品"
            transcript.clear()
            selected = friend?.let { row -> conversations.getOrPut(row.address) {
                Conversation(row.address, scope, row.rights) { if (selected?.address == row.address) render() }
            } }
            selected?.takeIf { it.home.state == HomeState.ONLINE }?.watch()
        }
        showChatBody()
        desk.showMode(ReadingMode.CHAT, !open || friend == null)
        paintList(); render()
    }

    private fun showChatBody() {
        chatBody.removeAll()
        if (selected == null) chatBody.add(empty) else {
            chatBody.add(earlier, BorderLayout.NORTH)
            chatBody.add(transcript.pane)
        }
        tint(chatBody, ink)
        chatBody.revalidate(); chatBody.repaint()
    }

    private fun render() {
        val current = selected
        val owner = roster.firstOrNull { it.address == current?.address }
        title.text = owner?.let(::name) ?: "Dalapp"
        deviceLabel.text = current?.home?.device ?: "消息"
        empty.text = when {
            !autoSelect || roster.isNotEmpty() -> "从名单里选择一位好友"
            homes.any { !it.local } -> familyEmpty
            local.state == HomeState.CONNECTING && pairLocal != null -> "在设置里连接其他设备"
            services?.models.isNullOrEmpty() -> "在手机上向这台电脑分享模型服务"
            else -> "添加好友，开始第一段对话"
        }
        earlier.isVisible = current?.pages?.hasEarlier == true && current.watching
        if (current != null) transcript.render(current.address, current.pages, current.verified, ink)
        refreshSteps()
        composer.render(current, current?.home?.services, ink)
        headerControls()
    }

    /** New receipts or running calls redraw the open group in place, keeping the reader's position. */
    private fun refreshSteps() {
        val shown = opened as? ToolActivity
        val next = shown?.let { transcript.activity(it.anchor) }
        var redraw = false
        if (shown != null && next != null && next !== shown) {
            opened = next
            redraw = next.steps != shown.steps
            if (redraw) fileTitle.text = next.summary().removePrefix("▸").trim()
        }
        // An ended turn drops its live output; the receipt then stands alone.
        if (followCommands()) redraw = true
        if (redraw) (opened as? ToolActivity)?.let { showSteps(it, keepPlace = true) }
    }

    private fun showSteps(activity: ToolActivity, keepPlace: Boolean) {
        val old = (fileBody.components.singleOrNull() as? JScrollPane)?.verticalScrollBar
        val atEnd = old != null && old.value + old.visibleAmount >= old.maximum - 28
        val value = old?.value ?: 0
        val body = activity.detail(ink, tails)
        replaceFileBody(body)
        if (keepPlace && old != null) SwingUtilities.invokeLater {
            (body as? JScrollPane)?.verticalScrollBar?.let { it.value = if (atEnd) it.maximum else value }
        }
    }

    /** Only this computer's own host exposes command output; a paired device's receipts never reach this pane.
     * Returns whether shown live output was dropped. */
    private fun followCommands(): Boolean {
        val activity = opened as? ToolActivity
        val owner = selected
        val run = owner?.active?.takeIf { owner.home.local && owner.verified }
        val calls = if (activity == null || run == null) emptySet() else
            activity.steps.filter { it.followsCommand() }.mapNotNullTo(linkedSetOf()) { it.call?.wireId() }
        if (calls == following) return false
        tailJob?.cancel()
        following = calls
        val dropped = tails.isNotEmpty()
        tails = emptyMap()
        if (owner == null || run == null || calls.isEmpty()) return dropped
        tailJob = scope.launch {
            while (isActive) {
                val next = calls.mapNotNull { call ->
                    try {
                        owner.home.call(HostRequest(HOST_COMMAND_TAIL, assistantId = owner.id, runId = run.id, itemId = call))
                            .commandTail?.let { call to it }
                    } catch (e: CancellationException) { throw e }
                    // The turn may have ended between polls; its receipt then replaces the live view.
                    catch (_: Exception) { null }
                }.toMap()
                if (next != tails) {
                    tails = next
                    (opened as? ToolActivity)?.let { showSteps(it, keepPlace = true) }
                }
                if (next.size == calls.size && next.values.all { it.finished }) break
                delay(1_000)
            }
        }
        return dropped
    }

    private fun headerControls() {
        back.isVisible = desk.narrow || desk.mode == ReadingMode.WORK || desk.mode != ReadingMode.CHAT && desk.width < 925
        layoutButton.isVisible = opened != null
    }
    private fun showRoster() {
        returnToChat()
        desk.showMode(ReadingMode.CHAT, true)
        headerControls()
    }
    private fun mode(next: ReadingMode) {
        if (settingsShown || selected == null || next != ReadingMode.CHAT && opened == null) return
        desk.showMode(next)
        headerControls()
    }
    private fun closeFile() { mode(ReadingMode.CHAT) }
    private fun deskReset() = desk.resetWidths()
    private fun layouts() {
        JPopupMenu().apply {
            item("聊天   Alt+1") { mode(ReadingMode.CHAT) }
            item("并排   Alt+2") { mode(ReadingMode.SIDE_BY_SIDE) }
            item("工作   Alt+3") { mode(ReadingMode.WORK) }
            show(layoutButton, 0, layoutButton.height)
        }
    }
    private fun JPopupMenu.item(title: String, action: () -> Unit) = add(JMenuItem().apply {
        putClientProperty("html.disable", true); text = title; font = face(); addActionListener { action() }
    })
    private fun more(itSource: JComponent) {
        JPopupMenu().apply {
            if (selected != null) item("对话文件") { fileList() }
            item("设置   Ctrl+,") { settings() }
            if (tray != null) item("收起到托盘", tray)
            show(itSource, itSource.width - preferredSize.width, itSource.height)
        }
    }

    private fun fileList() {
        val items = transcript.deliveries.asReversed()
        if (items.isEmpty()) {
            JOptionPane.showMessageDialog(this, "已加载的消息里没有交付文件。可先查看更早消息。")
            return
        }
        val choices = JList(items.map { it.name }.toTypedArray()).apply {
            cellRenderer = object : DefaultListCellRenderer() { init { putClientProperty("html.disable", true) } }
            visibleRowCount = minOf(items.size, 10); selectedIndex = 0
        }
        val current = selected
        if (JOptionPane.showConfirmDialog(this, scroll(choices), "已加载消息中的文件", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION && current === selected) items.getOrNull(choices.selectedIndex)?.let(::open)
    }

    private fun replaceFileBody(body: JComponent) {
        fileBody.removeAll(); fileBody.add(body); fileBody.revalidate(); fileBody.repaint()
    }

    /** Tool steps open beside the chat, like a delivered file, so the transcript stays one line per group. */
    private fun openSteps(activity: ToolActivity) {
        if (selected == null) return
        preview?.cancel()
        opened = activity
        fileTitle.text = activity.summary().removePrefix("▸").trim()
        followCommands()
        showSteps(activity, keepPlace = false)
        mode(if (desk.mode == ReadingMode.WORK) ReadingMode.WORK else ReadingMode.SIDE_BY_SIDE)
    }

    private fun open(delivery: DesktopDelivery) {
        val owner = selected?.takeIf { it.rights.files && delivery in transcript.deliveries } ?: return
        preview?.cancel()
        opened = delivery
        followCommands()
        fileTitle.text = delivery.name
        replaceFileBody(label("正在核对文件…").also { tint(it, ink) })
        mode(if (desk.mode == ReadingMode.WORK) ReadingMode.WORK else ReadingMode.SIDE_BY_SIDE)
        preview = scope.launch {
            try {
                val result = owner.home.files.load(owner.id, delivery)
                ensureActive()
                if (selected === owner) replaceFileBody(result.component().apply { putClientProperty("original", true) })
            } catch (e: Exception) {
                ensureActive()
                replaceFileBody(label("无法取件，请检查连接或打开最新交付。", 13).also { tint(it, ink) })
            }
        }
    }

    private fun create() {
        val models = services?.models.orEmpty()
        if (models.isEmpty()) { JOptionPane.showMessageDialog(this, "请先在手机的「设备管理」向这台电脑分享模型服务。"); return }
        val name = JTextField(20)
        val choice = JComboBox(models.toTypedArray()).apply {
            renderer = object : DefaultListCellRenderer() { init { putClientProperty("html.disable", true) } }
        }
        val form = panel(GridLayout(4, 1, 0, 5)).apply {
            add(label("名字")); add(name); add(label("使用这台电脑收到的模型")); add(choice)
        }
        if (JOptionPane.showConfirmDialog(this, form, "添加好友 · 这台电脑", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != 0) return
        val model = choice.selectedItem as? DesktopModel ?: return
        if (!ResidentProfile.validName(name.text.trim())) { JOptionPane.showMessageDialog(this, "请填写有效的名字。"); return }
        if (model !in services?.models.orEmpty()) { JOptionPane.showMessageDialog(this, "分享的模型已变动，请重新选择。"); return }
        val id = UUID.randomUUID().toString()
        creating = id; add.isEnabled = false
        scope.launch {
            try {
                val request = HostRequest("create", assistantId = id, name = name.text.trim(), modelId = model.id, modelGrant = model.grant)
                check(local.call(request).assistants.single().id == id)
                filter.text = ""
            } catch (e: Exception) {
                ensureActive()
                creating = null; add.isEnabled = true
                JOptionPane.showMessageDialog(this@Messages, if (e is Rejected) failureHint(e) else "未收到确认，请先核对好友列表。")
            }
        }
    }

    private fun showFamily() {
        if (family == null) return
        settingsShown = true
        cards.show(this, "family")
    }

    private fun settingsPage() = panel(tone = "paper", x = 19, y = 19).apply {
        add(panel(GridLayout(0, 1, 0, 12)).apply {
            add(row(button("‹ 返回") { returnToChat() }, label("设置", 21, true)))
            if (family != null) add(row(button("家庭互联  ›") { showFamily() }, label("使用其他设备上的好友", 13, muted = true)))
            add(row(button("项目文件夹  ›") { DesktopProjects(scope, local, this@Messages).show() },
                label("让好友在这台电脑的文件夹里工作", 13, muted = true)))
            add(row(label("外观"), button("暖白") { theme(false) }, button("深色") { theme(true) }))
            update?.let { add(it.settingsRow) }
            add(label("这台电脑已收到的服务", 17, true))
        }, BorderLayout.NORTH)
        add(scroll(received))
        add(label("要修改分享内容，请在手机上打开设备管理。", 13, muted = true), BorderLayout.SOUTH)
    }
    private fun paintServices() {
        val current = services ?: return
        received.text = buildString {
            appendLine()
            current.models.forEach { appendLine(it) }
            if (current.models.isEmpty()) appendLine("尚未收到模型服务")
            appendLine("\n技能 ${current.skills} 项    MCP ${current.mcps} 项")
            val labels = mapOf("web" to "网页", "search" to "搜索", "image" to "图像", "speech" to "语音")
            current.services.mapNotNull(labels::get).forEach { appendLine(it) }
        }
        received.caretPosition = 0
    }
    private fun theme(dark: Boolean) {
        ink = Ink(dark)
        (opened as? ToolActivity)?.let { showSteps(it, keepPlace = true) }
        tint(this, ink); render(); repaint()
        saveTheme(dark)
    }
    private fun settings() { settingsShown = true; cards.show(this, "settings") }
    private fun returnToChat() { settingsShown = false; cards.show(this, "messages") }
    private fun bind(key: String, action: () -> Unit) {
        getInputMap(WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(key), key)
        actionMap.put(key, object : AbstractAction() { override fun actionPerformed(event: ActionEvent) = action() })
    }
}
