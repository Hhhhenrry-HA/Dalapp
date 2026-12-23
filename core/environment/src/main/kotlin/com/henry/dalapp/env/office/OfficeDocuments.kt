package com.henry.dalapp.env.office

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Stable, content-free error code. No document content, filenames or parser messages in the error. */
class OfficeDocumentException internal constructor(val code: String) : IllegalArgumentException(code)

internal fun failOffice(code: String): Nothing = throw OfficeDocumentException(code)

/** Pure, blocking operations on a bounded in-memory package. Call from a worker thread. */
object OfficeDocuments {
    const val MAX_BYTES = com.henry.dalapp.model.WorkspacePath.MAX_DELIVERY_BYTES.toInt()
    val formats: Set<String> = setOf("pptx", "docx", "xlsx")
    const val MAX_CHANGES = 64
    const val ITEMS_PER_PAGE = 20

    /** One-based pages: slide order, or groups of 20 paragraphs/cells. Slide units are points. */
    fun inspect(bytes: ByteArray, page: Int = 1): JsonObject = checked {
        if (page < 1) failOffice("invalid_page")
        val archive = OfficeArchive(bytes)
        val main = archive.mainPart()
        if (main.format == "pptx") Presentation(archive, main.path).slide(page).inspect()
        else OfficeItems(page).scan(archive, main).inspect(main.format)
    }

    /** A script may never have used edit(). Validate the exact package being delivered. */
    internal fun verifyDelivery(bytes: ByteArray, format: String) = checked {
        val archive = OfficeArchive(bytes)
        val main = archive.mainPart()
        if (main.format != format) failOffice("format_mismatch")
        if (format == "pptx") {
            val deck = Presentation(archive, main.path)
            for (index in deck.paths.indices) deck.slide(index + 1).verifyChartLinks()
        } else {
            OfficeItems().scan(archive, main)
        }
        Unit
    }

    /** Each change has page, id and expected (full text), plus text or slide-specific fields.
     * No repeated targets. A failed precondition or round trip returns no package. */
    fun edit(bytes: ByteArray, changes: JsonArray, expectedFormat: String? = null): ByteArray = checked {
        if (changes.size !in 1..MAX_CHANGES) failOffice("invalid_changes")
        val original = OfficeArchive(bytes)
        val main = original.mainPart()
        if (expectedFormat != null && main.format != expectedFormat) failOffice("format_mismatch")
        val updates = ChangedParts()
        val verify: (OfficeArchive) -> Unit
        if (main.format == "pptx") {
            val edits = changes.map { ShapeEdit(it as? JsonObject ?: failOffice("invalid_changes")) }
            if (edits.distinctBy { it.page to it.id }.size != edits.size) failOffice("duplicate_target")
            val deck = Presentation(original, main.path)
            val pages = edits.groupBy { it.page }
            for ((page, selected) in pages) {
                val slide = deck.slide(page)
                for (edit in selected) slide.applyEdit(edit)
                updates.add(deck.path(page), slide.document)
            }
            verify = { reopened ->
                val saved = Presentation(reopened, main.path)
                if (saved.paths != deck.paths || saved.width != deck.width || saved.height != deck.height) {
                    failOffice("verification_failed")
                }
                for ((page, selected) in pages) {
                    val slide = saved.slide(page)
                    for (edit in selected) slide.verify(edit)
                }
            }
        } else {
            val edits = changes.map { ItemEdit(it as? JsonObject ?: failOffice("invalid_changes")) }
            if (edits.distinctBy { it.id }.size != edits.size) failOffice("duplicate_target")
            val scanned = OfficeItems(edits = edits, updates = updates).scan(original, main)
            verify = { reopened ->
                val saved = OfficeItems(edits = edits).scan(reopened, main)
                if (scanned.count != saved.count) failOffice("verification_failed")
            }
        }
        val result = original.rewrite(updates.parts)
        val reopened = OfficeArchive(result)
        original.verifyCopy(reopened, updates.parts)
        if (reopened.mainPart() != main) failOffice("verification_failed")
        verify(reopened)
        result
    }

    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (e: OfficeDocumentException) {
        throw e
    } catch (_: java.util.zip.DataFormatException) {
        failOffice("invalid_zip")
    } catch (_: org.xml.sax.SAXException) {
        failOffice("invalid_xml")
    } catch (_: Exception) {
        failOffice("invalid_document")
    }
}

internal const val EMU_PER_POINT = 12700.0
private val fields = setOf("id", "page", "expected", "text", "color", "fontSize", "x", "y", "width", "height")
private val rgb = Regex("#[A-Fa-f0-9]{6}")

internal class ChangedParts {
    val parts = linkedMapOf<String, ByteArray>()
    private var remaining = OfficeDocuments.MAX_BYTES / 2
    fun add(path: String, document: org.w3c.dom.Document) {
        val update = document.encodeXml()
        remaining -= update.size
        if (remaining < 0) failOffice("size_limit")
        if (parts.put(path, update) != null) failOffice("ambiguous_relation")
    }
}

internal open class Target(private val values: JsonObject) {
    protected fun invalid(): Nothing = failOffice("invalid_changes")
    protected fun string(name: String): String? {
        val value = values[name] ?: return null
        return (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
    }
    private fun number(name: String): JsonPrimitive? {
        val value = values[name] ?: return null
        return (value as? JsonPrimitive)?.takeIf { !it.isString } ?: invalid()
    }
    protected fun measure(name: String, min: Double, max: Double): Double? {
        val value = number(name) ?: return null
        return value.doubleOrNull?.takeIf { it in min..max } ?: invalid()
    }

    val id = string("id")?.takeIf { it.length in 1..32 } ?: invalid()
    val page = number("page")?.intOrNull?.takeIf { it >= 1 } ?: invalid()
    val expected = string("expected") ?: invalid()
    val text = string("text")
    init {
        if (expected.length > 32768) invalid()
        if (text != null && (text.length > 32768 || !Charsets.UTF_8.newEncoder().canEncode(text) ||
                text.any { it < ' ' && it != '\n' && it != '\t' || it == '\ufffe' || it == '\uffff' })) invalid()
    }
}

internal class ItemEdit(values: JsonObject) : Target(values) {
    val replacement = text ?: invalid()
    init { if (values.size != 4) invalid() }
}

internal class ShapeEdit(values: JsonObject) : Target(values) {
    val color = string("color")?.let { if (!rgb.matches(it)) invalid() else it.drop(1).uppercase(Locale.ROOT) }
    val size = measure("fontSize", 1.0, 4000.0)?.let { (it * 100).roundToInt() }
    val x = measure("x", -100000.0, 100000.0)?.let { (it * EMU_PER_POINT).roundToLong() }
    val y = measure("y", -100000.0, 100000.0)?.let { (it * EMU_PER_POINT).roundToLong() }
    val width = measure("width", 0.0001, 100000.0)?.let { (it * EMU_PER_POINT).roundToLong() }
    val height = measure("height", 0.0001, 100000.0)?.let { (it * EMU_PER_POINT).roundToLong() }
    val moves = x != null || y != null || width != null || height != null

    init {
        if (values.keys.any { it !in fields } || values.size < 4 || id.length > 10 || id.any { it !in '0'..'9' }) invalid()
        if (text != null && text.count { it == '\n' } != expected.count { it == '\n' }) failOffice("line_structure")
    }
}
