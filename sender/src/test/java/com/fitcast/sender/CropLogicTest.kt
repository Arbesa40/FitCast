package com.fitcast.sender

import com.fitcast.sender.video.AutoCropStabilizer
import com.fitcast.sender.video.BlackBarDetector
import com.fitcast.sender.video.CropAnimator
import com.fitcast.sender.video.CropMath
import com.fitcast.sender.video.CropMode
import com.fitcast.sender.video.Detection
import com.fitcast.sender.video.NormRect
import com.fitcast.sender.video.Viewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CropLogicTest {

    private fun assertRect(expected: NormRect, actual: NormRect, tol: Float = 0.003f) {
        assertTrue("expected $expected but was $actual", expected.approxEquals(actual, tol))
    }

    // ---- CropMath -------------------------------------------------------------------------

    @Test
    fun matchTvOn20by9LandscapePhoneCropsSidesTo16by9() {
        // 2400x1080 phone (20:9) → 16:9 TV: keep 1920 of 2400 px, centred.
        val crop = CropMath.cropFor(CropMode.MATCH_TV, 2400, 1080, 16f / 9f, null)
        assertRect(NormRect(0.1f, 0f, 0.9f, 1f), crop)
        assertEquals(16f / 9f, crop.pixelAspect(2400, 1080), 0.01f)
    }

    @Test
    fun matchTvWorksForManyPhoneShapes() {
        val shapes = listOf(2340 to 1080, 2400 to 1080, 2520 to 1080, 3200 to 1440, 2208 to 1768, 1920 to 1200, 1600 to 720)
        for ((w, h) in shapes) for (tv in listOf(16f / 9f, 21f / 9f, 4f / 3f)) {
            val crop = CropMath.cropFor(CropMode.MATCH_TV, w, h, tv, null)
            assertEquals("${w}x$h on $tv", tv, crop.pixelAspect(w, h), tv * 0.016f)
            assertTrue(crop.left >= 0f && crop.right <= 1f && crop.top >= 0f && crop.bottom <= 1f)
            // Always centred.
            assertEquals(crop.left, 1f - crop.right, 0.001f)
            assertEquals(crop.top, 1f - crop.bottom, 0.001f)
        }
    }

    @Test
    fun exact16by9SourceIsNotCropped() {
        assertTrue(CropMath.cropFor(CropMode.MATCH_TV, 1920, 1080, 16f / 9f, null).isFull)
        assertTrue(CropMath.cropFor(CropMode.R16_9, 1280, 720, 16f / 9f, null).isFull)
    }

    @Test
    fun fourByThreeOnWidePhoneTrimsSides() {
        val crop = CropMath.cropFor(CropMode.R4_3, 2400, 1080, 16f / 9f, null)
        assertEquals(4f / 3f, crop.pixelAspect(2400, 1080), 0.01f)
        assertEquals(0f, crop.top, 0f)
    }

    @Test
    fun twentyOneByNineOnNarrowerSourceTrimsTopAndBottom() {
        val crop = CropMath.cropFor(CropMode.R21_9, 1920, 1080, 16f / 9f, null)
        assertEquals(21f / 9f, crop.pixelAspect(1920, 1080), 0.01f)
        assertEquals(0f, crop.left, 0f)
        assertTrue(crop.top > 0f)
    }

    @Test
    fun portraitFallsBackToNoneExceptAuto() {
        assertTrue(CropMath.cropFor(CropMode.MATCH_TV, 1080, 2400, 16f / 9f, null).isFull)
        assertTrue(CropMath.cropFor(CropMode.R21_9, 1080, 2400, 16f / 9f, null).isFull)
        val auto = NormRect(0f, 0.3f, 1f, 0.6f)
        assertRect(auto, CropMath.cropFor(CropMode.AUTO, 1080, 2400, 16f / 9f, auto), 0.005f)
        assertEquals(CropMode.NONE, CropMath.effectiveMode(CropMode.MATCH_TV, 1080, 2400))
    }

    @Test
    fun autoWithoutDetectionShowsFullFrame() {
        assertTrue(CropMath.cropFor(CropMode.AUTO, 2400, 1080, 16f / 9f, null).isFull)
    }

    @Test
    fun fitViewportLetterboxesAndPillarboxes() {
        assertEquals(Viewport(0, 0, 1920, 1080), CropMath.fitViewport(16f / 9f, 1920, 1080))
        // 20:9 full phone screen on a 16:9 output → bars top and bottom.
        val v = CropMath.fitViewport(2400f / 1080f, 1920, 1080)
        assertEquals(1920, v.width); assertEquals(864, v.height); assertEquals(108, v.y)
        // Portrait phone → pillarbox.
        val p = CropMath.fitViewport(1080f / 2400f, 1920, 1080)
        assertEquals(1080, p.height); assertEquals(486, p.width); assertEquals((1920 - 486) / 2, p.x)
        // Within 1.5% → fill (1920x1072 output for a 16:9 crop).
        assertEquals(Viewport(0, 0, 1920, 1072), CropMath.fitViewport(16f / 9f, 1920, 1072))
    }

    @Test
    fun noneModeIgnoresDetection() {
        assertTrue(CropMath.cropFor(CropMode.NONE, 2400, 1080, 16f / 9f, NormRect(0.1f, 0f, 0.9f, 1f)).isFull)
    }

    // ---- BlackBarDetector -----------------------------------------------------------------

    // Builds an RGBA frame with black bars and a bright-ish noisy content area
    private fun frame(w: Int, h: Int, content: NormRect?, bottomUp: Boolean, luma: Int = 120): ByteArray {
        val px = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val topY = if (bottomUp) h - 1 - y else y
            val inside = content != null &&
                x >= (content.left * w).toInt() && x < (content.right * w).toInt() &&
                topY >= (content.top * h).toInt() && topY < (content.bottom * h).toInt()
            val v = if (inside) (luma + ((x * 7 + topY * 13) % 40)).coerceAtMost(255) else 4
            val i = (y * w + x) * 4
            px[i] = v.toByte(); px[i + 1] = v.toByte(); px[i + 2] = v.toByte(); px[i + 3] = -1
        }
        return px
    }

    @Test
    fun detectsPillarboxedVideo() {
        // 16:9 video centred on a 20:9 phone: bars left and right (10% each).
        val content = NormRect(0.1f, 0f, 0.9f, 1f)
        val d = BlackBarDetector().detect(frame(200, 90, content, bottomUp = true), 200, 90, bottomUp = true)
        assertRect(content, (d as Detection.Content).rect, 0.011f)
    }

    @Test
    fun detectsLetterboxedMovieInsidePillarbox() {
        val content = NormRect(0.1f, 0.12f, 0.9f, 0.88f)
        val d = BlackBarDetector().detect(frame(200, 90, content, bottomUp = false), 200, 90, bottomUp = false)
        assertRect(content, (d as Detection.Content).rect, 0.012f)
    }

    @Test
    fun bottomUpFlagFlipsCorrectly() {
        val content = NormRect(0f, 0f, 1f, 0.7f) // bar only at the bottom
        val d = BlackBarDetector().detect(frame(160, 90, content, bottomUp = true), 160, 90, bottomUp = true)
        assertRect(content, (d as Detection.Content).rect, 0.012f)
    }

    @Test
    fun fullContentReturnsFull() {
        val d = BlackBarDetector().detect(frame(160, 90, NormRect.FULL, true), 160, 90, true)
        assertTrue((d as Detection.Content).rect.isFull)
    }

    @Test
    fun thinBarsAreSnappedAway() {
        // A 1-cell bar on a 400-wide grid (0.25%) is below the 0.4% threshold.
        val content = NormRect(0.0025f, 0f, 1f, 1f)
        val d = BlackBarDetector().detect(frame(400, 90, content, true), 400, 90, true)
        assertTrue((d as Detection.Content).rect.isFull)
    }

    @Test
    fun allBlackFrameIsReported() {
        val d = BlackBarDetector().detect(frame(160, 90, null, true), 160, 90, true)
        assertEquals(Detection.AllBlack, d)
    }

    @Test
    fun searchRegionExcludesCutoutBand() {
        // Content fills the frame, but the left 5% is a cutout band we must never treat as video.
        val region = NormRect(0.05f, 0f, 1f, 1f)
        val d = BlackBarDetector().detect(frame(200, 90, NormRect.FULL, true), 200, 90, true, region)
        val rect = (d as Detection.Content).rect
        assertTrue(rect.left >= 0.05f - 1e-4f)
    }

    @Test
    fun darkSceneWithFewHighlightsIsNotCut() {
        // Content is dark (luma ~20-60) but not uniform black: should still count as content.
        val content = NormRect(0f, 0f, 1f, 1f)
        val d = BlackBarDetector().detect(frame(160, 90, content, true, luma = 20), 160, 90, true)
        assertTrue((d as Detection.Content).rect.isFull)
    }

    // ---- Stabilizer & animator ----------------------------------------------------------

    @Test
    fun stabilizerNeedsTwoMatchingChecks() {
        val s = AutoCropStabilizer()
        val r = NormRect(0.1f, 0f, 0.9f, 1f)
        assertNull(s.feed(Detection.Content(r)))
        assertNotNull(s.feed(Detection.Content(NormRect(0.105f, 0f, 0.895f, 1f))))
        assertNull("same rect again changes nothing", s.feed(Detection.Content(r)))
        // A one-off different detection is ignored.
        assertNull(s.feed(Detection.Content(NormRect.FULL)))
        assertNull(s.feed(Detection.Content(r)))
        assertEquals(r.left, s.applied!!.left, 0.01f)
    }

    @Test
    fun blackFramesNeverChangeCropButRaiseNotice() {
        val s = AutoCropStabilizer()
        assertNull(s.feed(Detection.AllBlack))
        assertTrue(!s.blackScreen)
        assertNull(s.feed(Detection.AllBlack))
        assertTrue(s.blackScreen)
        s.feed(Detection.Content(NormRect.FULL))
        assertTrue(!s.blackScreen)
    }

    @Test
    fun animatorEasesToTarget() {
        val a = CropAnimator(durationMs = 100)
        a.setTarget(NormRect.FULL, 0, animate = false)
        val target = NormRect(0.1f, 0f, 0.9f, 1f)
        a.setTarget(target, 1000)
        assertTrue(a.isAnimating(1050))
        val mid = a.value(1050)
        assertTrue(mid.left > 0f && mid.left < 0.1f)
        assertEquals(target, a.value(1100))
        assertTrue(!a.isAnimating(1100))
    }
}
