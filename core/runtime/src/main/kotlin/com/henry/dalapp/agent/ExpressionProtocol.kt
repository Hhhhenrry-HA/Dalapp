package com.henry.dalapp.agent

import com.henry.dalapp.speech.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

const val SEND_EXPRESSION = "send_reply"
const val SELF_SUBJECT = "self"
private const val MAX_REPLY_CHARS = 24 * 1024

/** A snapshot of the actual recipients and paid operations. Never embed secrets, image bytes or private paths. */
@Serializable
data class ExpressionApproval(
    val image: ImageGenProvider? = null,
    val speech: TtsProvider? = null,
    val mentions: List<String> = emptyList(),
    val descriptionOnly: Boolean = false,
    val imageHost: String = "",
    val speechHost: String = "",
    val selfReferences: Int = 0,
    val parts: List<ExpressionPart>,
) {
    val subjects get() = parts.singleOrNull { it.type == ExpressionPart.IMAGE }?.subjects.orEmpty()
    val surcharge get() = image.chargesForPortrait(selfReferences)

    companion object {
        /** UI and both ends of a guest transfer must review the same complete, unambiguous scene. */
        fun review(preview: JsonObject?, roster: List<GroupMember>, speakerId: String?): ExpressionApproval? {
            val value = try { Json.decodeFromJsonElement<ExpressionApproval>(preview ?: return null) }
                catch (_: IllegalArgumentException) { return null }
            val members = roster.map { it.id }.toSet()
            if (members.size != roster.size || SELF_SUBJECT in members) return null
            if (speakerId == null && roster.isNotEmpty() || speakerId != null && speakerId !in members) return null
            val peers = members.filter { it != speakerId }
            with(value) {
                if (!parts.validReplyShape() || mentions.distinct() != mentions || mentions.any { it !in peers } ||
                    subjects.any { it != SELF_SUBJECT && it !in peers }) return null
                if ((image != null) != parts.any { it.type == ExpressionPart.IMAGE } ||
                    (speech != null) != parts.any { it.type == ExpressionPart.VOICE }) return null
                fun String.validHost() = isNotBlank() && none { it.isWhitespace() || it.isISOControl() || it in "/@?#" }
                if (image != null && (image == ImageGenProvider.NONE || !imageHost.validHost()) ||
                    speech != null && (speech !in setOf(TtsProvider.OPENAI, TtsProvider.FISH_AUDIO) || !speechHost.validHost())) return null
                if (selfReferences !in 0..FriendExpression.MAX_PORTRAITS || selfReferences > 0 && SELF_SUBJECT !in subjects ||
                    subjects.size > 1 && selfReferences > 1 || descriptionOnly && (subjects != listOf(SELF_SUBJECT) || selfReferences != 0) ||
                    surcharge && (selfReferences != 1 || subjects.size != 1)) return null
            }
            return value
        }
    }
}

@Serializable
data class ExpressionPart(
    val type: String, val text: String, val subjects: List<String> = emptyList(),
    val speed: Double? = null, val instructions: String? = null,
) {
    companion object {
        const val TEXT = "text"
        const val IMAGE = "image"
        const val VOICE = "voice"
    }
}

private fun List<ExpressionPart>.validReplyShape(): Boolean {
    if (size !in 1..ReplyLayout.MAX_PARTS || any { it.text.isBlank() || it.text.length > MAX_REPLY_CHARS } ||
        sumOf { it.text.length } > MAX_REPLY_CHARS) return false
    var image = false
    var voice = false
    for (part in this) {
        if (part.type != ExpressionPart.VOICE && (part.speed != null || part.instructions != null) ||
            part.type != ExpressionPart.IMAGE && part.subjects.isNotEmpty()) return false
        when (part.type) {
            ExpressionPart.TEXT -> Unit
            ExpressionPart.IMAGE -> {
                if (image || part.subjects.distinct() != part.subjects) return false
                image = true
            }
            ExpressionPart.VOICE -> {
                if (voice || part.text.trim().length > MAX_VOICE_TEXT_CHARS ||
                    (part.instructions?.length ?: 0) > MAX_VOICE_INSTRUCTIONS_CHARS) return false
                voice = true
            }
            else -> return false
        }
    }
    return image || voice
}

internal data class ExpressionPlan(val parts: List<ExpressionPart>, val publication: GroupOutput?) {
    val picture = parts.singleOrNull { it.type == ExpressionPart.IMAGE }
    val voice = parts.singleOrNull { it.type == ExpressionPart.VOICE }
}

/** The normal, optional delivery and group routes all advertise the same ordered content. */
internal class ExpressionProtocol(
    private val image: ImageGenConfig?, private val speech: TtsConfig?,
    private val group: GroupTurn?, private val peers: List<String>, private val original: ToolDefinition?,
) {
    private val types = buildList {
        add(ExpressionPart.TEXT)
        if (image != null) add(ExpressionPart.IMAGE)
        if (speech != null) add(ExpressionPart.VOICE)
    }
    private val fields = buildJsonObject {
        putJsonObject("type") { put("type", "string"); putJsonArray("enum") { types.forEach { add(it) } } }
        putJsonObject("text") {
            put("type", "string")
            put("description", listOfNotNull("Markdown for a written part.",
                image?.let { "For an image, describe the scene, action and framing." },
                speech?.let { "For voice, the spoken words only (up to $MAX_VOICE_TEXT_CHARS characters). The listener can open the transcript." }
            ).joinToString(" "))
        }
        if (image != null) putJsonObject("subjects") {
            put("type", "array")
            put("description", "People visible in the image, in scene order. Use $SELF_SUBJECT for yourself" +
                (if (peers.isEmpty()) "" else " and member IDs for others, subject to approval") +
                ". The app adds their appearance. Omit for scenes without these people.")
            if (peers.isNotEmpty()) put("maxItems", image.portraitLimit)
            putJsonObject("items") { put("type", "string"); putJsonArray("enum") { add(SELF_SUBJECT); peers.forEach { add(it) } } }
        }
        speech?.voiceSpeedRange?.let { limits -> putJsonObject("speed") {
            put("type", "number"); put("minimum", limits.start); put("maximum", limits.endInclusive)
            put("description", "Speaking rate multiplier. Defaults to 1.")
        } }
        if (speech?.canChangeInstructions == true) putJsonObject("instructions") {
            put("type", "string"); put("maxLength", MAX_VOICE_INSTRUCTIONS_CHARS)
            put("description", "Voice direction, such as tone or emotion. Plain words, not spoken.")
        }
    }
    private val base = original?.parametersSchema?.get("properties") as? JsonObject
    val definition = ToolDefinition(original?.name ?: SEND_EXPRESSION, buildString {
        append("Send the final reply as a single call after other work is complete. ")
        append("Use parts when ${listOfNotNull(image?.let { "sharing a picture" }, speech?.let { "speaking in your own voice" }).joinToString(" or ")} fits the conversation. ")
        append("The app delivers the parts in order and ends the turn. Each medium can occur once, with written text anywhere. ")
        when {
            original?.name == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL -> append("For a written reply use body. For a media reply use parts instead.")
            group != null -> append("For a written question to other members use text and mentions. With parts, mentions are optional.")
            else -> append("For a written reply, answer directly.")
        }
    }, buildJsonObject {
        put("type", "object"); put("additionalProperties", false)
        putJsonObject("properties") {
            base?.forEach { (key, value) -> put(key, value) }
            putJsonObject("parts") {
                put("type", "array"); put("minItems", 1); put("maxItems", ReplyLayout.MAX_PARTS)
                put("description", "Complete reply including media. Combined text limit: $MAX_REPLY_CHARS characters.")
                putJsonObject("items") {
                    put("type", "object"); put("additionalProperties", false); put("properties", fields)
                    putJsonArray("required") { add("type"); add("text") }
                }
            }
        }
        if (original == null) putJsonArray("required") { add("parts") }
    }, readOnly = false)

    fun handles(args: JsonObject) = original == null || "parts" in args

    fun parse(args: JsonObject): ExpressionPlan? {
        if (args.keys.any { it != "parts" && !(group != null && it in setOf("mentions", "replyTo")) }) return null
        val publication = group?.let { it.expressionTarget(args) ?: return null }
        val list = args["parts"] as? JsonArray ?: return null
        if (list.size !in 1..ReplyLayout.MAX_PARTS) return null
        val parts = list.map { item ->
            val row = item as? JsonObject ?: return null
            if (row.keys.any { it !in fields } || row.values.any { it == JsonNull }) return null
            fun JsonElement?.string() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
            val type = row["type"].string()?.takeIf { it in types } ?: return null
            val text = row["text"].string()?.takeIf { it.isNotBlank() && it.length <= MAX_REPLY_CHARS } ?: return null
            if (type != ExpressionPart.IMAGE && "subjects" in row ||
                type != ExpressionPart.VOICE && ("speed" in row || "instructions" in row)) return null
            val subjects = if ("subjects" !in row) emptyList() else (row["subjects"] as? JsonArray ?: return null).map {
                it.string()?.takeIf { id -> id == SELF_SUBJECT || id in peers } ?: return null
            }
            if (subjects.distinct().size != subjects.size) return null
            val speed = row["speed"]?.let { (it as? JsonPrimitive)?.takeUnless { n -> n.isString }?.doubleOrNull ?: return null }
            val instructions = row["instructions"]?.let { it.string() ?: return null }
            if (type == ExpressionPart.VOICE) try {
                validateVoice(speech ?: return null, text, null, speed, instructions, "mp3")
            } catch (_: SpeechException) { return null }
            ExpressionPart(type, text, subjects, speed, instructions)
        }
        return if (parts.validReplyShape()) ExpressionPlan(parts, publication) else null
    }
}
