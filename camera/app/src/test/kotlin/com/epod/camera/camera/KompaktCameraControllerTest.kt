package com.epod.camera.camera

import android.app.Application
import android.hardware.camera2.CameraMetadata
import android.view.Surface
import com.epod.camera.model.FlashMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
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

        assertEquals(3, CameraConfigResolver.computeAeCompensationIndex(1f, 1, 3, -6, 6))
        assertEquals(2, CameraConfigResolver.computeAeCompensationIndex(0.5f, 1, 3, -6, 6))
        assertEquals(-2, CameraConfigResolver.computeAeCompensationIndex(-0.5f, 1, 3, -6, 6))
        assertEquals(-6, CameraConfigResolver.computeAeCompensationIndex(-5f, 1, 3, -6, 6))
        assertEquals(0, CameraConfigResolver.computeAeCompensationIndex(0.5f, 0, 1, -6, 6))
    }

    @Test
    fun `selectCaptureAndPreviewSizes handles non-4to3 oversized odd-dimension and empty fallbacks`() {
        // 1. Odd dimensions filtered out, non-4:3 bounded fallback chosen when no 4:3 bounded exists
        val nonFourThree = CameraConfigResolver.selectCaptureAndPreviewSizes(
            yuvSizes = listOf(
                CameraSize(1601, 1200), // odd width -> excluded
                CameraSize(4000, 3000), // above 3264x2448 cap
                CameraSize(1920, 1080), // 16:9 bounded
                CameraSize(1280, 720),
            ),
            previewSizes = listOf(CameraSize(640, 480), CameraSize(640, 360)),
        )
        assertEquals(CameraSize(1920, 1080), nonFourThree.capture)
        assertEquals(CameraSize(640, 360), nonFourThree.preview)

        // 2. Oversized-only pool falls back to smallest valid YUV
        val oversizedOnly = CameraConfigResolver.selectCaptureAndPreviewSizes(
            yuvSizes = listOf(CameraSize(4000, 3000), CameraSize(3840, 2880)),
            previewSizes = emptyList(),
        )
        assertEquals(CameraSize(3840, 2880), oversizedOnly.capture)
        assertEquals(CameraSize(640, 480), oversizedOnly.preview)

        // 3. Empty pools fall back to 640x480
        val emptyFallback = CameraConfigResolver.selectCaptureAndPreviewSizes(emptyList(), emptyList())
        assertEquals(CameraSize(640, 480), emptyFallback.capture)
        assertEquals(CameraSize(640, 480), emptyFallback.preview)
    }

    @Test
    fun `computePreviewTransform handles rotations 0 90 180 270 and zero-size guard`() {
        assertTrue(CameraConfigResolver.computePreviewTransform(0, 480, 640, 480, Surface.ROTATION_0).isIdentity)
        assertTrue(CameraConfigResolver.computePreviewTransform(320, 0, 640, 480, Surface.ROTATION_90).isIdentity)
        assertTrue(CameraConfigResolver.computePreviewTransform(320, 426, 0, 480, Surface.ROTATION_0).isIdentity)

        for (rot in listOf(Surface.ROTATION_0, Surface.ROTATION_90, Surface.ROTATION_180, Surface.ROTATION_270)) {
            val matrix = CameraConfigResolver.computePreviewTransform(320, 426, 640, 480, rot)
            val values = FloatArray(9)
            matrix.getValues(values)
            assertTrue("Non-finite matrix values for rotation=$rot", values.all { it.isFinite() })
            if (rot == Surface.ROTATION_180) {
                assertTrue("Expected negative scale on ROTATION_180", values[android.graphics.Matrix.MSCALE_X] < 0f)
            }
        }
    }

    @Test
    fun `runCaptureLockSequence executes onLocked before cancelAfTrigger`() = runTest {
        val events = mutableListOf<String>()
        val outcome = runCaptureLockSequence(
            isFixedFocus = false,
            needsAePrecapture = true,
            ops = object : CaptureSequenceOps {
                override suspend fun awaitAfLock(): Boolean {
                    events.add("awaitAfLock")
                    return true
                }
                override suspend fun awaitAePrecapture(): Boolean {
                    events.add("awaitAePrecapture")
                    return true
                }
                override suspend fun cancelAfTrigger() {
                    events.add("cancelAfTrigger")
                }
            },
            onLocked = { events.add("onLocked") },
        )
        assertTrue(outcome.afAttempted)
        assertTrue(outcome.afLocked)
        assertTrue(outcome.aePrecaptureAttempted)
        assertTrue(outcome.aePrecaptureReady)
        assertTrue(outcome.afCancelled)
        assertEquals(listOf("awaitAfLock", "awaitAePrecapture", "onLocked", "cancelAfTrigger"), events)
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
