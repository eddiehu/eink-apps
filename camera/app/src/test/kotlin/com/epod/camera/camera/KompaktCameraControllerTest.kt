package com.epod.camera.camera

import android.hardware.camera2.CameraMetadata
import com.epod.camera.model.FlashMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
    fun `ManagedImageReader closes immediately when idle and blocks subsequent leases`() {
        var readerCloseCount = 0
        val managed = ManagedImageReader("reader") { readerCloseCount++ }

        assertFalse(managed.isClosed)
        assertEquals(0, managed.activeImageCount)

        managed.requestClose()
        assertTrue(managed.isClosed)
        assertEquals(1, readerCloseCount)

        // Repeated close is idempotent and new leases are refused
        managed.requestClose()
        assertEquals(1, readerCloseCount)
        assertFalse(managed.tryAcquireLease())
    }

    @Test
    fun `ManagedImageReader defers reader close until last active image finishes`() {
        val events = mutableListOf<String>()
        val managed = ManagedImageReader("reader") { events.add("closeReader") }

        assertTrue(managed.tryAcquireLease())
        assertTrue(managed.tryAcquireLease())
        assertEquals(2, managed.activeImageCount)

        managed.requestClose()
        assertFalse(managed.isClosed)
        assertTrue(events.isEmpty())
        assertFalse(managed.tryAcquireLease())

        managed.releaseImage { events.add("closeImage1") }
        assertFalse(managed.isClosed)
        assertEquals(1, managed.activeImageCount)
        assertEquals(listOf("closeImage1"), events)

        managed.releaseImage { events.add("closeImage2") }
        assertTrue(managed.isClosed)
        assertEquals(0, managed.activeImageCount)
        assertEquals(listOf("closeImage1", "closeImage2", "closeReader"), events)

        // Subsequent close calls remain idempotent
        managed.requestClose()
        assertEquals(listOf("closeImage1", "closeImage2", "closeReader"), events)
    }

    @Test
    fun `runStillCaptureResult rethrows CancellationException and wraps other Throwables`() = runTest {
        var onErrorCalled = 0
        try {
            runStillCaptureResult<String>(onError = { onErrorCalled++ }) {
                throw CancellationException("caller cancelled")
            }
            fail("Expected CancellationException to propagate")
        } catch (e: CancellationException) {
            assertEquals("caller cancelled", e.message)
        }
        assertEquals(0, onErrorCalled)

        val failure = runStillCaptureResult<String>(onError = { onErrorCalled++ }) {
            throw IllegalStateException("camera hardware error")
        }
        assertTrue(failure.isFailure)
        assertEquals("camera hardware error", failure.exceptionOrNull()?.message)
        assertEquals(1, onErrorCalled)

        val timeoutFailure = runStillCaptureResult<String>(onError = { onErrorCalled++ }) {
            withTimeout(10L) {
                delay(1_000L)
                Result.success("never")
            }
        }
        assertTrue(timeoutFailure.isFailure)
        assertTrue(timeoutFailure.exceptionOrNull() is TimeoutCancellationException)
        assertEquals(2, onErrorCalled)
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
