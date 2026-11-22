package com.fitcast.receiver.media

// Audio master sync shows a frame once its PTS is within 20 ms of the audio clock
object AvSync {
    const val EARLY_TOLERANCE_US = 20_000L
    const val LATE_DROP_US = 100_000L

    // Video this far ahead of audio means the clocks disagree
    const val CLOCKS_DISAGREE_US = 1_000_000L

    sealed class Decision {
        data object Render : Decision()
        data object Drop : Decision()
        data class Wait(val us: Long) : Decision()
    }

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
