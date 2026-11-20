package com.fitcast.sender

import com.fitcast.sender.video.CropMath
import com.fitcast.sender.video.CropMode
import com.fitcast.sender.video.NormRect
import com.fitcast.sender.video.VideoRegionDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class VideoRegionDetectorTest {

    private val w = 256
    private val h = 115
    private val rnd = Random(7)

    // Synthetic phone screen: black background, static bright UI blocks, and a "video" rectangle whose pixels change every frame
    private fun frame(video: NormRect?, staticUi: List<NormRect>, dark: Boolean = false): ByteArray {
        val px = ByteArray(w * h * 4)
        for (yTop in 0 until h) for (x in 0 until w) {
            val fx = (x + 0.5f) / w
            val fy = (yTop + 0.5f) / h
            val inVideo = video != null && fx >= video.left && fx < video.right && fy >= video.top && fy < video.bottom
            val inUi = staticUi.any { fx >= it.left && fx < it.right && fy >= it.top && fy < it.bottom }
            val v = when {
                inVideo -> if (dark) 30 + rnd.nextInt(40) else 40 + rnd.nextInt(200)
                inUi -> 200 // static, bright
                else -> 3 // black background
            }
            val i = ((h - 1 - yTop) * w + x) * 4
            px[i] = v.toByte(); px[i + 1] = v.toByte(); px[i + 2] = v.toByte(); px[i + 3] = -1
        }
        return px
    }

    private fun run(video: NormRect?, ui: List<NormRect> = emptyList(), n: Int = 16, dark: Boolean = false): VideoRegionDetector.Result {
        val d = VideoRegionDetector()
        var r: VideoRegionDetector.Result = VideoRegionDetector.Result.NotReady
        repeat(n) { r = d.feed(frame(video, ui, dark), w, h, bottomUp = true) }
        return r
    }

    private fun assertRect(expected: NormRect, actual: NormRect, tol: Float = 1.5f / 256) {
        assertTrue("expected $expected but was $actual", expected.approxEquals(actual, maxOf(tol, 1.5f / h)))
    }

    @Test
    fun findsCentredVideoWithBlackBars() {
        val video = NormRect(0.1f, 0f, 0.9f, 1f)
        assertRect(video, (run(video) as VideoRegionDetector.Result.Region).rect)
    }

    @Test
    fun findsOffCentreVideo() {
        // The player draws the video shifted right (cutout on the left).
        val video = NormRect(0.15f, 0f, 0.95f, 1f)
        assertRect(video, (run(video) as VideoRegionDetector.Result.Region).rect)
    }

    @Test
    fun ignoresStaticUiAroundTheVideo() {
        // Portrait-style layout: video at the top, static title/buttons and a list below it, a header above.
        val video = NormRect(0f, 0.2f, 1f, 0.55f)
        val ui = listOf(NormRect(0f, 0f, 1f, 0.18f), NormRect(0.05f, 0.6f, 0.95f, 0.7f), NormRect(0f, 0.75f, 1f, 1f))
        assertRect(video, (run(video, ui) as VideoRegionDetector.Result.Region).rect)
    }

    @Test
    fun ignoresBrightStaticSidePanel() {
        // Landscape player with a bright static side panel touching the video.
        val video = NormRect(0f, 0.1f, 0.7f, 0.9f)
        val ui = listOf(NormRect(0.7f, 0f, 1f, 1f))
        assertRect(video, (run(video, ui) as VideoRegionDetector.Result.Region).rect)
    }

    @Test
    fun darkMovingVideoIsStillFound() {
        val video = NormRect(0.1f, 0.1f, 0.9f, 0.9f)
        assertRect(video, (run(video, dark = true) as VideoRegionDetector.Result.Region).rect)
    }

    @Test
    fun staticScreenReportsNoMotion() {
        assertEquals(VideoRegionDetector.Result.NoMotion, run(null, listOf(NormRect(0.1f, 0.1f, 0.9f, 0.5f))))
    }

    @Test
    fun tinyMovingThingIsNotAVideo() {
        // A small animated icon / progress spinner.
        assertEquals(VideoRegionDetector.Result.NotVideo, run(NormRect(0.45f, 0.45f, 0.52f, 0.52f)))
    }

    // A coloured loading ring spinning on black (shown by some players before the video starts)
    private fun spinnerFrames(gw: Int, gh: Int, n: Int, d: VideoRegionDetector): VideoRegionDetector.Result {
        var r: VideoRegionDetector.Result = VideoRegionDetector.Result.NotReady
        val cx = gw / 2f; val cy = gh / 2f
        val radius = minOf(gw, gh) * 0.3f
        for (f in 0 until n) {
            val px = ByteArray(gw * gh * 4)
            val angle = f * 0.6
            for (y in 0 until gh) for (x in 0 until gw) {
                val dx = x - cx; val dy = y - cy
                val dist = kotlin.math.sqrt(dx * dx + dy * dy)
                var v = 3
                if (dist in radius * 0.85f..radius) {
                    val a = kotlin.math.atan2(dy.toDouble(), dx.toDouble())
                    val rel = ((a - angle) % (2 * Math.PI) + 2 * Math.PI) % (2 * Math.PI)
                    if (rel < Math.PI) v = 230 // half of the ring is lit and it rotates
                }
                val i = (y * gw + x) * 4
                px[i] = v.toByte(); px[i + 1] = (v / 4).toByte(); px[i + 2] = (v / 4).toByte(); px[i + 3] = -1
            }
            r = d.feed(px, gw, gh, bottomUp = true)
        }
        return r
    }

    @Test
    fun loadingSpinnerIsNotAVideo() {
        val r = spinnerFrames(256, 115, 24, VideoRegionDetector())
        assertTrue("spinner was taken for a video: $r", r !is VideoRegionDetector.Result.Region)
    }

    // Portrait screen helpers (grid taller than wide)
    private fun portraitRun(video: NormRect?, ui: List<NormRect> = emptyList(), scroll: Boolean = false): VideoRegionDetector.Result {
        val pw = 115; val ph = 256
        val d = VideoRegionDetector()
        var r: VideoRegionDetector.Result = VideoRegionDetector.Result.NotReady
        repeat(16) { f ->
            val px = ByteArray(pw * ph * 4)
            for (yTop in 0 until ph) for (x in 0 until pw) {
                val fx = (x + 0.5f) / pw; val fy = (yTop + 0.5f) / ph
                val inVideo = video != null && fx >= video.left && fx < video.right && fy >= video.top && fy < video.bottom
                val inUi = ui.any { fx >= it.left && fx < it.right && fy >= it.top && fy < it.bottom }
                val v = when {
                    inVideo -> 40 + rnd.nextInt(200)
                    scroll -> if (((yTop + f * 7) / 6) % 2 == 0) 220 else 60 // stripes moving up: a scrolling feed
                    inUi -> 200
                    else -> 3
                }
                val i = ((ph - 1 - yTop) * pw + x) * 4
                px[i] = v.toByte(); px[i + 1] = v.toByte(); px[i + 2] = v.toByte(); px[i + 3] = -1
            }
            r = d.feed(px, pw, ph, bottomUp = true)
        }
        return r
    }

    @Test
    fun portraitFullWidthPlayerIsFound() {
        // 16:9 player across the top of a 9:20 phone (height ≈ 0.25 of the screen).
        val video = NormRect(0f, 0.08f, 1f, 0.33f)
        val r = portraitRun(video, ui = listOf(NormRect(0.05f, 0.4f, 0.95f, 0.9f)))
        assertTrue("got $r", r is VideoRegionDetector.Result.Region)
        assertRect(video, (r as VideoRegionDetector.Result.Region).rect, 2f / 115)
    }

    @Test
    fun portraitAnimatedAdIsIgnored() {
        // A square animated banner in the middle of a portrait page.
        val r = portraitRun(NormRect(0.2f, 0.4f, 0.8f, 0.6f))
        assertTrue("got $r", r !is VideoRegionDetector.Result.Region)
    }

    @Test
    fun portraitScrollingFeedIsIgnored() {
        val r = portraitRun(null, scroll = true)
        assertTrue("got $r", r !is VideoRegionDetector.Result.Region)
    }

    @Test
    fun portraitVerticalVideoIsLeftFullScreen() {
        // Shorts / TikTok style: the whole portrait screen moves. Not a landscape player, so no crop.
        val r = portraitRun(NormRect(0f, 0f, 1f, 1f))
        assertTrue("got $r", r !is VideoRegionDetector.Result.Region)
    }

    @Test
    fun notReadyUntilEnoughSamples() {
        assertEquals(VideoRegionDetector.Result.NotReady, run(NormRect(0.1f, 0f, 0.9f, 1f), n = 2))
    }

    @Test
    fun autoCropUsesDetectedAreaWithTinyOverscan() {
        val video = NormRect(0.15f, 0f, 0.95f, 1f)
        val crop = CropMath.cropFor(CropMode.AUTO, 2400, 1080, 16f / 9f, video)
        assertTrue(crop.left > video.left && crop.right < video.right)
        assertEquals(video.left + CropMath.CONTENT_OVERSCAN, crop.left, 1e-4f)
    }
}

class VideoCropStabilizerTest {
    private val video = NormRect(0.1f, 0f, 0.9f, 1f)
    private val noBars: (NormRect) -> Boolean = { false }
    private val allBars: (NormRect) -> Boolean = { true }

    // Feeds [rect] every 250 ms from [fromMs] for [durationMs]; returns the last non-null result
    private fun feedFor(
        s: com.fitcast.sender.video.VideoCropStabilizer, rect: NormRect, fromMs: Long, durationMs: Long,
        isBar: (NormRect) -> Boolean = noBars,
    ): NormRect? {
        var out: NormRect? = null
        var t = fromMs
        while (t <= fromMs + durationMs) { s.feed(rect, t, isBar)?.let { out = it }; t += 250 }
        return out
    }

    @Test
    fun firstFitAfterAgreement() {
        val s = com.fitcast.sender.video.VideoCropStabilizer()
        assertEquals(null, feedFor(s, video, 0, 1250))
        assertEquals(video, feedFor(s, video, 1500, 250))
    }

    @Test
    fun edgeNoiseIsIgnored() {
        val s = com.fitcast.sender.video.VideoCropStabilizer()
        feedFor(s, video, 0, 2000)
        val jitter = listOf(NormRect(0.11f, 0f, 0.9f, 1f), NormRect(0.1f, 0.01f, 0.89f, 1f), NormRect(0.12f, 0f, 0.91f, 0.99f))
        var t = 2500L
        repeat(40) { assertEquals(null, s.feed(jitter[it % jitter.size], t, allBars)); t += 250 }
        assertEquals(video, s.applied)
    }

    @Test
    fun neverShrinksIntoThePictureNoMatterHowLong() {
        val s = com.fitcast.sender.video.VideoCropStabilizer()
        feedFor(s, video, 0, 2000)
        // Interview with a static background: only the middle moves, for 5 minutes.
        val middle = NormRect(0.3f, 0.1f, 0.7f, 0.9f)
        assertEquals(null, feedFor(s, middle, 2500, 300_000, noBars))
        assertEquals(video, s.applied)
    }

    @Test
    fun shrinksOntoBlackBars() {
        val s = com.fitcast.sender.video.VideoCropStabilizer()
        feedFor(s, NormRect.FULL, 0, 2000)
        // The removed strips have been black for a while: they are pillarbox bars.
        assertEquals(video, feedFor(s, video, 2500, 2500, allBars))
    }

    @Test
    fun neverMovesOffThePicture() {
        val s = com.fitcast.sender.video.VideoCropStabilizer()
        feedFor(s, video, 0, 2000)
        val shifted = NormRect(0.2f, 0f, 1f, 1f) // would drop a non-black strip on the left
        assertEquals(null, feedFor(s, shifted, 2500, 60_000, noBars))
    }

    @Test
    fun growingIsAcceptedAfterTwoSeconds() {
        val s = com.fitcast.sender.video.VideoCropStabilizer()
        val small = NormRect(0f, 0.2f, 1f, 0.55f)
        feedFor(s, small, 0, 2000)
        assertEquals(null, feedFor(s, NormRect.FULL, 2500, 1500))
        assertEquals(NormRect.FULL, feedFor(s, NormRect.FULL, 4250, 500))
    }

    @Test
    fun alternatingEstimatesNeverFlipFlop() {
        val s = com.fitcast.sender.video.VideoCropStabilizer()
        feedFor(s, video, 0, 2000)
        val other = NormRect(0.0f, 0.0f, 1f, 1f)
        var t = 2500L
        repeat(80) { assertEquals(null, s.feed(if (it % 2 == 0) other else video, t, allBars)); t += 250 }
    }

    @Test
    fun removedStripsGeometry() {
        val strips = com.fitcast.sender.video.VideoCropStabilizer.removedStrips(NormRect.FULL, video)
        assertEquals(2, strips.size)
        assertEquals(NormRect(0f, 0f, 0.1f, 1f), strips[0])
        assertEquals(NormRect(0.9f, 0f, 1f, 1f), strips[1])
    }
}

class BarMemoryTest {
    @Test
    fun barsAreRecognisedButDarkVideoEdgesAreNot() {
        val w = 128; val h = 58
        val d = VideoRegionDetector()
        val rnd = Random(3)
        // Pillarbox bars at 0-10% and 90-100%; the video's own left edge (10-20%) is usually dark but brightens now and then (a dark scene)
        repeat(60) { n ->
            val px = ByteArray(w * h * 4)
            for (y in 0 until h) for (x in 0 until w) {
                val fx = (x + 0.5f) / w
                val v = when {
                    fx < 0.1f || fx >= 0.9f -> 2
                    fx < 0.2f -> if (n % 15 == 0) 150 else 10
                    else -> 40 + rnd.nextInt(200)
                }
                val i = (y * w + x) * 4
                px[i] = v.toByte(); px[i + 1] = v.toByte(); px[i + 2] = v.toByte(); px[i + 3] = -1
            }
            d.feed(px, w, h, bottomUp = true)
        }
        assertTrue(d.isBar(NormRect(0f, 0f, 0.1f, 1f)))
        assertTrue(d.isBar(NormRect(0.9f, 0f, 1f, 1f)))
        assertTrue(!d.isBar(NormRect(0.1f, 0f, 0.2f, 1f)))
    }
}
