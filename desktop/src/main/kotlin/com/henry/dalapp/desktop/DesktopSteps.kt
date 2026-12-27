package com.henry.dalapp.desktop

import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.CommandTail
import com.henry.dalapp.env.DiffGap
import com.henry.dalapp.env.DiffRowKind
import com.henry.dalapp.env.FileChange
import com.henry.dalapp.env.FileDiff
import com.henry.dalapp.env.FileEffect
import com.henry.dalapp.env.SHELL_OUTPUT
import com.henry.dalapp.env.SHELL_STOP
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.env.fileApprovalPreview
import com.henry.dalapp.env.fileDiffs
import com.henry.dalapp.env.view
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.ToolActivity
import com.henry.dalapp.host.ToolStep
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JTextPane
import javax.swing.text.DefaultStyledDocument
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

/** Desktop wording and Swing drawing for paired tool steps. Pairing and the diff model are shared
 * with the phone (core/host ToolTimeline, core/environment FileDiff); only the presentation lives here. */
private fun String.fields() = try { HostWire.json.parseToJsonElement(this) as? JsonObject } catch (_: IllegalArgumentException) { null }
private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.value(key: String) = (get(key) as? JsonPrimitive)?.content

internal fun ToolStep.action(): String = when (name) {
    ToolNames.READ -> "读取文件"
    ToolNames.READ_IMAGE -> "查看图片"
    ToolNames.LS -> "查看目录"
    ToolNames.GLOB -> "查找文件"
    ToolNames.GREP -> "搜索内容"
    ToolNames.WRITE -> "写入文件"
    ToolNames.APPLY_PATCH -> "修改文件"
    ToolNames.MOVE -> "移动文件"
    ToolNames.DELETE -> "删除文件"
    ToolNames.SHELL -> "执行命令"
    SHELL_OUTPUT -> "读取命令输出"
    SHELL_STOP -> "停止命令"
    ToolNames.READ_OFFICE -> "读取办公文档"
    ToolNames.EDIT_OFFICE -> "编辑办公文档"
    ToolNames.PRESENT -> "交付文件"
    else -> "其他操作"
}

private fun ToolOutcomeStatus.label() = when (this) {
    ToolOutcomeStatus.PENDING -> "等待中"
    ToolOutcomeStatus.AWAITING_APPROVAL -> "等你确认"
    ToolOutcomeStatus.RUNNING -> "进行中"
    ToolOutcomeStatus.SUCCEEDED -> "完成"
    ToolOutcomeStatus.FAILED -> "失败"
    ToolOutcomeStatus.SKIPPED -> "已拒绝"
    ToolOutcomeStatus.STOPPED -> "已停止"
    ToolOutcomeStatus.UNCONFIRMED -> "未确认"
}

/** One collapsed transcript line per group; the detail opens in the reading pane. */
internal fun ToolActivity.summary(): String {
    val actions = steps.map { it.action() }.distinct()
    val shown = actions.take(3).joinToString("、") + if (actions.size > 3) " 等" else ""
    val issues = steps.count { it.status == ToolOutcomeStatus.FAILED || it.status == ToolOutcomeStatus.UNCONFIRMED }
    return "▸  ${steps.size} 个步骤  ·  $shown" + if (issues > 0) "  ·  $issues 个未成功" else ""
}

/** The same group across renders, as the phone keys its history card. */
internal val ToolActivity.anchor get() = steps.first().batch.id

internal fun FileChange.label() = when (effect) {
    FileEffect.CREATE -> "新建：$path"
    FileEffect.UPDATE -> "修改：$path"
    FileEffect.DELETE -> "删除：$path"
    FileEffect.MOVE -> "移动：$path → ${destination.orEmpty()}"
    FileEffect.WRITE -> "写入：$path"
}

private fun DiffGap.label() = when (this) {
    DiffGap.OLD_EXCERPT -> "原内容只记录了开头几行。"
    DiffGap.OLD_NOT_RECORDED -> "没有记录被替换的原内容。"
    DiffGap.PREVIOUS_CONTENT_NOT_SHOWN -> "原文件内容不在此显示。"
    DiffGap.ROWS_CAPPED -> "改动过长，只显示前 ${FileDiff.MAX_ROWS} 行。"
    DiffGap.ROW_CLIPPED -> "过长的行已截断。"
}

/** Builds a passive styled document: prose in the UI face, comparisons in monospace with red/green rows. */
internal class StepDocument(private val ink: Ink) {
    val doc = DefaultStyledDocument()

    private fun style(size: Int, mono: Boolean = false, bold: Boolean = false, muted: Boolean = false) = SimpleAttributeSet().apply {
        StyleConstants.setFontFamily(this, if (mono) Font.MONOSPACED else face().family)
        StyleConstants.setFontSize(this, size)
        StyleConstants.setBold(this, bold)
        StyleConstants.setForeground(this, if (muted) ink.soft else ink.text)
    }

    fun heading(value: String) = line(value, style(15, bold = true), above = 14f)
    fun note(value: String) = line(value, style(13, muted = true))
    fun plain(value: String) = line(value, style(14))
    fun field(label: String, value: String?) { if (!value.isNullOrBlank()) line("$label：$value", style(14)) }
    fun block(value: String) { if (value.isNotEmpty()) line(value, style(13, mono = true)) }

    private fun line(value: String, attributes: SimpleAttributeSet, above: Float = 2f) {
        val at = doc.length
        doc.insertString(at, value.trimEnd('\n') + "\n", attributes)
        doc.setParagraphAttributes(at, 1, SimpleAttributeSet().apply { StyleConstants.setSpaceAbove(this, above) }, false)
    }

    fun diff(diff: FileDiff, showPath: Boolean = true) {
        if (showPath) line(diff.change.label(), style(14, bold = true), above = 8f)
        diff.gaps.forEach { note(it.label()) }
        // The reading pane and the approval dialog both scroll, so nothing is folded here.
        val view = diff.view()
        view.hunks.forEachIndexed { index, hunk ->
            if (index > 0) block("⋯")
            for (row in hunk) {
                val attributes = style(13, mono = true)
                when (row.kind) {
                    DiffRowKind.REMOVED -> StyleConstants.setBackground(attributes, ink.removed)
                    DiffRowKind.ADDED -> StyleConstants.setBackground(attributes, ink.added)
                    DiffRowKind.CONTEXT -> Unit
                }
                line("${row.oldNumber} ${row.newNumber} ${row.marker} ${row.text}", attributes, above = 0f)
            }
        }
    }

    fun component(): JComponent = scroll(object : JTextPane(doc) {
        // Monospace rows keep their width; long lines scroll sideways instead of wrapping.
        override fun getScrollableTracksViewportWidth() = parent == null || preferredSize.width <= parent.width
    }.apply {
        isEditable = false
        background = ink.paper
        border = BorderFactory.createEmptyBorder(10, 14, 14, 14)
        caretPosition = 0
        putClientProperty("original", true)
    }).apply { horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED }
}

/** Reading-pane detail for a group: each step's target, command and output, or its file comparison.
 * [live] holds the running turn's latest command output by call wire ID; it is never stored. */
internal fun ToolActivity.detail(ink: Ink, live: Map<String, CommandTail> = emptyMap()): JComponent {
    val out = StepDocument(ink)
    for (step in steps) {
        out.heading("${step.action()}  ·  ${step.status.label()}")
        val args = step.call?.argumentsJson?.fields()
        val receipt = step.receipt?.content?.fields()
        (receipt?.text("workspaceName") ?: step.call?.workspace?.name)?.let { out.field("位置", it) }
        out.field("你的说明", receipt?.text("userNote"))
        val snapshot = receipt?.takeIf { "changes" in it || "created" in it }
        val diffs = fileDiffs(step.name, args, snapshot)
        val file = args?.let { fileApprovalPreview(step.name, it, snapshot) }
        when {
            file != null && file.changes.isNotEmpty() -> {
                val drawn = diffs.mapTo(hashSetOf()) { it.change }
                file.changes.filter { it !in drawn }.forEach { out.plain(it.label()) }
                diffs.forEach { out.diff(it) }
            }
            step.name == ToolNames.SHELL || step.name == SHELL_OUTPUT || step.name == SHELL_STOP -> {
                if (step.name == ToolNames.SHELL) {
                    out.field("工作目录", args?.text("working_dir")?.ifBlank { null } ?: "项目根目录")
                    args?.text("command")?.let { out.block(it) }
                }
                if (receipt != null) {
                    out.field("状态", when (receipt.text("state")) {
                        "running" -> "仍在运行"
                        "exited" -> "已结束"
                        "timed_out" -> "超时"
                        "stopped" -> "已停止"
                        "failed_to_start" -> "未能启动"
                        "unconfirmed" -> "结果未确认"
                        else -> null
                    })
                    out.field("退出码", receipt.value("exitCode"))
                    receipt.text("stdout")?.let { out.note("标准输出"); out.block(it) }
                    receipt.text("stderr")?.takeIf(String::isNotEmpty)?.let { out.note("错误输出"); out.block(it) }
                    receipt.text("text")?.let { out.note("输出"); out.block(it) }
                }
                step.call?.wireId()?.let(live::get)?.let { tail ->
                    out.note(if (tail.finished) "命令已结束 · 最新输出" else "实时输出 · 最近 ${CommandTail.BYTES / 1024} KB")
                    tail.exitCode?.let { out.field("退出码", it.toString()) }
                    out.field("标准输出", "共 ${tail.stdoutBytes} 字节")
                    out.block(tail.stdout)
                    if (tail.stderrBytes > 0) {
                        out.field("错误输出", "共 ${tail.stderrBytes} 字节")
                        out.block(tail.stderr)
                    }
                }
            }
            else -> args?.let { a ->
                mapOf("path" to "路径", "fromPath" to "原位置", "toPath" to "新位置", "pattern" to "匹配", "query" to "搜索内容")
                    .forEach { (key, label) -> out.field(label, a.text(key)) }
            }
        }
    }
    return out.component()
}
