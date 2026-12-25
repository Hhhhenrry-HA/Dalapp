package com.henry.dalapp.agent

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

internal const val NOVEL_IMAGE_PATH = "/ai/generate-image"
internal const val NOVEL_V5_PATH = "$NOVEL_IMAGE_PATH-stream"
internal val ImageGenConfig.novelModel get() = model.trim().ifEmpty { ImageGenProvider.NOVELAI.defaultModel }
internal val ImageGenConfig.novelStream get() = novelModel in ImageGenChoices.novelV5Models
internal val ImageGenConfig.novelPath get() = if (novelStream) NOVEL_V5_PATH else NOVEL_IMAGE_PATH
private const val GENERATIONS = "/images/generations"
private const val EDITS = "/images/edits"
private const val RESPONSES = "/responses"
const val GEMINI_DEFAULT_VERSION = "/v1beta"
private const val GEMINI_OPERATION = ":generateContent"
private val googleVersion = Regex("""/v\d+(?:alpha\d*|beta\d*)?$""", RegexOption.IGNORE_CASE)

/** Only rewrite the encoded path: a proxy prefix and its query belong to every request. */
internal fun ImageGenConfig.imageApiBase(): HttpUrl {
    val url = baseUrl.trim().ifEmpty { provider.defaultBaseUrl }.toHttpUrl()
    require(url.username.isEmpty() && url.password.isEmpty())
    val path = url.encodedPath.trimEnd('/')
    val prefix = when (provider) {
        ImageGenProvider.NOVELAI -> when {
            path.endsWith(NOVEL_V5_PATH, ignoreCase = true) -> path.dropLast(NOVEL_V5_PATH.length)
            path.endsWith(NOVEL_IMAGE_PATH, ignoreCase = true) -> path.dropLast(NOVEL_IMAGE_PATH.length)
            else -> path
        }
        ImageGenProvider.OPENAI -> path.removeSuffix(GENERATIONS).removeSuffix(EDITS)
        ImageGenProvider.GPT_RESPONSES -> path.removeSuffix(RESPONSES)
        ImageGenProvider.GEMINI -> if (googleVersion.containsMatchIn(path)) path else "$path$GEMINI_DEFAULT_VERSION"
        ImageGenProvider.COMFLY -> path
        ImageGenProvider.NONE -> error("No image provider")
    }
    return url.newBuilder().encodedPath(prefix.ifEmpty { "/" }).fragment(null).build()
}

internal fun HttpUrl.imageRoute(path: String): HttpUrl =
    newBuilder().encodedPath(encodedPath.trimEnd('/') + path).build()

internal fun ImageGenConfig.generationUrl(edit: Boolean = false): HttpUrl {
    val base = imageApiBase()
    return when (provider) {
        ImageGenProvider.NOVELAI -> base.imageRoute(novelPath)
        ImageGenProvider.OPENAI -> base.imageRoute(if (edit) EDITS else GENERATIONS)
        ImageGenProvider.GPT_RESPONSES -> base.imageRoute(RESPONSES)
        ImageGenProvider.GEMINI -> base.imageRoute("/models").newBuilder()
            .addPathSegment("$imageModel$GEMINI_OPERATION").build()
        else -> error("No single generation endpoint for $provider")
    }
}

/** Only the destination host is suitable for a consent screen; the query may contain credentials. */
val ImageGenConfig.imageServiceHost: String get() = imageApiBase().host

fun ImageGenConfig.imageModelListBase(): String = imageApiBase().toString()

/** Show only the versioned operation suffix. The proxy prefix, query and model may be private. */
data class GeminiRoutePreview(val version: String) {
    val path get() = "$version/models/…$GEMINI_OPERATION"
}

fun ImageGenConfig.geminiRoutePreview(): GeminiRoutePreview? {
    if (provider != ImageGenProvider.GEMINI) return null
    return try {
        googleVersion.find(imageApiBase().encodedPath)?.value?.let(::GeminiRoutePreview)
    } catch (_: IllegalArgumentException) {
        null
    }
}
