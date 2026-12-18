package com.epod.camera.camera

import android.hardware.camera2.CameraMetadata
import com.epod.camera.model.FlashMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KompaktCameraControllerTest {

    @Test
    fun `selectCaptureAndPreviewSizes picks largest 4to3 YUV within 3264x2448 and matching preview`() {
        val yuv = listOf(
            CameraSize(4000, 3000), // above cap
            CameraSize(3264, 2448), // ideal 4:3
            CameraSize(3200, 1800), // 16:9
            CameraSize(1600, 1200),
            CameraSize(640, 480),
        )
        val preview = listOf(
            CameraSize(1920, 1080),
            CameraSize(1280, 960),
            CameraSize(640, 480),
            CameraSize(320, 240),
        )
        val selected = CameraConfigResolver.selectCaptureAndPreviewSizes(yuv, preview)
        assertEquals(CameraSize(3264, 2448), selected.capture)
        assertEquals(CameraSize(640, 480), selected.preview)
    }

    @Test
    fun `shouldApplyLogTonemap requires CONTRAST_CURVE and at least 2 points`() {
        assertFalse(CameraConfigResolver.shouldApplyLogTonemap(null, 64))
        assertFalse(CameraConfigResolver.shouldApplyLogTonemap(intArrayOf(CameraMetadata.TONEMAP_MODE_FAST), 64))
        assertFalse(
            CameraConfigResolver.shouldApplyLogTonemap(
                intArrayOf(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE),
                1,
            ),
        )
        assertTrue(
            CameraConfigResolver.shouldApplyLogTonemap(
                intArrayOf(CameraMetadata.TONEMAP_MODE_FAST, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE),
                33,
            ),
        )
    }

    @Test
    fun `fixed focus guard and AE precapture predicates`() {
        assertTrue(CameraConfigResolver.isFixedFocus(null))
        assertTrue(CameraConfigResolver.isFixedFocus(0f))
        assertTrue(CameraConfigResolver.isFixedFocus(-0.5f))
        assertFalse(CameraConfigResolver.isFixedFocus(10f))

        assertFalse(CameraConfigResolver.needsAePrecapture(FlashMode.OFF, hasFlashUnit = true))
        assertTrue(CameraConfigResolver.needsAePrecapture(FlashMode.AUTO, hasFlashUnit = true))
        assertTrue(CameraConfigResolver.needsAePrecapture(FlashMode.ON, hasFlashUnit = true))
        assertFalse(CameraConfigResolver.needsAePrecapture(FlashMode.ON, hasFlashUnit = false))

        assertEquals(3, CameraConfigResolver.computeAeCompensationIndex(1, 1, 3, -6, 6))
        assertEquals(-6, CameraConfigResolver.computeAeCompensationIndex(-5, 1, 3, -6, 6))
    }

    @Test
    fun `runCaptureLockSequence skips AF on fixed focus and cancels AF on timeout`() = runTest {
        var cancels = 0
        val fixedOutcome = runCaptureLockSequence(
            isFixedFocus = true,
            needsAePrecapture = false,
            ops = object : CaptureSequenceOps {
                override suspend fun awaitAfLock(): Boolean = error("Should not call AF on fixed focus")
                override suspend fun awaitAePrecapture(): Boolean = error("Should not call AE")
                override suspend fun cancelAfTrigger() { cancels++ }
            },
        )
        assertFalse(fixedOutcome.afAttempted)
        assertFalse(fixedOutcome.afCancelled)
        assertEquals(0, cancels)

        val timeoutOutcome = runCaptureLockSequence(
            isFixedFocus = false,
            needsAePrecapture = true,
            ops = object : CaptureSequenceOps {
                override suspend fun awaitAfLock(): Boolean {
                    delay(5_000)
                    return true
                }
                override suspend fun awaitAePrecapture(): Boolean {
                    delay(5_000)
                    return true
                }
                override suspend fun cancelAfTrigger() { cancels++ }
            },
            afTimeoutMs = 100L,
            aeTimeoutMs = 50L,
        )
        assertTrue(timeoutOutcome.afAttempted)
        assertFalse(timeoutOutcome.afLocked)
        assertTrue(timeoutOutcome.aePrecaptureAttempted)
        assertFalse(timeoutOutcome.aePrecaptureReady)
        assertTrue(timeoutOutcome.afCancelled)
        assertEquals(1, cancels)
    }
}
