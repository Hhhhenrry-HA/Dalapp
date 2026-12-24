package com.henry.dalapp.network

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.BuildConfig
import com.henry.dalapp.R

@Composable
internal fun CoreLicense() {
    val handler = LocalUriHandler.current
    val context = LocalContext.current
    var show by remember { mutableStateOf(false) }
    val source = stringResource(R.string.net_source, BuildConfig.MIHOMO_VERSION)
    val license = stringResource(R.string.net_license)
    val style = MaterialTheme.typography.bodySmall
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        val separator = "·"
        fun width(text: String) = measurer.measure(text, style, softWrap = false).size.width
        val gap = 10.dp
        val gapPx = with(androidx.compose.ui.platform.LocalDensity.current) { gap.roundToPx() }
        val fits = width(source) + width(separator) + width(license) + 2 * gapPx <= constraints.maxWidth
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (fits) source else stringResource(R.string.net_core_version, BuildConfig.MIHOMO_VERSION),
                    modifier = Modifier.weight(1f, fill = false).semantics { contentDescription = source }
                        .clickable { handler.openUri("https://github.com/MetaCubeX/mihomo/tree/${BuildConfig.MIHOMO_VERSION}") }
                        .padding(vertical = 16.dp),
                    style = style, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(separator, Modifier.padding(horizontal = gap), style = style)
                Text(license, Modifier.clickable { show = true }.padding(vertical = 16.dp), style = style, maxLines = 1)
            }
        }
    }
    if (show) {
        var data by remember { mutableStateOf(false) }
        val rules = stringResource(R.string.net_rules_license)
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text(if (data) rules else license) },
            text = {
                key(data) {
                    val fullText = remember {
                        val paths = if (data) listOf("china-rules/NOTICE.txt", "china-rules/LICENSE-domains.txt",
                            "china-rules/LICENSE-cidr.txt") else listOf("mihomo/LICENSE.txt")
                        paths.joinToString("\n\n") { path -> context.assets.open(path).bufferedReader().use { it.readText() } }
                    }
                    Text(fullText, Modifier.verticalScroll(rememberScrollState()))
                }
            },
            dismissButton = { TextButton(onClick = { data = !data }) { Text(if (data) license else rules) } },
            confirmButton = { TextButton(onClick = { show = false }) { Text(stringResource(android.R.string.ok)) } },
        )
    }
}
