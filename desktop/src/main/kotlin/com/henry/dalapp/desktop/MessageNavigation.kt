package com.henry.dalapp.desktop

import java.awt.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import javax.swing.*
import javax.swing.border.EmptyBorder
import kotlin.math.roundToInt

private enum class Section(val title: String) { CHAT("消息"), PEOPLE("好友"), TASKS("任务"), DEVICES("设备") }
private fun previewTime(timestamp: Long?): String {
    if (timestamp == null || timestamp <= 0) return ""
    val time = Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault())
    return when (ChronoUnit.DAYS.between(time.toLocalDate(), LocalDate.now())) {
        0L -> time.format(DateTimeFormatter.ofPattern("HH:mm"))
        1L -> "昨天"
        in 2L..6L -> "周" + "一二三四五六日"[time.dayOfWeek.value - 1]
        else -> time.format(DateTimeFormatter.ofPattern("M/d"))
    }
}

internal class MessageNavigation(
    private val displayName: (DesktopFriend) -> String, private val draft: (ChatAddress) -> String,
    private val select: (DesktopFriend, Boolean) -> Unit, private val device: (DesktopHome) -> Unit,
    create: () -> Unit, profile: () -> Unit, settings: () -> Unit, update: UpdateOffer?,
) : JPanel(BorderLayout()) {
    private var section = Section.CHAT
    private var ink = Ink(false)
    private var metrics = DeskSize(0, 0)
    private var roster = emptyList<DesktopFriend>()
    private var devices = emptyList<DesktopHome>()
    private var current: ChatAddress? = null
    private var empty = "正在连接…"
    private val search = SearchBox("搜索消息") { paintList() }
    private val plus = tool(Glyph.PLUS, "添加好友", 20, create)
    private val tabs = Section.entries.associateWith { value -> tab(value.title) { showSection(value) } }
    private val find = panel(BorderLayout(8, 0)).apply { add(search); add(plus, BorderLayout.EAST) }
    private val rail = panel(GridLayout(1, 4)).apply { tabs.values.forEach { add(it) } }
    private val rows = stack()
    private val list = scroll(rows)
    private val self = button("我的资料", profile).apply {
        icon = Portrait(null, 27); iconTextGap = 11; border = EmptyBorder(5, 8, 5, 8)
    }
    private val seen = mutableMapOf<ChatAddress, String?>()
    init {
        putClientProperty("tone", "side")
        add(panel().apply { add(find, BorderLayout.NORTH); add(rail) }, BorderLayout.NORTH)
        add(list)
        add(panel().apply {
            border = EmptyBorder(0, 14, 13, 14)
            if (update != null) add(update.banner, BorderLayout.NORTH)
            add(panel().apply {
                border = EmptyBorder(13, 0, 0, 0)
                add(self, BorderLayout.WEST); add(tool(Glyph.SETTINGS, "设置 · Ctrl+,", 19, settings), BorderLayout.EAST)
            })
        }, BorderLayout.SOUTH)
        search.editor.toolTipText = "搜索 · Ctrl+K"
        search.editor.addActionListener { rows.components.filterIsInstance<DeskButton>().firstOrNull()?.doClick(0) }
        resizeFor(DeskSize(1280, 800))
    }
    fun resizeFor(size: DeskSize) {
        metrics = size
        val y = (size.title - 35) / 2
        find.border = EmptyBorder(y, 16, size.title - 35 - y, 13)
        val side = if (size.wide) 19 else 16
        rail.border = EmptyBorder(if (size.wide) 2 else 4, side, side - if (size.wide) 0 else 4, side)
        rail.preferredSize = Dimension(0, if (size.wide) 55 else 50)
        val x = if (size.wide) 13 else 10
        rows.border = EmptyBorder(0, x, 12, x)
        self.font = face(if (size.wide) 15 else 14)
        paintList()
    }
    private fun showSection(next: Section) {
        section = next; search.prompt = "搜索${next.title}"; search.editor.text = ""
        paintList(); list.verticalScrollBar.value = 0
    }
    fun search() {
        showSection(Section.CHAT)
        if (isShowing) search.editor.requestFocusInWindow()
        else addHierarchyListener(object : java.awt.event.HierarchyListener {
            override fun hierarchyChanged(e: java.awt.event.HierarchyEvent) {
                if (!isShowing) return
                removeHierarchyListener(this)
                search.editor.requestFocusInWindow()
            }
        })
    }
    fun clearSearch(): Boolean {
        if (search.editor.text.isEmpty()) return false
        search.editor.text = ""; return true
    }
    fun created() { showSection(Section.CHAT) }
    fun display(friends: List<DesktopFriend>, homes: List<DesktopHome>, active: ChatAddress?, canAdd: Boolean, hint: String, palette: Ink) {
        roster = friends; devices = homes; current = active; empty = hint; plus.isEnabled = canAdd
        if (ink != palette) { ink = palette; tint(this, ink) }
        seen.keys.retainAll(friends.map { it.address }.toSet())
        for (friend in friends) if (friend.address == active || friend.address !in seen) {
            seen[friend.address] = friend.owner.preview?.lastIncomingId
        }
        paintList()
    }
    private fun heading(value: String) {
        if (rows.componentCount != 0) rows.add(panel().lineHeight(14))
        rows.add(label(value, 12, true).apply { putClientProperty("sub", true); border = EmptyBorder(0, 13, 0, 13) }.lineHeight(33))
    }
    private fun entry(avatar: Icon, title: String, side: String, snippet: String, description: String, active: Boolean, unread: Boolean, click: () -> Unit) {
        val large = metrics.wide
        val h = when { ink.compact -> 50; large -> 69; else -> 62 }
        val entry = button("", click).apply {
            radius = 11; border = EmptyBorder(0, 12, 0, 12)
            layout = BorderLayout(if (large) 13 else 11, 0)
            if (active) putClientProperty("tone", "selected")
            accessibleContext.accessibleName = description
            toolTipText = "${section.title} · $description"
            add(label().apply { icon = avatar }, BorderLayout.WEST)
            val lines = panel(BorderLayout(0, if (ink.compact) 0 else if (large) 5 else 3)).apply {
                val pad = (h - if (snippet.isEmpty()) 20 else if (ink.compact) 38 else if (large) 43 else 41) / 2
                border = EmptyBorder(pad, 0, pad, 0)
            }
            lines.add(panel(BorderLayout(6, 0)).apply {
                add(label(title, if (large) 16 else 14, active || unread).apply {
                    if (unread) {
                        horizontalTextPosition = SwingConstants.LEFT
                        icon = object : Icon {
                            override fun getIconWidth() = 6
                            override fun getIconHeight() = 6
                            override fun paintIcon(c: Component, g: Graphics, x: Int, y: Int) = g.smooth { color = ink.accent; fillOval(x, y, 6, 6) }
                        }
                    }
                })
                if (side.isNotEmpty()) add(label(side, if (large) 13 else 12, muted = true).apply {
                    preferredSize = Dimension(minOf(82, preferredSize.width), 20)
                }, BorderLayout.EAST)
            })
            if (snippet.isNotEmpty()) lines.add(label(snippet, if (large) 14 else 13, muted = true).apply {
                preferredSize = Dimension(0, 18)
            }, BorderLayout.SOUTH)
            add(lines)
        }
        rows.add(entry.lineHeight(h)); rows.add(panel().lineHeight(2))
    }
    fun paintList() {
        val query = search.editor.text.trim()
        val large = metrics.wide
        for ((value, button) in tabs) {
            button.selectTab(section == value, if (large) 15 else 14, ink)
            button.alert = value == Section.TASKS && roster.any { it.owner.active?.status == "APPROVAL" }
            button.repaint()
        }
        rows.removeAll()
        val matches = roster.filter { friend ->
            val owner = friend.owner
            listOfNotNull(displayName(friend), friend.address.home.device, draft(friend.address), owner.preview?.text,
                owner.active?.taskTitle, owner.latestTask?.taskTitle).any { it.contains(query, true) }
        }
        fun group(title: String, friends: List<DesktopFriend>) {
            if (friends.isEmpty()) return
            if (title.isNotEmpty()) heading(title)
            for (friend in friends) {
                val owner = friend.owner; val addr = friend.address; val home = addr.home
                val active = owner.active; val pending = active?.status == "APPROVAL"
                val waiting = if (pending) "等你确认" else "正在处理…"
                val offline = home.state != HomeState.ONLINE
                val note = when {
                    offline -> "离线"
                    pending -> waiting
                    draft(addr).isNotBlank() -> "[草稿] ${draft(addr).take(120)}"
                    active != null -> active.taskTitle.ifBlank { waiting }
                    else -> owner.preview?.text?.ifBlank { "附件" } ?: "开始聊天"
                }.replace('\n', ' ')
                val titleText = if (section != Section.TASKS) displayName(friend) else active?.taskTitle?.ifBlank { waiting } ?: owner.latestTask?.taskTitle.orEmpty().ifBlank { "定时任务" }
                val info = when (section) {
                    Section.PEOPLE -> home.label
                    Section.TASKS -> if (active != null) waiting else previewTime(owner.latestTask?.startedAt)
                    else -> previewTime(owner.preview?.createdAt)
                }
                val sub = when (section) {
                    Section.PEOPLE -> home.device + if (offline) " · 离线" else ""
                    Section.TASKS -> "${displayName(friend)} · ${home.label}"
                    else -> when {
                        !ink.previews && !pending && !offline -> ""
                        home.local -> note
                        else -> "${home.label} · $note"
                    }
                }
                val unread = owner.preview?.lastIncomingId?.let { it != seen[addr] } == true
                entry(Portrait(addr.tag, if (large) 39 else 34), titleText, info, sub, "${displayName(friend)} · ${home.device}", current == addr, unread) {
                    clearSearch(); select(friend, section == Section.TASKS)
                }
            }
        }
        when (section) {
            Section.CHAT -> group("", matches)
            Section.PEOPLE -> { group("本机好友", matches.filter { it.address.home.local }); group("其他设备上的好友", matches.filterNot { it.address.home.local }) }
            Section.TASKS -> {
                group("待确认", matches.filter { it.owner.active?.status == "APPROVAL" })
                group("进行中", matches.filter { it.owner.active != null && it.owner.active?.status != "APPROVAL" })
                group("最近的任务", matches.filter { it.owner.active == null && it.owner.latestTask != null })
            }
            Section.DEVICES -> for ((owned, values) in devices.groupBy { it.owned }.entries.sortedByDescending { it.key }) {
                val items = values.filter { home -> home.device.contains(query, true) || home.friends.any { displayName(it).contains(query, true) } }
                if (items.isEmpty()) continue
                heading(if (owned) "我的设备" else "受邀访问")
                for (home in items) {
                    val state = when (home.state) {
                        HomeState.ONLINE -> if (home.local) "本机" else "已连接"
                        HomeState.CONNECTING -> "连接中"
                        HomeState.WAITING, HomeState.UNCONFIRMED -> "待确认"
                        HomeState.OFFLINE -> "离线"
                        else -> "待核对"
                    }
                    entry(LineIcon(if (home.local) Glyph.PC else Glyph.DEVICES, 25), home.label, state,
                        home.friends.joinToString("、") { displayName(it) }, home.device, false, false) { device(home) }
                }
            }
        }
        if (rows.componentCount == 0) {
            val hint = when { query.isNotEmpty() -> "没有找到相关内容"; section == Section.TASKS -> "还没有任务"; else -> empty }
            rows.add(label(hint, 13, muted = true).apply { horizontalAlignment = SwingConstants.CENTER }.lineHeight(86))
        }
        tint(rows, ink); rows.revalidate(); rows.repaint()
    }
}

internal class MessageHeader(
    showList: () -> Unit, profile: () -> Unit, mode: (ReadingMode) -> Unit, more: () -> Unit,
) : JPanel(null) {
    private var metrics = DeskSize(1280, 800)
    private val drawer = tool(Glyph.SIDE, "查看会话", 19, showList)
    private val title = label(size = 16, bold = true)
    private val place = label(size = 12, muted = true)
    private val person = button("", profile).apply {
        layout = BorderLayout(7, 0); border = EmptyBorder(0, 6, 0, 6); accessibleContext.accessibleName = "好友资料"
        add(title); add(panel(BorderLayout(7, 0)).apply {
            add(place); add(label(muted = true).apply { icon = LineIcon(Glyph.DOWN, 14) }, BorderLayout.EAST)
        }, BorderLayout.EAST)
    }
    private val actions = tool(Glyph.MORE, "更多操作", 20, more)
    private val buttons = ReadingMode.entries.map { item -> tool(item.glyph, "${item.title}视图 · Alt+${item.ordinal + 1}", 19) { mode(item) } }
    private var marker = 0.0
    init { isOpaque = false; add(drawer); add(person); buttons.forEach { add(it) }; add(actions) }
    fun render(size: DeskSize, name: String?, home: DesktopHome?) {
        metrics = size
        title.text = name ?: "Dalapp"; title.font = face(if (metrics.wide) 18 else 16, true)
        val offline = home != null && home.state != HomeState.ONLINE
        place.text = when { offline && size.w > 380 -> "离线"; home != null && !home.local && size.w > 440 -> home.label; else -> "" }
        place.isVisible = place.text.isNotEmpty(); place.foreground = if (offline) actions.ink.danger else actions.ink.soft
        person.isEnabled = name != null; person.toolTipText = home?.let { "好友资料 · $name · ${it.device}" }
        buttons.forEach { it.isEnabled = name != null }
        revalidate(); repaint()
    }
    fun modes(selected: ReadingMode, collapsed: Boolean, position: Double) {
        marker = position; drawer.isVisible = collapsed
        for ((i, button) in buttons.withIndex()) {
            button.isVisible = !(metrics.single && i == ReadingMode.SIDE_BY_SIDE.ordinal)
            val active = i == selected.ordinal
            if (button.isSelected != active) button.isSelected = active
            button.foreground = if (active) button.ink.text else button.ink.soft
        }
        repaint()
    }
    private val slot get() = if (metrics.small) 34 else 38
    override fun doLayout() {
        val left = if (metrics.small) 6 else 17
        val right = if (metrics.small) 10 else 20
        val y = (height - 34) / 2
        drawer.setBounds(left, y, 36, 34)
        actions.setBounds(width - right - 32, y + 1, 32, 32)
        var x = actions.x - if (metrics.small) 6 else 14
        for (button in buttons.asReversed()) if (button.isVisible) { x -= slot; button.setBounds(x, y, slot, 34) }
        val start = left + if (drawer.isVisible) 36 else 0
        person.setBounds(start, y, minOf(person.preferredSize.width, (x - start).coerceAtLeast(0)), 34)
    }
    override fun paintComponent(g: Graphics) = g.smooth {
        color = actions.ink.selected
        fillRoundRect(buttons.first().x + 2 + (marker * slot).roundToInt(), (height - 30) / 2, slot - 4, 30, 18, 18)
    }
}
