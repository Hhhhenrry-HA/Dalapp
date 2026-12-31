package com.henry.dalapp.ui.screens

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.ui.components.*

@Composable
internal fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    SubPageScaffold(stringResource(R.string.home_about), onBack) { padding ->
        Column(Modifier.dalappPageWidth().padding(padding).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
            PreferenceBlock {
                Text(context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty(), Modifier.padding(16.dp))
                com.henry.dalapp.mobile.UpdateActions((context.applicationContext as com.henry.dalapp.DalappApplication).updates)
            }
        }
    }
}
