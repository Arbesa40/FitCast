package com.fitcast.sender.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fitcast.sender.BuildConfig
import com.fitcast.sender.settings.SenderSettings
import com.fitcast.sender.video.CropMode

class SettingsActions(
    val onBack: () -> Unit,
    val onOpen: (AppScreen) -> Unit,
    val onCropChanged: (CropMode) -> Unit,
    val onForgetTvs: () -> Unit,
)

@Composable
fun SettingsScreen(actions: SettingsActions) {
    val prefs by SenderSettings.flow.collectAsState()

    Scaffold(
        topBar = { BackTopBar("Settings", actions.onBack) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SectionTitle("Picture on the TV")
            SettingsGroup {
                val choices = listOf(
                    Triple(CropMode.AUTO, "Fit the video", "Finds the playing video and fills the TV with it (recommended)"),
                    Triple(CropMode.MATCH_TV, "Fill the TV", "Crops the middle of your screen to the TV's shape"),
                    Triple(CropMode.NONE, "Whole screen", "Shows everything on your phone, with black bars"),
                )
                choices.forEachIndexed { i, (mode, title, subtitle) ->
                    if (i > 0) GroupDivider()
                    ChoiceRow(title, subtitle, prefs.cropMode == mode) {
                        SenderSettings.update { it.copy(cropMode = mode) }
                        actions.onCropChanged(mode)
                    }
                }
            }

            SectionTitle("Quality")
            SettingsGroup {
                val choices = listOf(
                    Triple(0, "Auto", "Best for your phone and Wi-Fi (recommended)"),
                    Triple(1080, "High", "Full HD (1080p)"),
                    Triple(720, "Data saver", "720p: smoother on slow Wi-Fi"),
                )
                choices.forEachIndexed { i, (height, title, subtitle) ->
                    if (i > 0) GroupDivider()
                    ChoiceRow(title, subtitle, prefs.maxHeight == height) {
                        SenderSettings.update { it.copy(maxHeight = height) }
                    }
                }
            }

            SectionTitle("Smoothness")
            SettingsGroup {
                val choices = listOf(
                    Triple(0, "Auto", "Up to 60 fps when your phone can keep up (recommended)"),
                    Triple(30, "30 fps", "Easier on the battery and on older TVs"),
                )
                choices.forEachIndexed { i, (fps, title, subtitle) ->
                    if (i > 0) GroupDivider()
                    ChoiceRow(title, subtitle, prefs.maxFps == fps) {
                        SenderSettings.update { it.copy(maxFps = fps) }
                    }
                }
            }

            SettingsGroup {
                SwitchRow(
                    "Adjust to your Wi-Fi",
                    "Lowers quality on a weak connection instead of stuttering",
                    prefs.adaptiveBitrate,
                ) { on -> SenderSettings.update { it.copy(adaptiveBitrate = on) } }
            }

            SectionTitle("Sound")
            SettingsGroup {
                SwitchRow(
                    "Play sound on the TV",
                    "Your phone stays silent while casting",
                    prefs.audioEnabled,
                ) { on -> SenderSettings.update { it.copy(audioEnabled = on) } }
            }

            SectionTitle("Help")
            SettingsGroup {
                LinkRow("Keep fitcast running", "If casting stops by itself after a while") {
                    actions.onOpen(AppScreen.KEEP_RUNNING)
                }
                GroupDivider()
                LinkRow("Forget paired TVs", "You'll enter the TV's code again next time", actions.onForgetTvs)
                GroupDivider()
                LinkRow("Diagnostics", "Details to share if something doesn't work") {
                    actions.onOpen(AppScreen.DIAGNOSTICS)
                }
            }

            Spacer(Modifier.height(16.dp))
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Wordmark()
                Text(
                    "Version ${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
