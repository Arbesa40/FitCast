package com.fitcast.receiver.media

// Audio-master A/V sync (spec): a decoded video frame is shown when its PTS ≤ audio clock + 20 ms
object AvSync {
    const val EARLY_TOLERANCE_US = 20_000L
    const val LATE_DROP_US = 100_000L

    // If video is this far AHEAD of audio, the clocks disagree (audio just (re)started, sender restarted, capture paused)
    const val CLOCKS_DISAGREE_US = 1_000_000L

    sealed class Decision {
        data object Render : Decision()
        data object Drop : Decision()
        // Not due yet: check again after [us] microseconds
        data class Wait(val us: Long) : Decision()
    }

    // [audioClockUs] = PTS of the audio being heard right now, or null when there is no live audio
    fun decide(videoPtsUs: Long, audioClockUs: Long?): Decision {
        if (audioClockUs == null) return Decision.Render
        val ahead = videoPtsUs - audioClockUs
        return when {
            ahead > CLOCKS_DISAGREE_US -> Decision.Render
            ahead > EARLY_TOLERANCE_US -> Decision.Wait(ahead - EARLY_TOLERANCE_US)
            ahead < -LATE_DROP_US -> Decision.Drop
            else -> Decision.Render
        }
    }
}
