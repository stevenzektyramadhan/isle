package io.github.stevenzektyramadhan.isle.ui

import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.stevenzektyramadhan.isle.R
import io.github.stevenzektyramadhan.isle.model.AudioQuality
import io.github.stevenzektyramadhan.isle.model.PlayerCommand
import io.github.stevenzektyramadhan.isle.model.PlayerState
import io.github.stevenzektyramadhan.isle.update.AppUpdateResult
import io.github.stevenzektyramadhan.isle.update.ManualUpdateResult
import io.github.stevenzektyramadhan.isle.update.YtDlpUpdater
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
fun SettingsScreen(
    playerState: PlayerState,
    appUpdate: AppUpdateViewModel,
    onCommand: (PlayerCommand) -> Unit = {},
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val versionName = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        } catch (_: PackageManager.NameNotFoundException) {
            ""
        }
    }
    val updater = remember { YtDlpUpdater(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var ytdlpChecking by remember { mutableStateOf(false) }
    var ytdlpResult by remember { mutableStateOf<ManualUpdateResult?>(null) }
    var ytdlpVersion by remember { mutableStateOf<String?>(null) }
    var ytdlpLastCheckSecs by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(updater) {
        ytdlpVersion = updater.installedVersion()
        ytdlpLastCheckSecs = updater.lastCheckEpochSecs()
    }

    Surface(modifier.fillMaxSize(), color = IsleColors.background) {
        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(
                Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IsleIconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                    Icon(
                        painterResource(R.drawable.ic_arrow_back),
                        contentDescription = stringResource(R.string.settings_back),
                        tint = IsleColors.textPrimary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                    color = IsleColors.textPrimary,
                )
            }

            Column(
                Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                SettingsSection(title = stringResource(R.string.settings_playback_section)) {
                    Column(Modifier.selectableGroup()) {
                        Text(
                            stringResource(R.string.settings_audio_quality),
                            style = MaterialTheme.typography.labelLarge,
                            color = IsleColors.textSecondary,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp),
                        )
                        AudioQualityOptionRow(
                            title = stringResource(R.string.settings_quality_high_short),
                            subtitle = stringResource(R.string.settings_quality_high_desc),
                            selected = playerState.audioQuality == AudioQuality.HIGH,
                            onSelect = { onCommand(PlayerCommand.SetAudioQuality(AudioQuality.HIGH)) },
                        )
                        HorizontalDivider(color = IsleColors.divider, modifier = Modifier.padding(horizontal = 16.dp))
                        AudioQualityOptionRow(
                            title = stringResource(R.string.settings_quality_saver_short),
                            subtitle = stringResource(R.string.settings_quality_saver_desc),
                            selected = playerState.audioQuality == AudioQuality.DATA_SAVER,
                            onSelect = { onCommand(PlayerCommand.SetAudioQuality(AudioQuality.DATA_SAVER)) },
                        )
                        HorizontalDivider(color = IsleColors.divider)
                        SwitchRow(
                            title = stringResource(R.string.settings_show_artwork),
                            subtitle = stringResource(R.string.settings_show_artwork_desc),
                            checked = playerState.showArtwork,
                            onCheckedChange = { onCommand(PlayerCommand.SetShowArtwork(it)) },
                        )
                    }
                }

                SettingsSection(title = stringResource(R.string.settings_update_section)) {
                    Column {
                        SettingsActionRow(
                            title = if (appUpdate.checking) stringResource(R.string.settings_checking_isle) else stringResource(R.string.settings_check_isle_update),
                            subtitle = if (appUpdate.manual && !appUpdate.checking) {
                                when (appUpdate.result) {
                                    AppUpdateResult.Current -> stringResource(R.string.settings_isle_up_to_date)
                                    AppUpdateResult.Error -> stringResource(R.string.settings_isle_update_error)
                                    else -> null
                                }
                            } else null,
                            subtitleError = appUpdate.manual && !appUpdate.checking && appUpdate.result == AppUpdateResult.Error,
                            enabled = !appUpdate.checking,
                            loading = appUpdate.checking,
                            onClick = { appUpdate.check(true) },
                        )
                    }
                }

                if (appUpdate.result is AppUpdateResult.Available) {
                    AppUpdateNotice(appUpdate, context, Modifier.fillMaxWidth(), ignoreDismissed = true)
                }

                SettingsSection(
                    title = stringResource(R.string.settings_engine_section),
                    trailingBadge = {
                        playerState.ytdlpAvailable?.let { available ->
                            if (available) {
                                Surface(
                                    shape = CircleShape,
                                    color = IsleColors.accentSurface,
                                ) {
                                    Text(
                                        stringResource(R.string.settings_ytdlp_active),
                                        Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = IsleColors.accentMuted,
                                    )
                                }
                            } else {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.errorContainer,
                                ) {
                                    Text(
                                        stringResource(R.string.settings_ytdlp_unavailable),
                                        Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    },
                ) {
                    Column {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                stringResource(R.string.settings_engine_description),
                                style = MaterialTheme.typography.bodyMedium,
                                color = IsleColors.textSecondary,
                            )
                            val formattedLastCheck = remember(ytdlpLastCheckSecs) {
                                ytdlpLastCheckSecs?.let { secs ->
                                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(secs * 1_000L))
                                }
                            }
                            if (ytdlpVersion != null || formattedLastCheck != null) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    ytdlpVersion?.let { version ->
                                        Text(
                                            stringResource(R.string.settings_ytdlp_version, version),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = IsleColors.textSecondary,
                                        )
                                    }
                                    Text(
                                        formattedLastCheck?.let { stringResource(R.string.settings_ytdlp_last_checked, it) }
                                            ?: stringResource(R.string.settings_ytdlp_never_checked),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = IsleColors.textSecondary,
                                    )
                                }
                            }
                        }
                        HorizontalDivider(color = IsleColors.divider)
                        SettingsActionRow(
                            title = if (ytdlpChecking) stringResource(R.string.settings_checking_ytdlp) else stringResource(R.string.settings_check_ytdlp),
                            subtitle = when (ytdlpResult) {
                                ManualUpdateResult.SUCCESS -> stringResource(R.string.settings_ytdlp_success)
                                ManualUpdateResult.FAILURE -> stringResource(R.string.settings_ytdlp_failure)
                                ManualUpdateResult.INTEGRATION_REQUIRED -> stringResource(R.string.settings_ytdlp_integration)
                                null -> null
                            },
                            subtitleError = ytdlpResult == ManualUpdateResult.FAILURE,
                            enabled = !ytdlpChecking,
                            loading = ytdlpChecking,
                            onClick = {
                                ytdlpChecking = true
                                ytdlpResult = null
                                scope.launch {
                                    try {
                                        ytdlpResult = updater.checkManually()
                                        ytdlpVersion = updater.installedVersion()
                                        ytdlpLastCheckSecs = updater.lastCheckEpochSecs()
                                    } finally {
                                        ytdlpChecking = false
                                    }
                                }
                            },
                        )
                    }
                }

                SettingsSection(title = stringResource(R.string.settings_about_section)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                stringResource(R.string.app_name),
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                color = IsleColors.textPrimary,
                            )
                            if (versionName.isNotEmpty()) {
                                Surface(
                                    shape = CircleShape,
                                    color = IsleColors.surfaceStrong,
                                ) {
                                    Text(
                                        "v$versionName",
                                        Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = IsleColors.textSecondary,
                                    )
                                }
                            }
                        }
                        Text(
                            stringResource(R.string.settings_description),
                            style = MaterialTheme.typography.bodyMedium,
                            color = IsleColors.textSecondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    trailingBadge: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                color = IsleColors.textSecondary,
            )
            trailingBadge?.invoke()
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = IsleColors.surface,
        ) {
            content()
        }
    }
}

@Composable
private fun SettingsActionRow(
    title: String,
    subtitle: String?,
    subtitleError: Boolean,
    enabled: Boolean,
    loading: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = if (enabled) IsleColors.textPrimary else IsleColors.textSecondary,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (subtitleError) MaterialTheme.colorScheme.error else IsleColors.textSecondary,
                )
            }
        }
        if (loading) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = IsleColors.accentInteractive)
        } else {
            Icon(
                painterResource(R.drawable.ic_refresh),
                contentDescription = null,
                tint = IsleColors.textSecondary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun AudioQualityOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 60.dp)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSelect()
                },
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                ),
                color = if (selected) IsleColors.textPrimary else IsleColors.textSecondary,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = IsleColors.textSecondary,
            )
        }
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .border(
                    width = if (selected) 2.dp else 1.5.dp,
                    color = if (selected) IsleColors.accentMuted else IsleColors.textSecondary,
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(IsleColors.accentMuted),
                )
            }
        }
    }
}
