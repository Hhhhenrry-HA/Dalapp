package com.henry.dalapp.feature.chat

import android.content.Context
import android.net.Uri
import android.util.Log
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.AssistantPersona
import com.henry.dalapp.storage.ChatPresentationStore
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.readPersona
import com.henry.dalapp.storage.readPortrait
import com.henry.dalapp.storage.replacePersona
import com.henry.dalapp.storage.validPhoneAssistantId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Display labels never route a read or write. [sshId] identifies a saved device entry, not a credential. */
internal data class FriendPhotoTarget(
    val id: String,
    val name: String,
    val deviceLabel: String,
    val sshId: String? = null,
) {
    val hosted get() = HostedId.parse(id)
}

internal fun HostDevice.friendPhotoTarget(owner: HostedId) = assistants.singleOrNull {
    paired && serverId == owner.server && it.id == owner.assistant
}?.let { FriendPhotoTarget(owner.key, it.name, name, sshId) }

internal class FriendPhotoStorage(
    private val context: Context,
    private val repository: DalappRepository?,
    private val fleet: HostFleet?,
    private val isEligible: (FriendPhotoTarget) -> Boolean,
) {
    private fun checkTarget(target: FriendPhotoTarget) {
        check(isEligible(target))
        val owner = target.hosted
        if (owner == null) {
            check(target.sshId == null && validPhoneAssistantId(target.id))
        } else {
            val device = checkNotNull(fleet).devices.value.values.single { it.paired && it.serverId == owner.server }
            check(device.friendPhotoTarget(owner) == target)
        }
    }

    suspend fun persona(target: FriendPhotoTarget): AssistantPersona {
        checkTarget(target)
        val owner = target.hosted
        val persona = if (owner == null) checkNotNull(repository).observePersona(target.id).first()
            else checkNotNull(fleet).readPersona(owner)
        checkTarget(target)
        check(persona.name == target.name)
        return persona
    }

    suspend fun readPortrait(target: FriendPhotoTarget, ref: PortraitRef): ByteArray {
        checkTarget(target)
        val owner = target.hosted
        val bytes = if (owner == null) checkNotNull(repository).readPortrait(target.id, ref)
            else checkNotNull(fleet).readPortrait(owner, ref)
        checkTarget(target)
        return bytes
    }

    suspend fun changePortrait(
        target: FriendPhotoTarget,
        expected: AssistantPersona,
        refs: List<PortraitRef>,
        bytes: Map<String, ByteArray>,
    ): Boolean {
        check(expected.name == target.name)
        checkTarget(target)
        val replacement = expected.copy(expression = expected.expression.copy(portraits = refs))
        val owner = target.hosted
        return if (owner == null) checkNotNull(repository).replacePersona(target.id, expected, replacement, bytes)
            else checkNotNull(fleet).replacePersona(owner, expected, replacement, bytes) != null
    }

    suspend fun changeAvatar(target: FriendPhotoTarget, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val source = File.createTempFile("chat-photo-", ".jpg", context.cacheDir)
        try {
            source.writeBytes(bytes)
            checkTarget(target)
            if (target.hosted == null) check(checkNotNull(repository).observePersona(target.id).first().name == target.name)
            ChatPresentationStore.get(context).setAvatar(target.id, Uri.fromFile(source))
        } finally {
            try {
                if (!source.delete() && source.exists()) throw IOException("Could not remove temporary image")
            } catch (failure: IOException) {
                Log.w("FriendPhotoStorage", "Image cache cleanup failed", failure)
            }
        }
    }
}

/** Keep the original order unless making the new image primary; replacing slot one preserves its role. */
internal fun revisedPortraits(
    original: List<PortraitRef>,
    source: PortraitRef,
    replaceId: String?,
    makePrimary: Boolean,
): List<PortraitRef>? {
    val next = original.toMutableList()
    val existing = next.indexOfFirst { it.id == source.id }
    if (existing < 0) {
        if (next.size < FriendExpression.MAX_PORTRAITS) {
            next.add(source)
        } else {
            val replaced = next.indexOfFirst { it.id == replaceId }
            if (replaced < 0) return null
            next[replaced] = source
        }
    }
    if (makePrimary) {
        next.removeAll { it.id == source.id }
        next.add(0, source)
    }
    return next
}
