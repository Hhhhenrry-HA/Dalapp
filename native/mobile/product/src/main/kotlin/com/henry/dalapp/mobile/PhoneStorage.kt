package com.henry.dalapp.mobile

import android.app.Application
import java.io.File

/** Only the absence of the entire app-private root is a new install. */
internal fun openPhoneHome(app: Application): PhoneHome {
    val base = File(app.noBackupFilesDir, "dalapp-mobile")
    val owner = OwnerVault(base)
    val first = OwnerVault.absent(base)
    val key = if (first) owner.create() else owner.open()
    try {
        val vault = ConnectionVault(base)
        val slots = ProfileSlots(vault, vault::save, vault::discard, vault::forgetBoth)
        val resources = ConnectionVault(base, "resources", "dalapp.mobile.resources.v1")
        val online = app.checkSelfPermission(android.Manifest.permission.INTERNET) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        return PhoneHome(File(base, "home"), key, first, slots, resources,
            if (online) AndroidHttp(context = app) else null)
    } finally {
        key.fill(0)
    }
}
