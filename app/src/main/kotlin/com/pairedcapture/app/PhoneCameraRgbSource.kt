package com.pairedcapture.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat as AndroidImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.view.Surface
import android.view.WindowManager
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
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
import com.streaming.capture.api.OriginalImage
import com.streaming.capture.api.OwnedBytes
import com.streaming.capture.api.PreviewFrame
import com.streaming.capture.api.PhysicalSourceId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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

internal class CameraStillTimeoutException(message: String) : Exception(message)
internal const val CAMERA_INIT_TIMEOUT_MILLIS = 15_000L
internal const val CAMERA_STILL_TIMEOUT_MILLIS = 8_000L
internal const val RGB_STILL_WIDTH = 320
internal const val RGB_STILL_HEIGHT = 240

/**
 * Captures live RGB preview frames (ImageAnalysis) and genuine still photographs
 * (ImageCapture) from the Android phone's rear camera via CameraX.
 */
internal class PhoneCameraRgbSource(context: Context, private val onAnalysisFailure: (Throwable) -> Unit = {}) {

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

    private var boundCamera: Camera? = null
    private data class FocusSurface(val generation: Long, val width: Int, val height: Int, val left: Int, val top: Int)
    @Volatile private var focusSurface: FocusSurface? = null

    private val lifecycleOwner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    suspend fun start(sessionId: String) {
        CameraPermission.require(hasCameraPermission())
        withCameraDeadline(CAMERA_INIT_TIMEOUT_MILLIS, "CameraX initialization") {
            lifecycleMutex.withLock {
                if (activeSessionId == sessionId && imageCapture != null) return@withLock
                stopInternal()
                val activeGeneration = generation.incrementAndGet()
                activeSessionId = sessionId
                try {
                    val provider = withContext(Dispatchers.Main.immediate) {
                        lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
                        awaitCameraProvider()
                    }
                    cameraProvider = provider

                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    val targetRotation = currentDisplayRotation()
                    val stillSize = if (targetRotation == Surface.ROTATION_0 || targetRotation == Surface.ROTATION_180)
                        Size(RGB_STILL_HEIGHT, RGB_STILL_WIDTH) else Size(RGB_STILL_WIDTH, RGB_STILL_HEIGHT)
                    val capture = ImageCapture.Builder()
                        // Keep the still upright in the phone's current orientation. The prior
                        // fixed landscape target rotated portrait captures when saving/sharing.
                        .setTargetRotation(targetRotation)
                        .setResolutionSelector(ResolutionSelector.Builder()
                            .setResolutionStrategy(ResolutionStrategy(stillSize,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                            .build())
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .build()
                    imageCapture = capture

                    analysis.setAnalyzer(cameraExecutor) { image ->
            try {
                val currentSession = activeSessionId
                if (currentSession != null && SourceFrameEligibility.matches(currentSession, activeGeneration,
                        activeSessionId, generation.get())) {
                    val converted = try {
                        imageProxyToJpeg(image)
                    } catch (error: Exception) {
                        onAnalysisFailure(error)
                        null
                    }
                    if (converted != null) {
                        val crop = image.cropRect
                        focusSurface = FocusSurface(activeGeneration, image.width, image.height,
                            crop.left + (crop.left and 1), crop.top + (crop.top and 1))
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
            } catch (error: Exception) {
                onAnalysisFailure(error)
            } finally {
                image.close()
            }
                    }

                    withContext(Dispatchers.Main.immediate) {
                        if (boundUseCases.isNotEmpty()) provider.unbind(*boundUseCases.toTypedArray())
                        boundCamera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, analysis, capture)
                        boundUseCases = listOf(analysis, capture)
                    }
                } catch (error: Throwable) {
                    activeSessionId = null
                    generation.incrementAndGet()
                    imageCapture = null
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        cameraProvider?.let { existing ->
                            if (boundUseCases.isNotEmpty()) existing.unbind(*boundUseCases.toTypedArray())
                        }
                        boundUseCases = emptyList()
                        lifecycleOwner.registry.currentState = Lifecycle.State.CREATED
                    }
                    throw error
                }
            }
        }
    }

    private suspend fun awaitCameraProvider(): ProcessCameraProvider = suspendCancellableCoroutine { continuation ->
        try {
            val future = ProcessCameraProvider.getInstance(appContext)
            future.addListener({
                if (!continuation.isActive) return@addListener
                try { continuation.resume(future.get()) }
                catch (error: Exception) { continuation.resumeWithException(error) }
            }, appContext.mainExecutor)
        } catch (error: Exception) {
            if (continuation.isActive) continuation.resumeWithException(error)
        }
    }

    fun isCurrent(frame: PreviewFrame): Boolean = SourceFrameEligibility.matches(frame.session,
        frame.sourceGeneration, activeSessionId, generation.get()) &&
        frame.sourceIdentity == PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB

    fun isCurrent(image: OriginalImage): Boolean = image.sessionId?.let {
        SourceFrameEligibility.matches(it, image.sourceGeneration, activeSessionId, generation.get())
    } == true &&
        image.sourceIdentity == PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB

    suspend fun focus(frame: PreviewFrame, x: Float, y: Float) {
        check(isCurrent(frame)) { "Rear preview changed. Tap again." }
        val surface = checkNotNull(focusSurface?.takeIf { it.generation == frame.sourceGeneration })
        val camera = checkNotNull(boundCamera) { "Rear camera is unavailable." }
        val analysis = boundUseCases.filterIsInstance<ImageAnalysis>().single()
        val factory = SurfaceOrientedMeteringPointFactory(surface.width.toFloat(), surface.height.toFloat(), analysis)
        val point = factory.createPoint(surface.left + x * frame.format.width, surface.top + y * frame.format.height)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(5, java.util.concurrent.TimeUnit.SECONDS).build()
        check(camera.cameraInfo.isFocusMeteringSupported(action)) { "This rear camera does not support tap-to-focus." }
        val result = camera.cameraControl.startFocusAndMetering(action)
        val locked = suspendCancellableCoroutine<Boolean> { continuation ->
            result.addListener({
                if (continuation.isActive) {
                    try {
                        continuation.resume(result.get().isFocusSuccessful)
                    } catch (error: Exception) {
                        continuation.resumeWithException(error.cause ?: error)
                    }
                }
            }, ContextCompat.getMainExecutor(appContext))
        }
        check(locked) { "Focus did not lock. Try a higher-contrast edge." }
    }

    suspend fun captureStillFrame(sessionId: String): PreviewFrame {
        val capture = imageCapture
            ?: throw IllegalStateException("PhoneCameraRgbSource ImageCapture is not bound")
        capture.targetRotation = currentDisplayRotation()
        val requestGeneration = generation.get()
        if (activeSessionId != sessionId || requestGeneration <= 0L) {
            throw IllegalStateException("PhoneCameraRgbSource session mismatch")
        }
        val requester = StillCaptureRequester { callback ->
            capture.takePicture(
                cameraExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            require(image.format == AndroidImageFormat.JPEG) { "ImageCapture returned non-JPEG format ${image.format}" }
                            val buffer = image.planes.firstOrNull()?.buffer
                            val bytes = if (buffer != null) {
                                ByteArray(buffer.remaining()).also { buffer.get(it) }
                            } else {
                                ByteArray(0)
                            }
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                            callback(Result.success(StillCaptureResult(bytes, image.width, image.height,
                                bounds.outWidth, bounds.outHeight, image.imageInfo.rotationDegrees)))
                        } catch (error: Exception) {
                            callback(Result.failure(error))
                        } finally {
                            image.close()
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        callback(Result.failure(exception))
                    }
                }
            )
        }
        return try {
            withCameraDeadline(CAMERA_STILL_TIMEOUT_MILLIS, "CameraX ImageCapture") {
                requestCameraStill(sessionId, requestGeneration, requester,
                    currentSession = { activeSessionId }, currentGeneration = { generation.get() },
                    nextSequence = { sequence.incrementAndGet() })
            }
        } catch (timeout: CameraOperationTimeoutException) {
            throw CameraStillTimeoutException(timeout.message ?: "CameraX still capture timed out")
        }
    }

    suspend fun stop() {
        lifecycleMutex.withLock { stopInternal() }
    }

    private suspend fun stopInternal() {
        boundCamera = null
        focusSurface = null
        activeSessionId = null
        generation.incrementAndGet()
        imageCapture = null
        withContext(NonCancellable + Dispatchers.Main.immediate) {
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
        val crop = image.cropRect
        val planes = image.planes
        val nv21 = Yuv420Converter.toNv21(width, height,
            Yuv420Crop(crop.left, crop.top, crop.right, crop.bottom),
            YuvPlaneData(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride),
            YuvPlaneData(planes[1].buffer, planes[1].rowStride, planes[1].pixelStride),
            YuvPlaneData(planes[2].buffer, planes[2].rowStride, planes[2].pixelStride)) ?: return null

        val out = ByteArrayOutputStream()
        val yuvImage = YuvImage(nv21.bytes, AndroidImageFormat.NV21, nv21.width, nv21.height, null)
        check(yuvImage.compressToJpeg(Rect(0, 0, nv21.width, nv21.height), 85, out)) { "YUV conversion failed" }
        return ConvertedJpeg(out.toByteArray(), nv21.width, nv21.height)
    }

    @Suppress("DEPRECATION")
    private fun currentDisplayRotation(): Int =
        (appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
}

internal object CameraPermission {
    fun require(granted: Boolean) {
        if (!granted) throw SecurityException("CAMERA permission not granted for PhoneCameraRgbSource")
    }
}
