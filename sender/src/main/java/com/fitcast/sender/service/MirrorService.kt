package com.fitcast.sender.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import com.fitcast.sender.R
import com.fitcast.sender.net.ReceiverEndpoint
import com.fitcast.sender.session.MirrorSession
import com.fitcast.sender.session.MirrorTarget
import com.fitcast.sender.session.Phase
import com.fitcast.sender.session.SessionRepository
import com.fitcast.sender.settings.SenderSettings
import com.fitcast.sender.MainActivity
import com.fitcast.sender.util.FcLog
import com.fitcast.sender.video.CropMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

// Foreground service that owns the MediaProjection and the [MirrorSession]
class MirrorService : Service() {
    private var session: MirrorSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var notificationJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> {
                session?.stop() ?: stopSelfCleanly()
            }
            ACTION_REFIT -> {
                session?.refit() ?: stopSelfCleanly()
            }
            ACTION_SET_CROP -> {
                val mode = CropMode.fromName(intent.getStringExtra(EXTRA_CROP_MODE))
                session?.setCropMode(mode) ?: stopSelfCleanly()
            }
            ACTION_CYCLE_CROP -> {
                val modes = CropMode.entries
                val next = modes[(SenderSettings.current.cropMode.ordinal + 1) % modes.size]
                SenderSettings.update { it.copy(cropMode = next) }
                session?.setCropMode(next) ?: stopSelfCleanly()
            }
            else -> {
                // Restarted by the system without our extras (START_NOT_STICKY makes this rare): nothing to resume.
                stopSelfCleanly()
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (session != null) {
            FcLog.w(TAG, "Session already running; ignoring second start")
            return
        }
        // 1) Go foreground immediately (required within a few seconds of startForegroundService).
        val types = foregroundTypes()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, buildNotification("Starting…"), types)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification("Starting…"))
            }
        } catch (e: Exception) {
            FcLog.e(TAG, "startForeground failed", e)
            SessionRepository.update { it.copy(phase = Phase.IDLE, message = "Android refused to start screen sharing: ${e.message}") }
            stopSelf()
            return
        }

        // 2) Only now turn the consent into a MediaProjection.
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val projection = try {
            data?.let { mpm.getMediaProjection(resultCode, it) }
        } catch (e: Exception) {
            FcLog.e(TAG, "getMediaProjection failed", e)
            null
        }
        if (projection == null) {
            SessionRepository.update { it.copy(phase = Phase.IDLE, message = "Screen sharing permission was not granted.") }
            stopSelfCleanly()
            return
        }

        val target = targetFrom(intent)
        markRunning(this, true)
        val s = MirrorSession(this, projection, target) {
            // Session ended (stop button, TV left, error): leave the foreground and stop.
            scope.launch { stopSelfCleanly() }
        }
        session = s
        observeForNotification()
        s.start()
    }

    private fun foregroundTypes(): Int {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // Playback capture uses RECORD_AUDIO; on Android 11+ declare the microphone type too when allowed.
        val audioAllowed = SenderSettings.current.audioEnabled &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (audioAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return types
    }

    private fun targetFrom(intent: Intent): MirrorTarget {
        val record = intent.getIntExtra(EXTRA_RECORD_SECONDS, 0)
        if (record > 0) return MirrorTarget.RecordClip(record)
        return MirrorTarget.Receiver(
            ReceiverEndpoint(
                name = intent.getStringExtra(EXTRA_NAME) ?: "TV",
                host = intent.getStringExtra(EXTRA_HOST) ?: "",
                port = intent.getIntExtra(EXTRA_PORT, 0),
                id = intent.getStringExtra(EXTRA_ID) ?: "",
            ),
            pairingCode = intent.getStringExtra(EXTRA_CODE) ?: "",
        )
    }

    private fun observeForNotification() {
        notificationJob?.cancel()
        notificationJob = scope.launch {
            SessionRepository.state
                .map { st ->
                    when (st.phase) {
                        Phase.STARTING -> "Connecting to ${st.targetName}…"
                        Phase.STREAMING -> "Casting to ${st.targetName}"
                        Phase.RECORDING -> "Recording a test clip…"
                        Phase.RECONNECTING -> "Reconnecting to ${st.targetName}…"
                        Phase.STOPPING -> "Stopping…"
                        Phase.IDLE -> null
                    }
                }
                .distinctUntilChanged()
                .collect { text ->
                    lastNotificationText = text
                    if (text != null) getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification(text))
                }
        }
    }

    private var lastNotificationText: String? = null

    private fun refreshNotification() {
        val text = lastNotificationText ?: return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        ensureChannels(this)
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val refit = PendingIntent.getService(
            this, 2, Intent(this, MirrorService::class.java).setAction(ACTION_REFIT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val icon = Icon.createWithResource(this, R.drawable.ic_stat_fitcast)
        return Notification.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_fitcast)
            .setColor(getColor(R.color.fitcast_red))
            .setContentTitle("fitcast")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(Notification.Action.Builder(icon, "Stop", stop).build())
            .addAction(Notification.Action.Builder(icon, "Refit video", refit).build())
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun stopSelfCleanly() {
        session = null
        markRunning(this, false)
        notificationJob?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // If Android destroys us while streaming (rare: OEM task killers), release everything.
        session?.stop("FitCast was stopped.")
        session = null
        markRunning(this, false)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Service"
        const val ACTION_START = "com.fitcast.sender.START"
        const val ACTION_STOP = "com.fitcast.sender.STOP"
        const val ACTION_CYCLE_CROP = "com.fitcast.sender.CYCLE_CROP"
        const val ACTION_SET_CROP = "com.fitcast.sender.SET_CROP"
        const val ACTION_REFIT = "com.fitcast.sender.REFIT"
        const val EXTRA_CROP_MODE = "cropMode"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_NAME = "name"
        const val EXTRA_ID = "id"
        const val EXTRA_CODE = "code"
        const val EXTRA_RECORD_SECONDS = "recordSeconds"

        const val CHANNEL_ONGOING = "mirroring"
        const val CHANNEL_ALERTS = "alerts"
        private const val NOTIFICATION_ID = 42
        private const val DEATH_NOTIFICATION_ID = 43

        fun startIntent(context: Context, resultCode: Int, data: Intent, target: MirrorTarget): Intent =
            Intent(context, MirrorService::class.java).setAction(ACTION_START).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                when (target) {
                    is MirrorTarget.Receiver -> {
                        putExtra(EXTRA_HOST, target.endpoint.host)
                        putExtra(EXTRA_PORT, target.endpoint.port)
                        putExtra(EXTRA_NAME, target.endpoint.name)
                        putExtra(EXTRA_ID, target.endpoint.id)
                        putExtra(EXTRA_CODE, target.pairingCode)
                    }
                    is MirrorTarget.RecordClip -> putExtra(EXTRA_RECORD_SECONDS, target.seconds)
                }
            }

        fun stop(context: Context) {
            context.startService(Intent(context, MirrorService::class.java).setAction(ACTION_STOP))
        }

        fun refit(context: Context) {
            context.startService(Intent(context, MirrorService::class.java).setAction(ACTION_REFIT))
        }

        fun setCropMode(context: Context, mode: CropMode) {
            context.startService(
                Intent(context, MirrorService::class.java).setAction(ACTION_SET_CROP).putExtra(EXTRA_CROP_MODE, mode.name)
            )
        }

        fun ensureChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ONGOING) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ONGOING, "Casting", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Shown while fitcast is casting your screen"
                    }
                )
            }
            if (nm.getNotificationChannel(CHANNEL_ALERTS) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ALERTS, "Problems", NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = "Tells you if Android stopped fitcast unexpectedly"
                    }
                )
            }
        }

        // ---- Unexpected-death detection --------------------------------------------------- A "running" flag is written when a session

        private fun prefs(context: Context) = context.getSharedPreferences("fitcast_service", Context.MODE_PRIVATE)

        fun markRunning(context: Context, running: Boolean) {
            prefs(context).edit().putBoolean("running", running).commit()
        }

        fun checkForUnexpectedDeath(context: Context) {
            val p = prefs(context)
            if (!p.getBoolean("running", false)) return
            p.edit().putBoolean("running", false).apply()
            FcLog.w(TAG, "Previous session ended without a clean stop (process was killed)")
            ensureChannels(context)
            val open = PendingIntent.getActivity(
                context, 3,
                Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_SHOW_KEEP_RUNNING, true),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = Notification.Builder(context, CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_stat_fitcast)
                .setColor(context.getColor(R.color.fitcast_red))
                .setContentTitle("fitcast was stopped by your phone")
                .setContentText("Battery saving closed FitCast while mirroring. Tap to see how to keep it running.")
                .setStyle(
                    Notification.BigTextStyle().bigText(
                        "Battery saving closed FitCast while it was mirroring. Tap to see how to keep it running on this phone."
                    )
                )
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            try {
                context.getSystemService(NotificationManager::class.java).notify(DEATH_NOTIFICATION_ID, n)
            } catch (e: SecurityException) {
                // POST_NOTIFICATIONS not granted on Android 13+: the in-app banner still shows it.
            }
            SessionRepository.update {
                it.copy(message = "FitCast was closed by your phone's battery saver during the last session. See \"Keep FitCast running\".")
            }
        }
    }
}
