package com.henry.dalapp.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.henry.dalapp.env.DiffGap
import com.henry.dalapp.env.DiffLine
import com.henry.dalapp.env.DiffRowKind
import com.henry.dalapp.env.FileDiff
import com.henry.dalapp.env.fileDiffs
import com.henry.dalapp.env.view
import com.henry.dalapp.ui.theme.LocalCodeColors
import kotlinx.serialization.json.JsonObject

/** Old/new comparison for a file tool, or null when the request has nothing to compare. */
@Composable
internal fun rememberFileDiffs(name: String, args: JsonObject?, snapshot: JsonObject?): List<FileDiff> =
    remember(name, args, snapshot) { fileDiffs(name, args, snapshot) }

/** Monospace rows with red/green backgrounds; long lines scroll sideways, rows past
 * [FileDiff.PREVIEW_ROWS] fold behind an expand action. */
@Composable
internal fun FileDiffSection(diff: FileDiff, modifier: Modifier = Modifier, showPath: Boolean = true) {
    var expanded by rememberSaveable(diff.change) { mutableStateOf(false) }
    val view = remember(diff, expanded) { diff.view(if (expanded) Int.MAX_VALUE else FileDiff.PREVIEW_ROWS) }
    val colors = LocalCodeColors.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showPath) Text(diff.change.label(), style = MaterialTheme.typography.labelLarge)
        for (gap in diff.gaps) {
            Text(gap.label(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (view.hunks.isNotEmpty()) {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.horizontalScroll(rememberScrollState()).width(IntrinsicSize.Max).padding(vertical = 6.dp)) {
                    view.hunks.forEachIndexed { index, hunk ->
                        if (index > 0) Spacer(Modifier.height(8.dp))
                        for (line in hunk) DiffLineRow(line, when (line.kind) {
                            DiffRowKind.REMOVED -> colors.removedLine
                            DiffRowKind.ADDED -> colors.addedLine
                            DiffRowKind.CONTEXT -> Color.Transparent
                        })
                    }
                }
            }
        }
        if (view.folded > 0 || expanded) TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) stringResource(R.string.diff_collapse) else stringResource(R.string.diff_show_more, view.folded))
        }
    }
}

@Composable
private fun DiffLineRow(line: DiffLine, background: Color) {
    Text(
        "${line.oldNumber} ${line.newNumber} ${line.marker} ${line.text}",
        Modifier.fillMaxWidth().background(background).padding(horizontal = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
        softWrap = false,
        maxLines = 1,
    )
}

@Composable
private fun DiffGap.label(): String = when (this) {
    DiffGap.OLD_EXCERPT -> stringResource(R.string.diff_gap_old_excerpt)
    DiffGap.OLD_NOT_RECORDED -> stringResource(R.string.diff_gap_old_not_recorded)
    DiffGap.PREVIOUS_CONTENT_NOT_SHOWN -> stringResource(R.string.diff_gap_previous_content)
    DiffGap.ROWS_CAPPED -> stringResource(R.string.diff_gap_rows_capped, FileDiff.MAX_ROWS)
    DiffGap.ROW_CLIPPED -> stringResource(R.string.diff_gap_row_clipped)
}
