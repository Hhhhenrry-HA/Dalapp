package com.henry.dalapp.desktop

import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.identityMarker
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import java.awt.*
import java.util.UUID
import javax.swing.*
import javax.swing.border.EmptyBorder

/** Authenticated roster and navigation. A chat key includes its actual home and authorization. */
internal class Messages(
    private val scope: CoroutineScope, rpc: DesktopRpc, dark: Boolean,
    private val saveTheme: (Ink) -> Unit, private val tray: (() -> Unit)?,
    localId: String = "local", private val keys: com.henry.dalapp.server.WindowsClientKeys? = null,
    private val pairLocal: (() -> Unit)? = null, private val update: UpdateOffer? = null,
    appearance: Ink = Ink(dark),
) : JPanel(CardLayout()) {
    private var ink = appearance
    private var metrics = DeskSize(1280, 800)
    private val local = DesktopHome(localId, LOCAL_DEVICE, rpc)
    private var localStarted = false
    private val homes = mutableListOf(local)
    private var visibleHomes = emptyList<DesktopHome>()
    private val conversations = mutableMapOf<ChatAddress, Conversation>()
    private var selected: Conversation? = null
    private var roster = emptyList<DesktopFriend>()
    private var autoSelect = true
    private var creating: String? = null
    private var settingsShown = false
    private var familyShown = false
    private var previousFocus: Component? = null
    private val cards get() = layout as CardLayout
    private val family = keys?.let { FamilyPage(scope, localId, it, ::attach, ::forget, ::returnToChat, pairLocal) { ink } }
    private val prefs = DesktopSettings(ink, ::theme, ::returnToChat, { DesktopProjects(scope, local, this).show() },
        if (family == null) null else ::showFamily, tray, update)
    private val nav = MessageNavigation(::name, ::draft, ::jump, ::device, ::create, ::self, ::settings, update)
    private val header = MessageHeader(::showRoster, ::profile, ::mode, ::more)
    private val earlier = button("查看更早消息") { selected?.loadEarlier() }
    private val transcript = Transcript(::open, ::openSteps)
    private val composer = Composer(scope, nav::paintList, ::reportModel)
    private val reader = ReadingPane(scope, transcript, ::expand, ::reset, ::closeFile)
    private val hint = label(size = 14, muted = true).apply { horizontalAlignment = SwingConstants.CENTER }
    private val startButton = button("添加好友") { create() }.apply {
        icon = LineIcon(Glyph.PLUS); iconTextGap = 6; putClientProperty("tone", "accent"); radius = 17
    }
    private val empty = panel(GridBagLayout()).apply {
        add(panel().apply {
            preferredSize = Dimension(290, 134)
            add(label("Dalapp", 20, true).apply { horizontalAlignment = SwingConstants.CENTER }.lineHeight(42), BorderLayout.NORTH)
            add(hint)
            add(panel(FlowLayout(FlowLayout.CENTER, 8, 7)).apply { add(startButton) }, BorderLayout.SOUTH)
        })
    }
    private val chatBody = panel().apply {
        add(earlier, BorderLayout.NORTH); add(transcript.pane)
        transferHandler = composer.drop
        composer.acceptFiles(transcript.pane.viewport.view as JComponent)
    }
    private val chat = panel().apply {
        add(empty); add(composer, BorderLayout.SOUTH); transferHandler = composer.drop
    }
    private val desk: ReadingDesk = ReadingDesk(nav, header, chat, reader)
    init {
        desk.onResize = { next ->
            val previous = metrics; metrics = next
            if (previous.wide != next.wide || previous.title != next.title) nav.resizeFor(next)
            composer.resizeFor(next); render()
        }
        desk.onModes = { mode, collapsed, position ->
            header.modes(mode, collapsed, position); reader.layoutMode(mode)
            reader.active(mode != ReadingMode.CHAT && !settingsShown)
        }
        add(desk, "messages"); add(prefs, "settings"); family?.let { add(it, "family") }
        bind("ctrl COMMA") { settings() }
        bind("ctrl K") {
            if (settingsShown && !familyShown) prefs.search() else {
                showRoster(); nav.search()
            }
        }
        for (next in ReadingMode.entries) bind("alt ${next.ordinal + 1}") { mode(next) }
        bind("ESCAPE") { back() }; bind("alt LEFT") { back() }
        tint(this, ink); paintList(); render()
    }
    fun start() {
        if (pairLocal == null) paired() else showFamily()
        family?.restore(); update?.start()
        scope.coroutineContext.job.invokeOnCompletion { homes.toList().forEach { it.close() } }
    }
    fun paired() {
        if (localStarted) return
        localStarted = true; family?.paired(); watch(local)
        if (keys != null) OwnedHomes(scope, local, ::attach, ::forget).start()
        if (familyShown) returnToChat()
    }
    internal fun attach(home: DesktopHome) {
        require(!home.local)
        val existing = homes.firstOrNull { it.serverId == home.serverId && it.owned == home.owned }
        require(existing == null || existing === home)
        if (existing == null) {
            homes.add(home)
            if (home.state == HomeState.WAITING) { updateRoster(); return }
        }
        watch(home)
    }
    private fun watch(home: DesktopHome) {
        home.watch(scope) {
            if (!home.owned) family?.refresh()
            updateRoster()
        }
    }
    internal fun forget(home: DesktopHome) {
        if (home.local || !homes.remove(home)) return
        home.close(); updateRoster()
    }
    private fun updateRoster() {
        // Retain invitation records for management, never mix them into an owned route to the same device.
        visibleHomes = homes.filter { it !== local || localStarted }.sortedByDescending { it.owned }.distinctBy { it.serverId }
        roster = visibleHomes.flatMap { it.friends }.sortedByDescending { it.owner.preview?.createdAt ?: 0L }
        val addresses = roster.mapTo(mutableSetOf()) { it.address }
        conversations.keys.filterNot { it in addresses }.forEach { conversations.remove(it)?.discard() }
        val target = roster.firstOrNull { it.address.home === local && it.owner.id == creating }
        if (target != null) creating = null
        val current = selected
        when {
            target != null -> { nav.created(); select(target) }
            current != null && current.address !in addresses -> select(null)
            current == null && autoSelect && roster.isNotEmpty() -> select(roster.first())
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
    private fun draft(address: ChatAddress): String = conversations[address]?.let { chat ->
        chat.draft.ifBlank { chat.paths.firstOrNull()?.fileName?.toString().orEmpty() }
    }.orEmpty()
    private fun emptyText() = when {
        roster.isNotEmpty() -> "从名单里选择一位好友"
        !localStarted -> "在设置中查看其他设备的邀请"
        local.state == HomeState.CONNECTING -> "正在连接这台电脑…"
        local.state != HomeState.ONLINE -> "这台电脑离线，正在重连…"
        creating != null -> "正在添加好友…"
        else -> "点击搜索框旁的加号添加好友"
    }
    private fun paintList() {
        nav.display(roster, visibleHomes, selected?.address, creating == null && local.state == HomeState.ONLINE, emptyText(), ink)
    }
    private fun reportModel(message: String) = desk.notifyModel(message)
    private fun jump(friend: DesktopFriend, task: Boolean) {
        select(friend)
        if (task) transcript.bottom()
        composer.focusEditor()
    }
    private fun select(friend: DesktopFriend?) {
        if (friend != null && roster.none { it.address == friend.address }) return
        autoSelect = false
        val changed = selected?.address != friend?.address
        if (changed) {
            selected?.pause(); desk.notifyModel(null); reader.clear(); transcript.clear()
            selected = friend?.let { row -> conversations.getOrPut(row.address) {
                Conversation(row.address, scope, row.rights) { if (selected?.address == row.address) render() }
            } }
            chat.remove(if (friend == null) chatBody else empty)
            chat.add(if (friend == null) empty else chatBody)
            selected?.takeIf { it.home.state == HomeState.ONLINE }?.watch()
            chat.revalidate(); chat.repaint()
        }
        desk.showMode(if (metrics.single || friend == null) ReadingMode.CHAT else desk.mode, list = friend == null)
        paintList(); render()
    }
    private fun render() {
        val current = selected
        val person = roster.firstOrNull { it.address == current?.address }
        header.render(metrics, person?.let(::name), current?.home)
        earlier.isVisible = current?.pages?.hasEarlier == true && current.watching
        if (current != null) {
            transcript.render(current.address, current.pages, current.verified, ink, metrics, current.rights.files)
            reader.display(current, metrics, ink)
        } else {
            startButton.isVisible = roster.isEmpty() && local.state == HomeState.ONLINE && creating == null
            hint.text = if (startButton.isVisible) "添加一位住在这台电脑上的好友" else emptyText()
        }
        composer.render(current, current?.home?.services, ink)
    }
    private fun back() {
        when {
            familyShown -> returnToChat()
            settingsShown -> prefs.escape()
            nav.clearSearch() -> Unit
            desk.inList -> desk.hideList()
            desk.mode != ReadingMode.CHAT -> closeFile()
        }
    }
    private fun showRoster() {
        if (settingsShown) returnToChat()
        desk.showMode(desk.mode, list = true)
    }
    private fun mode(next: ReadingMode) {
        if (settingsShown || selected == null) return
        desk.showMode(next)
        if (next == ReadingMode.CHAT) composer.focusEditor()
    }
    private fun reset() = desk.resetWidths()
    private fun expand() = mode(if (desk.mode == ReadingMode.WORK) ReadingMode.SIDE_BY_SIDE else ReadingMode.WORK)
    private fun closeFile() = mode(ReadingMode.CHAT)
    private fun showReader() { if (desk.mode == ReadingMode.CHAT) mode(ReadingMode.SIDE_BY_SIDE) }
    private fun openSteps(activity: ToolActivity) {
        if (selected == null || transcript.activity(activity.anchor) !== activity) return
        reader.open(activity); showReader()
    }
    private fun open(delivery: DesktopDelivery) {
        if (selected?.rights?.files != true || delivery !in transcript.deliveries) return
        reader.open(delivery); showReader()
    }
    private fun more() {
        val current = selected
        DesktopSheet(this, "更多操作", ink).apply {
            if (current?.rights?.files == true) entry(Glyph.FOLDER, "对话文件") {
                if (selected === current) { reader.openFiles(); showReader() }
            }
            if (current != null) entry(Glyph.INFO, "好友资料") { if (selected === current) profile() }
            entry(Glyph.SETTINGS, "设置   Ctrl+,") { settings() }
            if (tray != null) entry(Glyph.PC, "收起到托盘", action = tray)
            show()
        }
    }
    private fun profile() {
        val friend = roster.firstOrNull { it.address == selected?.address } ?: return
        val home = friend.address.home
        val owner = selected?.pages?.head?.assistant ?: friend.owner
        DesktopSheet(this, "好友资料", ink).apply {
            profile(friend.address.tag, name(friend), home.device)
            note(if (home.state == HomeState.ONLINE) "已连接" else "离线")
            home.services?.models?.singleOrNull { it.id == owner.modelId }?.let { note("聊天模型：$it") }
            note("操作权限：${owner.mode.labelZh}")
            if (owner.identity.isNotBlank()) note(owner.identity)
            if (friend.rights.files) entry(Glyph.FOLDER, "对话文件") {
                if (selected?.address == friend.address) { reader.openFiles(); showReader() }
            }
            show()
        }
    }
    private fun self() {
        DesktopSheet(this, "我的资料", ink).apply {
            profile(null, "我", LOCAL_DEVICE)
            note("${roster.size} 位好友 · ${visibleHomes.count { it.state == HomeState.ONLINE }} 台设备在线")
            entry(Glyph.PALETTE, "外观与聊天文字") { settings() }
            if (tray != null) entry(Glyph.PC, "收起到托盘", action = tray)
            show()
        }
    }
    private fun device(home: DesktopHome) {
        DesktopSheet(this, home.device, ink).apply {
            for (friend in home.friends) entry(Glyph.CHAT, name(friend)) { jump(friend, false) }
            if (home.friends.isEmpty()) note("这台设备还没有可显示的好友。")
            if (home === local && creating == null && home.state == HomeState.ONLINE) entry(Glyph.PLUS, "添加本机好友") { create() }
            if (!home.owned && family != null) entry(Glyph.DEVICES, "受邀访问") { showFamily() }
            show()
        }
    }
    private fun create() {
        if (creating != null || local.state != HomeState.ONLINE) return
        val name = JTextField().apply {
            font = face(); border = EmptyBorder(7, 11, 7, 11); accessibleContext.accessibleName = "好友名字"
        }
        val hint = label(size = 13).apply { putClientProperty("error", true) }
        val sheet = DesktopSheet(this, "添加好友", ink)
        sheet.note("新好友住在这台电脑上，有自己的私聊、记忆和工作区。")
        sheet.gap(); sheet.add(label("好友名字", 13, true), 27)
        sheet.add(panel().apply { border = BorderFactory.createLineBorder(ink.edge); add(name) }, 37)
        sheet.add(hint, 27)
        val confirm = button("创建并聊天") {
            val value = name.text.trim()
            when {
                !ResidentProfile.validEditedName(value) -> {
                    hint.text = "请填写名字，最多 ${ResidentProfile.DISPLAY_NAME_UNITS / 2} 个汉字或 ${ResidentProfile.DISPLAY_NAME_UNITS} 个英文字母。"
                    name.requestFocusInWindow()
                }
                local.state != HomeState.ONLINE -> hint.text = "这台电脑离线，连接后再试。"
                else -> { sheet.close(); addFriend(value) }
            }
        }.apply { putClientProperty("tone", "accent"); radius = 17 }
        name.addActionListener { confirm.doClick(0) }
        sheet.add(panel(FlowLayout(FlowLayout.RIGHT, 7, 0)).apply { add(button("取消") { sheet.close() }); add(confirm) }, 36)
        sheet.show(name)
    }
    private fun addFriend(value: String) {
        val id = UUID.randomUUID().toString()
        creating = id; paintList(); render()
        scope.launch {
            try {
                val owner = local.call(DesktopModels.create(id, value)).assistants.single()
                check(owner.id == id)
            } catch (e: Exception) {
                ensureActive()
                if (creating == id) {
                    creating = null; paintList(); render()
                    notice(this@Messages, ink, "添加好友", if (e is Rejected) failureHint(e) else "未收到确认，请先核对好友列表。")
                }
            }
        }
    }
    private fun showFamily() {
        if (family == null) return
        familyShown = true; settingsShown = true; reader.active(false); cards.show(this, "family")
    }
    private fun theme(next: Ink) {
        ink = next; tint(this, next); paintList(); render(); revalidate(); repaint(); saveTheme(next)
    }
    private fun settings() {
        if (settingsShown) return
        previousFocus = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        settingsShown = true; reader.active(false); prefs.open(); cards.show(this, "settings")
    }
    private fun returnToChat() {
        familyShown = false; settingsShown = false
        cards.show(this, "messages"); reader.active(desk.mode != ReadingMode.CHAT)
        val old = previousFocus; previousFocus = null
        if (old != null && old.isShowing) old.requestFocusInWindow() else composer.focusEditor()
    }
}
