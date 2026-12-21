package com.henry.dalapp.integration

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.henry.dalapp.R

class DalappShortcutTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        unlockAndRun {
            val intent = systemIntent(this, action = "choose").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }
}

@RequiresApi(33)
internal fun requestDalappTile(context: Context) {
    fun showManualHelp() {
        Toast.makeText(context, R.string.system_shortcut_tile_help, Toast.LENGTH_SHORT).show()
    }
    val requested = withSystemShortcutService {
        val manager = context.getSystemService(StatusBarManager::class.java) ?: return@withSystemShortcutService false
        manager.requestAddTileService(
            ComponentName(context, DalappShortcutTile::class.java),
            context.getString(R.string.system_shortcut_tile),
            Icon.createWithResource(context, R.drawable.system_shortcut_tile),
            context.mainExecutor,
        ) { result ->
            if (result >= StatusBarManager.TILE_ADD_REQUEST_ERROR_MISMATCHED_PACKAGE) showManualHelp()
        }
        true
    }
    if (requested != true) showManualHelp()
}
