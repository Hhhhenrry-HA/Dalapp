package com.henry.dalapp.integration

import android.app.Application
import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WorkspaceAccessLifecycleTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val current = WorkspaceGrant("0323205c-c7ec-4412-b441-7aa829c3b365", "assistant",
        listOf("assistant", "workspace"), WorkspaceDiskKey(10, 9))

    private fun savedGrant(grant: WorkspaceGrant): WorkspaceAccess {
        check(app.getSharedPreferences("workspace_documents", Context.MODE_PRIVATE).edit()
            .putString("grant", grant.encode()).commit())
        return WorkspaceAccess(app)
    }

    private fun WorkspaceAccess.readRoot(token: String, physicalRoot: () -> WorkspaceDiskKey, read: () -> Unit = {}) {
        withCurrentRoot(token, open = { _, use -> use(physicalRoot()) }, key = { it }, block = { _, _ -> read() })
    }

    @Test fun withdrawingAnAffectedOwnerPersistsAndLeavesUnrelatedOwnerIntact() {
        val access = savedGrant(current)
        access.revokeOwners(setOf("another-assistant"))
        assertEquals(current, WorkspaceAccess(app).grant.value)
        access.revokeOwners(setOf("another-assistant", current.owner))
        assertNull(access.grant.value)
        assertNull(WorkspaceAccess(app).grant.value)
        assertThrows(FileNotFoundException::class.java) {
            access.readRoot(current.token, { error("Revoked document must not reach disk") })
        }
    }

    @Test fun rootReplacementRevokesButMissingChildDoesNot() {
        val access = savedGrant(current)
        assertThrows(ErrnoException::class.java) {
            access.readRoot(current.token, { current.rootKey }) { throw ErrnoException("child", OsConstants.ENOENT) }
        }
        assertEquals(current, access.grant.value)
        assertThrows(FileNotFoundException::class.java) {
            access.readRoot(current.token, { current.rootKey.copy(inode = current.rootKey.inode + 1) }) {
                error("A replacement directory must never serve content")
            }
        }
        assertNull(access.grant.value)
        assertNull(WorkspaceAccess(app).grant.value)
    }

    @Test fun missingRootRevokesAndRestoringOriginalDirectoryCannotReviveGrant() {
        val access = savedGrant(current)
        assertThrows(FileNotFoundException::class.java) {
            access.readRoot(current.token, { throw ErrnoException("root", OsConstants.ENOENT) })
        }
        val afterRestart = WorkspaceAccess(app)
        assertNull(afterRestart.grant.value)
        assertThrows(FileNotFoundException::class.java) {
            afterRestart.readRoot(current.token, { current.rootKey })
        }
    }
}
