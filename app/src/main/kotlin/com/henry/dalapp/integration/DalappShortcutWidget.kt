package com.henry.dalapp.integration

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.RemoteViews
import com.henry.dalapp.R
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
internal data class WidgetTarget(val id: String, val name: String, val device: String, val phone: Boolean)

internal fun List<WidgetTarget>.widgetLabels() = map { SystemTarget(it.id, it.name, it.device) }
    .withTargetLabels().associateBy { it.id }

@Serializable
internal enum class WidgetAction(val mode: String, val label: Int) {
    Choose("choose", R.string.system_shortcut_choose),
    Compose("compose", R.string.system_shortcut_widget_compose),
    Camera("camera", R.string.system_shortcut_widget_camera),
    Voice("voice", R.string.system_shortcut_widget_voice),
}

@Serializable
internal data class WidgetSelection(val target: String? = null, val action: WidgetAction = WidgetAction.Choose)

internal fun widgetActions(target: WidgetTarget?): List<WidgetAction> = when {
    target == null -> listOf(WidgetAction.Choose)
    target.phone || com.henry.dalapp.host.HostedId.parse(target.id) != null -> listOf(WidgetAction.Compose, WidgetAction.Camera, WidgetAction.Voice)
    else -> listOf(WidgetAction.Compose)
}

internal fun WidgetSelection.resolve(target: WidgetTarget?): WidgetSelection = when {
    target == null || target.id != this.target -> WidgetSelection()
    action !in widgetActions(target) -> copy(action = WidgetAction.Compose)
    else -> this
}

private const val PREFS = "dalapp_shortcut_widgets"
private const val TARGETS = "targets"
private fun key(id: Int) = "widget:$id"
private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

private inline fun <reified T> decode(raw: String?): T? = if (raw == null) null else try {
    Json.decodeFromString<T>(raw)
} catch (e: SerializationException) {
    Log.w("Dalapp", "Unable to read widget preferences (${e.javaClass.simpleName})")
    null
}

internal fun widgetTargets(context: Context): List<WidgetTarget> = decode(prefs(context).getString(TARGETS, null)) ?: emptyList()

internal fun widgetSelection(context: Context, id: Int): WidgetSelection =
    decode(prefs(context).getString(key(id), null)) ?: WidgetSelection()

internal fun saveWidget(context: Context, id: Int, selection: WidgetSelection) {
    prefs(context).edit().putString(key(id), Json.encodeToString(selection)).apply()
    renderWidget(context, AppWidgetManager.getInstance(context), id, widgetTargets(context))
}

/** The launcher may configure a widget without starting MainActivity. Persist only picker metadata. */
internal fun updateWidgetTargets(context: Context, targets: List<SystemTarget>, preserveServers: Set<String> = emptySet()) {
    val current = targets.distinctBy { it.id }.map { WidgetTarget(it.id, it.name, it.device, it.phone) }
    val old = widgetTargets(context)
    val preserved = old.filter { existing ->
        com.henry.dalapp.host.HostedId.parse(existing.id)?.server in preserveServers &&
            current.none { it.id == existing.id }
    }
    val snapshot = (current + preserved).distinctBy { it.id }
    val preferences = prefs(context)
    val encoded = Json.encodeToString(snapshot)
    if (preferences.getString(TARGETS, null) == encoded) return
    preferences.edit().putString(TARGETS, encoded).apply()
    val manager = AppWidgetManager.getInstance(context)
    manager.getAppWidgetIds(ComponentName(context, DalappShortcutWidget::class.java)).forEach { id ->
        renderWidget(context, manager, id, snapshot)
    }
}

class DalappShortcutWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        val targets = widgetTargets(context)
        appWidgetIds.forEach { renderWidget(context, manager, it, targets) }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val edit = prefs(context).edit()
        appWidgetIds.forEach { edit.remove(key(it)) }
        edit.apply()
    }
}

private fun renderWidget(context: Context, manager: AppWidgetManager, id: Int, targets: List<WidgetTarget>) {
    val stored = widgetSelection(context, id)
    val target = targets.firstOrNull { it.id == stored.target }
    val selection = stored.resolve(target)
    val configuration = Intent(context, DalappWidgetConfiguration::class.java)
        .setAction(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    val views = RemoteViews(context.packageName, R.layout.system_shortcut_widget).apply {
        val title = target?.let { targets.widgetLabels().getValue(it.id).launcherName }
        setTextViewText(R.id.system_widget_title, title ?: context.getString(R.string.system_shortcut_widget))
        val subtitle = if (stored.target != null && target == null) R.string.system_shortcut_target_removed else selection.action.label
        setTextViewText(R.id.system_widget_subtitle, context.getString(subtitle))
        setOnClickPendingIntent(R.id.system_widget_open, PendingIntent.getActivity(
            context, id, systemIntent(context, selection.target, selection.action.mode), flags,
        ))
        setOnClickPendingIntent(R.id.system_widget_configure, PendingIntent.getActivity(context, id, configuration, flags))
    }
    manager.updateAppWidget(id, views)
}
