package com.henry.dalapp.integration

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager

internal fun assistantDeviceUnlocked(context: Context): Boolean {
    val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return false
    val power = context.getSystemService(PowerManager::class.java) ?: return false
    return power.isInteractive && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
}

internal object AssistantPreferences {
    private const val FILE = "quick_assistant"
    private const val SYSTEM_PANEL = "system_panel"

    fun systemEnabled(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(SYSTEM_PANEL, false)

    fun setSystemEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(SYSTEM_PANEL, enabled).apply()
    }
}
