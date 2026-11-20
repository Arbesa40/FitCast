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
        // If a previous session was killed while the phone was muted, give the user their sound back.
        PhoneAudioMuter.restoreIfNeeded(this)
        // If the last session was killed by the system, explain it (see MirrorService).
        MirrorService.checkForUnexpectedDeath(this)
    }
}
