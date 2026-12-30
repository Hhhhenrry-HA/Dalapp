package com.henry.dalapp.integration

import android.content.*
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import android.widget.Toast
import com.henry.dalapp.MainActivity
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.screens.InboxRow
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal const val SHARE_PREFIX = "dalapp:share:"
internal fun JsonObject.shareTargets() = getValue("share").jsonArray.map { it.jsonPrimitive.content }

// Sharing shortcuts and explicitly pinned launcher icons have separate IDs.
// Removing a contact from the Sharesheet must not remove its pinned icon.
internal suspend fun Context.syncShareTargets(resident: AndroidResident, rows: List<InboxRow>) {
    if (Build.VERSION.SDK_INT < 29) return
    try {
        val keys = resident.read { command("phone_controls").jsonObject.shareTargets() }
        withContext(Dispatchers.IO) {
            val service = checkNotNull(getSystemService(ShortcutManager::class.java))
            val byAddress = rows.associateBy { it.key }
            val current = service.dynamicShortcuts
            val ours = current.filter { it.id.startsWith(SHARE_PREFIX) }
            val room = (service.maxShortcutCountPerActivity - (current.size - ours.size)).coerceAtLeast(0)
            val targets = keys.mapNotNull { byAddress[it] }.take(room)
            val wanted = targets.map { SHARE_PREFIX + it.key }
            val removed = ours.map { it.id } - wanted.toSet()
            if (removed.isNotEmpty()) service.removeDynamicShortcuts(removed)
            val pinned = service.pinnedShortcuts.filter { it.id.startsWith(SHARE_PREFIX) && it.isEnabled }
            val retired = pinned.filter { it.id.removePrefix(SHARE_PREFIX) !in byAddress }.map { it.id }
            if (retired.isNotEmpty()) service.disableShortcuts(retired, getString(R.string.system_shortcut_target_removed))
            val categories = setOf("com.henry.dalapp.integration.SHARE_TEXT", "com.henry.dalapp.integration.SHARE_FILES")
            val privatePins = pinned.filter { it.id !in retired && it.id !in wanted &&
                it.categories.orEmpty().any(categories::contains) }
            if (privatePins.isNotEmpty()) check(service.updateShortcuts(privatePins.map {
                ShortcutInfo.Builder(this@syncShareTargets, it.id)
                    .setCategories(setOf("com.henry.dalapp.integration.HOME")).build()
            }))
            val active = ours.associateBy { it.id }
            val updates = targets.mapIndexedNotNull { rank, row ->
                val id = wanted[rank]
                val currentItem = active[id]
                val label = if (targets.count { it.name == row.name } == 1) row.name else row.name + " · " + row.key
                if (currentItem != null && currentItem.shortLabel?.toString() == label && currentItem.rank == rank)
                    return@mapIndexedNotNull null
                ShortcutInfo.Builder(this@syncShareTargets, id)
                    .setShortLabel(label).setRank(rank).setCategories(categories)
                    .setActivity(ComponentName(this@syncShareTargets, MainActivity::class.java))
                    .setIntent(Intent(this@syncShareTargets, MainActivity::class.java)
                        .setAction(Intent.ACTION_VIEW).setData(chatLocation(row.key)))
                    .setIcon(Icon.createWithResource(this@syncShareTargets, R.mipmap.ic_launcher))
                    .build()
            }
            if (updates.isNotEmpty()) check(service.addDynamicShortcuts(updates))
        }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { Toast.makeText(this, R.string.share_target_failed, Toast.LENGTH_LONG).show() }
}
