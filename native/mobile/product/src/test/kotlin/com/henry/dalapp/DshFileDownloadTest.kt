package com.henry.dalapp

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DshFileDownloadTest {
    private val root = "https://dsh.example:8443/".toHttpUrl()
    private val id = "c478a6a2-8429-473b-912d-0a8cbd804322"
    private val blob = "blob:https://dsh.example:8443/$id"

    @Test fun onlyThePairedRootCanOfferItsBlob() {
        assertTrue(DshFileDownload.accepts(root, "$root#session", blob))
        listOf(null, "https://third.example/", "https://dsh.example/", "${root}?token=initial", "${root}preview", "https://user@dsh.example:8443/").forEach {
            assertFalse(DshFileDownload.accepts(root, it, blob))
        }
    }

    @Test fun unsupportedTargetsNeverEnterTheNativeReader() {
        listOf(
            "https://dsh.example:8443/api/file?path=%2Fprivate",
            "blob:null/$id",
            "blob:https://third.example/$id",
            "blob:http://dsh.example:8443/$id",
            "blob:https://dsh.example/$id",
            "blob:https://user@dsh.example:8443/$id",
            "$blob?token=value",
            "file:///sdcard/private.txt",
            "content://authority/file",
            "data:text/html,x",
        ).forEach { assertFalse(DshFileDownload.accepts(root, root.toString(), it)) }
    }

    @Test fun suggestedNameIsAFileNameOnly() {
        assertEquals("报告 +1.pdf", DshFileDownload.suggestedName("attachment; filename*=UTF-8''%E6%8A%A5%E5%91%8A%20%2B1.pdf"))
        assertEquals("report.txt", DshFileDownload.suggestedName("attachment; filename=\"../report.txt\""))
    }
}
