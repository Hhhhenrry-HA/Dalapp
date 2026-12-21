package com.henry.dalapp.integration

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.R
import com.henry.dalapp.TaskNotifications
import com.henry.dalapp.ui.components.DalappSwitchRow

@Composable
internal fun ReplySettings() {
    val app = LocalContext.current.applicationContext as DalappApplication
    val notifications = app.graph.taskAlerts as TaskNotifications
    val enabled by notifications.replyEnabled.collectAsStateWithLifecycle()
    DalappSwitchRow(
        title = stringResource(R.string.notification_reply_setting),
        subtitle = stringResource(R.string.notification_reply_setting_note),
        checked = enabled,
        onCheckedChange = notifications::setReplyEnabled,
    )
}
