package com.fitcast.sender

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.widget.Toast
import com.fitcast.sender.net.ReceiverDiscovery
import com.fitcast.sender.net.TrustedReceivers
import com.fitcast.sender.service.MirrorService
import com.fitcast.sender.session.MirrorTarget
import com.fitcast.sender.session.SessionRepository
import com.fitcast.sender.settings.SenderSettings
import com.fitcast.sender.ui.AppScreen
import com.fitcast.sender.ui.DiagnosticsScreen
import com.fitcast.sender.ui.FitCastTheme
import com.fitcast.sender.ui.HomeActions
import com.fitcast.sender.ui.HomeScreen
import com.fitcast.sender.ui.KeepRunningScreen
import com.fitcast.sender.ui.SettingsActions
import com.fitcast.sender.ui.SettingsScreen
import com.fitcast.sender.util.FcLog

// Single activity
class MainActivity : ComponentActivity() {
    private lateinit var discovery: ReceiverDiscovery
    private lateinit var trusted: TrustedReceivers
    private var pendingTarget: MirrorTarget? = null
    private var screen by mutableStateOf(AppScreen.HOME)

    private val consentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val target = pendingTarget
        pendingTarget = null
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && target != null) {
            startForegroundService(MirrorService.startIntent(this, result.resultCode, data, target))
        } else {
            SessionRepository.update { it.copy(message = "Screen sharing was cancelled.") }
        }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants[Manifest.permission.RECORD_AUDIO] == false) {
            FcLog.i(TAG, "Audio permission denied: will mirror video only")
        }
        launchConsent()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        discovery = ReceiverDiscovery(this)
        trusted = TrustedReceivers(this)
        if (intent?.getBooleanExtra(EXTRA_SHOW_KEEP_RUNNING, false) == true) screen = AppScreen.KEEP_RUNNING

        val homeActions = HomeActions(
            onConnect = { endpoint, code -> beginMirroring(MirrorTarget.Receiver(endpoint, code)) },
            onStop = { MirrorService.stop(this) },
            onRefit = { MirrorService.refit(this) },
            onRefresh = { discovery.restart() },
            onOpen = { s -> screen = s },
            isTrusted = { trusted.isTrusted(it) },
            lastManualAddress = { trusted.lastManualAddress },
            saveManualAddress = { trusted.lastManualAddress = it },
        )
        val settingsActions = SettingsActions(
            onBack = { screen = AppScreen.HOME },
            onOpen = { s -> screen = s },
            onCropChanged = { mode ->
                if (SessionRepository.state.value.isActive) MirrorService.setCropMode(this, mode)
            },
            onForgetTvs = {
                trusted.forgetAll()
                Toast.makeText(this, "Paired TVs forgotten", Toast.LENGTH_SHORT).show()
            },
        )

        setContent {
            FitCastTheme {
                // Diagnostics / help open from Settings, so Back returns there.
                val parent = if (screen == AppScreen.DIAGNOSTICS || screen == AppScreen.KEEP_RUNNING) AppScreen.SETTINGS else AppScreen.HOME
                BackHandler(enabled = screen != AppScreen.HOME) { screen = parent }
                when (screen) {
                    AppScreen.HOME -> HomeScreen(discovery, homeActions)
                    AppScreen.SETTINGS -> SettingsScreen(settingsActions)
                    AppScreen.DIAGNOSTICS -> DiagnosticsScreen(onBack = { screen = parent })
                    AppScreen.KEEP_RUNNING -> KeepRunningScreen(
                        onBack = { screen = parent },
                        onRequestBatteryExemption = { requestBatteryExemption() },
                        onOpenUrl = { url -> openUrl(url) },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_SHOW_KEEP_RUNNING, false)) screen = AppScreen.KEEP_RUNNING
    }

    override fun onStart() {
        super.onStart()
        discovery.start()
    }

    override fun onStop() {
        discovery.stop()
        super.onStop()
    }

    private fun beginMirroring(target: MirrorTarget) {
        if (SessionRepository.state.value.isActive) {
            SessionRepository.update { it.copy(message = "Stop the current session first.") }
            return
        }
        SessionRepository.update { it.copy(message = null, pairingNeededFor = null) }
        pendingTarget = target
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (target is MirrorTarget.Receiver && SenderSettings.current.audioEnabled && !granted(Manifest.permission.RECORD_AUDIO)) {
                add(Manifest.permission.RECORD_AUDIO)
            }
        }
        if (needed.isEmpty()) launchConsent() else permissionLauncher.launch(needed.toTypedArray())
    }

    private fun launchConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        try {
            consentLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (e: Exception) {
            pendingTarget = null
            SessionRepository.update { it.copy(message = "This device doesn't allow screen capture: ${e.message}") }
        }
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun requestBatteryExemption() {
        try {
            @Suppress("BatteryLife") // Mirroring is a long-running, user-initiated foreground task.
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            // Some OEM builds remove this screen: fall back to the general list.
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (ignored: Exception) {}
        }
    }

    private fun openUrl(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (ignored: Exception) {}
    }

    companion object {
        private const val TAG = "UI"
        const val EXTRA_SHOW_KEEP_RUNNING = "showKeepRunning"
    }
}
