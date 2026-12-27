package com.henry.dalapp.desktop

import java.awt.*
import java.util.prefs.Preferences
import javax.swing.*
import javax.swing.border.EmptyBorder

/** Only visual preferences belong to this Windows user. Conversation and model choices live at their home. */
internal fun readAppearance(prefs: Preferences) = Ink(
    dark = prefs.getBoolean("dark", false),
    highlight = Accent.entries.firstOrNull { it.name == prefs.get("accent", Accent.INK.name) } ?: Accent.INK,
    compact = prefs.getBoolean("compact", false), serif = prefs.getBoolean("serif", false),
    fontSize = prefs.getInt("fontSize", 0).takeIf { it == 13 || it == 18 } ?: 0,
    previews = prefs.getBoolean("previews", true),
)
internal fun saveAppearance(prefs: Preferences, ink: Ink) {
    prefs.putBoolean("dark", ink.dark); prefs.put("accent", ink.highlight.name)
    prefs.putBoolean("compact", ink.compact); prefs.putBoolean("serif", ink.serif)
    prefs.putInt("fontSize", ink.fontSize); prefs.putBoolean("previews", ink.previews)
}

/** A full-window layer below the shared caption. Never replace the underlying conversation card. */
internal class DesktopSettings(
    private var ink: Ink, private val change: (Ink) -> Unit, private val back: () -> Unit,
    private val projects: () -> Unit, private val invite: (() -> Unit)?, private val tray: (() -> Unit)?,
    private val update: UpdateOffer?,
) : JPanel(null) {
    private enum class Page(val title: String, val glyph: Glyph, val group: String, val keywords: String) {
        STYLE("外观", Glyph.PALETTE, "桌面", "主题 暖白 深色 强调色 字体 字号 列表 间距"),
        CHAT("聊天与快捷键", Glyph.KEYBOARD, "桌面", "发送 搜索 预览 布局 托盘"),
        PROJECTS("项目文件夹", Glyph.FOLDER, "这台电脑", "工作区 工具 授权"),
        INVITES("受邀访问", Glyph.DEVICES, "这台电脑", "连接 其他设备的邀请"),
        VERSION("版本", Glyph.INFO, "这台电脑", "更新 下载"),
    }
    private var current = Page.STYLE
    private var detail = false
    private var sizeNow = DeskSize(0, 0)
    private val pages = Page.entries.filterNot { it == Page.INVITES && invite == null || it == Page.VERSION && update == null }
    private val links = stack().apply { border = EmptyBorder(0, 10, 8, 10) }
    private val search = SearchBox("搜索设置", true) { paintLinks() }
    private val brand = panel(BorderLayout(8, 0)).apply {
        border = EmptyBorder(0, 13, 0, 0)
        add(tool(Glyph.BACK, "返回对话", action = back), BorderLayout.WEST); add(label("设置", 17, true))
    }
    private val nav = panel().apply {
        add(panel().apply { border = EmptyBorder(7, 14, 15, 14); add(search) }, BorderLayout.NORTH)
        add(scroll(links))
    }
    private val heading = label(size = 24, bold = true)
    private val crumb = tool(Glyph.BACK, "返回设置") { detail = false; revalidate(); repaint() }
    private val title = panel(BorderLayout(8, 0)).apply { add(crumb, BorderLayout.WEST); add(heading) }
    private val rows = stack()
    private val pane = scroll(rows)
    private val page = Paper().apply { add(title, BorderLayout.NORTH); add(pane) }
    init {
        putClientProperty("tone", "side"); add(brand); add(nav); add(page)
        search.editor.addActionListener { matches().firstOrNull()?.let(::choose) }
    }
    fun open() {
        search.editor.text = ""; detail = false
        paintLinks(); paintPage(); revalidate(); repaint()
    }
    fun search() {
        detail = false; doLayout(); search.editor.requestFocusInWindow(); search.editor.selectAll()
    }
    fun escape() {
        when {
            search.editor.text.isNotEmpty() -> search.editor.text = ""
            width <= 760 && detail -> { detail = false; revalidate(); repaint() }
            else -> back()
        }
    }
    private fun matches() = pages.filter { (it.title + it.keywords).contains(search.editor.text.trim(), true) }
    private fun choose(next: Page) {
        current = next; detail = true
        paintLinks(); paintPage(); pane.verticalScrollBar.value = 0; revalidate(); repaint()
    }
    private fun paintLinks() {
        links.removeAll()
        val choices = matches()
        for ((group, values) in choices.groupBy { it.group }) {
            if (links.componentCount != 0) links.add(panel().lineHeight(14))
            links.add(label(group, 12, muted = true).apply { border = EmptyBorder(0, 12, 0, 12) }.lineHeight(32))
            for (item in values) {
                links.add(button(item.title) { choose(item) }.apply {
                    horizontalAlignment = SwingConstants.LEFT; border = EmptyBorder(0, 12, 0, 12)
                    icon = LineIcon(item.glyph); iconTextGap = 13; radius = 9
                    font = face(if (sizeNow.wide) 15 else 14)
                    if (item == current) putClientProperty("tone", "selected")
                }.lineHeight(if (sizeNow.w <= 760) 45 else 38))
                links.add(panel().lineHeight(3))
            }
        }
        if (choices.isEmpty()) links.add(label("没有找到相关设置", 13, muted = true).lineHeight(45))
        tint(links, ink); links.revalidate(); links.repaint()
    }
    private fun paintPage() {
        rows.removeAll(); heading.text = current.title
        val rowHeight = if (sizeNow.h <= 760) 54 else 61
        var divided = false
        fun section(title: String) {
            if (rows.componentCount > 0) rows.add(panel().lineHeight(24))
            rows.add(label(title, 13, muted = true).lineHeight(26)); divided = false
        }
        fun setting(glyph: Glyph, name: String, value: JComponent) {
            rows.add(panel(BorderLayout(12, 0)).apply {
                if (divided) border = BorderFactory.createMatteBorder(1, 0, 0, 0, ink.line)
                add(label(name, if (sizeNow.wide) 15 else 14).apply {
                    if (sizeNow.w > 520) { icon = LineIcon(glyph, 20); iconTextGap = 16 }
                })
                add(value, BorderLayout.EAST)
            }.lineHeight(rowHeight))
            divided = true
        }
        fun choice(glyph: Glyph, name: String, value: String, options: List<Pair<String, Ink>>) {
            val selector = button(value) {
                DesktopSheet(this, name, ink, 320).apply {
                    for ((option, next) in options) entry(glyph, option, option == value) {
                        this@DesktopSettings.ink = next; change(next); paintPage(); paintLinks(); repaint()
                    }
                    show()
                }
            }.apply { icon = LineIcon(Glyph.DOWN, 14); horizontalTextPosition = SwingConstants.LEFT; iconTextGap = 10; font = face() }
            setting(glyph, name, selector)
        }
        when (current) {
            Page.STYLE -> {
                section("界面")
                choice(Glyph.MOON, "应用主题", if (ink.dark) "深色" else "暖白", listOf("暖白" to ink.copy(dark = false), "深色" to ink.copy(dark = true)))
                choice(Glyph.PALETTE, "强调色", ink.highlight.title, Accent.entries.map { it.title to ink.copy(highlight = it) })
                choice(Glyph.LINES, "消息列表间距", if (ink.compact) "紧凑" else "标准", listOf("标准" to ink.copy(compact = false), "紧凑" to ink.copy(compact = true)))
                section("聊天文字")
                choice(Glyph.FONT, "字体", if (ink.serif) "宋体" else "系统默认", listOf("系统默认" to ink.copy(serif = false), "宋体" to ink.copy(serif = true)))
                val sizes = listOf("小" to ink.copy(fontSize = 13), "标准" to ink.copy(fontSize = 0), "大" to ink.copy(fontSize = 18))
                choice(Glyph.SIZE, "字号", sizes.first { it.second == ink }.first, sizes)
                rows.add(label("聊天文字预览", muted = true).apply { font = ink.prose(sizeNow); icon = LineIcon(Glyph.EYE); iconTextGap = 12 }.lineHeight(rowHeight))
            }
            Page.CHAT -> {
                section("消息列表")
                choice(Glyph.EYE, "消息预览", if (ink.previews) "显示" else "隐藏", listOf("显示" to ink.copy(previews = true), "隐藏" to ink.copy(previews = false)))
                section("快捷键")
                for ((key, text) in listOf("发送消息" to "Ctrl + Enter", "换行" to "Enter", "搜索" to "Ctrl + K", "设置" to "Ctrl + ,", "聊天 / 并排 / 工作" to "Alt + 1 / 2 / 3")) {
                    setting(Glyph.KEYBOARD, key, label(text, 13, muted = true))
                }
                if (tray != null) { section("窗口"); setting(Glyph.PC, "托盘", button("收起到托盘", tray)) }
            }
            Page.PROJECTS -> { section("授权好友在本机文件夹里工作"); setting(Glyph.FOLDER, current.title, button("管理", projects)) }
            Page.INVITES -> { section(current.title); setting(Glyph.DEVICES, "其他设备的邀请", button("打开", checkNotNull(invite))) }
            Page.VERSION -> rows.add(checkNotNull(update).settingsRow.lineHeight(112))
        }
        tint(this, ink); rows.revalidate(); rows.repaint()
    }
    override fun doLayout() {
        val next = DeskSize(width, SwingUtilities.getWindowAncestor(this)?.height ?: height)
        val narrow = width <= 760
        val left = if (narrow) 0 else next.list
        val brandH = next.title
        val area = width - left
        val inset = maxOf((area - 730) / 2, when { width <= 520 -> 17; narrow -> 20; width <= 900 -> 22; else -> (width / 25).coerceIn(26, 66) })
        brand.setBounds(0, 0, if (narrow) width else left, brandH)
        nav.isVisible = !narrow || !detail; page.isVisible = !narrow || detail; crumb.isVisible = narrow
        nav.setBounds(0, brandH, brand.width, height - brandH)
        val top = if (narrow) brandH else 0
        page.setBounds(left, top, area, height - top)
        if (next == sizeNow) return
        val rebuild = sizeNow.wide != next.wide || (sizeNow.h <= 760) != (next.h <= 760) || (sizeNow.w <= 520) != (width <= 520) || (sizeNow.w <= 760) != narrow
        sizeNow = next
        heading.font = face(if (narrow) 18 else 24, true)
        title.preferredSize = Dimension(0, when { narrow -> 64; next.h <= 760 -> 60; else -> 78 })
        title.border = EmptyBorder(0, inset, 0, inset); rows.border = EmptyBorder(0, inset, 28, inset)
        if (rebuild && isVisible) { paintLinks(); paintPage() }
    }
}
