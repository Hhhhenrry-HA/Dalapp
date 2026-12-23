package com.henry.dalapp.integration

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R

class DalappWidgetConfiguration : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, result)
        val manager = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, DalappShortcutWidget::class.java)
        if (intent.action != AppWidgetManager.ACTION_APPWIDGET_CONFIGURE || id <= 0 ||
            manager.getAppWidgetInfo(id)?.provider != provider) {
            finish()
            return
        }
        val stored = widgetSelection(this, id)
        val targets = widgetTargets(this)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                WidgetConfiguration(targets, stored) { choice ->
                    if (manager.getAppWidgetInfo(id)?.provider == provider) {
                        saveWidget(this, id, choice.resolve(widgetTargets(this).firstOrNull { it.id == choice.target }))
                        setResult(RESULT_OK, result)
                    }
                    finish()
                }
            }
        }
    }
}

@Composable
private fun WidgetConfiguration(targets: List<WidgetTarget>, stored: WidgetSelection, save: (WidgetSelection) -> Unit) {
    val labels = remember(targets) { targets.widgetLabels() }
    val initial = stored.resolve(targets.firstOrNull { it.id == stored.target })
    var targetId by rememberSaveable { mutableStateOf(initial.target) }
    var actionName by rememberSaveable { mutableStateOf(initial.action.name) }
    val target = targets.firstOrNull { it.id == targetId }
    val actions = widgetActions(target)
    val action = actions.firstOrNull { it.name == actionName } ?: actions.first()
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 20.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.system_shortcut_widget_configure), style = MaterialTheme.typography.headlineSmall)
            LazyColumn(Modifier.weight(1f).selectableGroup().padding(vertical = 12.dp)) {
                item {
                    SelectWidgetOption(stringResource(R.string.system_shortcut_choose), null, target == null) {
                        targetId = null
                        actionName = WidgetAction.Choose.name
                    }
                }
                items(targets, key = { it.id }) { item ->
                    SelectWidgetOption(labels.getValue(item.id).displayName, item.device, targetId == item.id) {
                        targetId = item.id
                        actionName = WidgetAction.Compose.name
                    }
                }
            }
            if (actions.size > 1) {
                Text(stringResource(R.string.system_shortcut_widget_action), style = MaterialTheme.typography.titleMedium)
                Column(Modifier.selectableGroup()) {
                    actions.forEach { option ->
                        SelectWidgetOption(stringResource(option.label), null, action == option) { actionName = option.name }
                    }
                }
            }
            Button(onClick = { save(WidgetSelection(target?.id, action)) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.system_shortcut_widget_save))
            }
        }
    }
}

@Composable
private fun SelectWidgetOption(title: String, detail: String?, selected: Boolean, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = if (detail == null) null else ({ Text(detail) }),
        leadingContent = { RadioButton(selected, onClick = null) },
        modifier = Modifier.selectable(selected, role = Role.RadioButton, onClick = onClick),
    )
}
