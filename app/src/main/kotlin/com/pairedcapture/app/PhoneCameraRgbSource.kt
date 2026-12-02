package com.pairedcapture.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat as AndroidImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.graphics.BitmapFactory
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
import com.streaming.capture.api.AcquisitionType
import com.streaming.capture.api.Feed
import com.streaming.capture.api.FrameTiming
import com.streaming.capture.api.ImageFormat
import com.streaming.capture.api.OwnedBytes
import com.streaming.capture.api.PreviewFrame
import com.streaming.capture.api.PhysicalSourceId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val generation = AtomicLong(0L)
    private val lifecycleMutex = Mutex()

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
        lifecycleMutex.withLock {
        if (activeSessionId == sessionId && imageCapture != null) return@withLock
        stopInternal()
        val activeGeneration = generation.incrementAndGet()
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
                if (currentSession != null && generation.get() == activeGeneration) {
                    val converted = imageProxyToJpeg(image)
                    if (converted != null) {
                        val nowNanos = SystemClock.elapsedRealtimeNanos()
                        _frames.tryEmit(
                            PreviewFrame(
                                pixels = OwnedBytes(converted.bytes),
                                feed = Feed.VISIBLE,
                                format = ImageFormat(
                                    encoding = "JPEG",
                                    width = converted.width,
                                    height = converted.height,
                                    orientationDegrees = image.imageInfo.rotationDegrees
                                ),
                                timing = FrameTiming(
                                    arrivalNanos = nowNanos,
                                    arrivalClock = ANDROID_ARRIVAL_CLOCK
                                ),
                                session = currentSession,
                                sequence = sequence.incrementAndGet(),
                                sourceIdentity = PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB,
                                sourceGeneration = activeGeneration,
                                acquisitionType = AcquisitionType.CAMERAX_PREVIEW_FRAME
                            )
                        )
                    }
                }
            } finally {
                image.close()
            }
        }

        withContext(Dispatchers.Main) {
            cameraProvider?.let { existing ->
                existing.unbind(*boundUseCases.toTypedArray())
            }
            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                analysis,
                capture
            )
            boundUseCases = listOf(analysis, capture)
        }
        }
    }

    fun isCurrent(frame: PreviewFrame): Boolean = frame.session == activeSessionId &&
        frame.sourceGeneration == generation.get() && frame.sourceIdentity == PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB

    suspend fun captureStillFrame(sessionId: String): PreviewFrame {
        val capture = imageCapture
            ?: throw IllegalStateException("PhoneCameraRgbSource ImageCapture is not bound")
        val requestGeneration = generation.get()
        if (activeSessionId != sessionId || requestGeneration <= 0L) {
            throw IllegalStateException("PhoneCameraRgbSource session mismatch")
        }

        return suspendCancellableCoroutine { continuation ->
            capture.takePicture(
                cameraExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            if (!continuation.isActive || activeSessionId != sessionId || generation.get() != requestGeneration) return
                            require(image.format == AndroidImageFormat.JPEG) { "ImageCapture returned non-JPEG format ${image.format}" }
                            val nowNanos = SystemClock.elapsedRealtimeNanos()
                            val buffer = image.planes.firstOrNull()?.buffer
                            val bytes = if (buffer != null) {
                                ByteArray(buffer.remaining()).also { buffer.get(it) }
                            } else {
                                ByteArray(0)
                            }
                            require(bytes.size > 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
                                "ImageCapture JPEG payload is malformed"
                            }
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                            require(bounds.outWidth == image.width && bounds.outHeight == image.height) {
                                "ImageCapture dimensions do not match JPEG payload"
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
                                    sequence = sequence.incrementAndGet(),
                                    sourceIdentity = PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB,
                                    sourceGeneration = requestGeneration,
                                    acquisitionType = AcquisitionType.CAMERAX_STILL
                                )
                            )
                        } catch (error: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(error)
                        } finally {
                            image.close()
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        if (continuation.isActive) continuation.resumeWithException(exception)
                    }
                }
            )
        }
    }

    suspend fun stop() {
        lifecycleMutex.withLock { stopInternal() }
    }

    private suspend fun stopInternal() {
        activeSessionId = null
        generation.incrementAndGet()
        imageCapture = null
        withContext(Dispatchers.Main) {
            cameraProvider?.let { provider ->
                if (boundUseCases.isNotEmpty()) provider.unbind(*boundUseCases.toTypedArray())
            }
            boundUseCases = emptyList()
            lifecycleOwner.registry.currentState = Lifecycle.State.CREATED
        }
    }

    fun shutdown() {
        cameraExecutor.shutdown()
    }

    private var boundUseCases: List<androidx.camera.core.UseCase> = emptyList()

    private data class ConvertedJpeg(val bytes: ByteArray, val width: Int, val height: Int)

    private fun imageProxyToJpeg(image: ImageProxy): ConvertedJpeg? {
        if (image.format != AndroidImageFormat.YUV_420_888 || image.planes.size < 3) return null
        val width = image.width
        val height = image.height
        val crop = image.cropRect.let { Rect(it.left, it.top, it.right, it.bottom) }
        crop.left = crop.left.coerceIn(0, width - 1)
        crop.top = crop.top.coerceIn(0, height - 1)
        crop.right = crop.right.coerceIn(crop.left + 1, width)
        crop.bottom = crop.bottom.coerceIn(crop.top + 1, height)
        crop.left += crop.left and 1
        crop.top += crop.top and 1
        crop.right -= crop.right and 1
        crop.bottom -= crop.bottom and 1
        val outWidth = crop.width()
        val outHeight = crop.height()
        if (outWidth <= 0 || outHeight <= 0) return null
        val nv21 = ByteArray(outWidth * outHeight * 3 / 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yBase = yBuf.position()
        val uBase = uBuf.position()
        val vBase = vBuf.position()
        var pos = 0
        for (row in crop.top until crop.bottom) {
            val rowStart = yBase + row * yPlane.rowStride
            for (col in crop.left until crop.right) {
                nv21[pos++] = yBuf.get(rowStart + col * yPlane.pixelStride)
            }
        }

        for (row in crop.top / 2 until crop.bottom / 2) {
            val uRowStart = uBase + row * uPlane.rowStride
            val vRowStart = vBase + row * vPlane.rowStride
            for (col in crop.left / 2 until crop.right / 2) {
                nv21[pos++] = vBuf.get(vRowStart + col * vPlane.pixelStride)
                nv21[pos++] = uBuf.get(uRowStart + col * uPlane.pixelStride)
            }
        }

        val out = ByteArrayOutputStream()
        val yuvImage = YuvImage(nv21, AndroidImageFormat.NV21, outWidth, outHeight, null)
        check(yuvImage.compressToJpeg(Rect(0, 0, outWidth, outHeight), 85, out)) { "YUV conversion failed" }
        return ConvertedJpeg(out.toByteArray(), outWidth, outHeight)
    }
}
