package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

internal const val NOVEL_PORTRAIT_MAX_BYTES = 10 * 1024 * 1024
internal const val NOVEL_PORTRAIT_PART = "director_ref_0"
const val NOVEL_PORTRAIT_READ_ERROR = "角色主图读取或转换失败，请换用可打开的 PNG 或 JPEG 图片。"

/** Android and the JVM host decode pixels with their native image APIs. Geometry is shared. */
fun interface NovelPortraitRenderer {
    fun render(bytes: ByteArray, layout: (Int, Int) -> NovelPortraitLayout): ByteArray
}

data class NovelPortraitLayout(
    val width: Int,
    val height: Int,
    val drawWidth: Int,
    val drawHeight: Int,
) {
    val x: Int get() = (width - drawWidth) / 2
    val y: Int get() = (height - drawHeight) / 2

    /** Decode near the target canvas size rather than allocating the original full-size image. */
    fun sourceSampleSize(sourceWidth: Int, sourceHeight: Int): Int {
        val limit = maxOf(width, height)
        val longest = maxOf(sourceWidth, sourceHeight)
        var sample = 1
        while (longest / sample > 2 * limit) sample *= 2
        return sample
    }
}

private val legacyCanvases = listOf(1024 to 1536, 1472 to 1472, 1536 to 1024)
// Upstream V5 precise-reference buckets: 64px blocks, up to 256 blocks per image.
private val v5Canvases = buildList {
    for (blocks in 64 downTo 17) add((256 / blocks * 64) to (blocks * 64))
    add(1024 to 1024)
    for (blocks in 17..64) add((blocks * 64) to (256 / blocks * 64))
}

internal fun novelPortraitLayout(w: Int, h: Int, v5: Boolean): NovelPortraitLayout {
    require(w > 0 && h > 0)
    val sourceRatio = ln(w.toDouble() / h)
    val (width, height) = (if (v5) v5Canvases else legacyCanvases).minBy { (cw, ch) -> abs(ln(cw.toDouble() / ch) - sourceRatio) }
    val scale = minOf(width.toDouble() / w, height.toDouble() / h)
    return NovelPortraitLayout(width, height, (w * scale).roundToInt().coerceIn(1, width), (h * scale).roundToInt().coerceIn(1, height))
}

internal fun novelPortraitParameters(data: String): JsonObject = buildJsonObject {
    put("director_reference_images_cached", buildJsonArray {
        add(buildJsonObject {
            put("cache_secret_key", JsonPrimitive(UUID.randomUUID().toString()))
            put("data", JsonPrimitive(data))
        })
    })
    put("director_reference_descriptions", buildJsonArray {
        add(buildJsonObject {
            put("caption", buildJsonObject {
                put("base_caption", JsonPrimitive("character"))
                put("char_captions", buildJsonArray {})
            })
            put("legacy_uc", JsonPrimitive(false))
        })
    })
    put("director_reference_information_extracted", buildJsonArray { add(JsonPrimitive(1)) })
    put("director_reference_strength_values", buildJsonArray { add(JsonPrimitive(1)) })
    put("director_reference_secondary_strength_values", buildJsonArray { add(JsonPrimitive(0)) })
}
