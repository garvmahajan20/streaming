package com.pairedcapture.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat as AndroidImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.streaming.capture.api.ANDROID_ARRIVAL_CLOCK
import com.streaming.capture.api.Feed
import com.streaming.capture.api.FrameTiming
import com.streaming.capture.api.ImageFormat
import com.streaming.capture.api.OwnedBytes
import com.streaming.capture.api.PreviewFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Captures live RGB preview frames (ImageAnalysis) and genuine still photographs
 * (ImageCapture) from the Android phone's rear camera via CameraX.
 */
internal class PhoneCameraRgbSource(context: Context) {

    private val appContext = context.applicationContext
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val sequence = AtomicLong(0L)

    private val _frames = MutableSharedFlow<PreviewFrame>(extraBufferCapacity = 4)
    val frames: Flow<PreviewFrame> = _frames.asSharedFlow()

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var cameraProvider: ProcessCameraProvider? = null

    @Volatile
    private var imageCapture: ImageCapture? = null

    private val lifecycleOwner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    suspend fun start(sessionId: String) {
        if (!hasCameraPermission()) {
            throw SecurityException("CAMERA permission not granted for PhoneCameraRgbSource")
        }
        activeSessionId = sessionId
        val provider = withContext(Dispatchers.Main) {
            lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
            val future = ProcessCameraProvider.getInstance(appContext)
            withContext(Dispatchers.IO) { future.get() }
        }
        cameraProvider = provider

        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
        imageCapture = capture

        analysis.setAnalyzer(cameraExecutor) { image ->
            try {
                val currentSession = activeSessionId
                if (currentSession != null) {
                    val jpeg = imageProxyToJpeg(image)
                    if (jpeg != null) {
                        val nowNanos = SystemClock.elapsedRealtimeNanos()
                        _frames.tryEmit(
                            PreviewFrame(
                                pixels = OwnedBytes(jpeg),
                                feed = Feed.VISIBLE,
                                format = ImageFormat(
                                    encoding = "JPEG",
                                    width = image.width,
                                    height = image.height,
                                    orientationDegrees = image.imageInfo.rotationDegrees
                                ),
                                timing = FrameTiming(
                                    arrivalNanos = nowNanos,
                                    arrivalClock = ANDROID_ARRIVAL_CLOCK
                                ),
                                session = currentSession,
                                sequence = sequence.incrementAndGet()
                            )
                        )
                    }
                }
            } finally {
                image.close()
            }
        }

        withContext(Dispatchers.Main) {
            provider.unbindAll()
            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                analysis,
                capture
            )
        }
    }

    suspend fun captureStillFrame(sessionId: String): PreviewFrame {
        val capture = imageCapture
            ?: throw IllegalStateException("PhoneCameraRgbSource ImageCapture is not bound")
        if (activeSessionId != sessionId) {
            throw IllegalStateException("PhoneCameraRgbSource session mismatch")
        }

        return suspendCancellableCoroutine { continuation ->
            capture.takePicture(
                cameraExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            val nowNanos = SystemClock.elapsedRealtimeNanos()
                            val buffer = image.planes.firstOrNull()?.buffer
                            val bytes = if (buffer != null) {
                                ByteArray(buffer.remaining()).also { buffer.get(it) }
                            } else {
                                ByteArray(0)
                            }
                            continuation.resume(
                                PreviewFrame(
                                    pixels = OwnedBytes(bytes),
                                    feed = Feed.VISIBLE,
                                    format = ImageFormat(
                                        encoding = "JPEG",
                                        width = image.width,
                                        height = image.height,
                                        orientationDegrees = image.imageInfo.rotationDegrees
                                    ),
                                    timing = FrameTiming(
                                        arrivalNanos = nowNanos,
                                        arrivalClock = ANDROID_ARRIVAL_CLOCK
                                    ),
                                    session = sessionId,
                                    sequence = sequence.incrementAndGet()
                                )
                            )
                        } finally {
                            image.close()
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        continuation.resumeWithException(exception)
                    }
                }
            )
        }
    }

    suspend fun stop() {
        activeSessionId = null
        imageCapture = null
        withContext(Dispatchers.Main) {
            cameraProvider?.unbindAll()
            lifecycleOwner.registry.currentState = Lifecycle.State.CREATED
        }
    }

    fun shutdown() {
        cameraExecutor.shutdown()
    }

    private fun imageProxyToJpeg(image: ImageProxy): ByteArray? {
        if (image.format != AndroidImageFormat.YUV_420_888 || image.planes.size < 3) return null
        val width = image.width
        val height = image.height
        val nv21 = ByteArray(width * height * 3 / 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        var pos = 0
        for (row in 0 until height) {
            val rowStart = row * yPlane.rowStride
            for (col in 0 until width) {
                nv21[pos++] = yBuf.get(rowStart + col * yPlane.pixelStride)
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        for (row in 0 until chromaHeight) {
            val uRowStart = row * uPlane.rowStride
            val vRowStart = row * vPlane.rowStride
            for (col in 0 until chromaWidth) {
                nv21[pos++] = vBuf.get(vRowStart + col * vPlane.pixelStride)
                nv21[pos++] = uBuf.get(uRowStart + col * uPlane.pixelStride)
            }
        }

        val out = ByteArrayOutputStream()
        val yuvImage = YuvImage(nv21, AndroidImageFormat.NV21, width, height, null)
        yuvImage.compressToJpeg(Rect(0, 0, width, height), 85, out)
        return out.toByteArray()
    }
}
