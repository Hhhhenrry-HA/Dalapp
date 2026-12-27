package com.henry.dalapp.feature.environment

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun LanQrCamera(modifier: Modifier, onRead: (String) -> Unit, onError: () -> Unit) {
    var view by remember { mutableStateOf<TextureView?>(null) }
    val read by rememberUpdatedState(onRead)
    val error by rememberUpdatedState(onError)
    AndroidView(modifier = modifier, factory = { TextureView(it).also { texture -> view = texture } })
    val texture = view ?: return
    LifecycleResumeEffect(texture) {
        val camera = LanCameraPreview(texture, { read(it) }, { error() })
        camera.start()
        onPauseOrDispose { camera.close() }
    }
}

/** Camera/session state lives on main. The frame worker only copies luma and decodes QR locally. */
private class LanCameraPreview(
    private val texture: TextureView,
    private val onRead: (String) -> Unit,
    private val onError: () -> Unit,
) : TextureView.SurfaceTextureListener {
    private val manager = texture.context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())
    private val delivered = AtomicBoolean(false)
    private var closed = false
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var worker: HandlerThread? = null
    private var reader: ImageReader? = null
    private var preview: Surface? = null
    private var previewSize: Size? = null
    private var sensorOrientation = 0

    fun start() {
        texture.surfaceTextureListener = this
        texture.surfaceTexture?.takeIf { texture.isAvailable }?.let { open(it) }
    }

    @SuppressLint("MissingPermission")
    private fun open(surface: SurfaceTexture) {
        if (closed) return
        if (texture.context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            fail()
            return
        }
        try {
            val id = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK
            }
            if (id == null) { fail(); return }
            val characteristics = manager.getCameraCharacteristics(id)
            val streams = checkNotNull(characteristics[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP])
            val size = scanSize(streams.getOutputSizes(SurfaceTexture::class.java))
            val analysis = scanSize(streams.getOutputSizes(ImageFormat.YUV_420_888))
            sensorOrientation = characteristics[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0
            previewSize = size
            surface.setDefaultBufferSize(size.width, size.height)
            transform()
            val output = Surface(surface).also { preview = it }
            val frames = ImageReader.newInstance(analysis.width, analysis.height, ImageFormat.YUV_420_888, 2)
                .also { reader = it }
            val thread = HandlerThread("DalappQrFrames").also { worker = it; it.start() }
            frames.setOnImageAvailableListener({ source ->
                source.acquireLatestImage()?.use { image ->
                    if (!delivered.get()) decodeQr(image)?.let { text ->
                        if (delivered.compareAndSet(false, true)) main.post {
                            if (!closed) { close(); onRead(text) }
                        }
                    }
                }
            }, Handler(thread.looper))
            val continuousFocus = characteristics[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]
                ?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (closed) { device.close(); return }
                    camera = device
                    beginPreview(device, output, frames.surface, continuousFocus)
                }

                override fun onDisconnected(device: CameraDevice) { device.close(); fail() }
                override fun onError(device: CameraDevice, error: Int) { device.close(); fail() }
            }, main)
        } catch (_: Exception) {
            fail()
        }
    }

    @Suppress("DEPRECATION")
    private fun beginPreview(device: CameraDevice, view: Surface, analysis: Surface, continuousFocus: Boolean) {
        try {
            device.createCaptureSession(listOf(view, analysis), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(active: CameraCaptureSession) {
                    if (closed) { active.close(); return }
                    session = active
                    try {
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(view)
                            addTarget(analysis)
                            if (continuousFocus) set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        active.setRepeatingRequest(request.build(), null, main)
                    } catch (_: Exception) { fail() }
                }

                override fun onConfigureFailed(active: CameraCaptureSession) { active.close(); fail() }
            }, main)
        } catch (_: Exception) { fail() }
    }

    private fun transform() {
        val size = previewSize ?: return
        val width = texture.width.toFloat()
        val height = texture.height.toFloat()
        if (width == 0f || height == 0f) return
        val displayDegrees = when (texture.display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val degrees = (sensorOrientation - displayDegrees + 360) % 360
        val swapped = degrees % 180 != 0
        val scale = minOf(width / (if (swapped) size.height else size.width),
            height / (if (swapped) size.width else size.height))
        texture.setTransform(Matrix().apply {
            setScale(size.width / width, size.height / height)
            postTranslate(-size.width / 2f, -size.height / 2f)
            postRotate(degrees.toFloat())
            postScale(scale, scale)
            postTranslate(width / 2f, height / 2f)
        })
    }

    private fun fail() {
        if (!closed) { close(); onError() }
    }

    fun close() {
        if (closed) return
        closed = true
        delivered.set(true)
        texture.surfaceTextureListener = null
        session?.close()
        camera?.close()
        preview?.release()
        val frames = reader ?: return
        frames.setOnImageAvailableListener(null, null)
        val thread = worker
        if (thread == null) frames.close() else {
            // Serialize close after any frame currently being decoded.
            Handler(thread.looper).post {
                frames.close()
                thread.quitSafely()
            }
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = open(surface)
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = transform()
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean { close(); return true }
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
}

private fun scanSize(sizes: Array<Size>): Size = sizes.filter { it.width <= 1280 && it.height <= 1280 }
    .maxByOrNull { it.width * it.height } ?: sizes.minBy { it.width * it.height }

private fun decodeQr(image: Image): String? {
    // YUV_420_888 guarantees a pixel stride of one for its Y plane; row padding may vary.
    val plane = image.planes[0]
    val width = image.width
    val height = image.height
    val luma = ByteArray(width * height)
    val buffer = plane.buffer
    val start = buffer.position()
    for (row in 0 until height) {
        buffer.position(start + row * plane.rowStride)
        buffer.get(luma, row * width, width)
    }
    val source = PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false)
    return try { QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text }
    catch (_: ReaderException) { null }
}
