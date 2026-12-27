package com.henry.dalapp.desktop

import org.junit.Assert.*
import org.junit.Test

class DesktopUpdateTest {
    private fun release(digest: String?) = """
        {"tag_name":"v0.0.35","assets":[
          {"name":"dalapp-v0.0.35.apk","size":1,"browser_download_url":"https://example.invalid/a.apk","digest":"sha256:00"},
          {"name":"dalapp-v0.0.35-windows-x64.msi","size":42,"browser_download_url":"https://example.invalid/d.msi"
           ${digest?.let { ",\"digest\":\"$it\"" }.orEmpty()}}
        ]}
    """.trimIndent()

    @Test fun `only a Windows installer with a recorded SHA-256 is offered`() {
        val found = checkNotNull(DesktopUpdate.parseRelease(release("sha256:ABCDEF")))
        assertEquals("0.0.35", found.version)
        assertEquals("dalapp-v0.0.35-windows-x64.msi", found.name)
        assertEquals(42L, found.size)
        assertEquals("abcdef", found.sha256)
        assertNull(DesktopUpdate.parseRelease(release(null)))
        assertNull(DesktopUpdate.parseRelease("""{"tag_name":"v0.0.34","assets":[]}"""))
    }

    @Test fun `versions compare numerically`() {
        assertTrue(DesktopUpdate.newerThan("0.0.10", "0.0.9"))
        assertTrue(DesktopUpdate.newerThan("0.1.0", "0.0.99"))
        assertFalse(DesktopUpdate.newerThan("0.0.35", "0.0.35"))
        assertFalse(DesktopUpdate.newerThan("0.0.34", "0.0.35"))
    }
}
