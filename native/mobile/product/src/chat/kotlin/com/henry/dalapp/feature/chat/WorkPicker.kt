package com.henry.dalapp.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CallSplit
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.storage.WorkThread

@Composable
internal fun WorkButton(target: Dp, active: Int, open: () -> Unit) {
    IconButton(open, Modifier.size(target)) {
        BadgedBox(badge = { if (active > 0) Badge { Text(active.toString()) } }) {
            Icon(Icons.Rounded.Layers, stringResource(R.string.work_title))
        }
    }
}

@Composable
private fun status(work: WorkThread) = stringResource(when (work.state) {
    "running" -> R.string.work_running
    "approval" -> R.string.work_approval
    "done" -> R.string.work_done
    "stopping" -> R.string.work_stopping
    "stopped" -> R.string.work_stopped
    "interrupted" -> R.string.work_interrupted
    else -> R.string.work_failed
})

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkPicker(jobs: List<WorkThread>, viewer: String, names: Map<String, String>,
                        open: (String) -> Unit, dismiss: () -> Unit, legacy: (() -> Unit)?) {
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(bottom = 18.dp)) {
            Text(stringResource(R.string.work_title), Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
                style = MaterialTheme.typography.titleLarge)
            if (jobs.isEmpty()) Text(stringResource(R.string.work_empty),
                Modifier.padding(horizontal = 24.dp, vertical = 28.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyColumn(Modifier.weight(1f, fill = false)) {
                items(jobs.sortedByDescending { it.active }, key = { it.id }) { job ->
                    val other = if (job.owner == viewer) job.issuer else job.owner
                    val origin = when {
                        job.handoff == null -> stringResource(R.string.work_here)
                        else -> stringResource(if (job.owner == viewer) R.string.work_from else R.string.work_to,
                            names[other] ?: stringResource(R.string.work_friend))
                    }
                    Row(Modifier.fillMaxWidth().clickable { open(job.id) }.padding(horizontal = 24.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        val tint = when {
                            job.state == "approval" -> MaterialTheme.colorScheme.tertiary
                            job.active -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Icon(if (job.handoff == null) Icons.Rounded.Layers else Icons.Rounded.CallSplit, null, tint = tint)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(job.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(origin, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(status(job), color = tint, style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (legacy != null) item {
                    TextButton(legacy, Modifier.padding(horizontal = 16.dp)) { Text(stringResource(R.string.work_earlier)) }
                }
            }
        }
    }
}

@Composable
internal fun WorkHeader(job: WorkThread, name: String, back: () -> Unit, remove: (() -> Unit)?) {
    var confirm by remember(job.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.work_back)) }
        Column(Modifier.weight(1f)) {
            Text(job.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(stringResource(R.string.work_owner, name, status(job)), style = MaterialTheme.typography.labelSmall,
                color = if (job.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (remove != null && !job.active) {
            var menu by remember { mutableStateOf(false) }
            Box {
                IconButton({ menu = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.assistant_menu_title)) }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.work_remove)) },
                        onClick = { menu = false; confirm = true })
                }
            }
            if (confirm) AlertDialog(onDismissRequest = { confirm = false },
                text = { Text(stringResource(R.string.work_remove_confirm, job.title)) },
                confirmButton = { TextButton({ confirm = false; remove() }) { Text(stringResource(R.string.work_remove)) } },
                dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.work_cancel)) } })
        }
    }
}
