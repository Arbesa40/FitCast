package com.fitcast.sender

import com.fitcast.sender.compat.QualityLadder
import com.fitcast.sender.compat.QualityLevel
import com.fitcast.sender.net.AdaptiveBitrate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityLogicTest {

    @Test
    fun ladderOrderMatchesSpec() {
        assertEquals(
            listOf("1080p60", "1080p30", "720p60", "720p30", "540p30"),
            QualityLadder.candidates(3840, 2160, 60).map { it.toString() },
        )
    }

    @Test
    fun ladderRespectsReceiverAndUserLimits() {
        assertEquals(listOf("720p30", "540p30"), QualityLadder.candidates(1280, 720, 30).map { it.toString() })
        assertEquals(
            listOf("720p30", "540p30"),
            QualityLadder.candidates(1920, 1080, 60, userMaxHeight = 720, userMaxFps = 30).map { it.toString() },
        )
        // A receiver that can't do even 540p still gets the lowest rung.
        assertEquals(listOf("540p30"), QualityLadder.candidates(640, 360, 30).map { it.toString() })
    }

    @Test
    fun ladderCanStartAtRememberedLevel() {
        val list = QualityLadder.candidates(1920, 1080, 60, startAt = QualityLevel(720, 60))
        assertEquals("720p60", list.first().toString())
        assertEquals(QualityLevel(720, 30), QualityLadder.lower(QualityLevel(720, 60), list))
        assertNull(QualityLadder.lower(QualityLevel(540, 30), list))
    }

    @Test
    fun outputSizeFollowsReceiverAspect() {
        assertEquals(1920 to 1080, QualityLadder.outputSize(1080, 16f / 9f, 8))
        assertEquals(1920 to 1072, QualityLadder.outputSize(1080, 16f / 9f, 16))
        assertEquals(2520 to 1080, QualityLadder.outputSize(1080, 21f / 9f, 8))
        assertEquals(1440 to 1080, QualityLadder.outputSize(1080, 4f / 3f, 8))
        assertEquals(960 to 536, QualityLadder.outputSize(540, 16f / 9f, 8))
        val (w, h) = QualityLadder.outputSize(720, 16f / 9f, 16)
        assertTrue(w % 16 == 0 && h % 16 == 0)
    }

    @Test
    fun defaultBitrates() {
        assertEquals(8_000_000, QualityLadder.defaultBitrate(1920, 1080, 60))
        assertTrue(QualityLadder.defaultBitrate(1280, 720, 30) in 2_000_000..3_000_000)
        assertEquals(5_000_000, QualityLadder.defaultBitrate(1920, 1080, 60, userMbps = 5f))
    }

    @Test
    fun abrStepsDownOnSustainedCongestion() {
        val abr = AdaptiveBitrate(8_000_000)
        assertNull(abr.onSample(0, 300, 20)) // one sample is not enough
        assertEquals(AdaptiveBitrate.Action.SetBitrate(6_000_000), abr.onSample(500, 300, 20))
        assertNull(abr.onSample(1000, 300, 20))
        assertEquals(AdaptiveBitrate.Action.SetBitrate(4_000_000), abr.onSample(1500, 300, 20))
        abr.onSample(2000, 300, 20)
        assertEquals(AdaptiveBitrate.Action.SetBitrate(2_500_000), abr.onSample(2500, 300, 20))
        // At the lowest level: after the hold time, ask for a lower resolution.
        var t = 3000L
        var action: AdaptiveBitrate.Action? = null
        while (t < 8000 && action == null) { action = abr.onSample(t, 300, 20); t += 500 }
        assertEquals(AdaptiveBitrate.Action.LowerResolution, action)
    }

    @Test
    fun abrStepsUpAfterTenSecondsStable() {
        val abr = AdaptiveBitrate(8_000_000)
        abr.onSample(0, 300, 20); abr.onSample(500, 300, 20) // → 6 Mbps
        var t = 1000L
        var action: AdaptiveBitrate.Action? = null
        while (action == null) { action = abr.onSample(t, 5, 20); t += 500 }
        assertEquals(AdaptiveBitrate.Action.SetBitrate(8_000_000), action)
        assertTrue("stepped up only after ~10 s", t - 1000 >= 10_000)
    }

    @Test
    fun abrHighRttCountsAsCongestion() {
        val abr = AdaptiveBitrate(8_000_000)
        abr.onSample(0, 0, 400)
        assertEquals(AdaptiveBitrate.Action.SetBitrate(6_000_000), abr.onSample(500, 0, 400))
    }

    @Test
    fun abrRaisesResolutionAfterLongStability() {
        val abr = AdaptiveBitrate(8_000_000)
        abr.resetForNewResolution(5_000_000, 0, dropped = true)
        var t = 0L
        val actions = mutableListOf<AdaptiveBitrate.Action>()
        while (t < 60_000) { abr.onSample(t, 5, 10)?.let { actions += it }; t += 500 }
        assertTrue(actions.contains(AdaptiveBitrate.Action.RaiseResolution))
    }

    @Test
    fun abrIgnoresMildBacklog() {
        val abr = AdaptiveBitrate(8_000_000)
        repeat(20) { assertNull(abr.onSample(it * 500L, 80, 30)) }
    }
}
