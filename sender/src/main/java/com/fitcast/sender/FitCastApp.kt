package com.fitcast.sender

import android.app.Application
import com.fitcast.sender.service.MirrorService
import com.fitcast.sender.audio.PhoneAudioMuter
import com.fitcast.sender.settings.SenderSettings
import com.fitcast.sender.util.FcLog

class FitCastApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SenderSettings.init(this)
        FcLog.verboseFrames = SenderSettings.current.verboseLogging
        MirrorService.ensureChannels(this)
        // Restore sound if a previous session was killed while muted
        PhoneAudioMuter.restoreIfNeeded(this)
        // Explain if the last session was killed by the system
        MirrorService.checkForUnexpectedDeath(this)
    }
}
