package com.fitcast.sender.session

import android.net.Uri
import com.fitcast.sender.net.ReceiverEndpoint
import com.fitcast.sender.video.CropMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

// What a session sends its picture to
sealed class MirrorTarget {
    abstract val displayName: String

    data class Receiver(val endpoint: ReceiverEndpoint, val pairingCode: String = "") : MirrorTarget() {
        override val displayName get() = endpoint.name
    }

    // Milestone-3 style test: capture + crop + encode into an MP4 on the phone, no TV needed
    data class RecordClip(val seconds: Int = 15) : MirrorTarget() {
        override val displayName get() = "Test recording (${seconds}s)"
    }
}

enum class Phase { IDLE, STARTING, STREAMING, RECORDING, RECONNECTING, STOPPING }

data class LiveStats(
    val fps: Int = 0,
    val bitrateKbps: Int = 0,
    val rttMs: Long = 0,
    val backlogMs: Long = 0,
    val encodeSize: String = "",
    val encoderName: String = "",
    val captureSize: String = "",
    val cropMode: CropMode = CropMode.NONE,
    val cropDescription: String = "",
    val receiverFps: Float = 0f,
    val receiverDropped: Long = 0,
    val senderDropped: Long = 0,
    val audioActive: Boolean = false,
)

data class SessionState(
    val phase: Phase = Phase.IDLE,
    val targetName: String = "",
    // Last error / end reason to show the user (cleared when a new session starts)
    val message: String? = null,
    // Live notice, e.g
    val notice: String? = null,
    val stats: LiveStats = LiveStats(),
    val lastRecording: Uri? = null,
    // Set when the TV asked for a pairing code (wrong/missing code): the UI prompts for it
    val pairingNeededFor: ReceiverEndpoint? = null,
) {
    val isActive: Boolean get() = phase != Phase.IDLE
}

// Single source of truth shared by the foreground service, the notification and the UI
object SessionRepository {
    private val mutable = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = mutable.asStateFlow()

    fun update(transform: (SessionState) -> SessionState) = mutable.update(transform)
}
