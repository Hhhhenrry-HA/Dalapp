package com.henry.dalapp.agent

import com.henry.dalapp.speech.TtsConfig
import kotlinx.coroutines.*
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** A single capability check for local chat, previews and outbound sharing grants. */
fun canDraw(config: ImageGenConfig): Boolean {
    if (config.provider == ImageGenProvider.NONE) return false
    val base = try { config.imageApiBase() } catch (_: IllegalArgumentException) { return false }
    return when (config.provider) {
        ImageGenProvider.COMFLY -> config.comflyWorkflowJson.isNotBlank()
        ImageGenProvider.OPENAI -> config.apiKey.isNotBlank() ||
            base.host.trimEnd('.') != ImageGenConfig(provider = ImageGenProvider.OPENAI).imageApiBase().host
        else -> config.apiKey.isNotBlank()
    }
}

class ExpressionProblem(val detail: String) : Exception(detail) {
    companion object {
        const val DECLINED = "已取消这次发送，没有请求绘图或语音服务。"
        const val CHANGED = "好友设定或服务已更改，请核对后再发送。"
        const val PORTRAIT = "未能读取这次出镜的好友资料，请检查参考图和设备连接。"
        const val LIMIT = "当前绘图服务无法使用这组参考图。请调整出镜人数或更换绘图服务。"
        const val FAILED = "没有收到成品。服务可能已计费，请核对后再决定是否重试。"
    }
}

/** One paid part. Preparing references or waiting for a dispatcher has not sent a request. */
internal class MediaDispatch(private val started: () -> Unit = {}) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<MediaDispatch>
    @Volatile var submitted = false
        private set
    fun submit() {
        submitted = true
        started()
    }
}

/** One-shot access to guest inputs provided by the approving device. */
interface GuestPortraits {
    suspend fun readGuest(member: GroupMember): PortraitSubject
}

/** Hosts bind only the current speaker's services. Peer input is resolved only after a separate explicit approval. */
class ExpressionServices(
    val image: ImageGenConfig?, val tts: TtsConfig?,
    val draw: suspend (ImageGenRequest) -> MessageAttachment,
    val speak: suspend (TtsConfig, ExpressionPart) -> MessageAttachment,
    val current: suspend (image: Boolean, speech: Boolean) -> Boolean,
    val portrait: suspend (PortraitRef) -> ByteArray,
    val guest: suspend (GroupMember) -> PortraitSubject,
)

/** Hosts supply only ownership and storage. Both use the same media clients and output bounds. */
fun chatMedia(
    image: ImageGenConfig?, tts: TtsConfig?, client: ImageGenClient,
    saveVoice: (String, String, ByteArray, String) -> MessageAttachment,
    current: suspend (image: Boolean, speech: Boolean) -> Boolean,
    portrait: suspend (PortraitRef) -> ByteArray,
    guest: suspend (GroupMember) -> PortraitSubject,
) = ExpressionServices(image, tts,
    draw = { request -> client.generate(checkNotNull(image), request).attachments.single() },
    speak = { voice, part ->
        SpeechTool(voice, { voice }, saveVoice).synthesize(part.text.trim(), null, part.speed, part.instructions, "mp3")
    }, current, portrait, guest)

suspend fun FriendExpression.asGuest(name: String, bytes: suspend (PortraitRef) -> ByteArray): PortraitSubject {
    if (images == MediaPermission.DENY) throw ExpressionProblem(ExpressionProblem.PORTRAIT)
    return PortraitSubject(name, appearance, portraits.take(1).map { it.attachment(bytes(it)) })
}

fun ToolRegistry.enableExpression(profile: ResidentProfile, services: ExpressionServices, interactive: Boolean = true) {
    val settings = profile.expression
    constrainMediaTool(IMAGE_GENERATE_TOOL_NAME, settings.images) { services.current(true, false) }
    constrainMediaTool(GENERATE_SPEECH_TOOL, settings.speech) { services.current(false, true) }
    if (!interactive) return
    val image = services.image?.takeIf { settings.images != MediaPermission.DENY && canDraw(it) }
    val speech = services.tts?.let(settings::resolveSpeech)?.takeIf { settings.speech != MediaPermission.DENY && it.canGenerateVoice }
    if (image == null && speech == null) return
    val original = if (group == null) find(DeliverResponseProtocol.DELIVER_RESPONSE_TOOL) else checkNotNull(find(group.replyToolName))
    val peers = if (group?.addressedByOwner == true && image != null && image.portraitLimit > 1) {
        group.input.thread.profile.members.filter { it.id != group.input.memberId }
    } else emptyList()
    val protocol = ExpressionProtocol(image, speech, group, peers.map { it.id }, original?.definition)
    expression = ChatExpression(profile, group, services, protocol, image, speech, peers)
}

internal class ChatExpression(
    private val profile: ResidentProfile, private val group: GroupTurn?, private val services: ExpressionServices,
    val protocol: ExpressionProtocol, private val image: ImageGenConfig?, private val speech: TtsConfig?,
    private val peers: List<GroupMember>,
) {
    private val settings = profile.expression

    /** Null means the full group approval would not fit. No consent or media work has started. */
    suspend fun send(
        call: ToolCall, plan: ExpressionPlan, mode: ApprovalMode, approvals: ApprovalRequester,
        draft: (ReplyContent) -> Unit, interrupted: suspend (ReplyContent) -> Unit, effects: TurnEffects,
    ): ReplyContent? {
        val picture = plan.picture
        val voice = plan.voice
        val people = picture?.subjects.orEmpty()
        val hasPeer = people.any { it != SELF_SUBJECT }
        val hasPortrait = SELF_SUBJECT in people && settings.portraits.isNotEmpty()
        val descriptionOnly = hasPortrait && image?.portraitLimit == 0
        if (descriptionOnly && settings.appearance.isBlank()) throw ExpressionProblem(ExpressionProblem.LIMIT)
        if (hasPeer && people.size > checkNotNull(image).portraitLimit) throw ExpressionProblem(ExpressionProblem.LIMIT)
        val refs = if (!hasPortrait) emptyList() else settings.portraits.take(if (hasPeer) 1 else checkNotNull(image).singlePortraitReferenceLimit)
        val imageHost = if (picture == null) "" else try { checkNotNull(image).imageServiceHost }
            catch (_: IllegalArgumentException) { throw ExpressionProblem(ExpressionProblem.CHANGED) }
        val speechHost = if (voice == null) "" else try { com.henry.dalapp.speech.SpeechTransport.ttsEndpoint(checkNotNull(speech)).host }
            catch (_: com.henry.dalapp.speech.SpeechException) { throw ExpressionProblem(ExpressionProblem.CHANGED) }
        val mentions = plan.publication?.mentions.orEmpty()
        val preview = ExpressionApproval(image?.provider.takeIf { picture != null }, speech?.provider.takeIf { voice != null },
            mentions, descriptionOnly, imageHost, speechHost, refs.size, plan.parts)
        if (hasPeer || preview.surcharge || descriptionOnly || picture != null && settings.images.needsApproval(mode) ||
            voice != null && settings.speech.needsApproval(mode) || mentions.isNotEmpty() && mode == ApprovalMode.ASK) {
            val approvalCall = call.copy(name = SEND_EXPRESSION, argumentsJson = "{}")
            val payload = AgentJson.encodeToJsonElement(preview).jsonObject
            if (group != null && !ApprovalLimits.fits(approvalCall, payload.toString())) return null
            val confirmed = approvals.requestPreparedApproval(approvalCall, protocol.definition, payload)
            if (!confirmed) throw ExpressionProblem(ExpressionProblem.DECLINED)
        }
        suspend fun verify() {
            currentCoroutineContext().ensureActive()
            if (!services.current(picture != null, voice != null)) throw ExpressionProblem(ExpressionProblem.CHANGED)
            currentCoroutineContext().ensureActive()
        }
        verify()
        val request = picture?.let { part ->
            val config = checkNotNull(image)
            val subjects = try {
                people.mapIndexed { index, key ->
                    currentCoroutineContext().ensureActive()
                    val subject = if (key == SELF_SUBJECT) {
                        PortraitSubject(profile.name, settings.appearance, refs.map { it.attachment(services.portrait(it)) })
                    } else services.guest(peers.single { it.id == key })
                    // The provider only needs scene order; never send device names or roster IDs.
                    if (people.size == 1) subject else subject.copy(name = "${index + 1}. ${subject.name}")
                }
            } catch (e: CancellationException) { throw e }
              catch (e: ExpressionProblem) { throw e }
              catch (_: Exception) { throw ExpressionProblem(ExpressionProblem.PORTRAIT) }
            try {
                ImageGenRequest(prompt = part.text, maxImages = 1).withPortraits(config, subjects)
            } catch (_: IllegalArgumentException) { throw ExpressionProblem(ExpressionProblem.LIMIT) }
        }
        if (people.isNotEmpty()) verify()
        draft(plan.compose(pending = true))
        val files = arrayOfNulls<MessageAttachment>(plan.parts.size)
        val failures = arrayOfNulls<MediaFailure>(plan.parts.size)
        try {
            coroutineScope {
                plan.parts.mapIndexedNotNull { index, part ->
                    if (part.type == ExpressionPart.TEXT) return@mapIndexedNotNull null
                    val dispatch = MediaDispatch()
                    async(dispatch) {
                        currentCoroutineContext().ensureActive()
                        try {
                            files[index] = if (part.type == ExpressionPart.IMAGE) services.draw(checkNotNull(request))
                                else services.speak(checkNotNull(speech), part)
                        } catch (e: CancellationException) {
                            if (dispatch.submitted) effects.lost()
                            throw e
                        } catch (e: Exception) {
                            failures[index] = e.failureCategory()
                            if (failures[index] == null) effects.lost()
                        }
                    }
                }.awaitAll()
            }
            currentCoroutineContext().ensureActive()
            if (effects.unconfirmed) throw IncompleteToolWork(true)
        } catch (e: Exception) {
            // Keep completed paid results, not unsent text or a prospective group mention.
            if (files.any { it != null }) withContext(NonCancellable) { interrupted(plan.compose(files, completedOnly = true)) }
            throw e
        }
        val reply = plan.compose(files, failures)
        if (reply.files.isEmpty() && reply.text.isBlank()) {
            throw ExpressionProblem(failures.filterNotNull().firstOrNull()?.explanation ?: ExpressionProblem.FAILED)
        }
        if (group != null) group.addressed(checkNotNull(plan.publication))
        return reply
    }
}

internal data class ReplyContent(val text: String, val files: List<MessageAttachment>, val layout: ReplyLayout) {
    fun message(base: AgentMessage, pending: Boolean = false) = base.copy(content = text, attachments = files,
        toolCalls = emptyList(), providerPayloadJson = null, expression = layout, isStreaming = pending)
}

internal fun Exception.mediaToolFailure(detail: String) = ToolExecutionResult(
    if (failureCategory() == null) ToolOutcomeStatus.UNCONFIRMED else ToolOutcomeStatus.FAILED,
    kotlinx.serialization.json.buildJsonObject {
        put("ok", kotlinx.serialization.json.JsonPrimitive(false))
        put("error", kotlinx.serialization.json.JsonPrimitive(detail))
    }.toString(),
)

private fun Exception.failureCategory(): MediaFailure? {
    val code = when (this) {
        is ImageServiceFailure -> return confirmedFailure
        is com.henry.dalapp.speech.SpeechException -> {
            when (error) {
                com.henry.dalapp.speech.SpeechError.STORAGE -> return MediaFailure.STORAGE
                com.henry.dalapp.speech.SpeechError.INVALID_CREDENTIALS -> return MediaFailure.AUTHORIZATION
                com.henry.dalapp.speech.SpeechError.NOT_CONFIGURED, com.henry.dalapp.speech.SpeechError.INVALID_ENDPOINT,
                com.henry.dalapp.speech.SpeechError.INVALID_ARGUMENTS -> return MediaFailure.REJECTED
                else -> Unit
            }
            httpStatus
        }
        else -> null
    }
    return mediaHttpFailureCategory(code)
}

/** Build a single layout from the model order, not coroutine completion order. Drafts have no playable files. */
private fun ExpressionPlan.compose(
    files: Array<MessageAttachment?>? = null, failures: Array<MediaFailure?>? = null,
    pending: Boolean = false, completedOnly: Boolean = false,
): ReplyContent {
    val text = StringBuilder()
    val order = buildList {
        for ((index, part) in parts.withIndex()) {
            val available = files?.get(index) != null
            if (completedOnly && !available) continue
            val kind = when (part.type) {
                ExpressionPart.TEXT -> ReplyKind.TEXT
                ExpressionPart.VOICE -> if (available || pending) ReplyKind.VOICE else ReplyKind.VOICE_FAILED
                else -> if (available || pending) ReplyKind.IMAGE else ReplyKind.IMAGE_FAILED
            }
            if (kind == ReplyKind.TEXT || kind == ReplyKind.VOICE_FAILED) {
                if (text.isNotEmpty()) text.append(ReplyLayout.SEPARATOR)
                text.append(part.text)
                add(ReplyPart(kind, part.text.length, failures?.get(index)))
            } else add(ReplyPart(kind, failure = failures?.get(index)))
        }
    }
    return ReplyContent(text.toString(), files?.filterNotNull().orEmpty(), ReplyLayout(order))
}
