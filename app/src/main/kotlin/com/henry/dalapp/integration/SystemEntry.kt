package com.henry.dalapp.integration

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import com.henry.dalapp.MainActivity
import com.henry.dalapp.R
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.feature.chat.SystemDestination
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.validPhoneAssistantId
import java.util.UUID

internal data class SystemTarget(
    val id: String, val name: String, val device: String,
    val destination: SystemDestination = SystemDestination.of(id),
    val sameName: Boolean = false,
    private val marker: String? = null,
) {
    val displayName get() = marker?.let { "$name · $it" } ?: name
    // Launchers may truncate the end and never show a device subtitle.
    val launcherName get() = if (sameName) "${marker ?: device} · $name" else name
    fun chatTitle(context: Context): String = if (sameName || destination == SystemDestination.HOST)
        context.getString(R.string.inbox_search_target_label, displayName, device) else displayName
    val files get() = destination.acceptsFiles
    val phone get() = destination == SystemDestination.PHONE
    fun supports(action: String) = destination.supports(action)
}

internal fun systemTargets(phone: List<ConversationSummary>, hosts: Collection<HostDevice>, groups: List<GroupThread>) = buildList {
    for (item in phone) if (item.isAssistant && validPhoneAssistantId(item.id)) {
        add(SystemTarget(item.id, item.title, "手机"))
    }
    for (item in groups) add(SystemTarget(com.henry.dalapp.agent.groupConversation(item.id), item.profile.title, "群聊"))
    for (host in hosts.filter { it.paired && it.serverId.isNotBlank() }) for (item in host.assistants) {
        add(SystemTarget(HostedId(host.serverId, item.id).key, item.name, host.name))
    }
}.withTargetLabels()

/** Label the full roster before filtering, prioritising a share hint or applying launcher quotas. */
internal fun List<SystemTarget>.withTargetLabels(): List<SystemTarget> {
    val roster = distinctBy { it.id }
    val counts = roster.groupingBy { it.name }.eachCount()
    val peers = roster.groupBy({ it.name to it.device }, { it.id })
    return roster.map { item ->
        val marker = com.henry.dalapp.agent.identityMarker(item.id, peers.getValue(item.name to item.device))
        item.copy(sameName = counts.getValue(item.name) > 1, marker = marker)
    }
}

internal const val SYSTEM_DRAFT_TEXT_LIMIT = 100_000
private const val ENTRY = "com.henry.dalapp.SYSTEM_ENTRY"
private const val TARGET = "target"
private const val MODE = "mode"

internal fun systemIntent(context: Context, target: String? = null, action: String = "compose"): Intent =
    Intent(context, MainActivity::class.java).setAction(ENTRY).putExtra(TARGET, target).putExtra(MODE, action)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

internal data class Incoming(
    val text: String, val files: List<Uri>, val target: String?, val mode: String = "compose",
    val id: String = UUID.randomUUID().toString(),
) {
    val navigationOnly get() = mode == "compose" && text.isEmpty() && files.isEmpty()
    fun accepts(item: SystemTarget) = item.destination.supports(mode, files.isNotEmpty())
}

/** Exported intents can only navigate or offer a draft. No send, implicit clipboard read or persistent grant. */
@Suppress("DEPRECATION")
internal fun readIncoming(context: Context, intent: Intent): Incoming? {
    val action = intent.action
    if (action !in setOf(ENTRY, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_VIEW)) return null
    val text = if (action == Intent.ACTION_VIEW) "" else intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
    require(text.length <= SYSTEM_DRAFT_TEXT_LIMIT)
    if (action == ENTRY) {
        val mode = intent.getStringExtra(MODE) ?: "compose"
        require(mode in setOf("compose", "choose", "camera", "voice"))
        return Incoming(text, emptyList(), intent.getStringExtra(TARGET), mode)
    }
    val files = linkedSetOf<Uri>()
    var body = text
    if (action == Intent.ACTION_VIEW) files += requireNotNull(intent.data)
    else {
        when (val stream = intent.extras?.get(Intent.EXTRA_STREAM)) {
            null -> Unit
            is Uri -> files += stream
            is List<*> -> {
                require(stream.size <= 10)
                stream.forEach { files += requireNotNull(it as? Uri) }
            }
            else -> throw IllegalArgumentException()
        }
        intent.clipData?.let { clip ->
            require(clip.itemCount <= 10)
            val texts = mutableListOf<String>()
            for (index in 0 until clip.itemCount) {
                val item = clip.getItemAt(index)
                item.uri?.let { files += it }
                if (text.isEmpty()) item.text?.let { texts += it.toString() }
            }
            if (body.isEmpty()) body = texts.joinToString("\n")
        }
    }
    require(body.length <= SYSTEM_DRAFT_TEXT_LIMIT && (body.isNotBlank() || files.isNotEmpty()) && files.size <= 10)
    requireReadable(context, files)
    val target = if (action != Intent.ACTION_VIEW && isDirectShareEnabled(context))
        directShareTarget(intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID)) else null
    return Incoming(body, files.toList(), target)
}

internal fun requireReadable(context: Context, files: Collection<Uri>) {
    for (uri in files) {
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank() && '@' !in uri.authority.orEmpty())
        require(uri.authority !in setOf("${context.packageName}.fileprovider", "${context.packageName}.workspace.documents"))
        require(context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
    }
}
