package com.henry.dalapp.server

import com.henry.dalapp.agent.NovelPortraitLayout
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JvmNovelPortraitTest {
    @Test fun jpegIsRegeneratedAsPngOnBlackCanvasWithoutCropping() {
        val source = BufferedImage(20, 40, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until source.height) for (x in 0 until source.width) {
            source.setRGB(x, y, if (y < 20) Color.RED.rgb else Color.GREEN.rgb)
        }
        val bytes = ByteArrayOutputStream().use {
            check(ImageIO.write(source, "jpeg", it))
            it.toByteArray()
        }
        val result = jvmNovelPortraitRenderer.render(bytes) { width, height ->
            assertEquals(20 to 40, width to height)
            NovelPortraitLayout(64, 64, 32, 64)
        }
        val decoded = checkNotNull(ImageIO.read(ByteArrayInputStream(result)))
        assertEquals(64 to 64, decoded.width to decoded.height)
        assertEquals(Color.BLACK.rgb, decoded.getRGB(0, 32))
        assertEquals(Color.BLACK.rgb, decoded.getRGB(63, 32))
        assertTrue(Color(decoded.getRGB(32, 0)).let { it.red > 200 && it.green < 50 })
        assertTrue(Color(decoded.getRGB(32, 63)).let { it.green > 200 && it.red < 50 })
    }
}
