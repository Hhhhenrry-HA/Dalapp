package com.henry.dalapp.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.henry.dalapp.agent.NovelPortraitRenderer
import java.io.ByteArrayOutputStream

internal val androidNovelPortraitRenderer = NovelPortraitRenderer { bytes, layout ->
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val target = layout(bounds.outWidth, bounds.outHeight)
    val options = BitmapFactory.Options().apply {
        inSampleSize = target.sourceSampleSize(bounds.outWidth, bounds.outHeight)
    }
    val source = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    try {
        val result = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
        try {
            result.eraseColor(Color.BLACK)
            result.setHasAlpha(false)
            val area = Rect(target.x, target.y, target.x + target.drawWidth, target.y + target.drawHeight)
            Canvas(result).drawBitmap(source, null, area, Paint(Paint.FILTER_BITMAP_FLAG))
            ByteArrayOutputStream().use { out ->
                check(result.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            result.recycle()
        }
    } finally {
        source.recycle()
    }
}
