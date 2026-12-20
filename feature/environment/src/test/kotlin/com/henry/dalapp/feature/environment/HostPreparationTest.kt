package com.henry.dalapp.feature.environment

import com.henry.dalapp.env.DalappHostBlocker.*
import com.henry.dalapp.env.SshHostChanged
import kotlinx.coroutines.runBlocking
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HostPreparationTest {
    @Test fun lostCommandReplyTriggersOneReinspectionWithoutRepeatingTheChange() = runBlocking {
        val events = mutableListOf<String>()
        applyAndReinspect(apply = { events.add("applied"); throw IOException() }, recheck = { confirmed ->
            assertFalse(confirmed)
            events.add("rechecked")
        })
        assertEquals(listOf("applied", "rechecked"), events)
        val changed = runCatching { applyAndReinspect({ throw SshHostChanged() }, { error("must not reconnect") }) }
        assertTrue(changed.exceptionOrNull() is SshHostChanged)
    }
    @Test fun systemdDiagnosisDoesNotAuthorizeChangingThePlatform() {
        assertTrue(canDiagnosePreparation(listOf(USER_SYSTEMD_UNAVAILABLE)))
        assertTrue(offeredPreparation(listOf(USER_SYSTEMD_UNAVAILABLE)).isEmpty())
        for (blocker in listOf(UNSUPPORTED_OS, UNSUPPORTED_ARCHITECTURE, INSTALL_PATH_CONFLICT, DEPLOYMENT_PENDING, UNSUPPORTED_DATA)) {
            assertEquals(blocker == INSTALL_PATH_CONFLICT, canDiagnosePreparation(listOf(blocker, JAVA_17_REQUIRED)))
            assertTrue(offeredPreparation(listOf(blocker, JAVA_17_REQUIRED)).isEmpty())
        }
        assertTrue(needsDifferentServer(listOf(UNSUPPORTED_ARCHITECTURE)))
        assertFalse(needsDifferentServer(listOf(INSTALL_PATH_CONFLICT)))
    }

    @Test fun unsupportedPackageManagerOrAccountCannotBeProposedForChanges() {
        val offered = setOf(JAVA_17_REQUIRED, REQUIRED_TOOLS_MISSING, LINGER_REQUIRED)
        val facts = mapOf("packageManager" to "apt", "admin" to "root", "init" to "systemd", "missingTools" to "flock")
        assertEquals(offered, applicablePreparation(offered, facts))
        assertEquals(setOf(LINGER_REQUIRED), applicablePreparation(offered, facts + ("packageManager" to "other")))
        assertTrue(applicablePreparation(offered, facts + ("admin" to "not_detected")).isEmpty())
        assertEquals(setOf(JAVA_17_REQUIRED), applicablePreparation(offered, facts + ("missingTools" to "systemctl,loginctl")))
    }

    @Test fun diagnosticsProjectKnownFactsOnly() {
        val projected = readPreparationFacts("""
            distro=secret-host-name
            packageManager=apt
            admin=sudo_available
            init=systemd
            missingTools=flock,private-value,unzip,flock,
            address=private-address
        """.trimIndent())
        assertEquals(mapOf("distro" to "unknown", "packageManager" to "apt", "admin" to "sudo_available",
            "init" to "systemd", "missingTools" to "flock,unzip"), projected)
    }

    @Test fun spaceAndPathIssuesExposeOnlyCountsAndClassificationAndNoActions() {
        val mib = 1024L * 1024L
        val facts = inspectionAdviceFacts(listOf(INSTALL_PATH_CONFLICT, JAVA_17_REQUIRED), 21L * mib, 28L * mib + 1L)
        assertEquals(mapOf("installPathStatus" to "conflict", "diskStatus" to "insufficient_install_space",
            "availableMiB" to "21", "requiredMiB" to "29"), facts)
        assertTrue(applicablePreparation(setOf(JAVA_17_REQUIRED), facts).isEmpty())
    }

    @Test fun storageCheckCountsArchiveAndExpandedContentsTogether() {
        val files = listOf("some content".encodeToByteArray(), ByteArray(600) { 7 })
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            files.forEachIndexed { index, bytes ->
                zip.putNextEntry(ZipEntry("file-$index"))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val archive = output.toByteArray()
        val needed = deploymentFootprint(archive.inputStream())
        assertEquals(archive.size.toLong() + files.sumOf { it.size }, needed)
        assertTrue(hasInsufficientInstallSpace(needed - 1, needed))
        assertFalse(hasInsufficientInstallSpace(needed, needed))
        assertFalse(hasInsufficientInstallSpace(null, needed))
    }
}
