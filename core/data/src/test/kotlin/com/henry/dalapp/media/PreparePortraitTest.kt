package com.henry.dalapp.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.PortraitRef
import java.io.File
import java.io.IOException
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreparePortraitTest {
    @Test fun noisyRotatedPhotoFitsTheReferenceBudgetAndDropsSourceMetadata() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = File.createTempFile("portrait", ".jpg", context.cacheDir)
        try {
            val width = 1600
            val height = 900
            val random = Random(51)
            val colors = IntArray(width * height) { random.nextInt() or 0xff000000.toInt() }
            val bitmap = Bitmap.createBitmap(colors, width, height, Bitmap.Config.ARGB_8888)
            try { source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it)) } }
            finally { bitmap.recycle() }
            ExifInterface(source.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                setAttribute(ExifInterface.TAG_ARTIST, "source owner")
                saveAttributes()
            }
            val bytes = source.inputStream().use { preparePortrait(it) }
            assertTrue(bytes.size in 1..PortraitRef.MAX_BYTES)
            val ref = PortraitRef.from(bytes)
            assertTrue(ref.matches(bytes))
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
            assertEquals(height.toDouble() / width, size.outWidth.toDouble() / size.outHeight, 0.02)
            val exif = ExifInterface(bytes.inputStream())
            assertNull(exif.getAttribute(ExifInterface.TAG_ARTIST))
            // Re-encoded JPEGs may omit Orientation (UNDEFINED) or report NORMAL; both mean
            // the already-rotated pixels must not receive a second rotation.
            assertTrue(exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) in
                setOf(ExifInterface.ORIENTATION_UNDEFINED, ExifInterface.ORIENTATION_NORMAL))
        } finally { source.delete() }
    }

    @Test fun unreadableSourceNeverBecomesAReference() {
        assertThrows(IOException::class.java) { preparePortrait(byteArrayOf(7, 12, 51)) }
    }
}
