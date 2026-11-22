package com.fitcast.sender

import com.fitcast.sender.video.CropAnimator
import com.fitcast.sender.video.CropMath
import com.fitcast.sender.video.CropMode
import com.fitcast.sender.video.NormRect
import com.fitcast.sender.video.Viewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CropLogicTest {
    private fun assertRect(expected: NormRect, actual: NormRect, tol: Float = 0.003f) {
        assertTrue("expected $expected but was $actual", expected.approxEquals(actual, tol))
    }

    @Test
    fun matchTvOn20by9LandscapePhoneCropsSidesTo16by9() {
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
        val v = CropMath.fitViewport(2400f / 1080f, 1920, 1080)
        assertEquals(1920, v.width); assertEquals(864, v.height); assertEquals(108, v.y)
        val p = CropMath.fitViewport(1080f / 2400f, 1920, 1080)
        assertEquals(1080, p.height); assertEquals(486, p.width); assertEquals((1920 - 486) / 2, p.x)
        assertEquals(Viewport(0, 0, 1920, 1072), CropMath.fitViewport(16f / 9f, 1920, 1072))
    }

    @Test
    fun noneModeIgnoresDetection() {
        assertTrue(CropMath.cropFor(CropMode.NONE, 2400, 1080, 16f / 9f, NormRect(0.1f, 0f, 0.9f, 1f)).isFull)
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
