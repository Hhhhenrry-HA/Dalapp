package com.henry.dalapp.desktop

import com.henry.dalapp.agent.ApprovalDecision
import com.henry.dalapp.env.FileEffect
import com.henry.dalapp.env.MEMORY_SCOPE
import com.henry.dalapp.env.SHARED_SCOPE
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.env.fileApprovalPreview
import com.henry.dalapp.env.fileDiffs
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostWire
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.Dimension
import javax.swing.*

/** Show the prepared target before asking for consent. Keep the unabridged request available;
 * summaries never supply arguments or choose which approval to resolve. */
internal class DesktopApproval(private val run: HostRun, private val home: DesktopHome) {
    private val call = checkNotNull(run.approvalCall)
    val action = when (call.name) {
        ToolNames.WRITE -> "写入文件"
        ToolNames.MOVE -> "移动文件或文件夹"
        ToolNames.DELETE -> "删除文件或文件夹"
        ToolNames.APPLY_PATCH -> "修改文件"
        ToolNames.SHELL -> if (home.local) "执行 PowerShell 命令" else "执行命令"
        ToolNames.EDIT_OFFICE -> "编辑办公文档"
        ToolNames.PRESENT -> "交付文件"
        else -> "查看操作"
    }

    private fun String.fields() = try { HostWire.json.parseToJsonElement(this) as? JsonObject }
        catch (_: IllegalArgumentException) { null }

    /** The prepared target and, for file edits, the same old/new comparison the phone shows. */
    private fun summary(ink: Ink): JComponent? {
        val args = call.argumentsJson.fields() ?: return null
        val preview = run.preview.takeIf(String::isNotBlank)?.let { it.fields() ?: return null }
        fun field(key: String) = ((preview?.get(key) ?: args[key]) as? JsonPrimitive)?.content
        val file = fileApprovalPreview(call.name, args, preview)
        val place = when (field("scope")) {
            MEMORY_SCOPE -> "私有记忆"
            SHARED_SCOPE -> "共享记忆"
            else -> field("workspaceName") ?: call.workspace?.name ?: field("workspace")
        }
        val out = StepDocument(ink)
        out.field("位置", place)
        when {
            file != null && file.changes.isNotEmpty() -> {
                if (file.mayOverwrite) out.note(when {
                    preview?.get("overwritten") != JsonPrimitive(true) -> "注意：可能覆盖原有内容。"
                    preview?.get("descriptionPreserved") == JsonPrimitive(true) -> "将替换正文，保留原有说明。"
                    else -> "注意：将覆盖目标位置的原有内容。"
                })
                if (field("mode") == "directory") out.note("操作范围包括文件夹及其中的内容。")
                if (file.changes.any { it.effect == FileEffect.MOVE && it.destination == null }) return null
                val diffs = fileDiffs(call.name, args, preview)
                val drawn = diffs.mapTo(hashSetOf()) { it.change }
                // Moves, deletes and edits without text keep their one-line target; the rest show the comparison.
                file.changes.filter { it !in drawn }.forEach { out.plain(it.label()) }
                diffs.forEach { out.diff(it) }
                if (call.name == ToolNames.WRITE && diffs.isEmpty()) return null
            }
            call.name == ToolNames.SHELL -> {
                out.field("工作目录", field("working_dir") ?: "项目根目录")
                field("timeout_ms")?.let { out.field("超时", "$it 毫秒") }
                out.block(field("command") ?: return null)
            }
            else -> return null
        }
        return out.component()
    }

    /** The short invitation never substitutes for reviewing the actual request and its prepared target. */
    fun card(ink: Ink, device: String, review: (decline: Boolean) -> Unit): JComponent {
        val args = call.argumentsJson.fields()
        val preview = run.preview.fields()
        val target = args?.let { fileApprovalPreview(call.name, it, preview) }?.changes?.firstOrNull()?.path
            ?: call.workspace?.name ?: run.taskTitle.ifBlank { action }
        val info = button(target) { review(false) }.apply {
            horizontalAlignment = SwingConstants.LEFT; font = face(14, true); iconTextGap = 8
            border = BorderFactory.createEmptyBorder(3, 1, 3, 1)
            icon = LineIcon(if (call.name == ToolNames.SHELL) Glyph.TERM else Glyph.FILE, 17)
            describe("查看完整请求 · $target")
        }
        val actions = row(button("拒绝") { review(true) }, button("查看并确认") { review(false) }.apply {
            putClientProperty("tone", "accent"); radius = 17
            border = BorderFactory.createEmptyBorder(7, 15, 7, 15)
        })
        val destination = panel().apply {
            add(info); add(label("$device · $action", 13, muted = true).apply {
                border = BorderFactory.createEmptyBorder(2, 25, 2, 0)
            }, java.awt.BorderLayout.SOUTH)
        }
        return object : JPanel(null) {
            init {
                isOpaque = false; add(destination); add(actions)
                border = BorderFactory.createMatteBorder(1, 0, 0, 0, ink.line)
            }
            override fun getPreferredSize() = Dimension(1, if (width in 1..399) 112 else 86)
            override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
                val wraps = (this.width in 1..399) != (width in 1..399)
                super.setBounds(x, y, width, height)
                if (wraps) parent?.revalidate()
            }
            override fun doLayout() {
                val narrow = width < 400
                val w = actions.preferredSize.width
                destination.setBounds(6, 12, (width - if (narrow) 12 else w + 20).coerceAtLeast(1), 52)
                actions.setBounds(width - w, if (narrow) 65 else 20, w, 38)
            }
        }
    }

    /** Null when the user postpones. A decline carries the optional note for the assistant. */
    fun review(parent: JComponent, owner: String, ink: Ink, decline: Boolean): ApprovalDecision? {
        fun page(value: String) = scroll(JTextArea(value).apply {
            isEditable = false; lineWrap = true; wrapStyleWord = true; font = face(); caretPosition = 0
            border = BorderFactory.createEmptyBorder(10, 12, 10, 12)
        })
        val full = page(listOfNotNull(call.workspace?.name, call.name, call.argumentsJson, run.preview).joinToString("\n\n"))
        val content = summary(ink)?.let { body -> JTabbedPane().apply {
            addTab(action, body); addTab("完整请求", full)
        } } ?: full
        content.preferredSize = Dimension(parent.width.coerceIn(280, 760), 380)
        val note = JTextArea(3, 40).apply {
            lineWrap = true; wrapStyleWord = true; font = face()
            document = object : javax.swing.text.PlainDocument() {
                override fun insertString(offset: Int, text: String?, attributes: javax.swing.text.AttributeSet?) {
                    if (text != null && length + text.length <= ApprovalDecision.MAX_NOTE_CHARS) super.insertString(offset, text, attributes)
                }
            }
        }
        val request = panel().apply {
            add(label(listOf(owner, run.taskTitle).filter(String::isNotBlank).joinToString("  ·  "), 15, true), java.awt.BorderLayout.NORTH)
            add(content)
            // Scene consent has no receipt to carry a note.
            if (call.name != com.henry.dalapp.agent.SEND_EXPRESSION) add(panel().apply {
                add(label("拒绝时告诉助手原因（可选）", 13, muted = true), java.awt.BorderLayout.NORTH)
                add(scroll(note))
            }, java.awt.BorderLayout.SOUTH)
        }
        val sheet = DesktopSheet(parent, "${home.device} · $action", ink, parent.width.coerceIn(460, 808))
        var result: ApprovalDecision? = null
        fun answer(approved: Boolean) {
            result = if (approved) ApprovalDecision(true) else ApprovalDecision(false, ApprovalDecision.cleanNote(note.text).orEmpty())
            sheet.close()
        }
        sheet.add(request, (SwingUtilities.getWindowAncestor(parent).height - 220).coerceIn(240, 530))
        sheet.gap()
        val actions = panel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 6, 0))
        actions.add(button("稍后") { sheet.close() })
        actions.add(button("拒绝") { answer(false) }.apply { if (decline) putClientProperty("tone", "accent"); radius = 17 })
        if (!decline) actions.add(button("允许一次") { answer(true) }.apply { putClientProperty("tone", "accent"); radius = 17 })
        sheet.add(actions, 38)
        sheet.show(if (decline) note else null)
        return result
    }
}
