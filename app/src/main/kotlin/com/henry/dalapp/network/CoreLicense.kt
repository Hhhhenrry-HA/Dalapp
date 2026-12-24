package com.henry.dalapp.network

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
    Column {
        TextButton(onClick = { handler.openUri("https://github.com/MetaCubeX/mihomo/tree/${BuildConfig.MIHOMO_VERSION}") }) {
            Text(stringResource(R.string.net_source, BuildConfig.MIHOMO_VERSION))
        }
        TextButton(onClick = { show = true }) { Text(stringResource(R.string.net_license)) }
    }
    if (show) AlertDialog(
        onDismissRequest = { show = false },
        text = {
            val license = remember { context.assets.open("mihomo/LICENSE.txt").bufferedReader().use { it.readText() } }
            Text(license, Modifier.verticalScroll(rememberScrollState()))
        },
        confirmButton = { TextButton(onClick = { show = false }) { Text(stringResource(android.R.string.ok)) } },
    )
}
