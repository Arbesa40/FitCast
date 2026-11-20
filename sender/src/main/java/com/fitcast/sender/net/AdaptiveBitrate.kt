package com.fitcast.sender.net

import kotlin.math.roundToInt

// Adaptive quality controller (spec, milestone 6)
class AdaptiveBitrate(
    baseBitrate: Int,
    private val congestedBacklogMs: Long = 150,
    private val congestedRttMs: Long = 250,
    private val stableBacklogMs: Long = 40,
    private val stepUpAfterMs: Long = 10_000,
    private val lowestHoldMs: Long = 3_000,
    private val raiseResolutionAfterMs: Long = 20_000,
) {
    sealed class Action {
        data class SetBitrate(val bitrate: Int) : Action()
        data object LowerResolution : Action()
        data object RaiseResolution : Action()
    }

    private val factors = floatArrayOf(1f, 0.75f, 0.5f, 0.3125f)
    private var base = baseBitrate
    var levelIndex = 0
        private set
    val currentBitrate: Int get() = (base * factors[levelIndex]).roundToInt()

    private var congestedSamples = 0
    private var stableSinceMs = -1L
    private var lowestSinceMs = -1L
    // How many resolution steps below the starting resolution we are
    var resolutionDrops = 0
        private set

    // Call after the encoder is recreated at a new resolution with its own default bitrate
    fun resetForNewResolution(newBaseBitrate: Int, nowMs: Long, dropped: Boolean) {
        base = newBaseBitrate
        if (dropped) resolutionDrops++ else if (resolutionDrops > 0) resolutionDrops--
        // After dropping resolution start in the middle so we don't immediately re-congest.
        levelIndex = if (dropped) 1 else factors.size - 1
        congestedSamples = 0
        stableSinceMs = nowMs
        lowestSinceMs = -1L
    }

    fun onSample(nowMs: Long, backlogMs: Long, rttMs: Long): Action? {
        val congested = backlogMs > congestedBacklogMs || rttMs > congestedRttMs
        if (congested) {
            stableSinceMs = -1L
            congestedSamples++
            if (congestedSamples < 2) return null
            congestedSamples = 0
            if (levelIndex < factors.size - 1) {
                levelIndex++
                if (levelIndex == factors.size - 1) lowestSinceMs = nowMs
                return Action.SetBitrate(currentBitrate)
            }
            if (lowestSinceMs < 0) lowestSinceMs = nowMs
            if (nowMs - lowestSinceMs >= lowestHoldMs) {
                lowestSinceMs = nowMs
                return Action.LowerResolution
            }
            return null
        }

        congestedSamples = 0
        if (backlogMs > stableBacklogMs) {
            stableSinceMs = -1L
            return null
        }
        if (stableSinceMs < 0) stableSinceMs = nowMs
        val stableFor = nowMs - stableSinceMs
        if (levelIndex > 0 && stableFor >= stepUpAfterMs) {
            levelIndex--
            stableSinceMs = nowMs
            if (levelIndex < factors.size - 1) lowestSinceMs = -1L
            return Action.SetBitrate(currentBitrate)
        }
        if (levelIndex == 0 && resolutionDrops > 0 && stableFor >= raiseResolutionAfterMs) {
            stableSinceMs = nowMs
            return Action.RaiseResolution
        }
        return null
    }
}
