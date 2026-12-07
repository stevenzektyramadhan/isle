package io.github.stevenzektyramadhan.isle.ui

import android.content.res.Configuration
import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import java.util.Locale
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.stevenzektyramadhan.isle.R
import io.github.stevenzektyramadhan.isle.data.LyricsFetchResult
import io.github.stevenzektyramadhan.isle.data.LyricsStore
import io.github.stevenzektyramadhan.isle.model.PlaybackPosition
import io.github.stevenzektyramadhan.isle.model.PlayerCommand
import io.github.stevenzektyramadhan.isle.model.PlayerState
import io.github.stevenzektyramadhan.isle.model.RepeatMode
import io.github.stevenzektyramadhan.isle.model.SleepTimerPreset
import io.github.stevenzektyramadhan.isle.model.TrackItem
import io.github.stevenzektyramadhan.isle.model.effectiveArtworkUrl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

@Composable
fun PlayerScreen(
    state: PlayerState,
    onCommand: (PlayerCommand) -> Unit,
    onClose: () -> Unit,
    onOpenQueue: () -> Unit,
    modifier: Modifier = Modifier,
    positionFlow: StateFlow<PlaybackPosition> = remember { MutableStateFlow(PlaybackPosition()) },
) {
    val track = state.currentTrack ?: return
    val favorite = state.favorites.any { it.originalUrl == track.originalUrl }
    val configuration = LocalConfiguration.current
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val needsCompactScroll = landscape || configuration.screenHeightDp < 580 || configuration.fontScale >= 1.5f

    var volumeExpanded by rememberSaveable { mutableStateOf(false) }
    var timerSheetOpen by rememberSaveable { mutableStateOf(false) }
    var lyricsOpen by rememberSaveable { mutableStateOf(false) }

    // Swipe down to collapse
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 110.dp.toPx() }
    val dragOffsetY = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { translationY = dragOffsetY.value }
            .draggable(
                orientation = Orientation.Vertical,
                enabled = !needsCompactScroll && !lyricsOpen,
                state = rememberDraggableState { delta ->
                    scope.launch {
                        dragOffsetY.snapTo((dragOffsetY.value + delta).coerceAtLeast(0f))
                    }
                },
                onDragStopped = { velocity ->
                    scope.launch {
                        if (dragOffsetY.value > dismissThresholdPx || velocity > 900f) {
                            onClose()
                            dragOffsetY.snapTo(0f)
                        } else {
                            dragOffsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                        }
                    }
                },
            ),
    ) {
        if (landscape) {
            Row(
                Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .widthIn(max = 840.dp)
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(28.dp),
            ) {
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PlayerHeader(
                        state = state,
                        onClose = onClose,
                        onOpenQueue = onOpenQueue,
                        showHandle = false,
                    )
                    AnimatedContent(
                        targetState = lyricsOpen,
                        transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                        label = "landscape-artwork-lyrics",
                    ) { showLyrics ->
                        if (showLyrics) {
                            LyricsPanel(
                                track = track,
                                positionFlow = positionFlow,
                                isPlaying = state.isPlaying,
                                onSeekTo = { onCommand(PlayerCommand.SeekTo(it)) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(180.dp),
                            )
                        } else {
                            TrackArtworkCard(
                                playing = state.isPlaying,
                                sourceLabel = trackSourceLabel(track.originalUrl),
                                artworkUrl = track.effectiveArtworkUrl(),
                                showArtwork = state.showArtwork,
                                modifier = Modifier.size(164.dp),
                            )
                        }
                    }
                    PlayerTrackInfo(track, favorite = favorite, onToggleFavorite = { onCommand(PlayerCommand.ToggleFavorite(track)) })
                    PlayerSeekRow(
                        positionFlow = positionFlow,
                        fallbackDurationSecs = track.durationSecs,
                        onSeekTo = { onCommand(PlayerCommand.SeekTo(it)) },
                    )
                    PlayerControls(state, onCommand)
                }

                Column(
                    Modifier
                        .weight(0.95f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Spacer(Modifier.height(40.dp))
                    PlayerVolumePanel(state, onCommand)
                    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
                        SwitchRow(
                            title = stringResource(R.string.autoplay),
                            subtitle = state.autoplayAnchor?.title?.let { stringResource(R.string.home_autoplay_anchor, it) }
                                ?: stringResource(R.string.autoplay_description),
                            checked = state.autoplayEnabled,
                            onCheckedChange = { onCommand(PlayerCommand.ToggleAutoplay) },
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        PlayerLyricsTrigger(lyricsOpen, onClick = { lyricsOpen = !lyricsOpen }, modifier = Modifier.weight(1f))
                        PlayerTimerTrigger(state.sleepTimer, onClick = { timerSheetOpen = true }, modifier = Modifier.weight(1f))
                        PlayerQueueTrigger(state.queue.size, onOpenQueue, modifier = Modifier.weight(1f))
                    }
                }
            }
        } else {
            val portraitModifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = 24.dp, vertical = 8.dp)
                .let { if (needsCompactScroll) it.verticalScroll(rememberScrollState()) else it }

            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                Column(
                    modifier = portraitModifier.widthIn(max = 560.dp),
                    verticalArrangement = if (needsCompactScroll) Arrangement.spacedBy(16.dp) else Arrangement.SpaceBetween,
                ) {
                    PlayerHeader(
                        state = state,
                        onClose = onClose,
                        onOpenQueue = onOpenQueue,
                        showHandle = true,
                    )

                    // Adaptive artwork or on-demand lyrics area keeps full player on 1 screen
                    Box(
                        modifier = if (needsCompactScroll) {
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp)
                        } else {
                            Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(vertical = 12.dp)
                        },
                        contentAlignment = Alignment.Center,
                    ) {
                        AnimatedContent(
                            targetState = lyricsOpen,
                            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                            label = "portrait-artwork-lyrics",
                        ) { showLyrics ->
                            if (showLyrics) {
                                LyricsPanel(
                                    track = track,
                                    positionFlow = positionFlow,
                                    isPlaying = state.isPlaying,
                                    onSeekTo = { onCommand(PlayerCommand.SeekTo(it)) },
                                    modifier = if (needsCompactScroll) {
                                        Modifier
                                            .fillMaxWidth()
                                            .height(260.dp)
                                    } else {
                                        Modifier.fillMaxSize()
                                    },
                                )
                            } else {
                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    TrackArtworkCard(
                                        playing = state.isPlaying,
                                        sourceLabel = trackSourceLabel(track.originalUrl),
                                        artworkUrl = track.effectiveArtworkUrl(),
                                        showArtwork = state.showArtwork,
                                        modifier = Modifier
                                            .sizeIn(maxWidth = 280.dp, maxHeight = 280.dp)
                                            .aspectRatio(1f),
                                    )
                                }
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        PlayerTrackInfo(track, favorite = favorite, onToggleFavorite = { onCommand(PlayerCommand.ToggleFavorite(track)) })

                        PlayerSeekRow(
                            positionFlow = positionFlow,
                            fallbackDurationSecs = track.durationSecs,
                            onSeekTo = { onCommand(PlayerCommand.SeekTo(it)) },
                        )

                        PlayerControls(state, onCommand)

                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            AnimatedVisibility(
                                visible = volumeExpanded,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut(),
                            ) {
                                PlayerVolumePanel(state, onCommand)
                            }

                            PlayerUtilityRow(
                                state = state,
                                volumeExpanded = volumeExpanded,
                                lyricsOpen = lyricsOpen,
                                onToggleVolume = { volumeExpanded = !volumeExpanded },
                                onToggleLyrics = { lyricsOpen = !lyricsOpen },
                                onOpenTimer = { timerSheetOpen = true },
                                onToggleAutoplay = { onCommand(PlayerCommand.ToggleAutoplay) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (timerSheetOpen) {
        SleepTimerSheet(
            activePreset = state.sleepTimer,
            onSelect = { preset ->
                onCommand(PlayerCommand.SetSleepTimer(preset))
                timerSheetOpen = false
            },
            onCancelTimer = {
                onCommand(PlayerCommand.CancelSleepTimer)
                timerSheetOpen = false
            },
            onClose = { timerSheetOpen = false },
        )
    }
}

@Composable
private fun sleepTimerLabel(preset: SleepTimerPreset): String = stringResource(
    when (preset) {
        SleepTimerPreset.MINUTES_15 -> R.string.sleep_timer_15
        SleepTimerPreset.MINUTES_30 -> R.string.sleep_timer_30
        SleepTimerPreset.MINUTES_45 -> R.string.sleep_timer_45
        SleepTimerPreset.MINUTES_60 -> R.string.sleep_timer_60
        SleepTimerPreset.END_OF_TRACK -> R.string.sleep_timer_end_track
    },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SleepTimerSheet(
    activePreset: SleepTimerPreset?,
    onSelect: (SleepTimerPreset) -> Unit,
    onCancelTimer: () -> Unit,
    onClose: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onClose,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        scrimColor = Color.Black.copy(alpha = 0.6f),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.sleep_timer_title), style = MaterialTheme.typography.headlineSmall)
                IsleIconButton(onClick = onClose) {
                    Icon(
                        painterResource(R.drawable.ic_close),
                        contentDescription = stringResource(R.string.close),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            SleepTimerPreset.entries.forEach { preset ->
                val selected = activePreset == preset
                Surface(
                    onClick = { onSelect(preset) },
                    shape = MaterialTheme.shapes.medium,
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = sleepTimerLabel(preset),
                            style = MaterialTheme.typography.titleSmall,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        )
                        if (selected) {
                            Icon(
                                painterResource(R.drawable.ic_timer),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
            if (activePreset != null) {
                HorizontalDivider(Modifier.padding(top = 4.dp), color = IsleColors.divider)
                TextButton(
                    onClick = onCancelTimer,
                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                ) {
                    Text(stringResource(R.string.sleep_timer_cancel), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun PlayerHeader(
    state: PlayerState,
    onClose: () -> Unit,
    onOpenQueue: () -> Unit,
    showHandle: Boolean,
) {
    val closeDesc = stringResource(R.string.player_close)
    val queueDesc = stringResource(R.string.player_queue_open)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (showHandle) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f),
                modifier = Modifier
                    .padding(top = 4.dp, bottom = 6.dp)
                    .size(width = 36.dp, height = 4.dp),
            ) {}
        }
        Box(Modifier.fillMaxWidth()) {
            IsleIconButton(
                onClick = onClose,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .size(48.dp),
            ) {
                Icon(
                    painterResource(R.drawable.ic_chevron_down),
                    contentDescription = closeDesc,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = if (state.isPlaying) stringResource(R.string.player_live) else stringResource(R.string.player_paused),
                style = MaterialTheme.typography.labelMedium,
                color = if (state.isPlaying) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center),
            )
            BadgedBox(
                modifier = Modifier.align(Alignment.CenterEnd),
                badge = {
                    if (state.queue.isNotEmpty()) {
                        Badge(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ) {
                            Text("${state.queue.size}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                },
            ) {
                IsleIconButton(onClick = onOpenQueue, modifier = Modifier.size(48.dp)) {
                    Icon(
                        painterResource(R.drawable.ic_queue),
                        contentDescription = queueDesc,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerTrackInfo(track: TrackItem, favorite: Boolean, onToggleFavorite: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.headlineMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onBackground,
            )
            track.artist?.takeIf(String::isNotBlank)?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IsleIconButton(onClick = onToggleFavorite, modifier = Modifier.size(48.dp)) {
            Icon(
                painter = painterResource(if (favorite) R.drawable.ic_favorite else R.drawable.ic_favorite_border),
                contentDescription = stringResource(if (favorite) R.string.favorite_remove else R.string.favorite_add),
                tint = if (favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

@Composable
private fun PlayerSeekRow(
    positionFlow: StateFlow<PlaybackPosition>,
    fallbackDurationSecs: Long?,
    onSeekTo: (Long) -> Unit,
) {
    val position by positionFlow.collectAsStateWithLifecycle()
    val duration = (position.durationSecs ?: fallbackDurationSecs)?.takeIf { it > 0 }
    var dragValue by remember { mutableStateOf<Float?>(null) }
    val seekProgress = dragValue ?: if (duration != null) (position.elapsedSecs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val seekDesc = stringResource(R.string.player_seek)
    val elapsedSecs = if (duration != null) (seekProgress * duration).toLong() else position.elapsedSecs
    val elapsed = formatPlayerTime(elapsedSecs)
    val total = duration?.let(::formatPlayerTime) ?: "--:--"
    Column(Modifier.fillMaxWidth()) {
        IsleSlider(
            value = seekProgress,
            onValueChange = { dragValue = it },
            enabled = duration != null,
            semanticsName = seekDesc,
            stateDescription = "$elapsed / $total",
            onValueChangeFinished = {
                dragValue?.let { v -> if (duration != null) onSeekTo((v * duration).toLong()) }
                dragValue = null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(elapsed, style = IsleTypography.tabularTime, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(total, style = IsleTypography.tabularTime, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun PlayerControls(state: PlayerState, onCommand: (PlayerCommand) -> Unit) {
    val shuffleDesc = stringResource(R.string.player_shuffle)
    val prevDesc = stringResource(R.string.player_previous)
    val nextDesc = stringResource(R.string.player_next)
    val playPauseDesc = stringResource(if (state.isPlaying) R.string.pause else R.string.play)
    val repeatDesc = stringResource(
        when (state.repeatMode) {
            RepeatMode.OFF -> R.string.player_repeat_off
            RepeatMode.ALL -> R.string.player_repeat_all
            RepeatMode.ONE -> R.string.player_repeat_one
        },
    )
    val canShuffle = state.queue.size >= 2
    val haptics = LocalHapticFeedback.current

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IsleIconButton(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCommand(PlayerCommand.ShuffleQueue)
            },
            enabled = canShuffle,
            modifier = Modifier
                .size(48.dp)
                .alpha(if (canShuffle) 1f else 0.35f),
        ) {
            Icon(
                painterResource(R.drawable.ic_shuffle),
                contentDescription = shuffleDesc,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
        IsleIconButton(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCommand(PlayerCommand.Previous)
            },
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                painterResource(R.drawable.ic_skip_previous),
                contentDescription = prevDesc,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(28.dp),
            )
        }
        PlayPauseButton(
            playing = state.isPlaying,
            onClick = { onCommand(PlayerCommand.TogglePlayPause) },
            modifier = Modifier.size(68.dp),
            description = playPauseDesc,
            iconSize = 32.dp,
        )
        IsleIconButton(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCommand(PlayerCommand.Next)
            },
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                painterResource(R.drawable.ic_skip_next),
                contentDescription = nextDesc,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(28.dp),
            )
        }
        IsleIconButton(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCommand(PlayerCommand.CycleRepeatMode)
            },
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                painterResource(if (state.repeatMode == RepeatMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat),
                contentDescription = repeatDesc,
                tint = if (state.repeatMode != RepeatMode.OFF) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun PlayerVolumePanel(state: PlayerState, onCommand: (PlayerCommand) -> Unit) {
    val volumeDesc = stringResource(R.string.volume)
    var draggingVolume by remember { mutableStateOf<Float?>(null) }
    val displayedVolume = (draggingVolume ?: state.volume).coerceIn(0f, 1f)
    val percent = "${(displayedVolume * 100).toInt()}%"
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painterResource(R.drawable.ic_volume_down),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            IsleSlider(
                value = displayedVolume,
                onValueChange = {
                    draggingVolume = it
                    onCommand(PlayerCommand.SetVolume(it, persist = false))
                },
                semanticsName = volumeDesc,
                stateDescription = percent,
                onValueChangeFinished = {
                    val finalVolume = draggingVolume ?: state.volume
                    draggingVolume = null
                    onCommand(PlayerCommand.SetVolume(finalVolume, persist = true))
                },
                modifier = Modifier.weight(1f),
            )
            Text(
                percent,
                style = IsleTypography.tabularTime,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(38.dp),
            )
        }
    }
}

@Composable
private fun PlayerUtilityRow(
    state: PlayerState,
    volumeExpanded: Boolean,
    lyricsOpen: Boolean,
    onToggleVolume: () -> Unit,
    onToggleLyrics: () -> Unit,
    onOpenTimer: () -> Unit,
    onToggleAutoplay: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val volumePercent = "${(state.volume.coerceIn(0f, 1f) * 100).toInt()}%"
    val timerActive = state.sleepTimer != null
    Row(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UtilityActionTile(
            icon = if (state.volume < 0.45f) R.drawable.ic_volume_down else R.drawable.ic_volume_up,
            label = volumePercent,
            contentDescription = stringResource(R.string.player_volume_toggle),
            active = volumeExpanded,
            tabularLabel = true,
            onClick = onToggleVolume,
            modifier = Modifier.weight(1f),
        )
        UtilityActionTile(
            icon = R.drawable.ic_lyrics,
            label = stringResource(R.string.player_utility_lyrics),
            contentDescription = stringResource(R.string.player_lyrics_toggle),
            active = lyricsOpen,
            onClick = onToggleLyrics,
            modifier = Modifier.weight(1f),
        )
        UtilityActionTile(
            icon = R.drawable.ic_timer,
            label = state.sleepTimer?.let { sleepTimerLabel(it) } ?: stringResource(R.string.sleep_timer_chip),
            contentDescription = stringResource(R.string.sleep_timer_title),
            active = timerActive,
            onClick = onOpenTimer,
            modifier = Modifier.weight(1f),
        )
        val autoplayDesc = stringResource(R.string.autoplay)
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = if (state.autoplayEnabled) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 48.dp)
                .clip(RoundedCornerShape(14.dp))
                .toggleable(
                    value = state.autoplayEnabled,
                    role = Role.Switch,
                    onValueChange = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleAutoplay()
                    },
                )
                .semantics { contentDescription = autoplayDesc },
        ) {
            UtilityTileContent(
                icon = R.drawable.ic_autoplay,
                label = stringResource(R.string.player_utility_autoplay),
                active = state.autoplayEnabled,
                tabularLabel = false,
            )
        }
    }
}

@Composable
private fun UtilityActionTile(
    icon: Int,
    label: String,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tabularLabel: Boolean = false,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .semantics { this.contentDescription = contentDescription },
    ) {
        UtilityTileContent(
            icon = icon,
            label = label,
            active = active,
            tabularLabel = tabularLabel,
        )
    }
}

@Composable
private fun UtilityTileContent(
    icon: Int,
    label: String,
    active: Boolean,
    tabularLabel: Boolean,
) {
    val tint = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = if (tabularLabel) IsleTypography.tabularTime.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize) else MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PlayerLyricsTrigger(active: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.defaultMinSize(minHeight = 48.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            Icon(
                painterResource(R.drawable.ic_lyrics),
                contentDescription = stringResource(R.string.player_lyrics_toggle),
                tint = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = stringResource(R.string.player_utility_lyrics),
                style = MaterialTheme.typography.labelMedium,
                color = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PlayerTimerTrigger(activePreset: SleepTimerPreset?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val active = activePreset != null
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.defaultMinSize(minHeight = 48.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            Icon(
                painterResource(R.drawable.ic_timer),
                contentDescription = stringResource(R.string.sleep_timer_title),
                tint = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = activePreset?.let { sleepTimerLabel(it) } ?: stringResource(R.string.sleep_timer_chip),
                style = MaterialTheme.typography.labelMedium,
                color = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PlayerQueueTrigger(queueSize: Int, onOpenQueue: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onOpenQueue,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.defaultMinSize(minHeight = 48.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                painterResource(R.drawable.ic_queue),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Text(
                stringResource(R.string.player_queue_pill, queueSize),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LyricsPanel(
    track: TrackItem,
    positionFlow: StateFlow<PlaybackPosition>,
    isPlaying: Boolean,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val position by positionFlow.collectAsStateWithLifecycle()
    val elapsedMillis = position.elapsedMillis
    val haptics = LocalHapticFeedback.current
    var retryNonce by remember { mutableIntStateOf(0) }
    var result by remember(track.originalUrl, retryNonce) { mutableStateOf<LyricsFetchResult?>(null) }
    var offsetMillis by remember(track.originalUrl) { mutableLongStateOf(LyricsStore.getOffset(track.originalUrl)) }
    var displayPosMillis by remember(track.originalUrl) { mutableLongStateOf(elapsedMillis) }
    var syncExpanded by rememberSaveable(track.originalUrl) { mutableStateOf(false) }

    LaunchedEffect(track.originalUrl, retryNonce) {
        result = null
        result = LyricsStore.repository.fetchLyrics(track)
    }

    LaunchedEffect(track.originalUrl, elapsedMillis, isPlaying) {
        displayPosMillis = elapsedMillis
        if (isPlaying) {
            val anchorWall = SystemClock.elapsedRealtime()
            val anchorPos = elapsedMillis
            while (true) {
                delay(80)
                displayPosMillis = anchorPos + (SystemClock.elapsedRealtime() - anchorWall)
            }
        }
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, IsleColors.subtleBorder),
    ) {
        when (val current = result) {
            null -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.primary)
                        Text(stringResource(R.string.lyrics_loading), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            LyricsFetchResult.NotFound -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(R.string.lyrics_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            LyricsFetchResult.Error -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(R.string.lyrics_error),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        TextButton(onClick = { retryNonce++ }, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) {
                            Text(stringResource(R.string.status_retry))
                        }
                    }
                }
            }
            is LyricsFetchResult.Found -> {
                val versions = remember(current.data) { current.data.allVersions() }
                var versionIndex by remember(track.originalUrl, versions) {
                    mutableIntStateOf(LyricsStore.getVersionIndex(track.originalUrl).coerceIn(0, versions.lastIndex))
                }
                val data = versions[versionIndex]
                when {
                    data.instrumental -> {
                        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                            Text(
                                stringResource(R.string.lyrics_instrumental),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    data.synced.isNotEmpty() -> {
                        val listState = rememberLazyListState()
                        val effectivePosMillis = displayPosMillis + offsetMillis + 200L
                        val activeIndex = remember(data.synced, effectivePosMillis) {
                            data.synced.indexOfLast { it.timeMillis <= effectivePosMillis }
                        }
                        var hasScrolledInitially by remember(track.originalUrl, data) { mutableStateOf(false) }
                        LaunchedEffect(activeIndex) {
                            if (activeIndex >= 0) {
                                val targetIndex = (activeIndex - 2).coerceAtLeast(0)
                                if (!hasScrolledInitially) {
                                    hasScrolledInitially = true
                                    listState.scrollToItem(targetIndex)
                                } else {
                                    listState.animateScrollToItem(targetIndex)
                                }
                            }
                        }
                        Column(Modifier.fillMaxSize()) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp),
                                contentPadding = PaddingValues(vertical = 20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(data.synced, key = { idx, line -> "$idx:${line.timeMillis}" }) { idx, line ->
                                    val active = idx == activeIndex
                                    Text(
                                        text = line.text,
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                        ),
                                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(MaterialTheme.shapes.small)
                                            .combinedClickable(
                                                onClick = {
                                                    val seekTargetSecs = ((line.timeMillis - offsetMillis).coerceAtLeast(0L)) / 1000L
                                                    onSeekTo(seekTargetSecs)
                                                },
                                                onLongClick = {
                                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    val snapped = (line.timeMillis - displayPosMillis).coerceIn(-30_000L, 30_000L)
                                                    offsetMillis = snapped
                                                    LyricsStore.setOffset(track.originalUrl, snapped)
                                                },
                                            )
                                            .padding(vertical = 4.dp, horizontal = 4.dp),
                                    )
                                }
                            }
                            AnimatedVisibility(
                                visible = syncExpanded,
                                enter = expandVertically() + fadeIn(),
                                exit = shrinkVertically() + fadeOut(),
                            ) {
                                Column(Modifier.fillMaxWidth()) {
                                    HorizontalDivider(color = IsleColors.divider)
                                    LyricsSyncBar(
                                        offsetMillis = offsetMillis,
                                        versionIndex = versionIndex,
                                        versionCount = versions.size,
                                        onAdjust = { delta ->
                                            val next = (offsetMillis + delta).coerceIn(-30_000L, 30_000L)
                                            offsetMillis = next
                                            LyricsStore.setOffset(track.originalUrl, next)
                                        },
                                        onReset = {
                                            offsetMillis = 0L
                                            LyricsStore.setOffset(track.originalUrl, 0L)
                                        },
                                        onCycleVersion = {
                                            val nextIndex = (versionIndex + 1) % versions.size
                                            versionIndex = nextIndex
                                            LyricsStore.setVersionIndex(track.originalUrl, nextIndex)
                                            offsetMillis = 0L
                                            LyricsStore.setOffset(track.originalUrl, 0L)
                                        },
                                    )
                                }
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val syncLabel = buildString {
                                    append(stringResource(R.string.lyrics_sync_toggle))
                                    if (offsetMillis != 0L) {
                                        append(" · ")
                                        append(String.format(Locale.ROOT, "%+.1fs", offsetMillis / 1000.0))
                                    } else if (versionIndex > 0 && versions.size > 1) {
                                        append(" · ")
                                        append(stringResource(R.string.lyrics_version_chip, versionIndex + 1, versions.size))
                                    }
                                }
                                val hasSyncCustomization = syncExpanded || offsetMillis != 0L || versionIndex > 0
                                Surface(
                                    onClick = { syncExpanded = !syncExpanded },
                                    shape = CircleShape,
                                    color = if (hasSyncCustomization) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier.defaultMinSize(minHeight = 36.dp),
                                ) {
                                    Text(
                                        text = syncLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (hasSyncCustomization) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                    }
                    !data.plain.isNullOrBlank() -> {
                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 20.dp, vertical = 20.dp),
                        ) {
                            Text(
                                text = data.plain,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LyricsSyncBar(
    offsetMillis: Long,
    versionIndex: Int,
    versionCount: Int,
    onAdjust: (Long) -> Unit,
    onReset: () -> Unit,
    onCycleVersion: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.lyrics_synced_hint),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            val laterDesc = stringResource(R.string.lyrics_offset_later)
            val earlierDesc = stringResource(R.string.lyrics_offset_earlier)
            val switchVersionDesc = stringResource(R.string.lyrics_switch_version)
            Surface(
                onClick = { onAdjust(-500L) },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .defaultMinSize(minHeight = 40.dp)
                    .semantics { contentDescription = laterDesc },
            ) {
                Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = "-0.5s",
                        style = IsleTypography.tabularTime,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (versionCount > 1) {
                    Surface(
                        onClick = onCycleVersion,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 40.dp)
                            .semantics { contentDescription = switchVersionDesc },
                    ) {
                        Box(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(R.string.lyrics_version_chip, versionIndex + 1, versionCount),
                                style = IsleTypography.tabularTime,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
                if (offsetMillis != 0L) {
                    val formatted = String.format(Locale.ROOT, "%+.1fs", offsetMillis / 1000.0)
                    Surface(
                        onClick = onReset,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.defaultMinSize(minHeight = 40.dp),
                    ) {
                        Box(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(R.string.lyrics_offset_reset, formatted),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }
            Surface(
                onClick = { onAdjust(500L) },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .defaultMinSize(minHeight = 40.dp)
                    .semantics { contentDescription = earlierDesc },
            ) {
                Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = "+0.5s",
                        style = IsleTypography.tabularTime,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

internal fun formatPlayerTime(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0)
    return if (safe >= 3600) "%d:%02d:%02d".format(safe / 3600, safe / 60 % 60, safe % 60)
    else "%d:%02d".format(safe / 60, safe % 60)
}
