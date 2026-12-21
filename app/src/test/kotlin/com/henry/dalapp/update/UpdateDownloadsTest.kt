package com.henry.dalapp.update

import android.app.Application
import android.app.DownloadManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateDownloadsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val asset = UpdateDownload("arm64.apk", "https://example.org/arm64.apk", "32 MB")
    private val release = UpdateInfo("9999.0.0", "", "", listOf(asset))

    private fun transfers() = checkNotNull(app.getSystemService(DownloadManager::class.java))
        .query(DownloadManager.Query()).use { checkNotNull(it).count }

    @Test fun reopeningUsesSameSystemTaskAndCancelRemovesIt() = runBlocking {
        val before = transfers()
        val initial = MutableStateFlow<UpdateInstallState>(UpdateInstallState.Idle)
        UpdateDownloads(app, initial).start(release, asset)
        assertTrue(initial.value is UpdateInstallState.Downloading)
        assertEquals(before + 1, transfers())

        val state = MutableStateFlow<UpdateInstallState>(UpdateInstallState.Idle)
        val manager = checkNotNull(app.getSystemService(DownloadManager::class.java))
        val id = manager.query(DownloadManager.Query()).use { cursor ->
            checkNotNull(cursor)
            check(cursor.moveToFirst())
            cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID))
        }
        val request = checkNotNull(org.robolectric.Shadows.shadowOf(manager).getRequest(id))
        val system = org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowDownloadManager.ShadowRequest>(request)
        system.setStatus(DownloadManager.STATUS_PAUSED)
        system.setTotalSize(400L)
        system.setBytesSoFar(100L)
        val reopened = UpdateDownloads(app, state)
        val (restored, current) = checkNotNull(reopened.restore())
        assertEquals(release, restored)
        assertEquals(UpdateInstallState.Downloading(asset.name, 0.25f, waiting = true), current)
        assertEquals(before + 1, transfers())
        state.value = current
        system.setStatus(DownloadManager.STATUS_RUNNING)
        system.setBytesSoFar(200L)
        reopened.refresh()
        assertEquals(UpdateInstallState.Downloading(asset.name, 0.5f), state.value)
        reopened.cancel()
        reopened.refresh()
        assertEquals(UpdateInstallState.Idle, state.value)
        assertEquals(before, transfers())
        assertNull(UpdateDownloads(app, state).restore())
    }

    @Test fun installedReleaseNoLongerOffersAnOldPackage() = runBlocking {
        val state = MutableStateFlow<UpdateInstallState>(UpdateInstallState.Idle)
        val before = transfers()
        UpdateDownloads(app, state).start(release.copy(version = "0.0.0"), asset)
        assertEquals(before + 1, transfers())
        assertNull(UpdateDownloads(app, state).restore())
        assertEquals(before, transfers())
    }
}
