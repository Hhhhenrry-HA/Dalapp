package com.henry.dalapp.host

import com.henry.dalapp.agent.ExpressionApproval
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.agent.PortraitSubject
import com.henry.dalapp.agent.SELF_SUBJECT
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

// Five 512 KiB portraits in Base64 plus the text and approval envelope fit the 4 MiB RPC request.
const val MAX_CROSS_HOST_GUESTS = 5

/** The phone sends only an approved guest's description and optional primary portrait in the approval frame. */
@Serializable
data class HostGuestPortrait(
    val memberId: String,
    val appearance: String,
    val photo: HostGuestPhoto? = null,
) {
    override fun toString() = "HostGuestPortrait"

    fun subject(member: GroupMember): PortraitSubject? {
        if (memberId != member.id || !FriendExpression.validAppearance(appearance)) return null
        val ref = if (photo == null) emptyList() else listOf(photo.attachment() ?: return null)
        return PortraitSubject(member.name, appearance, ref)
    }

    companion object {
        fun from(member: GroupMember, subject: PortraitSubject): HostGuestPortrait {
            require(subject.name == member.name && FriendExpression.validAppearance(subject.appearance) && subject.references.size <= 1)
            val photo = subject.references.singleOrNull()?.let {
                val bytes = requireNotNull(it.contentSource?.invoke())
                HostGuestPhoto(PortraitRef.from(bytes), Base64.getEncoder().encodeToString(bytes))
            }
            return HostGuestPortrait(member.id, subject.appearance, photo)
        }
    }
}

@Serializable
data class HostGuestPhoto(val ref: PortraitRef, val data: String) {
    override fun toString() = "HostGuestPhoto"

    internal fun attachment(): com.henry.dalapp.agent.MessageAttachment? {
        if (!ref.valid() || data.length != (ref.sizeBytes.toInt() + 2) / 3 * 4) return null
        val bytes = try { Base64.getDecoder().decode(data) } catch (_: IllegalArgumentException) { return null }
        return if (ref.matches(bytes)) ref.attachment(bytes) else null
    }
}

fun crossHostGuests(speaker: HostedId, subjects: List<String>): List<String> = subjects.filter {
    it != SELF_SUBJECT && it != speaker.key && HostedId.parse(it)?.server != speaker.server
}

/** Use the prepared scene, never raw tool arguments. Resolve names on each side from the authorized roster. */
fun preparedGroupSubjects(preview: JsonObject, speaker: HostedId, roster: List<GroupMember>): List<GroupMember>? {
    val approval = ExpressionApproval.review(preview, roster, speaker.key) ?: return null
    val members = roster.associateBy(GroupMember::id)
    return approval.subjects.filter { it != SELF_SUBJECT }.map(members::getValue)
}
