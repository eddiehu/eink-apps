package com.epod.camera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import com.epod.camera.data.CaptureQueueStore
import com.epod.camera.data.YuvPlaneInput
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.QueuedShotMeta
import com.epod.camera.model.WbPreset
import com.epod.camera.processing.ColorMath
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Camera2 controller for Mudita Kompakt:
 * - State machine (`CLOSED`/`OPENING`/`OPEN`/`CAPTURING`/`CLOSING`) serialized on a single
 *   dedicated `HandlerThread` (never `join()`ed on Main) plus monotonic `generation` token.
 * - Bounded IO executor for `.i420` writes off `cameraHandler` (`ImageReader.maxImages = 3`).
 * - Single `PREVIEW + YUV_420_888` session queried from `StreamConfigurationMap`.
 * - Shared repeating-request [CameraCaptureSession.CaptureCallback] observing `CONTROL_AF_STATE`
 *   and `CONTROL_AE_STATE` across frames; `CONTROL_AF_TRIGGER_CANCEL` runs in `finally` after the
 *   still capture completes or fails.
 * - Preview on `TONEMAP_MODE_FAST`; still capture uses `EDGE_MODE_OFF`, `NOISE_REDUCTION_MODE_MINIMAL`,
 *   and clamped `min(33, maxCurvePoints)` `TONEMAP_MODE_CONTRAST_CURVE` when supported, recording
 *   actual `tonemapLogApplied` from [CaptureResult].
 */
class KompaktCameraController(
    private val context: Context,
    private val queueStore: CaptureQueueStore,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : CameraCaptureGateway {
    private class CaptureResultWaiter(
        val deferred: CompletableDeferred<Boolean>,
        val isReady: (CaptureResult) -> Boolean,
    )

    private val appContext = context.applicationContext
    private val cameraManager: CameraManager? =
        appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private val handlerLock = Any()
    private val generation = AtomicLong(0L)
    private val deviceOrientationDeg = AtomicInteger(0)

    private val _stateFlow = MutableStateFlow(CameraState.CLOSED)
    override val stateFlow: StateFlow<CameraState> = _stateFlow.asStateFlow()

    private val _selectedPreviewSizeFlow = MutableStateFlow(Size(640, 480))
    override val selectedPreviewSizeFlow: StateFlow<Size> = _selectedPreviewSizeFlow.asStateFlow()

    private val _lastErrorFlow = MutableStateFlow<String?>(null)
    override val lastErrorFlow: StateFlow<String?> = _lastErrorFlow.asStateFlow()

    @Volatile private var cameraThread: HandlerThread? = null
    @Volatile private var cameraHandler: Handler? = null
    @Volatile private var cameraDevice: CameraDevice? = null
    @Volatile private var captureSession: CameraCaptureSession? = null
    @Volatile private var managedImageReader: ManagedImageReader<ImageReader>? = null
    @Volatile private var previewSurface: Surface? = null
    @Volatile private var currentParams: CaptureParams = CaptureParams(
        stock = FilmStock.DEFAULT,
        grainLevel = GrainLevel.DEFAULT,
        flashMode = FlashMode.DEFAULT,
        evBias = EvBias.DEFAULT,
        wbPreset = WbPreset.DEFAULT,
    )

    // Cached camera characteristics
    @Volatile private var sensorOrientationDeg: Int = 90
    @Volatile private var fixedFocus: Boolean = false
    @Volatile private var hasFlashUnit: Boolean = false
    @Volatile private var supportsLogTonemap: Boolean = false
    @Volatile private var logTonemapCurve: TonemapCurve? = null
    @Volatile private var aeCompMin: Int = 0
    @Volatile private var aeCompMax: Int = 0
    @Volatile private var aeCompStepNum: Int = 1
    @Volatile private var aeCompStepDen: Int = 1
    @Volatile private var captureSize: Size = Size(640, 480)

    private val pendingCaptureImage = AtomicReference<CompletableDeferred<Image>?>(null)
    private val activeResultWaiter = AtomicReference<CaptureResultWaiter?>(null)

    private val repeatingCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureProgressed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            partialResult: CaptureResult,
        ) {
            checkResultWaiter(partialResult)
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            checkResultWaiter(result)
        }
    }

    private val ioExecutor: ExecutorService = ThreadPoolExecutor(
        1,
        1,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(4),
    ) { r -> Thread(r, "epod-camera-io").apply { isDaemon = true } }

    private val orientationListener = object : OrientationEventListener(appContext) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation != ORIENTATION_UNKNOWN) {
                deviceOrientationDeg.set(orientation)
            }
        }
    }

    private fun checkResultWaiter(result: CaptureResult) {
        val waiter = activeResultWaiter.get() ?: return
        if (waiter.isReady(result)) {
            if (activeResultWaiter.compareAndSet(waiter, null)) {
                waiter.deferred.complete(true)
            }
        }
    }

    private fun ensureCameraHandler(): Handler = synchronized(handlerLock) {
        val existing = cameraHandler
        if (existing != null) return existing
        val thread = HandlerThread("epod-camera2").apply { start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler
        handler
    }

    @SuppressLint("MissingPermission")
    fun open(surfaceTexture: SurfaceTexture, params: CaptureParams) {
        currentParams = params
        val gen = generation.incrementAndGet()
        val handler = ensureCameraHandler()
        if (orientationListener.canDetectOrientation()) {
            orientationListener.enable()
        }
        handler.post {
            if (generation.get() != gen) return@post
            openInternal(surfaceTexture, gen)
        }
    }

    override fun updatePreviewParams(params: CaptureParams) {
        currentParams = params
        val handler = cameraHandler ?: return
        handler.post { applyRepeatingPreview() }
    }

    fun close() {
        val gen = generation.incrementAndGet()
        orientationListener.disable()
        _stateFlow.value = CameraState.CLOSING
        val handler = cameraHandler
        if (handler != null) {
            handler.post {
                closeInternal(expectedGen = gen)
            }
        } else {
            _stateFlow.value = CameraState.CLOSED
        }
    }

    /** Stops the background camera thread safely (never calls `join()` on Main). */
    fun release() {
        close()
        val thread = synchronized(handlerLock) {
            val t = cameraThread
            cameraThread = null
            cameraHandler = null
            t
        }
        thread?.quitSafely()
        ioExecutor.shutdown()
    }

    @SuppressLint("MissingPermission")
    private fun openInternal(surfaceTexture: SurfaceTexture, gen: Long) {
        // Close any lingering session/device/surfaces before opening a fresh camera handle.
        closeResourcesInternal()
        try {
            if (generation.get() != gen) return
            val manager = cameraManager ?: run {
                _lastErrorFlow.value = "CameraManager unavailable"
                _stateFlow.value = CameraState.CLOSED
                return
            }
            val cameraId = selectRearCameraId(manager) ?: run {
                _lastErrorFlow.value = "No rear camera found"
                _stateFlow.value = CameraState.CLOSED
                return
            }
            val chars = manager.getCameraCharacteristics(cameraId)
            cacheCharacteristics(chars)
            surfaceTexture.setDefaultBufferSize(
                _selectedPreviewSizeFlow.value.width,
                _selectedPreviewSizeFlow.value.height,
            )

            _stateFlow.value = CameraState.OPENING
            _lastErrorFlow.value = null
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (generation.get() != gen) {
                            runCatching { device.close() }
                            return
                        }
                        closeResourcesInternal()
                        cameraDevice = device
                        createCaptureSession(device, surfaceTexture, gen)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        if (cameraDevice === device) {
                            closeResourcesInternal()
                        } else {
                            runCatching { device.close() }
                        }
                        if (generation.get() == gen) {
                            _stateFlow.value = CameraState.CLOSED
                        }
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        if (cameraDevice === device) {
                            closeResourcesInternal()
                        } else {
                            runCatching { device.close() }
                        }
                        if (generation.get() == gen) {
                            _lastErrorFlow.value = "Camera error ($error)"
                            _stateFlow.value = CameraState.CLOSED
                        }
                    }
                },
                cameraHandler,
            )
        } catch (t: Throwable) {
            closeResourcesInternal()
            _lastErrorFlow.value = t.message ?: "Failed to open camera"
            _stateFlow.value = CameraState.CLOSED
        }
    }

    private fun closeInternal(expectedGen: Long) {
        closeResourcesInternal()
        if (generation.get() == expectedGen) {
            _stateFlow.value = CameraState.CLOSED
        }
    }

    private fun closeResourcesInternal() {
        activeResultWaiter.getAndSet(null)?.deferred?.complete(false)
        pendingCaptureImage.getAndSet(null)?.cancel()
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        val reader = managedImageReader
        managedImageReader = null
        reader?.requestClose()
        runCatching { previewSurface?.release() }
        previewSurface = null
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSession(device: CameraDevice, surfaceTexture: SurfaceTexture, gen: Long) {
        val handler = cameraHandler ?: run {
            closeResourcesInternal()
            return
        }
        var managedReader: ManagedImageReader<ImageReader>? = null
        var surface: Surface? = null
        try {
            val reader = ImageReader.newInstance(
                captureSize.width,
                captureSize.height,
                ImageFormat.YUV_420_888,
                IMAGE_READER_MAX_IMAGES,
            )
            val managed = ManagedImageReader(reader) { it.close() }
            managedReader = managed
            reader.setOnImageAvailableListener(
                { r ->
                    if (!managed.tryAcquireLease()) return@setOnImageAvailableListener
                    val img = runCatching { r.acquireLatestImage() }.getOrNull()
                    if (img == null) {
                        managed.releaseImage()
                        return@setOnImageAvailableListener
                    }
                    val deferred = pendingCaptureImage.getAndSet(null)
                    if (deferred == null || !deferred.complete(img)) {
                        managed.releaseImage { img.close() }
                    }
                },
                handler,
            )
            managedImageReader = managed
            surface = Surface(surfaceTexture)
            previewSurface = surface

            device.createCaptureSession(
                listOf(surface, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (generation.get() != gen || cameraDevice !== device) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        _stateFlow.value = CameraState.OPEN
                        applyRepeatingPreview()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runCatching { session.close() }
                        if (cameraDevice === device || generation.get() == gen) {
                            closeResourcesInternal()
                            if (generation.get() == gen) {
                                _lastErrorFlow.value = "Camera session configure failed"
                                _stateFlow.value = CameraState.CLOSED
                            }
                        } else {
                            managed.requestClose()
                            runCatching { surface?.release() }
                        }
                    }
                },
                handler,
            )
        } catch (t: Throwable) {
            if (managedImageReader !== managedReader) managedReader?.requestClose()
            if (previewSurface !== surface) runCatching { surface?.release() }
            if (cameraDevice === device || generation.get() == gen) {
                closeResourcesInternal()
                if (generation.get() == gen) {
                    _lastErrorFlow.value = t.message ?: "Failed to configure camera session"
                    _stateFlow.value = CameraState.CLOSED
                }
            }
        }
    }

    private fun applyRepeatingPreview() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = previewSurface ?: return
        val handler = cameraHandler ?: return
        val params = currentParams
        runCatching {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(surface)
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                if (fixedFocus) CaptureRequest.CONTROL_AF_MODE_OFF else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            )
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
            applyCommonExposureAndWb(builder, params)
            session.setRepeatingRequest(builder.build(), repeatingCaptureCallback, handler)
        }
    }

    private fun applyCommonExposureAndWb(builder: CaptureRequest.Builder, params: CaptureParams) {
        val aeIdx = CameraConfigResolver.computeAeCompensationIndex(
            evStops = params.evBias.stops,
            stepNumerator = aeCompStepNum,
            stepDenominator = aeCompStepDen,
            minIndex = aeCompMin,
            maxIndex = aeCompMax,
        )
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, aeIdx)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraConfigResolver.wbPresetToAwbMode(params.wbPreset))

        val aeMode = when {
            !hasFlashUnit || params.flashMode == FlashMode.OFF -> CaptureRequest.CONTROL_AE_MODE_ON
            params.flashMode == FlashMode.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
            else -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
        }
        builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
        if (!hasFlashUnit || params.flashMode == FlashMode.OFF) {
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        }
    }

    /**
     * Runs a single still capture (AF/AE lock with timeouts, flat/log `YUV_420_888` still while AF
     * stays locked, `CONTROL_AF_TRIGGER_CANCEL` in `finally` after the still completes/fails), then
     * offloads `.i420` streaming + best-effort thumbnail generation to [ioExecutor].
     */
    override suspend fun captureStill(params: CaptureParams): Result<QueuedShotMeta> {
        val gen = generation.get()
        val device = cameraDevice ?: return Result.failure(IllegalStateException("Camera not open"))
        val session = captureSession ?: return Result.failure(IllegalStateException("Session not ready"))
        val managedReader = managedImageReader ?: return Result.failure(IllegalStateException("ImageReader not ready"))
        val surface = previewSurface ?: return Result.failure(IllegalStateException("Preview surface missing"))
        val handler = cameraHandler ?: return Result.failure(IllegalStateException("Camera handler missing"))

        if (!_stateFlow.compareAndSet(CameraState.OPEN, CameraState.CAPTURING)) {
            return Result.failure(IllegalStateException("Camera busy (${_stateFlow.value})"))
        }

        var capturedImage: Image? = null
        try {
            return runStillCaptureResult(
                onError = { t -> Log.w(TAG, "captureStill failed: ${t.message}") },
            ) {
                val needsPrecapture = CameraConfigResolver.needsAePrecapture(params.flashMode, hasFlashUnit)
                var capturedResult: TotalCaptureResult? = null

                runCaptureLockSequence(
                    isFixedFocus = fixedFocus,
                    needsAePrecapture = needsPrecapture,
                    ops = object : CaptureSequenceOps {
                        override suspend fun awaitAfLock(): Boolean =
                            triggerSingleAndWait(
                                device = device,
                                session = session,
                                surface = surface,
                                handler = handler,
                                params = params,
                                configure = { builder ->
                                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                                },
                                isReady = { result ->
                                    val af = result.get(CaptureResult.CONTROL_AF_STATE)
                                    af == null ||
                                        af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                                        af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
                                        af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                                },
                            )

                        override suspend fun awaitAePrecapture(): Boolean =
                            triggerSingleAndWait(
                                device = device,
                                session = session,
                                surface = surface,
                                handler = handler,
                                params = params,
                                configure = { builder ->
                                    builder.set(
                                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START,
                                    )
                                },
                                isReady = { result ->
                                    val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                                    ae == null ||
                                        ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                        ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                                        ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                                },
                            )

                        override suspend fun cancelAfTrigger() {
                            if (generation.get() != gen) return
                            val cancelBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            cancelBuilder.addTarget(surface)
                            cancelBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                            cancelBuilder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
                            applyCommonExposureAndWb(cancelBuilder, params)
                            session.capture(cancelBuilder.build(), null, handler)
                        }
                    },
                    onLocked = {
                        if (generation.get() != gen) {
                            throw IllegalStateException("Camera closed during capture")
                        }
                        val imageDeferred = CompletableDeferred<Image>()
                        val resultDeferred = CompletableDeferred<TotalCaptureResult>()
                        capturedImage = try {
                            pendingCaptureImage.getAndSet(imageDeferred)?.cancel()

                            val stillBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                            stillBuilder.addTarget(managedReader.reader.surface)
                            stillBuilder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            stillBuilder.set(
                                CaptureRequest.CONTROL_AF_MODE,
                                if (fixedFocus) CaptureRequest.CONTROL_AF_MODE_OFF else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                            )
                            stillBuilder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                            stillBuilder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                            val curve = logTonemapCurve
                            if (supportsLogTonemap && curve != null) {
                                stillBuilder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                                stillBuilder.set(CaptureRequest.TONEMAP_CURVE, curve)
                            } else {
                                stillBuilder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
                            }
                            applyCommonExposureAndWb(stillBuilder, params)

                            session.capture(
                                stillBuilder.build(),
                                object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        session: CameraCaptureSession,
                                        request: CaptureRequest,
                                        result: TotalCaptureResult,
                                    ) {
                                        resultDeferred.complete(result)
                                    }

                                    override fun onCaptureFailed(
                                        session: CameraCaptureSession,
                                        request: CaptureRequest,
                                        failure: CaptureFailure,
                                    ) {
                                        resultDeferred.completeExceptionally(
                                            IllegalStateException("Still capture failed (${failure.reason})"),
                                        )
                                    }
                                },
                                handler,
                            )

                            withTimeout(STILL_IMAGE_TIMEOUT_MS) { imageDeferred.await() }
                        } catch (t: Throwable) {
                            pendingCaptureImage.compareAndSet(imageDeferred, null)
                            imageDeferred.cancel()
                            if (imageDeferred.isCompleted && !imageDeferred.isCancelled) {
                                managedReader.releaseImage { imageDeferred.getCompleted().close() }
                            }
                            throw t
                        }
                        capturedResult = withTimeoutOrNull(STILL_IMAGE_TIMEOUT_MS) {
                            try {
                                resultDeferred.await()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                null
                            }
                        }
                    },
                )

                val image = capturedImage ?: return@runStillCaptureResult Result.failure(IllegalStateException("No image captured"))
                val totalResult = capturedResult

                val tonemapModeResult = totalResult?.get(CaptureResult.TONEMAP_MODE) ?: -1
                val tonemapApplied = tonemapModeResult == CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE
                val iso = totalResult?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
                val exposureNs = totalResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                val rotationDeg = ColorMath.computeJpegOrientation(sensorOrientationDeg, deviceOrientationDeg.get())
                val meta = QueuedShotMeta(
                    id = UUID.randomUUID().toString(),
                    stockId = params.stock.id,
                    grainLevel = params.grainLevel.storageKey,
                    width = image.width,
                    height = image.height,
                    i420Bytes = CaptureQueueStore.expectedI420Bytes(image.width, image.height),
                    tonemapLogApplied = tonemapApplied,
                    iso = iso,
                    exposureNs = exposureNs,
                    rotationDeg = rotationDeg,
                    timestampMs = clockMs(),
                    wbMode = params.wbPreset.storageKey,
                    retryCount = 0,
                    evBias = params.evBias.storageKey,
                    flashMode = params.flashMode.storageKey,
                    tonemapModeResult = tonemapModeResult,
                )

                val writeDeferred = CompletableDeferred<Result<QueuedShotMeta>>()
                capturedImage = null
                try {
                    ioExecutor.execute {
                        try {
                            val planes = image.planes
                            val yIn = YuvPlaneInput(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride)
                            val uIn = YuvPlaneInput(planes[1].buffer, planes[1].rowStride, planes[1].pixelStride)
                            val vIn = YuvPlaneInput(planes[2].buffer, planes[2].rowStride, planes[2].pixelStride)
                            val thumbBytes = runCatching {
                                buildLumaThumbnailPng(yIn, image.width, image.height)
                            }.getOrNull()
                            val committed = queueStore.enqueueYuv(meta, yIn, uIn, vIn, thumbBytes)
                            writeDeferred.complete(Result.success(committed))
                        } catch (t: Throwable) {
                            writeDeferred.complete(Result.failure(t))
                        } finally {
                            managedReader.releaseImage { image.close() }
                        }
                    }
                } catch (t: Throwable) {
                    managedReader.releaseImage { image.close() }
                    return@runStillCaptureResult Result.failure(t)
                }
                writeDeferred.await()
            }
        } finally {
            capturedImage?.let { img ->
                capturedImage = null
                managedReader.releaseImage { img.close() }
            }
            if (generation.get() == gen && cameraDevice != null) {
                _stateFlow.compareAndSet(CameraState.CAPTURING, CameraState.OPEN)
                handler.post { applyRepeatingPreview() }
            }
        }
    }

    private suspend fun triggerSingleAndWait(
        device: CameraDevice,
        session: CameraCaptureSession,
        surface: Surface,
        handler: Handler,
        params: CaptureParams,
        configure: (CaptureRequest.Builder) -> Unit,
        isReady: (CaptureResult) -> Boolean,
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val waiter = CaptureResultWaiter(deferred, isReady)
        activeResultWaiter.getAndSet(waiter)?.deferred?.complete(false)
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(surface)
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
            applyCommonExposureAndWb(builder, params)
            configure(builder)
            session.capture(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureProgressed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        partialResult: CaptureResult,
                    ) {
                        checkResultWaiter(partialResult)
                    }

                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        checkResultWaiter(result)
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure,
                    ) {
                        if (activeResultWaiter.compareAndSet(waiter, null)) {
                            deferred.complete(false)
                        }
                    }
                },
                handler,
            )
            return deferred.await()
        } finally {
            activeResultWaiter.compareAndSet(waiter, null)
        }
    }

    private fun selectRearCameraId(manager: CameraManager): String? {
        val ids = manager.cameraIdList
        return ids.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull()
    }

    private fun cacheCharacteristics(chars: CameraCharacteristics) {
        sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        fixedFocus = CameraConfigResolver.isFixedFocus(
            chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE),
        )
        hasFlashUnit = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val availableTonemaps = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        val maxCurvePts = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS)
        supportsLogTonemap = CameraConfigResolver.shouldApplyLogTonemap(availableTonemaps, maxCurvePts)
        logTonemapCurve = if (supportsLogTonemap) {
            val pts = ColorMath.buildLogTonemapCurvePoints(maxCurvePts ?: ColorMath.MAX_TONEMAP_CURVE_POINTS)
            TonemapCurve(pts, pts, pts)
        } else {
            null
        }
        val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        aeCompMin = aeRange?.lower ?: 0
        aeCompMax = aeRange?.upper ?: 0
        aeCompStepNum = aeStep?.numerator ?: 1
        aeCompStepDen = aeStep?.denominator ?: 1

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.map { CameraSize(it.width, it.height) }
            .orEmpty()
        val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)
            ?.map { CameraSize(it.width, it.height) }
            .orEmpty()
        val selected = CameraConfigResolver.selectCaptureAndPreviewSizes(yuvSizes, previewSizes)
        captureSize = Size(selected.capture.width, selected.capture.height)
        _selectedPreviewSizeFlow.value = Size(selected.preview.width, selected.preview.height)
    }

    private fun buildLumaThumbnailPng(yPlane: YuvPlaneInput, width: Int, height: Int): ByteArray? {
        val tw = 160
        val th = max(1, (tw * height) / max(1, width))
        val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.RGB_565)
        try {
            val dup = yPlane.buffer.duplicate()
            val rowPixels = IntArray(tw)
            val stepX = width.toFloat() / tw
            val stepY = height.toFloat() / th
            for (y in 0 until th) {
                val sy = min(height - 1, (y * stepY).toInt())
                val rowBase = sy * yPlane.rowStride
                for (x in 0 until tw) {
                    val sx = min(width - 1, (x * stepX).toInt())
                    val luma = dup.get(rowBase + sx * yPlane.pixelStride).toInt() and 0xFF
                    rowPixels[x] = (0xFF shl 24) or (luma shl 16) or (luma shl 8) or luma
                }
                bmp.setPixels(rowPixels, 0, tw, 0, y, tw, 1)
            }
            val out = ByteArrayOutputStream(8192)
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 85, out)) return null
            return out.toByteArray()
        } finally {
            bmp.recycle()
        }
    }

    companion object {
        private const val TAG = "KompaktCameraController"
        const val IMAGE_READER_MAX_IMAGES = 3
        const val AF_LOCK_TIMEOUT_MS = 1500L
        const val AE_PRECAPTURE_TIMEOUT_MS = 1000L
        private const val STILL_IMAGE_TIMEOUT_MS = 3000L
    }
}

/**
 * Thread-safe reference-counted wrapper around an [ImageReader] (generic for pure-JVM testing).
 * Defers closing the underlying reader while acquired [Image] buffers are still being read on
 * `ioExecutor` so native direct plane buffers are never invalidated mid-write on API 31.
 */
internal class ManagedImageReader<R>(
    val reader: R,
    private val closeReader: (R) -> Unit,
) {
    private val lock = Any()
    private var activeImages: Int = 0
    private var closeRequested: Boolean = false
    private var readerClosed: Boolean = false

    fun tryAcquireLease(): Boolean = synchronized(lock) {
        if (closeRequested || readerClosed) return false
        activeImages++
        true
    }

    fun releaseImage(closeImage: () -> Unit = {}) {
        runCatching { closeImage() }
        val shouldClose = synchronized(lock) {
            if (activeImages > 0) {
                activeImages--
            }
            if (closeRequested && activeImages == 0 && !readerClosed) {
                readerClosed = true
                true
            } else {
                false
            }
        }
        if (shouldClose) {
            runCatching { closeReader(reader) }
        }
    }

    fun requestClose() {
        val shouldClose = synchronized(lock) {
            closeRequested = true
            if (activeImages == 0 && !readerClosed) {
                readerClosed = true
                true
            } else {
                false
            }
        }
        if (shouldClose) {
            runCatching { closeReader(reader) }
        }
    }

    val activeImageCount: Int
        get() = synchronized(lock) { activeImages }

    val isClosed: Boolean
        get() = synchronized(lock) { readerClosed }
}

internal suspend inline fun <T> runStillCaptureResult(
    onError: (Throwable) -> Unit = {},
    block: () -> Result<T>,
): Result<T> = try {
    block()
} catch (e: TimeoutCancellationException) {
    onError(e)
    Result.failure(e)
} catch (e: CancellationException) {
    throw e
} catch (t: Throwable) {
    onError(t)
    Result.failure(t)
}
