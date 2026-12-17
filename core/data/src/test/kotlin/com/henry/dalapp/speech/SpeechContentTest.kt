package com.henry.dalapp.speech

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechContentTest {
    @Test fun stripsMarkdownChromeAndKeepsReadableLabels() {
        val input = """
            # **标题**
            - 参考 [公开手册](https://example.invalid/manual)
            ![截图](https://example.invalid/image.png)
            ```kotlin
            println("程序片段")
            ```
            也可以点 `继续`。
        """.trimIndent()
        assertEquals(listOf("标题 参考 公开手册 也可以点 继续。"), SpeechText.segments(SpeechText.plain(input)))
    }

    @Test fun longInputsStayBoundedWithoutSplittingSurrogates() {
        val text = "中文🙂".repeat(700)
        val segments = SpeechText.segments(text, 101)
        assertTrue(segments.size > 1)
        assertEquals(text, segments.joinToString(""))
        for (segment in segments) {
            assertTrue(segment.length <= 101)
            assertFalse(Character.isLowSurrogate(segment.first()))
            assertFalse(Character.isHighSurrogate(segment.last()))
        }
    }

    @Test fun wavContainsExactlyTheRecordedMonoPcmFrames() {
        val wave = ByteBuffer.allocate(100).order(ByteOrder.LITTLE_ENDIAN)
        wave.position(44)
        wave.putShort(-123).putShort(456)
        val bytes = SpeechRecording.finishWav(wave, 2)
        val fields = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(48, bytes.size)
        assertEquals("RIFF", bytes.decodeToString(0, 4))
        assertEquals("WAVE", bytes.decodeToString(8, 12))
        assertEquals(40, fields.getInt(4))
        assertEquals("data", bytes.decodeToString(36, 40))
        assertEquals(1, fields.getShort(20).toInt())
        assertEquals(1, fields.getShort(22).toInt())
        assertEquals(16_000, fields.getInt(24))
        assertEquals(16, fields.getShort(34).toInt())
        assertEquals(4, fields.getInt(40))
        assertEquals(-123, fields.getShort(44).toInt())
        assertEquals(456, fields.getShort(46).toInt())
    }
}
