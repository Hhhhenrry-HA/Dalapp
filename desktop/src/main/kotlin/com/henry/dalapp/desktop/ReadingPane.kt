package com.henry.dalapp.desktop

import com.henry.dalapp.env.CommandTail
import com.henry.dalapp.env.SHELL_OUTPUT
import com.henry.dalapp.env.SHELL_STOP
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import java.awt.*
import javax.swing.*
import javax.swing.border.EmptyBorder

/** File content, its delivery list, and tool receipts are separate views of this conversation only. */
internal class ReadingPane(
    private val scope: CoroutineScope, private val transcript: Transcript, private val expand: () -> Unit,
    private val reset: () -> Unit, private val close: () -> Unit,
) : JPanel(BorderLayout()) {
    private enum class Page(val title: String, val glyph: Glyph) {
        PREVIEW("预览", Glyph.EYE), FILES("文件", Glyph.FOLDER), STEPS("步骤", Glyph.TRACE),
        CHANGES("变更", Glyph.DIFF), COMMANDS("终端", Glyph.TERM),
    }
    private var ink = Ink(false)
    private var owner: Conversation? = null
    private var page = Page.PREVIEW
    private var preview: Job? = null
    private var delivery: DesktopDelivery? = null
    private var steps: ToolActivity? = null
    private var following = emptySet<String>()
    private var tails = emptyMap<String, CommandTail>()
    private var tailJob: Job? = null
    private var runId: String? = null
    private var reading = false
    private var entries = emptyList<DesktopDelivery>()
    private val buttons = Page.entries.associateWith { value -> tab(value.title) { show(value) } }
    private val resetButton = tool(Glyph.RETRY, "复位分栏", 16, reset)
    private val expandButton = tool(Glyph.EXPAND, "展开工作区", 17, expand)
    private val dismiss = tool(Glyph.CLOSE, "关闭阅读区", 19, close)
    private val header = panel(BorderLayout(2, 0)).apply {
        add(panel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { buttons.values.forEach { add(it) } })
        add(panel(GridLayout(1, 0, 2, 0)).apply { add(resetButton); add(expandButton); add(dismiss) }, BorderLayout.EAST)
    }
    private val document = panel()
    private val files = stack()
    private val detail = panel()
    private val body = JPanel(CardLayout()).apply {
        putClientProperty("tone", "paper"); add(document, Page.PREVIEW.name); add(scroll(files), Page.FILES.name); add(detail, Page.STEPS.name)
    }
    private val title = label(size = 13).apply { putClientProperty("sub", true); iconTextGap = 7 }
    private val source = label(size = 12).apply { putClientProperty("sub", true); iconTextGap = 6 }
    private var mode = ReadingMode.CHAT
    private var metrics = DeskSize(1280, 800)
    private var compact: Boolean? = null
    init {
        putClientProperty("tone", "paper")
        add(panel().apply { add(header); add(title, BorderLayout.SOUTH) }, BorderLayout.NORTH)
        add(body); add(source, BorderLayout.SOUTH)
        placeholder("从对话或文件列表中选择成品")
    }
    private fun placeholder(message: String) {
        val empty = label(message, 13, muted = true).apply {
            horizontalAlignment = SwingConstants.CENTER; verticalTextPosition = SwingConstants.BOTTOM
            horizontalTextPosition = SwingConstants.CENTER; iconTextGap = 15; icon = LineIcon(Glyph.FILE, 38)
        }
        replaceDocument(empty)
    }
    private fun replaceDocument(view: JComponent) {
        document.removeAll(); document.add(view); tint(document, ink); document.revalidate(); document.repaint()
    }
    fun clear() {
        owner = null; preview?.cancel(); delivery = null; steps = null; entries = emptyList()
        detail.removeAll(); files.removeAll(); title.text = ""; source.text = ""
        placeholder("从对话或文件列表中选择成品"); show(Page.PREVIEW)
    }
    fun layoutMode(next: ReadingMode) {
        if (mode == next) return
        mode = next
        expandButton.describe(if (next == ReadingMode.WORK) "返回并排" else "展开工作区")
        compact = null; revalidate()
    }
    fun active(value: Boolean) {
        if (reading == value) return
        reading = value
        if (followCommands()) showSteps(true)
    }
    private val showingSteps get() = page == Page.STEPS || page == Page.CHANGES || page == Page.COMMANDS
    private fun change(step: ToolStep) = step.name in setOf(ToolNames.WRITE, ToolNames.APPLY_PATCH, ToolNames.MOVE, ToolNames.DELETE, ToolNames.EDIT_OFFICE)
    private fun command(step: ToolStep) = step.name in setOf(ToolNames.SHELL, SHELL_OUTPUT, SHELL_STOP)
    private fun filtered() = steps?.steps.orEmpty().filter { step -> when (page) {
        Page.CHANGES -> change(step); Page.COMMANDS -> command(step); else -> true
    } }
    private fun updateTabs() {
        val items = steps?.steps.orEmpty()
        buttons.getValue(Page.STEPS).isVisible = items.isNotEmpty()
        buttons.getValue(Page.CHANGES).isVisible = items.any(::change)
        buttons.getValue(Page.COMMANDS).isVisible = items.any(::command)
        buttons.getValue(Page.FILES).isVisible = owner?.rights?.files == true
        for ((key, button) in buttons) button.selectTab(key == page, if (metrics.wide) 15 else 14, ink)
        compact = null; revalidate(); repaint()
    }
    private fun show(next: Page) {
        page = next
        (body.layout as CardLayout).show(body, if (showingSteps) Page.STEPS.name else next.name)
        updateTabs(); updateTitle(); followCommands()
        if (showingSteps) showSteps(false)
    }
    private fun updateTitle() {
        title.text = when (page) {
            Page.PREVIEW -> delivery?.name.orEmpty()
            Page.FILES -> "这段对话已加载的文件"
            else -> steps?.summary().orEmpty()
        }
        title.isVisible = title.text.isNotEmpty(); title.icon = LineIcon(if (page == Page.PREVIEW) Glyph.FILE else page.glyph, 16)
        source.text = owner?.let { "${it.home.device} / ${it.pages.head?.assistant?.name.orEmpty()}" }.orEmpty()
        source.icon = LineIcon(if (owner?.home?.local == true) Glyph.PC else Glyph.DEVICES, 15)
    }
    fun display(current: Conversation, size: DeskSize, palette: Ink) {
        val redraw = owner !== current || ink != palette || size.wide != metrics.wide || size.single != metrics.single
        owner = current
        ink = palette; metrics = size
        val next = if (current.rights.files) transcript.deliveries else emptyList()
        if (entries != next || files.componentCount == 0) {
            entries = next; files.removeAll()
            if (next.isEmpty()) files.add(label("还没有交付文件", 13, muted = true).lineHeight(54))
            for (file in next.asReversed()) files.add(button(file.name) { open(file) }.apply {
                horizontalAlignment = SwingConstants.LEFT; iconTextGap = 10; icon = LineIcon(Glyph.FILE)
                toolTipText = "预览 · ${file.name}"
            }.lineHeight(45))
            tint(files, ink); files.revalidate(); files.repaint()
            if (delivery != null && delivery !in next) {
                preview?.cancel(); delivery = null; placeholder("从对话或文件列表中选择成品")
            }
        }
        val previous = steps
        val currentGroup = previous?.let { transcript.activity(it.anchor) } ?: transcript.groups.lastOrNull()
        val changed = previous?.steps != currentGroup?.steps
        steps = currentGroup
        if (showingSteps && filtered().isEmpty()) show(if (steps == null) Page.PREVIEW else Page.STEPS)
        if (changed || redraw) updateTabs()
        source.border = BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, ink.line), EmptyBorder(8, 18, 8, 18))
        updateTitle()
        val dropped = followCommands()
        if (showingSteps && (redraw || changed || dropped)) showSteps(true)
    }
    fun open(activity: ToolActivity) {
        steps = activity; show(Page.STEPS)
    }
    fun open(file: DesktopDelivery) {
        val current = owner?.takeIf { it.rights.files && file in entries } ?: return
        val same = file == delivery
        show(Page.PREVIEW)
        if (same && preview?.isActive == true) return
        preview?.cancel(); delivery = file; updateTitle(); placeholder("正在核对文件…")
        preview = scope.launch {
            try {
                val result = current.home.files.load(current.id, file)
                ensureActive()
                if (current === owner && file == delivery) replaceDocument(result.component())
            } catch (e: Exception) {
                ensureActive()
                if (current === owner) placeholder("无法取件，请检查连接或打开最新交付。")
            }
        }
    }
    fun openFiles() { show(Page.FILES) }
    private fun showSteps(keepPlace: Boolean) {
        val activity = steps ?: return
        val old = detail.components.singleOrNull() as? JScrollPane
        val atEnd = old?.verticalScrollBar?.let { it.value + it.visibleAmount >= it.maximum - 28 } == true
        val pos = old?.viewport?.viewPosition
        val next = ToolActivity(filtered(), activity.rounds).detail(ink, tails)
        detail.removeAll(); detail.add(next); detail.revalidate(); detail.repaint()
        if (keepPlace && pos != null && next is JScrollPane) SwingUtilities.invokeLater {
            if (next.parent === detail) {
                next.horizontalScrollBar.value = pos.x; next.verticalScrollBar.value = if (atEnd) next.verticalScrollBar.maximum else pos.y
            }
        }
    }
    private fun followCommands(): Boolean {
        val current = owner
        val run = current?.active?.takeIf { reading && showingSteps && current.home.local && current.verified }
        val calls = if (run == null) emptySet() else filtered().filter { it.followsCommand() }.mapNotNullTo(linkedSetOf()) { it.call?.wireId() }
        if (calls == following && runId == run?.id) return false
        tailJob?.cancel(); following = calls; runId = run?.id
        val dropped = tails.isNotEmpty(); tails = emptyMap()
        if (current == null || run == null || calls.isEmpty()) return dropped
        tailJob = scope.launch {
            while (isActive) {
                val next = calls.mapNotNull { call ->
                    try {
                        current.home.call(HostRequest(HOST_COMMAND_TAIL, assistantId = current.id, runId = run.id, itemId = call))
                            .commandTail?.let { call to it }
                    } catch (e: CancellationException) { throw e }
                    // A command can finish between polls; its receipt replaces the tail on the next chat update.
                    catch (_: Exception) { null }
                }.toMap()
                ensureActive()
                if (next != tails) { tails = next; showSteps(true) }
                if (next.size == calls.size && next.values.all { it.finished }) break
                delay(1_000)
            }
        }
        return dropped
    }
    override fun doLayout() {
        resetButton.isVisible = !metrics.single && width >= 360
        val tight = width <= 440 || width < buttons.values.count { it.isVisible } * 73 + 125
        if (compact != tight) {
            compact = tight
            val top = if (metrics.wide) 50 else 44
            header.border = EmptyBorder(0, if (tight) 10 else 16, 0, if (tight) 6 else 12)
            header.preferredSize = Dimension(0, top)
            for ((key, button) in buttons) {
                button.icon = if (tight) null else LineIcon(key.glyph, 16)
                button.preferredSize = Dimension(if (tight) 42 else 73, top - 3)
            }
            expandButton.isVisible = !metrics.single
            title.border = EmptyBorder(5, 18, 5, 18); title.preferredSize = Dimension(0, 41)
            files.border = EmptyBorder(8, 18, 10, 18)
        }
        super.doLayout()
    }
}
