package com.henry.dalapp.integration

import android.app.*
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.*
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.henry.dalapp.*
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.screens.InboxRow
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@androidx.annotation.RequiresApi(33)
internal fun requestDalappTile(context: Context) {
    fun manual() = Toast.makeText(context, R.string.system_shortcut_tile_help, Toast.LENGTH_LONG).show()
    try {
        checkNotNull(context.getSystemService(StatusBarManager::class.java)).requestAddTileService(
            ComponentName(context, DalappShortcutTile::class.java), context.getString(R.string.system_shortcut_tile),
            Icon.createWithResource(context, R.drawable.system_shortcut_tile), context.mainExecutor
        ) { if (it >= StatusBarManager.TILE_ADD_REQUEST_ERROR_MISMATCHED_PACKAGE) manual() }
    } catch (_: RuntimeException) { manual() }
}

class DalappShortcutTile : TileService() {
    @Suppress("DEPRECATION")
    override fun onClick() {
        super.onClick()
        unlockAndRun {
            val intent = Intent(this, MainActivity::class.java).setAction(CHOOSE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            else startActivityAndCollapse(intent)
        }
    }
}

@Composable
internal fun PickDestination(rows: List<InboxRow>, close: () -> Unit, pick: (InboxRow, String) -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.system_shortcut_choose)) },
        text = {
            LazyColumn {
                if (rows.isEmpty()) item { Text(stringResource(R.string.system_shortcut_no_targets)) }
                items(rows, key = { it.key }) { row ->
                    val label = row.displayName(rows)
                    TextButton({ pick(row, label) }, Modifier.fillMaxWidth()) { Text(label) }
                }
            }
        }, confirmButton = {}, dismissButton = { TextButton(close) { Text(stringResource(android.R.string.cancel)) } })
}

private val Context.app get() = applicationContext as DalappApplication
private val Context.manager get() = AppWidgetManager.getInstance(this)
private const val ID = AppWidgetManager.EXTRA_APPWIDGET_ID
private val actions = mapOf("open" to R.string.system_shortcut_widget_compose,
    "camera" to R.string.system_shortcut_widget_camera, "voice" to R.string.system_shortcut_widget_voice)

internal suspend fun AndroidResident.recipients() = read { Json.decodeFromJsonElement<List<InboxRow>>(command("inbox")) }
private suspend fun Context.widget(id: Int) = app.resident.read {
    command("phone_widget") { put("id", id) } as? JsonObject
}

private suspend fun Context.render(id: Int, rows: List<InboxRow>) {
    val setting = widget(id)
    val row = rows.find { it.key == setting?.string("address") }
    val configure = Intent(this, DalappWidgetConfiguration::class.java)
        .setAction(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).putExtra(ID, id)
    val launch = Intent(this, WidgetOpen::class.java).putExtra(ID, id)
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    val views = RemoteViews(packageName, R.layout.system_shortcut_widget)
    views.setTextViewText(R.id.system_widget_title, row?.name ?: getString(R.string.system_shortcut_widget))
    views.setTextViewText(R.id.system_widget_subtitle,
        getString(if (row == null) R.string.system_shortcut_target_removed else actions.getValue(checkNotNull(setting).string("action"))))
    views.setOnClickPendingIntent(R.id.system_widget_open, PendingIntent.getActivity(this, id, launch, flags))
    views.setOnClickPendingIntent(R.id.system_widget_configure, PendingIntent.getActivity(this, id, configure, flags))
    manager.updateAppWidget(id, views)
}

class DalappShortcutWidget : AppWidgetProvider() {
    private fun respond(context: Context, action: suspend () -> Unit) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try { action() }
            catch (_: Exception) { Toast.makeText(context, R.string.quick_assistant_load_failed, Toast.LENGTH_LONG).show() }
            finally { pending.finish() }
        }
    }
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = respond(context) {
        val rows = context.app.resident.recipients()
        for (id in ids) context.render(id, rows)
    }
    override fun onDeleted(context: Context, ids: IntArray) = respond(context) {
        context.app.resident.change { command("delete_widgets") { putJsonArray("ids") { ids.forEach { add(it) } } } }
    }
}

class WidgetOpen : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // Recreating a launcher window must not retrigger audio or the camera.
        if (state != null) { finish(); return }
        lifecycleScope.launch {
            try {
                val id = intent.getIntExtra(ID, 0)
                val provider = ComponentName(this@WidgetOpen, DalappShortcutWidget::class.java)
                val saved = if (id > 0 && manager.getAppWidgetInfo(id)?.provider == provider) widget(id) else null
                if (saved == null || !assistantDeviceUnlocked(this@WidgetOpen)) {
                    Toast.makeText(this@WidgetOpen, R.string.system_shortcut_target_removed, Toast.LENGTH_SHORT).show()
                } else showInApp(PhoneEntry(target = saved.string("address"), capture = saved.string("action").takeUnless { it == "open" }))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { Toast.makeText(this@WidgetOpen, R.string.quick_assistant_open_failed, Toast.LENGTH_LONG).show() }
            finally { finish() }
        }
    }
}

class DalappWidgetConfiguration : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setResult(RESULT_CANCELED)
        val id = intent.getIntExtra(ID, 0)
        val provider = ComponentName(this, DalappShortcutWidget::class.java)
        if (id <= 0 || manager.getAppWidgetInfo(id)?.provider != provider) { finish(); return }
        setContent { PhoneTheme(app.resident) { _, _ ->
            var rows by remember { mutableStateOf<List<InboxRow>?>(null) }
            var row by remember { mutableStateOf<InboxRow?>(null) }
            var saving by remember { mutableStateOf(false) }
            fun error() { Toast.makeText(this, R.string.quick_assistant_load_failed, Toast.LENGTH_LONG).show() }
            LaunchedEffect(id) {
                try { rows = app.resident.recipients() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { error(); finish() }
            }
            val list = rows
            val selected = row
            if (list == null) CircularProgressIndicator()
            else if (selected == null) PickDestination(list, ::finish) { choice, _ -> row = choice }
            else AlertDialog(onDismissRequest = { if (!saving) row = null },
                title = { Text(selected.displayName(list)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.system_shortcut_widget_action))
                        actions.filterKeys { !selected.group || it == "open" }.forEach { (action, label) ->
                            TextButton(enabled = !saving, onClick = {
                                saving = true
                                lifecycleScope.launch {
                                    try {
                                        check(manager.getAppWidgetInfo(id)?.provider == provider)
                                        app.resident.change {
                                            command("phone_widget") {
                                                put("id", id)
                                                putJsonArray("edit") { add(selected.key); add(action) }
                                            }
                                        }
                                        render(id, list)
                                        setResult(RESULT_OK, Intent().putExtra(ID, id))
                                        finish()
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { error(); saving = false }
                                }
                            }) { Text(stringResource(label)) }
                        }
                    }
                }, confirmButton = {}, dismissButton = { TextButton(::finish, enabled = !saving) { Text(stringResource(android.R.string.cancel)) } })
        } }
    }
}
