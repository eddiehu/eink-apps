package com.epod.camera.camera

import android.graphics.Matrix
import android.graphics.RectF
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.util.Size
import android.view.Surface
import com.epod.camera.model.EvBias
import com.epod.camera.model.FilmStock
import com.epod.camera.model.FlashMode
import com.epod.camera.model.GrainLevel
import com.epod.camera.model.QueuedShotMeta
import com.epod.camera.model.WbPreset
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

enum class CameraState {
    CLOSED,
    OPENING,
    OPEN,
    CAPTURING,
    CLOSING,
}

data class CaptureParams(
    val stock: FilmStock,
    val grainLevel: GrainLevel,
    val flashMode: FlashMode,
    val evBias: EvBias,
    val wbPreset: WbPreset,
)

data class CameraSize(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height.toLong()
    val aspect: Float get() = if (height > 0) width.toFloat() / height.toFloat() else 0f
}

data class SelectedSizes(
    val capture: CameraSize,
    val preview: CameraSize,
)

/**
 * Pure-JVM configuration and capture-sequence helpers extracted from [KompaktCameraController]
 * so HAL fallback rules, fixed-focus guards, and timeout sequencing are unit-testable.
 */
object CameraConfigResolver {
    const val MAX_CAPTURE_WIDTH = 3264
    const val MAX_CAPTURE_HEIGHT = 2448
    const val TARGET_PREVIEW_WIDTH = 640
    const val TARGET_PREVIEW_HEIGHT = 480
    private const val TARGET_ASPECT_4_3 = 4f / 3f
    private const val ASPECT_TOLERANCE = 0.08f

    fun selectCaptureAndPreviewSizes(
        yuvSizes: List<CameraSize>,
        previewSizes: List<CameraSize>,
    ): SelectedSizes {
        val validYuv = yuvSizes.filter { it.width > 0 && it.height > 0 && it.width % 2 == 0 && it.height % 2 == 0 }
        val boundedYuv = validYuv.filter { it.width <= MAX_CAPTURE_WIDTH && it.height <= MAX_CAPTURE_HEIGHT }
        val fourThreeYuv = boundedYuv.filter { abs(it.aspect - TARGET_ASPECT_4_3) <= ASPECT_TOLERANCE }
        val capture = fourThreeYuv.maxByOrNull { it.area }
            ?: boundedYuv.maxByOrNull { it.area }
            ?: validYuv.minByOrNull { it.area }
            ?: CameraSize(640, 480)

        val validPreview = previewSizes.filter { it.width > 0 && it.height > 0 }
        val matchingAspectPreview = validPreview.filter { abs(it.aspect - capture.aspect) <= ASPECT_TOLERANCE }
        val previewPool = matchingAspectPreview.ifEmpty { validPreview }
        val preview = previewPool.minByOrNull { s ->
            val dw = s.width - TARGET_PREVIEW_WIDTH
            val dh = s.height - TARGET_PREVIEW_HEIGHT
            dw * dw + dh * dh
        } ?: CameraSize(TARGET_PREVIEW_WIDTH, TARGET_PREVIEW_HEIGHT)

        return SelectedSizes(capture = capture, preview = preview)
    }

    fun shouldApplyLogTonemap(availableModes: IntArray?, maxCurvePoints: Int?): Boolean {
        val modes = availableModes ?: return false
        val maxPts = maxCurvePoints ?: 0
        return modes.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) && maxPts >= 2
    }

    fun isFixedFocus(minFocusDistance: Float?): Boolean =
        minFocusDistance == null || minFocusDistance <= 0f

    fun needsAePrecapture(flashMode: FlashMode, hasFlashUnit: Boolean): Boolean =
        hasFlashUnit && (flashMode == FlashMode.AUTO || flashMode == FlashMode.ON)

    fun computeAeCompensationIndex(
        evStops: Float,
        stepNumerator: Int,
        stepDenominator: Int,
        minIndex: Int,
        maxIndex: Int,
    ): Int {
        if (stepNumerator <= 0 || stepDenominator <= 0) return 0
        val step = stepNumerator.toFloat() / stepDenominator.toFloat()
        val raw = kotlin.math.round(evStops / step).toInt()
        return raw.coerceIn(minIndex, maxIndex)
    }

    fun wbPresetToAwbMode(preset: WbPreset): Int = when (preset) {
        WbPreset.AUTO -> CaptureRequest.CONTROL_AWB_MODE_AUTO
        WbPreset.DAYLIGHT -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
        WbPreset.SHADE -> CaptureRequest.CONTROL_AWB_MODE_SHADE
        WbPreset.TUNGSTEN -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
    }

    fun computePreviewTransform(
        viewWidth: Int,
        viewHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        displayRotation: Int,
    ): Matrix {
        val matrix = Matrix()
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return matrix
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, bufferHeight.toFloat(), bufferWidth.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()
        if (displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = max(
                viewHeight.toFloat() / bufferHeight.toFloat(),
                viewWidth.toFloat() / bufferWidth.toFloat(),
            )
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (displayRotation - 2)).toFloat(), centerX, centerY)
        } else {
            val scaleX = viewWidth.toFloat() / bufferHeight.toFloat()
            val scaleY = viewHeight.toFloat() / bufferWidth.toFloat()
            val scale = max(scaleX, scaleY)
            matrix.setScale(
                (bufferHeight * scale) / viewWidth,
                (bufferWidth * scale) / viewHeight,
                centerX,
                centerY,
            )
            if (displayRotation == Surface.ROTATION_180) {
                matrix.postRotate(180f, centerX, centerY)
            }
        }
        return matrix
    }
}

interface CaptureSequenceOps {
    suspend fun awaitAfLock(): Boolean
    suspend fun awaitAePrecapture(): Boolean
    suspend fun cancelAfTrigger()
}

data class CaptureSequenceOutcome(
    val afAttempted: Boolean,
    val afLocked: Boolean,
    val aePrecaptureAttempted: Boolean,
    val aePrecaptureReady: Boolean,
    val afCancelled: Boolean,
)

/**
 * Pure coroutine sequencer enforcing fixed-focus guard, AE precapture for flash AUTO/ON,
 * bounded timeouts (`1500 ms` AF + `1000 ms` precapture), optional [onLocked] still-capture block
 * executed while AF remains locked, and guaranteed `CONTROL_AF_TRIGGER_CANCEL` in `finally`.
 */
suspend fun runCaptureLockSequence(
    isFixedFocus: Boolean,
    needsAePrecapture: Boolean,
    ops: CaptureSequenceOps,
    afTimeoutMs: Long = KompaktCameraController.AF_LOCK_TIMEOUT_MS,
    aeTimeoutMs: Long = KompaktCameraController.AE_PRECAPTURE_TIMEOUT_MS,
    onLocked: suspend () -> Unit = {},
): CaptureSequenceOutcome {
    var afAttempted = false
    var afLocked = false
    var aeAttempted = false
    var aeReady = false
    var afCancelled = false
    try {
        if (!isFixedFocus) {
            afAttempted = true
            afLocked = try {
                withTimeout(afTimeoutMs) { ops.awaitAfLock() }
            } catch (_: TimeoutCancellationException) {
                false
            }
        }
        if (needsAePrecapture) {
            aeAttempted = true
            aeReady = try {
                withTimeout(aeTimeoutMs) { ops.awaitAePrecapture() }
            } catch (_: TimeoutCancellationException) {
                false
            }
        }
        onLocked()
    } finally {
        if (afAttempted) {
            withContext(NonCancellable) {
                runCatching { ops.cancelAfTrigger() }
            }
            afCancelled = true
        }
    }
    return CaptureSequenceOutcome(
        afAttempted = afAttempted,
        afLocked = afLocked,
        aePrecaptureAttempted = aeAttempted,
        aePrecaptureReady = aeReady,
        afCancelled = afCancelled,
    )
}

interface CameraCaptureGateway {
    val stateFlow: StateFlow<CameraState>
    val selectedPreviewSizeFlow: StateFlow<Size>
    val lastErrorFlow: StateFlow<String?>
    fun updatePreviewParams(params: CaptureParams)
    suspend fun captureStill(params: CaptureParams): Result<QueuedShotMeta>
}
