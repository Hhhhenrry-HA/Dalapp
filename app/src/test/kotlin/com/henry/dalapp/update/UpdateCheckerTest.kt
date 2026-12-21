package com.henry.dalapp.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 保护 GitHub Release 解析、语义化版本比较和本机架构 APK 选择契约。 */
class UpdateCheckerTest {

    @Test fun transferProgressHandlesUnknownSizeAndLargePackages() {
        assertEquals(null, downloadFraction(0L, -1L))
        assertEquals(null, downloadFraction(-1L, 100L))
        assertEquals(0.5f, downloadFraction(3_000_000_000L, 6_000_000_000L))
        assertEquals(1f, downloadFraction(101L, 100L))
    }

    @Test fun foregroundChecksRespectTimeSpentInBackground() {
        val minute = 60_000L
        assertEquals(0L, nextUpdateDelay(null, 10L))
        assertEquals(30 * minute, nextUpdateDelay(10L, 10L))
        assertEquals(5 * minute, nextUpdateDelay(10L, 10L + 25 * minute))
        assertEquals(0L, nextUpdateDelay(10L, 10L + 30 * minute))
        assertEquals(0L, nextUpdateDelay(10L, 10L + 90 * minute))
    }

    @Test
    fun semVersionOrderingHandlesPatchMinorAndPrerelease() {
        assertTrue(SemVersion("0.0.2") > SemVersion("0.0.1"))
        assertTrue(SemVersion("v0.1.0") > SemVersion("0.0.99"))
        assertTrue(SemVersion("1.0.0") > SemVersion("1.0.0-beta.2"))
        assertEquals(0, SemVersion("v0.0.1").compareTo(SemVersion("0.0.1")))
    }

    @Test fun versionPrecedenceHandlesNumericIdentifiersAndIgnoresBuildMetadata() {
        val ordered = listOf("alpha", "alpha.1", "alpha.beta", "beta", "beta.2", "beta.11",
            "beta.99999999999999999999", "beta.next", "rc.1").map { SemVersion("1.0.0-$it") } + SemVersion("1.0.0")
        assertTrue(ordered.zipWithNext().all { (older, newer) -> older < newer })
        assertEquals(1, setOf(SemVersion("v1.2"), SemVersion("1.2.0+build.42")).size)
        assertEquals(SemVersion("1.0.0-beta.2+first"), SemVersion("1.0.0-beta.2+second"))
    }

    @Test
    fun parseGitHubReleaseFiltersApkAssetsAndStripsTagPrefix() {
        val raw = """
            {
              "tag_name": "v0.0.2",
              "published_at": "2026-12-11T10:00:00Z",
              "body": "## 更新内容\n- 新增绘图后端",
              "assets": [
                {"name": "checksums.txt", "browser_download_url": "https://example.com/checksums.txt", "size": 128},
                {"name": "dalapp-v0.0.2.apk", "browser_download_url": "https://example.com/dalapp-v0.0.2.apk", "size": 26214400}
              ]
            }
        """.trimIndent()

        val info = parseGitHubRelease(raw)
        assertEquals("0.0.2", info.version)
        assertEquals("## 更新内容\n- 新增绘图后端", info.changelog)
        assertEquals(1, info.downloads.size)
        assertEquals("dalapp-v0.0.2.apk", info.downloads.single().name)
        assertEquals("25.0 MB", info.downloads.single().size)
    }

    @Test
    fun selectBestUpdateDownloadPrefersMatchingAbiThenUniversal() {
        val downloads = listOf(
            UpdateDownload("dalapp-v0.0.2-x86_64.apk", "https://example.com/x86", "20 MB"),
            UpdateDownload("dalapp-v0.0.2-universal.apk", "https://example.com/uni", "25 MB"),
            UpdateDownload("dalapp-v0.0.2-arm64-v8a.apk", "https://example.com/arm64", "21 MB"),
        )
        assertEquals(
            "dalapp-v0.0.2-arm64-v8a.apk",
            selectBestUpdateDownload(downloads, listOf("arm64-v8a", "armeabi-v7a"))?.name,
        )
        assertEquals(
            "dalapp-v0.0.2-universal.apk",
            selectBestUpdateDownload(downloads, listOf("riscv64"))?.name,
        )
    }
}
