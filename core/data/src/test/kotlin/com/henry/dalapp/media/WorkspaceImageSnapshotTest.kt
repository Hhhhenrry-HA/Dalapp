package com.henry.dalapp.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.ImageGenClient
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.env.ImageSnapshot
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.storage.AttachmentStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceImageSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `compatible images preserve bytes in distinct owned snapshots`() {
        val store = AttachmentStore(temporary.newFolder("attachments"))
        val snapshots = WorkspaceImageSnapshot(store)
        val formats = listOf(
            Triple("png", "image/png", Bitmap.CompressFormat.PNG),
            Triple("jpg", "image/jpeg", Bitmap.CompressFormat.JPEG),
            Triple("webp", "image/webp", Bitmap.CompressFormat.WEBP_LOSSLESS),
        )
        for ((extension, mime, format) in formats) {
            val source = temporary.newFile("workspace.$extension")
            val bytes = encode(20, 10, format) { eraseColor(Color.RED) }
            source.writeBytes(bytes)
            val first = snapshots.save(source.name, mime, source.readBytes())
            val second = snapshots.save(source.name, mime, source.readBytes())
            assertEquals(source.name, first.name)
            assertEquals(AttachmentKind.IMAGE, first.kind)
            assertEquals(mime, first.mimeType)
            assertNotEquals(first.id, second.id)
            assertNotEquals(first.localPath, second.localPath)
            assertArrayEquals(bytes, owned(store, first).readBytes())
            assertArrayEquals(bytes, owned(store, second).readBytes())
            assertArrayEquals(bytes, source.readBytes())
            // The snapshot remains useful even if the workspace file is replaced or deleted.
            assertTrue(source.delete())
            assertArrayEquals(bytes, owned(store, first).readBytes())
        }
    }

    @Test fun `resize preserves alpha and a large transparent snapshot fits the byte budget`() {
        val store = AttachmentStore(temporary.newFolder("attachments"))
        val snapshots = WorkspaceImageSnapshot(store)
        val oversizedEdge = encode(1600, 800, Bitmap.CompressFormat.PNG) { setPixel(500, 500, Color.RED) }
        val image = snapshots.save("transparent.png", "image/png", oversizedEdge)
        assertEquals("image/png", image.mimeType)
        val resized = decode(store, image)
        assertEquals(1568, resized.width)
        assertEquals(784, resized.height)
        assertEquals(0, Color.alpha(resized.getPixel(0, 0)))
        resized.recycle()

        // Independently exercise the byte cap without crossing the edge cap.
        val size = 1300
        val random = Random(10)
        val denseAlpha = encode(size, size, Bitmap.CompressFormat.PNG) {
            val pixels = IntArray(size * size) { random.nextInt() }
            setPixels(pixels, 0, size, 0, 0, size, size)
        }
        assertTrue(denseAlpha.size > SEND_BYTES)
        val smaller = snapshots.save("noise.png", "image/png", denseAlpha)
        val fit = decode(store, smaller)
        assertTrue(smaller.sizeBytes <= SEND_BYTES)
        assertTrue(fit.width < size)
        assertEquals(fit.width, fit.height)
        assertTrue(fit.hasAlpha())
        fit.recycle()
    }

    @Test fun `cancel during save discards only the snapshot without a receipt`() = runTest {
        val store = AttachmentStore(temporary.newFolder("attachments"))
        val workspace = LocalDirectoryWorkspace(temporary.root)
        val source = temporary.newFile("shot.png").apply {
            writeBytes(encode(12, 10, Bitmap.CompressFormat.PNG) { eraseColor(Color.GREEN) })
        }
        val snapshots = WorkspaceImageSnapshot(store)
        val committed = snapshots.save(source.name, "image/png", source.readBytes())
        snapshots.receiptStored(listOf(committed))
        val task = launch {
            val tool = workspace.createTools(images = ImageSnapshot { name, mime, bytes ->
                snapshots.save(name, mime, bytes).also { cancel() }
            }).single { it.definition.name == "read_image" }
            try {
                val result = tool.execute(JsonObject(mapOf("path" to JsonPrimitive(source.name))))
                snapshots.receiptStored(result.attachments)
            } finally {
                snapshots.discardPending()
            }
        }
        task.join()
        assertTrue(task.isCancelled)
        assertEquals(listOf(owned(store, committed)), store.root.listFiles().orEmpty().toList())
        assertArrayEquals(source.readBytes(), owned(store, committed).readBytes())
    }

    @Test fun `cancelling a multi-image generation discards the partial batch but keeps images with receipts`() = runBlocking {
        val store = AttachmentStore(temporary.newFolder("generated"))
        val snapshots = WorkspaceImageSnapshot(store)
        val png = encode(12, 10, Bitmap.CompressFormat.PNG) { eraseColor(Color.GREEN) }
        val committed = snapshots.saveGeneratedImage("committed.png", "image/png", png)
        snapshots.receiptStored(listOf(committed))

        val secondStarted = CompletableDeferred<Unit>()
        val cancelled = CountDownLatch(1)
        val http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: Call) { cancelled.countDown() }
        }).addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/prompt" -> """{"prompt_id":"fixture"}""".toResponseBody()
                "/history" -> """{"fixture":{"outputs":{"5":{"images":[{"filename":"first.png"},{"filename":"second.png"}]}}}}""".toResponseBody()
                "/view" -> {
                    if (request.url.queryParameter("filename") == "second.png") {
                        secondStarted.complete(Unit)
                        check(cancelled.await(5, TimeUnit.SECONDS)) { "Second download was not cancelled" }
                        throw IOException("cancelled fixture")
                    }
                    png.toResponseBody()
                }
                else -> error("Unexpected image request")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
        }.build()
        val generator = ImageGenClient(store.root, http).withImageStorage(snapshots::saveGeneratedImage)
        val config = ImageGenConfig(provider = ImageGenProvider.COMFLY, baseUrl = "https://image-fixture.invalid",
            comflyWorkflowJson = """{"1":{"inputs":{"text":""}},"3":{"inputs":{"seed":1}},
                "2":{"inputs":{"text":""}},"4":{"inputs":{"width":512,"height":512}},"5":{"inputs":{"images":["3",0]}}}""")
        val work = launch {
            try {
                generator.generate(config, "sample")
                error("An incomplete batch must not produce a result")
            } finally {
                snapshots.discardPending()
            }
        }
        withTimeout(5_000) { secondStarted.await() }
        try {
            assertEquals(2, store.root.listFiles().orEmpty().size)
        } finally {
            withTimeout(5_000) { work.cancelAndJoin() }
        }
        assertTrue(work.isCancelled)
        assertEquals(listOf(owned(store, committed)), store.root.listFiles().orEmpty().toList())
        assertArrayEquals(png, owned(store, committed).readBytes())
    }

    @Test fun `animated GIF is sent as the first frame with matching MIME`() {
        // 2x1, red then blue. Both frames use the same global two-color table.
        val gif = hex("47 49 46 38 39 61 02 00 01 00 80 00 00 FF 00 00 00 00 FF " +
            "2C 00 00 00 00 02 00 01 00 00 02 02 04 0A 00 " +
            "2C 00 00 00 00 02 00 01 00 00 02 02 4C 0A 00 3B")
        val store = AttachmentStore(temporary.newFolder("attachments"))
        val result = WorkspaceImageSnapshot(store).save("animation.gif", "image/gif", gif)
        assertTrue(result.mimeType in setOf("image/png", "image/jpeg"))
        assertEquals(if (result.mimeType == "image/png") "animation.png" else "animation.jpg", result.name)
        val still = decode(store, result)
        assertEquals(2, still.width)
        assertEquals(1, still.height)
        assertTrue(Color.red(still.getPixel(0, 0)) > 220)
        assertTrue(Color.blue(still.getPixel(0, 0)) < 30)
        still.recycle()
    }

    @Test fun `rotated JPEG is stored with orientation baked into the pixels`() {
        val jpeg = encode(64, 32, Bitmap.CompressFormat.JPEG) {
            for (y in 0 until height) for (x in 0 until width) setPixel(x, y, if (x < 32) Color.RED else Color.BLUE)
        }
        // APP1, little-endian TIFF, IFD0 Orientation=6 (90 degrees clockwise).
        val app1 = hex("FF E1 00 22 45 78 69 66 00 00 49 49 2A 00 08 00 00 00 " +
            "01 00 12 01 03 00 01 00 00 00 06 00 00 00 00 00 00 00")
        val source = jpeg.copyOfRange(0, 2) + app1 + jpeg.copyOfRange(2, jpeg.size)
        val store = AttachmentStore(temporary.newFolder("attachments"))
        val result = WorkspaceImageSnapshot(store).save("camera.jpg", "image/jpeg", source)
        assertEquals("image/jpeg", result.mimeType)
        val upright = decode(store, result)
        assertEquals(32, upright.width)
        assertEquals(64, upright.height)
        assertTrue(Color.red(upright.getPixel(16, 8)) > 220)
        assertTrue(Color.blue(upright.getPixel(16, 55)) > 220)
        upright.recycle()
    }

    @Test fun `mismatched or undecodable files leave no attachment`() {
        val store = AttachmentStore(temporary.newFolder("attachments"))
        val snapshots = WorkspaceImageSnapshot(store)
        val png = encode(16, 16, Bitmap.CompressFormat.PNG) { eraseColor(Color.BLUE) }
        val invalidJpeg = hex("FF D8 FF E0 00 02 FF D9") // Has a signature and trailer but no decodable frame.
        assertThrows(IllegalArgumentException::class.java) { snapshots.save("wrong.jpg", "image/jpeg", png) }
        assertThrows(IllegalArgumentException::class.java) { snapshots.save("fake.jpg", "image/jpeg", invalidJpeg) }
        assertThrows(IllegalArgumentException::class.java) { snapshots.save("cut.png", "image/png", png.copyOf(png.size - 1)) }
        assertTrue(store.root.listFiles().orEmpty().isEmpty())
    }

    private fun owned(store: AttachmentStore, result: MessageAttachment): File =
        checkNotNull(store.resolveOwned(result.localPath)).also { assertEquals(it.length(), result.sizeBytes) }

    private fun decode(store: AttachmentStore, result: MessageAttachment): Bitmap {
        val options = BitmapFactory.Options()
        return checkNotNull(BitmapFactory.decodeFile(owned(store, result).path, options)).also {
            assertEquals(result.mimeType, options.outMimeType)
        }
    }

    private fun encode(width: Int, height: Int, format: Bitmap.CompressFormat, paint: Bitmap.() -> Unit): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.paint()
            ByteArrayOutputStream().also { assertTrue(bitmap.compress(format, 95, it)) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun hex(bytes: String): ByteArray = bytes.split(' ').map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        const val SEND_BYTES = 3_670_016L
    }
}
