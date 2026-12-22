package com.henry.dalapp.feature.chat.browser

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WebCaptureOptionsTest {
    @Test
    fun `export defaults to viewport PNG`() {
        val options = captureOptions(Json.parseToJsonElement("{}").jsonObject)
        assertEquals(CaptureFormat.PNG, options.format)
        assertEquals(false, options.fullPage)
        assertNull(options.selector)
    }

    @Test
    fun `PDF supports full page and an explicit CSS selector`() {
        val options = captureOptions(Json.parseToJsonElement("""{"format":"pdf","fullPage":true,"selector":"#invoice > table"}""").jsonObject)
        assertEquals(CaptureFormat.PDF, options.format)
        assertEquals(true, options.fullPage)
        assertEquals("#invoice > table", options.selector)
    }

    @Test
    fun `rejects invalid export parameters rather than capturing something different`() {
        for (json in listOf("""{"format":"jpg"}""", """{"fullPage":"true"}""", """{"selector":" "}""")) {
            assertThrows(IllegalArgumentException::class.java) { captureOptions(Json.parseToJsonElement(json).jsonObject) }
        }
    }

    @Test
    fun `long regions cover short final rows and columns without duplicated pixels`() {
        val region = CaptureRect(20, 80, 29, 88)
        assertEquals(
            listOf(CaptureRect(20, 80, 26, 85), CaptureRect(26, 80, 29, 85),
                CaptureRect(20, 85, 26, 88), CaptureRect(26, 85, 29, 88)),
            region.tiles(maxWidth = 6, maxHeight = 5).toList(),
        )
    }
}
