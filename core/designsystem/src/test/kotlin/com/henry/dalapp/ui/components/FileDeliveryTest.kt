package com.henry.dalapp.ui.components

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files

class FileDeliveryTest {
    @Test fun namesCannotSelectAPath() {
        assertEquals("报告.pdf", FileDelivery.name("../../报告.pdf"))
        assertEquals("report.txt", FileDelivery.name("C:\\outside\\rep\u202Eort.txt"))
        assertEquals("文件", FileDelivery.name("../.."))
    }

    @Test fun workspacePathsRejectAmbiguousOrEscapingSegments() {
        assertEquals(listOf("reports", "说明.txt"), deliveryPathSegments("reports/说明.txt"))
        assertEquals(listOf("report:final.md"), deliveryPathSegments("report:final.md"))
        assertEquals(listOf("reports", "v:📎.md"), deliveryPathSegments("reports/v:📎.md"))
        listOf("", "/file", "../file", "dir/../file", "./file", "dir//file", "a/", "dir\\file", "C:/file", "C:file",
            "dir/a\u0000", "dir/a\uD800", "dir/.dalapp-txn-test/old-1", "dir/ \t/child").forEach {
            assertNull(deliveryPathSegments(it))
        }
    }

    @Test fun anOversizedChunkDoesNotWriteAPartialChunk() {
        val target = ByteArrayOutputStream()
        val output = LimitedDeliveryOutput(target, 3)
        output.write(byteArrayOf(1, 2))
        assertThrows(FileDeliveryLimit::class.java) { output.write(byteArrayOf(3, 4)) }
        output.write(3)
        assertThrows(FileDeliveryLimit::class.java) { output.write(4) }
        assertArrayEquals(byteArrayOf(1, 2, 3), target.toByteArray())
    }

    @Test fun repeatedStagingOfIdenticalFileReusesCopyAndRenewsRetention() = runTest {
        val dir = Files.createTempDirectory("delivery-test").toFile()
        try {
            val root = dir.resolve("file-delivery")
            val staging = dir.resolve("file-delivery-staging")
            val payload = "hello-report".encodeToByteArray()
            val t0 = 1_700_000_000_000L
            val first = FileDelivery.stageInto(root, staging, "report.pdf", "application/pdf", now = t0) {
                it.write(payload)
            }
            val t1 = t0 + 30 * 60 * 1000L
            repeat(10) {
                val again = FileDelivery.stageInto(root, staging, "report.pdf", "application/pdf", now = t1) {
                    it.write(payload)
                }
                assertEquals(first.file.canonicalPath, again.file.canonicalPath)
            }
            assertEquals(1, root.listFiles()?.size)
            assertTrue(first.file.parentFile!!.lastModified() >= t1)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun differentVersionsWithSameNameKeepDistinctCopiesAndAllowMoreThanEightSmallFiles() = runTest {
        val dir = Files.createTempDirectory("delivery-test-many").toFile()
        try {
            val root = dir.resolve("file-delivery")
            val staging = dir.resolve("file-delivery-staging")
            val now = 1_700_000_000_000L
            val paths = (1..12).map { index ->
                FileDelivery.stageInto(root, staging, "deck.pptx", "application/octet-stream", now = now) {
                    it.write("version-$index".encodeToByteArray())
                }.file.canonicalPath
            }
            assertEquals(12, paths.toSet().size)
            assertNotEquals(paths[0], paths[1])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aReplacedOrEvictedStagedOriginalIsNotReusable() = runTest {
        val dir = Files.createTempDirectory("delivery-version").toFile()
        try {
            val content = byteArrayOf(1, 2, 3)
            val digest = java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(content))
            val staged = FileDelivery.stageInto(dir.resolve("copies"), dir.resolve("staging"), "photo.png", "image/png") {
                it.write(content)
            }
            assertTrue(staged.matchesVersion(content.size.toLong(), digest))
            staged.file.writeBytes(byteArrayOf(3, 2, 1))
            assertFalse(staged.matchesVersion(content.size.toLong(), digest))
            assertTrue(staged.file.delete())
            assertFalse(staged.matchesVersion(content.size.toLong(), digest))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun expiredCopiesAreCleanedBeforeCheckingQuota() = runTest {
        val dir = Files.createTempDirectory("delivery-test-expiry").toFile()
        try {
            val root = dir.resolve("file-delivery")
            val staging = dir.resolve("file-delivery-staging")
            val t0 = 1_700_000_000_000L
            val old = FileDelivery.stageInto(root, staging, "a.bin", "application/octet-stream", now = t0, maxCacheBytes = 10) {
                it.write(ByteArray(8) { 1 })
            }
            var rejected = false
            try {
                FileDelivery.stageInto(root, staging, "b.bin", "application/octet-stream", now = t0 + 1000L, maxCacheBytes = 10) {
                    it.write(ByteArray(8) { 2 })
                }
            } catch (_: FileDeliveryLimit) {
                rejected = true
            }
            assertTrue(rejected)
            val afterExpiry = FileDelivery.stageInto(
                root, staging, "b.bin", "application/octet-stream",
                now = t0 + FileDelivery.RETENTION_MILLIS + 1000L, maxCacheBytes = 10,
            ) {
                it.write(ByteArray(8) { 2 })
            }
            assertFalse(old.file.exists())
            assertTrue(afterExpiry.file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun externalViewPlanExcludesSelfAndFallsBackWhenNoExternalViewerExists() {
        val self = ExternalTarget("com.henry.dalapp", "com.henry.dalapp.MainActivity")
        val wps = ExternalTarget("cn.wps.moffice_eng", "cn.wps.moffice.DocumentActivity")
        val office = ExternalTarget("com.microsoft.office.officehubrow", "com.microsoft.office.ViewActivity")
        val resolver = ExternalTarget("android", "com.android.internal.app.ResolverActivity")

        assertEquals(ExternalViewPlan.None, planExternalView(self.packageName, listOf(self), self))
        assertEquals(ExternalViewPlan.None, planExternalView(self.packageName, emptyList(), null))
        assertEquals(ExternalViewPlan.Direct(wps), planExternalView(self.packageName, listOf(self, wps), resolver))
        assertEquals(ExternalViewPlan.DefaultExternal, planExternalView(self.packageName, listOf(self, wps, office), wps))
        assertEquals(
            ExternalViewPlan.ChooserExcluding(listOf(self)),
            planExternalView(self.packageName, listOf(self, wps, office), resolver),
        )
        assertEquals(
            ExternalViewPlan.ChooserExcluding(listOf(self)),
            planExternalView(self.packageName, listOf(self, wps, office), self),
        )
    }
}
