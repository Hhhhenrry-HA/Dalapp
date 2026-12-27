package com.henry.dalapp.desktop

import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.ImageFileFormat
import com.henry.dalapp.agent.attachmentKind
import com.henry.dalapp.env.office.OfficeDocumentException
import com.henry.dalapp.env.office.OfficeDocuments
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.BorderLayout
import java.awt.FileDialog
import java.awt.Frame
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.Locale
import java.util.concurrent.ExecutionException
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.swing.BorderFactory
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextPane
import javax.swing.SwingUtilities
import javax.swing.SwingWorker
import javax.swing.text.DefaultStyledDocument
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

/** Retain only the verified original and a passive representation, never a path or a live reader. */
internal class DesktopPreview private constructor(
    private val name: String,
    private val bytes: ByteArray,
    private val text: String?,
    private val markdown: DefaultStyledDocument?,
    private val image: BufferedImage?,
) {
    fun component(): JComponent {
        check(SwingUtilities.isEventDispatchThread())
        val view = when {
            image != null -> JLabel(ImageIcon(image))
            markdown != null -> JTextPane(markdown).apply {
                isEditable = false
                caretPosition = 0
            }
            else -> JTextArea(text ?: "此文件无法直接预览，可以另存为原文件。").apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                caretPosition = 0
            }
        }
        if (view !is JLabel) {
            view.font = face(15)
            view.foreground = java.awt.Color(0x2b2622)
            view.background = java.awt.Color.WHITE
        }
        view.border = BorderFactory.createEmptyBorder(14, 16, 16, 16)
        view.putClientProperty("original", true)
        val save = DeskButton().apply {
            text = "另存为…"; icon = LineIcon(Glyph.SAVE, 16); addActionListener { saveAs(this) }
        }
        return panel(BorderLayout(), x = 14).apply {
            add(scroll(view).apply {
                horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
            }, BorderLayout.CENTER)
            add(panel().apply { add(save, BorderLayout.EAST) }, BorderLayout.SOUTH)
        }
    }

    private fun saveAs(button: JButton) {
        val dialog = FileDialog(SwingUtilities.getWindowAncestor(button) as? Frame, "另存为", FileDialog.SAVE)
        val destination = try {
            dialog.file = name.map { if (it in "\\/:*?\"<>|" || it.isISOControl()) '_' else it }
                .joinToString("").trimEnd('.', ' ').ifEmpty { "attachment" }
            dialog.isVisible = true
            val file = dialog.file ?: return
            Path.of(dialog.directory, file)
        } finally {
            dialog.dispose()
        }
        button.isEnabled = false
        object : SwingWorker<Unit, Unit>() {
            override fun doInBackground() {
                // Never overwrite an existing file, including a link or a file created after selection.
                Files.write(destination, bytes, CREATE_NEW, WRITE, NOFOLLOW_LINKS)
            }

            override fun done() {
                button.isEnabled = true
                val message = try {
                    get()
                    return
                } catch (e: ExecutionException) {
                    if (e.cause is FileAlreadyExistsException) "文件已存在，请另选名称。" else "保存失败，请检查位置和可用空间。"
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    "未能确认保存结果。"
                }
                JOptionPane.showMessageDialog(button, message, "另存为", JOptionPane.ERROR_MESSAGE)
            }
        }.execute()
    }

    companion object {
        suspend fun prepare(delivery: DesktopDelivery, bytes: ByteArray): DesktopPreview {
            val extension = delivery.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val format = ImageFileFormat.detect(bytes)
            val image = format?.let { decodeImage(it, bytes) }
            val text = when {
                format != null -> null
                extension in OfficeDocuments.formats -> officeText(bytes, extension)
                attachmentKind(delivery.name, delivery.mime) == AttachmentKind.TEXT_DOCUMENT -> plainText(bytes)
                else -> null
            }
            val markdown = if (text != null && extension in setOf("md", "markdown")) markdownDocument(text) else null
            return DesktopPreview(delivery.name, bytes, if (markdown == null) text else null, markdown, image)
        }
    }
}

private const val MAX_TEXT_BYTES = 256 * 1024
private const val MAX_OFFICE_PAGES = 12
private const val MAX_IMAGE_SIDE = 8192
private const val MAX_IMAGE_PIXELS = 16_000_000L

private fun plainText(bytes: ByteArray): String? {
    if (bytes.size > MAX_TEXT_BYTES) return null
    val utf16 = bytes.size >= 2 && ((bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()) ||
        (bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte()))
    val charset = if (utf16) Charsets.UTF_16 else Charsets.UTF_8
    return try {
        charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF").takeUnless { '\u0000' in it }
    } catch (_: CharacterCodingException) {
        null
    }
}

/** Headings only. Links, images and HTML remain literal text; there is no HTML document or URL loader. */
private fun markdownDocument(text: String): DefaultStyledDocument {
    val doc = DefaultStyledDocument()
    val heading = SimpleAttributeSet().apply {
        StyleConstants.setBold(this, true)
        StyleConstants.setFontSize(this, 18)
    }
    for (line in text.lineSequence()) {
        val level = line.takeWhile { it == '#' }.length
        val title = level in 1..6 && line.getOrNull(level) == ' '
        val content = if (title) line.drop(level + 1) else line
        doc.insertString(doc.length, "$content\n", if (title) heading else null)
    }
    return doc
}

/** Use the shared bounded package reader, not a browser or a local Office installation. */
private suspend fun officeText(bytes: ByteArray, format: String): String? {
    val text = StringBuilder()
    try {
        var page = 1
        do {
            currentCoroutineContext().ensureActive()
            val data = OfficeDocuments.inspect(bytes, page)
            if (data.getValue("format").jsonPrimitive.content != format) return null
            val pages = data.getValue("pageCount").jsonPrimitive.int
            val items = data.getValue(if (format == "pptx") "shapes" else "items").jsonArray
            if (format == "pptx") text.appendLine("第 $page 页")
            for (item in items) {
                val fields = item.jsonObject
                val value = fields.getValue("text").jsonPrimitive.content
                if (format == "xlsx") text.append(fields.getValue("sheet").jsonPrimitive.content).append(' ')
                    .append(fields.getValue("cell").jsonPrimitive.content).append('\t')
                text.appendLine(value)
            }
            if (page == pages) break
            if (page == MAX_OFFICE_PAGES || text.length >= MAX_TEXT_BYTES) {
                text.appendLine("… 仅显示部分内容，请另存为查看完整文件。")
                break
            }
            page++
        } while (true)
    } catch (_: OfficeDocumentException) {
        return null
    }
    return text.toString().takeUnless { it.isBlank() }
}

private fun decodeImage(format: ImageFileFormat, bytes: ByteArray): BufferedImage? {
    if (format == ImageFileFormat.WEBP) return null
    val reader = ImageIO.getImageReadersByFormatName(format.ext).asSequence().firstOrNull() ?: return null
    return try {
        MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            if (width !in 1..MAX_IMAGE_SIDE || height !in 1..MAX_IMAGE_SIDE || width.toLong() * height > MAX_IMAGE_PIXELS) return null
            reader.read(0)
        }
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        // Some JDK readers throw unchecked exceptions on malformed frames.
        null
    } finally {
        reader.dispose()
    }
}
