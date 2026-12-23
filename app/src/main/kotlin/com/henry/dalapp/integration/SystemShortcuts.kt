package com.henry.dalapp.integration

import android.content.ComponentName
import android.content.Context
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.henry.dalapp.MainActivity
import com.henry.dalapp.R
import kotlinx.coroutines.flow.MutableStateFlow

private const val PREFIX = "dalapp:target:"
private val genericShortcuts = listOf(WidgetAction.Choose, WidgetAction.Camera, WidgetAction.Voice)
private fun genericId(action: WidgetAction) = "dalapp:action:${action.mode}"
private const val PREFS = "dalapp_system_shortcuts"
private const val SHARE = "direct_share"
private val changes = MutableStateFlow(0)
internal const val SHARE_TEXT = "com.henry.dalapp.integration.SHARE_TEXT"
internal const val SHARE_FILES = "com.henry.dalapp.integration.SHARE_FILES"
// Empty categories arrive at the service as null ('leave unchanged' on update).
private val homeOnly = setOf("com.henry.dalapp.integration.HOME")

internal fun directShareTarget(shortcutId: String?): String? = shortcutId
    ?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.takeIf { it.isNotBlank() }

internal fun isDirectShareEnabled(context: Context): Boolean = Build.VERSION.SDK_INT >= 29 &&
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(SHARE, false)

internal fun setDirectShareEnabled(context: Context, enabled: Boolean) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(SHARE, enabled).apply()
    changes.value += 1
}

internal fun shortcutPriority(context: Context): List<String> = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    .getString("priority_targets", null).orEmpty().split('\u0001').filter { it.isNotBlank() }

internal fun setShortcutPriority(context: Context, ids: List<String>) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        .putString("priority_targets", ids.distinct().joinToString("\u0001")).apply()
    changes.value += 1
}

@Composable
internal fun rememberShortcutPriority(): List<String> {
    val revision by changes.collectAsState()
    val context = LocalContext.current
    return remember(context, revision) { shortcutPriority(context) }
}

@Composable
internal fun rememberDirectShareEnabled(): Boolean {
    val context = LocalContext.current
    val revision by changes.collectAsState()
    return remember(context, revision) { isDirectShareEnabled(context) }
}

internal data class SystemShortcutSpec(
    val target: SystemTarget?,
    val categories: Set<String> = homeOnly,
    val action: WidgetAction = if (target == null) WidgetAction.Choose else WidgetAction.Compose,
) {
    val id: String get() = target?.let { PREFIX + it.id } ?: genericId(action)

    fun build(context: Context, rank: Int = 0): ShortcutInfo {
        val name = target?.displayName?.takeUnless { it.isBlank() } ?: context.getString(action.label)
        return ShortcutInfo.Builder(context, id)
            .setActivity(ComponentName(context, MainActivity::class.java))
            .setShortLabel(target?.launcherName?.takeUnless { it.isBlank() } ?: name)
            .setLongLabel(target?.let { context.getString(R.string.system_shortcut_target_label, name, it.device) } ?: name)
            .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(systemIntent(context, target?.id, action.mode))
            .setCategories(categories)
            .setRank(rank)
            .build()
    }
}

internal data class SystemShortcutPlan(
    val dynamic: List<SystemShortcutSpec>,
    val pinnedOnly: List<SystemShortcutSpec>,
    val removed: Set<String>,
)

private fun orderedTargets(targets: List<SystemTarget>, priorityIds: List<String>): List<SystemTarget> {
    val rank = priorityIds.withIndex().associate { it.value to it.index }
    return targets.distinctBy { it.id }.sortedWith(compareBy<SystemTarget> { rank[it.id] ?: Int.MAX_VALUE })
}

internal fun systemShortcutPlan(
    targets: List<SystemTarget>, shareEnabled: Boolean, slots: Int,
    pinnedIds: Set<String>, dynamicIds: Set<String>, priorityIds: List<String> = emptyList(),
    allowRemovals: Boolean = true, preserveServers: Set<String> = emptySet(),
): SystemShortcutPlan {
    val ordered = orderedTargets(targets, priorityIds)
    val live = ordered.associateBy { PREFIX + it.id }
    val generic = genericShortcuts.filter { action -> action == WidgetAction.Choose || ordered.any { it.supports(action.mode) } }
        .map { SystemShortcutSpec(null, action = it) }
    val sharing = if (shareEnabled) live.values.map { target ->
        SystemShortcutSpec(target, if (target.files) setOf(SHARE_TEXT, SHARE_FILES) else setOf(SHARE_TEXT))
    } else emptyList()
    // Generic actions are always reserved first; named targets fill the remaining quota by user priority.
    val dynamic = (generic + sharing).take(slots.coerceAtLeast(0))
    val selected = dynamic.mapTo(mutableSetOf()) { it.id }
    val pinnedOnly = pinnedIds.filter { it !in selected }.mapNotNull { id ->
        live[id]?.let { SystemShortcutSpec(it) }
    }
    val removed = if (allowRemovals) (pinnedIds + dynamicIds).filterTo(mutableSetOf()) { id ->
        val target = directShareTarget(id)
        val offline = target?.let { com.henry.dalapp.host.HostedId.parse(it)?.server in preserveServers } == true
        val missing = target != null && id !in live
        missing && !offline
    } else emptySet()
    return SystemShortcutPlan(dynamic, pinnedOnly, removed)
}

@Composable
internal fun SystemShortcuts(targets: List<SystemTarget>, snapshotComplete: Boolean, preserveServers: Set<String>) {
    val context = LocalContext.current.applicationContext
    val share = rememberDirectShareEnabled()
    var resume by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(context) {
        resume++
        onPauseOrDispose { }
    }
    val priority = rememberShortcutPriority()
    LaunchedEffect(context, targets, share, priority, resume, snapshotComplete, preserveServers) {
        withSystemShortcutService { if (snapshotComplete) updateWidgetTargets(context, targets, preserveServers) }
        withSystemShortcutService { reconcileShortcuts(context, targets, share, priority, snapshotComplete, preserveServers) }
    }
}

private fun ownedShortcut(id: String): Boolean = directShareTarget(id) != null || genericShortcuts.any { genericId(it) == id }

internal inline fun <T> withSystemShortcutService(block: () -> T): T? = try {
    block()
} catch (e: RuntimeException) {
    Log.w("Dalapp", "Android shortcut service unavailable (${e.javaClass.simpleName})")
    null
}

private fun reconcileShortcuts(
    context: Context, targets: List<SystemTarget>, shareEnabled: Boolean,
    priorityIds: List<String>, completeSnapshot: Boolean, preserveServers: Set<String>,
) {
    val manager = context.getSystemService(ShortcutManager::class.java) ?: return
    val activity = ComponentName(context, MainActivity::class.java)
    val dynamic = manager.dynamicShortcuts.associateBy { it.id }
    val pinned = manager.pinnedShortcuts.associateBy { it.id }
    val other = dynamic.values.count { it.activity == activity && !ownedShortcut(it.id) }
    val manifest = manager.manifestShortcuts.count { it.activity == activity }
    // Opting out is independent of roster readiness. Keep launcher pins, remove sharing metadata.
    if (!shareEnabled) {
        val names = dynamic.keys.filter { directShareTarget(it) != null }
        if (names.isNotEmpty()) manager.removeDynamicShortcuts(names)
        val pins = pinned.values.filter { directShareTarget(it.id) != null && it.categories.orEmpty() != homeOnly }
        if (pins.isNotEmpty() && !manager.updateShortcuts(pins.map {
                ShortcutInfo.Builder(context, it.id).setCategories(homeOnly).build()
            })) Log.w("Dalapp", "Pinned shortcut updates are rate limited")
    }
    if (!completeSnapshot) return
    fun preserve(id: String) = shareEnabled && com.henry.dalapp.host.HostedId.parse(directShareTarget(id))?.server in preserveServers &&
        targets.none { PREFIX + it.id == id }
    val reserved = dynamic.keys.count(::preserve)
    val plan = systemShortcutPlan(targets, shareEnabled, manager.maxShortcutCountPerActivity - manifest - other - reserved,
        pinned.keys, dynamic.keys, priorityIds, preserveServers = preserveServers)
    val removed = plan.removed.filter { id -> (pinned[id] ?: dynamic[id])?.isEnabled == true }
    if (removed.isNotEmpty()) manager.disableShortcuts(removed, context.getString(R.string.system_shortcut_target_removed))
    val keep = plan.dynamic.mapTo(mutableSetOf()) { it.id }
    val displaced = dynamic.keys.filter { id ->
        ownedShortcut(id) && id !in keep && id !in plan.removed && !preserve(id) && (shareEnabled || directShareTarget(id) == null)
    }
    if (displaced.isNotEmpty()) manager.removeDynamicShortcuts(displaced)

    val revived = (plan.dynamic + plan.pinnedOnly).map { it.id }.filter { pinned[it]?.isEnabled == false }
    if (revived.isNotEmpty()) manager.enableShortcuts(revived)

    fun changed(old: ShortcutInfo?, expected: ShortcutInfo, checkRank: Boolean) = old == null ||
        old.categories.orEmpty() != expected.categories.orEmpty() || old.shortLabel != expected.shortLabel ||
        old.longLabel != expected.longLabel || (checkRank && old.rank != expected.rank)

    val pinUpdates = plan.pinnedOnly.map { it.build(context) }.filter { changed(pinned[it.id], it, false) }
    if (pinUpdates.isNotEmpty() && !manager.updateShortcuts(pinUpdates)) {
        Log.w("Dalapp", "Pinned shortcut updates are rate limited")
    }
    val publications = plan.dynamic.mapIndexed { rank, spec -> spec.build(context, rank) }
        .filter { changed(dynamic[it.id], it, true) }
    if (publications.isNotEmpty() && !manager.addDynamicShortcuts(publications)) {
        Log.w("Dalapp", "Dynamic shortcut updates are rate limited")
    }
}
