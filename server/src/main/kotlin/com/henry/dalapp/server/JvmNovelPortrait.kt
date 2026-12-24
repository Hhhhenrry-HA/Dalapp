package com.henry.dalapp.server

import com.henry.dalapp.agent.NovelPortraitRenderer
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

internal val jvmNovelPortraitRenderer = NovelPortraitRenderer { bytes, layout ->
    MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: error("Unsupported portrait image")
        try {
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            val target = layout(width, height)
            val sample = target.sourceSampleSize(width, height)
            val params = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
            val source = reader.read(0, params)
            val result = BufferedImage(target.width, target.height, BufferedImage.TYPE_INT_RGB)
            val graphics = result.createGraphics()
            try {
                graphics.color = Color.BLACK
                graphics.fillRect(0, 0, target.width, target.height)
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                graphics.drawImage(source, target.x, target.y, target.drawWidth, target.drawHeight, null)
            } finally {
                graphics.dispose()
            }
            ByteArrayOutputStream().use { out ->
                check(ImageIO.write(result, "png", out))
                out.toByteArray()
            }
        } finally {
            reader.dispose()
        }
    }
}
