package io.github.stevenzektyramadhan.isle.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.stevenzektyramadhan.isle.R
import io.github.stevenzektyramadhan.isle.model.PlayerCommand
import io.github.stevenzektyramadhan.isle.model.PlayerState
import io.github.stevenzektyramadhan.isle.model.effectiveArtworkUrl
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(state: PlayerState, onCommand: (PlayerCommand) -> Unit, onClose: () -> Unit) {
    val closeDescription = stringResource(R.string.close)
    val dragHandleDesc = stringResource(R.string.queue_drag_handle)
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.72f).dp
    val haptics = LocalHapticFeedback.current
    val motionAllowed = LocalMotionEnabled.current
    val rowHeightPx = with(LocalDensity.current) { 64.dp.toPx() }
    val currentOnCommand by rememberUpdatedState(onCommand)
    val currentQueueSize by rememberUpdatedState(state.queue.size)

    var confirmClearQueue by rememberSaveable { mutableStateOf(false) }
    var shuffleFeedbackVisible by remember { mutableStateOf(false) }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var draggingIndex by remember { mutableIntStateOf(-1) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(shuffleFeedbackVisible) {
        if (shuffleFeedbackVisible) {
            delay(2_000L)
            shuffleFeedbackVisible = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = onClose,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = IsleColors.textPrimary,
        scrimColor = IsleColors.scrim,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = IsleSpacing.lg)
                .padding(bottom = IsleSpacing.md)
                .heightIn(max = maxHeight),
            verticalArrangement = Arrangement.spacedBy(IsleSpacing.md),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 4.dp)) {
                    Text(
                        stringResource(R.string.queue),
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = IsleColors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        stringResource(R.string.queue_tracks, state.queue.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = IsleColors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val canShuffle = state.queue.size >= 2
                IsleIconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCommand(PlayerCommand.ShuffleQueue)
                        shuffleFeedbackVisible = true
                    },
                    enabled = canShuffle,
                    modifier = Modifier
                        .size(48.dp)
                        .alpha(if (canShuffle) 1f else 0.35f),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_shuffle),
                        contentDescription = stringResource(R.string.queue_shuffle),
                        tint = IsleColors.textSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                IsleTextButton(
                    onClick = { confirmClearQueue = true },
                    enabled = state.queue.isNotEmpty(),
                    contentColor = MaterialTheme.colorScheme.error,
                ) {
                    Text(stringResource(R.string.queue_clear))
                }
                IsleIconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                    Icon(
                        painterResource(R.drawable.ic_close),
                        contentDescription = closeDescription,
                        tint = IsleColors.textSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            AnimatedVisibility(
                visible = shuffleFeedbackVisible,
                enter = if (motionAllowed) fadeIn() else EnterTransition.None,
                exit = if (motionAllowed) fadeOut() else ExitTransition.None,
            ) {
                Surface(
                    shape = CircleShape,
                    color = IsleColors.accentSurface,
                ) {
                    Text(
                        text = stringResource(R.string.feedback_queue_shuffled),
                        style = MaterialTheme.typography.labelMedium,
                        color = IsleColors.onAccentSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }

            state.currentTrack?.let { track ->
                var currentArtLoaded by remember(track.originalUrl, state.showArtwork) { mutableStateOf(false) }
                Surface(
                    onClick = onClose,
                    color = IsleColors.accentSurface,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TrackThumbnail(
                            artworkUrl = track.effectiveArtworkUrl(),
                            showArtwork = state.showArtwork,
                            modifier = Modifier.size(44.dp),
                            cornerRadius = 10.dp,
                            borderColor = IsleColors.miniPlayerBorder,
                            containerColor = IsleColors.miniPlayerThumbBg,
                            onBitmapLoaded = { currentArtLoaded = it },
                        ) {
                            EqualizerBars(playing = state.isPlaying, color = IsleColors.accentInteractive)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                stringResource(R.string.queue_current),
                                style = MaterialTheme.typography.labelSmall,
                                color = IsleColors.accentMuted,
                            )
                            Text(
                                cleanDisplayTitle(track.title),
                                style = MaterialTheme.typography.titleSmall,
                                color = IsleColors.onAccentSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            cleanDisplayArtist(track.artist)?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = IsleColors.onAccentSurfaceMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (currentArtLoaded) {
                            EqualizerBars(playing = state.isPlaying, color = IsleColors.accentInteractive)
                        }
                    }
                }
            }

            Text(
                stringResource(R.string.queue_up_next),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = IsleColors.textSecondary,
            )

            if (state.queue.isEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(stringResource(R.string.queue_empty), style = MaterialTheme.typography.titleMedium, color = IsleColors.textPrimary)
                    Text(
                        stringResource(R.string.queue_empty_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = IsleColors.textSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                val queueKeys = remember(state.queue) {
                    val counts = HashMap<String, Int>(state.queue.size)
                    state.queue.map { track ->
                        val seen = counts[track.originalUrl] ?: 0
                        counts[track.originalUrl] = seen + 1
                        "${track.originalUrl}#$seen"
                    }
                }
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    itemsIndexed(state.queue, key = { index, _ -> queueKeys[index] }) { index, item ->
                        val itemKey = queueKeys[index]
                        val isDragging = draggingKey == itemKey
                        val currentIndex by rememberUpdatedState(index)
                        var menuExpanded by remember { mutableStateOf(false) }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .zIndex(if (isDragging) 1f else 0f)
                                .graphicsLayer { translationY = if (isDragging) dragOffsetY else 0f }
                                .background(
                                    color = if (isDragging) IsleColors.surfaceStrong else Color.Transparent,
                                    shape = RoundedCornerShape(12.dp),
                                )
                                .defaultMinSize(minHeight = 60.dp)
                                .clickable { onCommand(PlayerCommand.PlayQueueItem(index)) }
                                .padding(start = 4.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            TrackThumbnail(
                                artworkUrl = item.effectiveArtworkUrl(),
                                showArtwork = state.showArtwork,
                                modifier = Modifier.size(44.dp),
                                cornerRadius = 10.dp,
                                borderColor = IsleColors.subtleBorder,
                                containerColor = IsleColors.recessed,
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_music_note),
                                    contentDescription = null,
                                    tint = IsleColors.textSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    cleanDisplayTitle(item.title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = IsleColors.textPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                cleanDisplayArtist(item.artist)?.let { artist ->
                                    Text(
                                        artist,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = IsleColors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            item.durationSecs?.let { secs ->
                                Text(
                                    formatPlayerTime(secs),
                                    style = IsleTypography.tabularDuration,
                                    color = IsleColors.textSecondary,
                                )
                            }
                            if (state.queue.size >= 2) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .semantics { contentDescription = dragHandleDesc }
                                        .pointerInput(itemKey, state.queue.size) {
                                            detectVerticalDragGestures(
                                                onDragStart = {
                                                    draggingKey = itemKey
                                                    draggingIndex = currentIndex
                                                    dragOffsetY = 0f
                                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                },
                                                onVerticalDrag = { change, dragAmount ->
                                                    change.consume()
                                                    dragOffsetY += dragAmount
                                                    val maxIdx = (currentQueueSize - 1).coerceAtLeast(0)
                                                    if (draggingIndex in 0..maxIdx) {
                                                        while (dragOffsetY >= rowHeightPx && draggingIndex < maxIdx) {
                                                            val target = draggingIndex + 1
                                                            currentOnCommand(PlayerCommand.MoveQueueItem(draggingIndex, target))
                                                            draggingIndex = target
                                                            dragOffsetY -= rowHeightPx
                                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        }
                                                        while (dragOffsetY <= -rowHeightPx && draggingIndex > 0) {
                                                            val target = draggingIndex - 1
                                                            currentOnCommand(PlayerCommand.MoveQueueItem(draggingIndex, target))
                                                            draggingIndex = target
                                                            dragOffsetY += rowHeightPx
                                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        }
                                                    }
                                                },
                                                onDragEnd = {
                                                    draggingKey = null
                                                    draggingIndex = -1
                                                    dragOffsetY = 0f
                                                },
                                                onDragCancel = {
                                                    draggingKey = null
                                                    draggingIndex = -1
                                                    dragOffsetY = 0f
                                                },
                                            )
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Canvas(Modifier.size(width = 16.dp, height = 10.dp)) {
                                        val stroke = 1.75.dp.toPx()
                                        drawLine(
                                            color = IsleColors.textSecondary,
                                            start = Offset(0f, stroke / 2f),
                                            end = Offset(size.width, stroke / 2f),
                                            strokeWidth = stroke,
                                            cap = StrokeCap.Round,
                                        )
                                        drawLine(
                                            color = IsleColors.textSecondary,
                                            start = Offset(0f, size.height - stroke / 2f),
                                            end = Offset(size.width, size.height - stroke / 2f),
                                            strokeWidth = stroke,
                                            cap = StrokeCap.Round,
                                        )
                                    }
                                }
                            }
                            Box {
                                IsleIconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(48.dp)) {
                                    Icon(
                                        painterResource(R.drawable.ic_more_vert),
                                        contentDescription = stringResource(R.string.queue_item_actions),
                                        tint = IsleColors.textSecondary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false },
                                    containerColor = IsleColors.surfaceStrong,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(0.75.dp, IsleColors.subtleBorder),
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.action_play_now)) },
                                        leadingIcon = { Icon(painterResource(R.drawable.ic_play), null) },
                                        onClick = {
                                            menuExpanded = false
                                            onCommand(PlayerCommand.PlayQueueItem(index))
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.queue_move_up)) },
                                        enabled = index > 0,
                                        leadingIcon = { Icon(painterResource(R.drawable.ic_chevron_up), null) },
                                        onClick = {
                                            menuExpanded = false
                                            onCommand(PlayerCommand.MoveQueueItem(index, index - 1))
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.queue_move_down)) },
                                        enabled = index < state.queue.lastIndex,
                                        leadingIcon = { Icon(painterResource(R.drawable.ic_chevron_down), null) },
                                        onClick = {
                                            menuExpanded = false
                                            onCommand(PlayerCommand.MoveQueueItem(index, index + 1))
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.queue_remove), color = MaterialTheme.colorScheme.error) },
                                        leadingIcon = { Icon(painterResource(R.drawable.ic_close), null, tint = MaterialTheme.colorScheme.error) },
                                        onClick = {
                                            menuExpanded = false
                                            onCommand(PlayerCommand.RemoveQueueItem(index))
                                        },
                                    )
                                }
                            }
                        }
                        if (index < state.queue.lastIndex) {
                            HorizontalDivider(color = IsleColors.divider)
                        }
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = IsleColors.surface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                SwitchRow(
                    title = stringResource(R.string.autoplay),
                    subtitle = state.autoplayAnchor?.title?.let { stringResource(R.string.home_autoplay_anchor, cleanDisplayTitle(it)) }
                        ?: stringResource(R.string.autoplay_description),
                    checked = state.autoplayEnabled,
                    onCheckedChange = { onCommand(PlayerCommand.ToggleAutoplay) },
                )
            }
        }
    }

    if (confirmClearQueue) {
        IsleConfirmDialog(
            title = stringResource(R.string.confirm_clear_queue_title),
            message = stringResource(R.string.confirm_clear_queue_message),
            confirmLabel = stringResource(R.string.queue_clear),
            cancelLabel = stringResource(R.string.confirm_cancel),
            onConfirm = {
                confirmClearQueue = false
                onCommand(PlayerCommand.ClearQueue)
            },
            onDismiss = { confirmClearQueue = false },
        )
    }
}
