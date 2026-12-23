package com.henry.dalapp.env.office

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.w3c.dom.Element
import java.security.MessageDigest

internal class ChartPreview(val digest: String, val series: JsonArray?)

/** A digest covers the entire native chart part. Samples describe literal or cached points only;
 * the data source can be stale, external, or absent. Do not resolve links or open embedded files. */
internal fun chartPreview(bytes: ByteArray, sample: Boolean): ChartPreview {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    }
    if (!sample) return ChartPreview(digest, null)
    val root = parseXml(bytes).root(C, "chartSpace")
    val series = root.getElementsByTagNameNS(C, "ser")
    val sampleValues = buildJsonArray {
        for (i in 0 until minOf(8, series.length)) {
            val item = series.item(i) as Element
            val title = item.one(C, "tx")
            val name = title?.one(C, "v")?.textContent ?: title?.one(C, "strRef")?.one(C, "strCache")
                ?.all(C, "pt")?.firstOrNull()?.one(C, "v")?.textContent
            val source = item.one(C, "val") ?: item.one(C, "yVal")
            val cache = source?.one(C, "numLit") ?: source?.one(C, "numRef")?.one(C, "numCache")
            val points = cache?.all(C, "pt").orEmpty()
            add(buildJsonObject {
                if (name != null) put("name", name.prefix(128))
                val count = cache?.one(C, "ptCount")?.getAttribute("val")?.toIntOrNull() ?: points.size
                put("pointCount", count)
                val values = points.take(12).map { it.one(C, "v")?.textContent.orEmpty() }
                put("values", JsonArray(values.map { JsonPrimitive(it.prefix(64)) }))
                put("partial", cache == null || points.size != count || points.size > 12 || values.any { it.length > 64 })
            })
        }
    }
    return ChartPreview(digest, sampleValues)
}

private fun String.prefix(limit: Int): String =
    if (length > limit && this[limit].isLowSurrogate()) take(limit - 1) else take(limit)
