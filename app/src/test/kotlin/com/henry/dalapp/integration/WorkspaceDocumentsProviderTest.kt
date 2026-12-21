package com.henry.dalapp.integration

import android.app.Application
import android.content.pm.ProviderInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WorkspaceDocumentsProviderTest {
    @Test fun freshApplicationOffersNoRootsOrDocumentsEvenWithAKnownIdShape() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val provider = WorkspaceDocumentsProvider().apply {
            attachInfo(app, ProviderInfo().apply {
                authority = "${app.packageName}.workspace.documents"
                readPermission = "android.permission.MANAGE_DOCUMENTS"
                writePermission = "android.permission.MANAGE_DOCUMENTS"
                exported = true
                grantUriPermissions = true
            })
        }
        val root = "0323205c-c7ec-4412-b441-7aa829c3b365"
        val child = "$root/notes.txt"
        provider.queryRoots(null).use { assertEquals(0, it.count) }
        assertFalse(provider.isChildDocument(root, child))
        assertThrows(FileNotFoundException::class.java) { provider.queryDocument(child, null) }
        assertThrows(FileNotFoundException::class.java) { provider.openDocument(child, "r", null) }
        assertThrows(SecurityException::class.java) { provider.openDocument(child, "rw", null) }
    }
}
