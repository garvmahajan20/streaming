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
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Captures live RGB frames from the Android phone's rear camera via CameraX
 * and emits them as PreviewFrame(Feed.VISIBLE) for the right pane.
 */
internal class PhoneCameraRgbSource(context: Context) {

    private val appContext = context.applicationContext
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val sequence = AtomicLong(0L)

    private val _frames = MutableSharedFlow<PreviewFrame>(extraBufferCapacity = 4)
    val frames: Flow<PreviewFrame> = _frames.asSharedFlow()

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var cameraProvider: ProcessCameraProvider? = null

    private val lifecycleOwner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    suspend fun start(sessionId: String) {
        if (!hasCameraPermission()) return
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

        analysis.setAnalyzer(analysisExecutor) { image ->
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
                analysis
            )
        }
    }

    suspend fun stop() {
        activeSessionId = null
        withContext(Dispatchers.Main) {
            cameraProvider?.unbindAll()
            lifecycleOwner.registry.currentState = Lifecycle.State.CREATED
        }
    }

    private fun imageProxyToJpeg(image: ImageProxy): ByteArray? {
        if (image.format != AndroidImageFormat.YUV_420_888 || image.planes.size < 3) return null
        val yBuffer = image.planes[0].buffer
        val uBuffer = image.planes[1].buffer
        val vBuffer = image.planes[2].buffer

        val ySize = yBuffer.remaining()
        val uSize = uBuffer.remaining()
        val vSize = vBuffer.remaining()
        val nv21 = ByteArray(ySize + uSize + vSize)

        yBuffer.get(nv21, 0, ySize)
        vBuffer.get(nv21, ySize, vSize)
        uBuffer.get(nv21, ySize + vSize, uSize)

        val out = ByteArrayOutputStream()
        val yuvImage = YuvImage(nv21, AndroidImageFormat.NV21, image.width, image.height, null)
        yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 85, out)
        return out.toByteArray()
    }
}
