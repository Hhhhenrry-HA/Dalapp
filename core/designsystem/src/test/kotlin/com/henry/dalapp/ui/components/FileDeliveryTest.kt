package com.henry.dalapp.ui.components

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream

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
}
