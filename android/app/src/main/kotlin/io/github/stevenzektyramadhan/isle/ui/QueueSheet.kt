package io.github.stevenzektyramadhan.isle.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stevenzektyramadhan.isle.R
import io.github.stevenzektyramadhan.isle.model.PlayerCommand
import io.github.stevenzektyramadhan.isle.model.PlayerState
import io.github.stevenzektyramadhan.isle.model.effectiveArtworkUrl

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(state: PlayerState, onCommand: (PlayerCommand) -> Unit, onClose: () -> Unit) {
    val closeDescription = stringResource(R.string.close)
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.70f).dp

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
                .padding(bottom = 12.dp)
                .heightIn(max = maxHeight),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.queue), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        stringResource(R.string.queue_tracks, state.queue.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val canShuffle = state.queue.size >= 2
                IsleIconButton(
                    onClick = { onCommand(PlayerCommand.ShuffleQueue) },
                    enabled = canShuffle,
                    modifier = Modifier
                        .size(48.dp)
                        .alpha(if (canShuffle) 1f else 0.35f),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_shuffle),
                        contentDescription = stringResource(R.string.queue_shuffle),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
                TextButton(
                    onClick = { onCommand(PlayerCommand.ClearQueue) },
                    enabled = state.queue.isNotEmpty(),
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                ) {
                    Text(
                        stringResource(R.string.queue_clear),
                        color = if (state.queue.isNotEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    )
                }
                IsleIconButton(onClick = onClose) {
                    Icon(
                        painterResource(R.drawable.ic_close),
                        contentDescription = closeDescription,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            state.currentTrack?.let { track ->
                Surface(
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                    shape = MaterialTheme.shapes.medium,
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
                            modifier = Modifier.size(40.dp),
                            cornerRadius = 10.dp,
                        ) {
                            EqualizerBars(playing = state.isPlaying)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                stringResource(R.string.queue_current),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                track.title,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            track.artist?.takeIf(String::isNotBlank)?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (state.showArtwork && !track.effectiveArtworkUrl().isNullOrBlank()) {
                            EqualizerBars(playing = state.isPlaying)
                        }
                    }
                }
            }

            Text(
                stringResource(R.string.queue_up_next),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (state.queue.isEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(stringResource(R.string.queue_empty), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.queue_empty_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                        var menuExpanded by remember { mutableStateOf(false) }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 60.dp)
                                .clickable { onCommand(PlayerCommand.PlayQueueItem(index)) }
                                .padding(start = 4.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            TrackThumbnail(
                                artworkUrl = item.effectiveArtworkUrl(),
                                showArtwork = state.showArtwork,
                                modifier = Modifier.size(40.dp),
                                cornerRadius = 10.dp,
                            ) {
                                Text(
                                    text = "${index + 1}",
                                    style = IsleTypography.tabularDuration,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    item.title,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val sub = listOfNotNull(
                                    item.artist?.takeIf(String::isNotBlank),
                                    item.durationSecs?.let(::formatPlayerTime),
                                ).joinToString(" · ")
                                if (sub.isNotEmpty()) {
                                    Text(
                                        sub,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Box {
                                IsleIconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(48.dp)) {
                                    Icon(
                                        painterResource(R.drawable.ic_more_vert),
                                        contentDescription = stringResource(R.string.queue_item_actions),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false },
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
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

            HorizontalDivider(color = IsleColors.divider)

            SwitchRow(
                title = stringResource(R.string.autoplay),
                subtitle = state.autoplayAnchor?.title?.let { stringResource(R.string.home_autoplay_anchor, it) }
                    ?: stringResource(R.string.autoplay_description),
                checked = state.autoplayEnabled,
                onCheckedChange = { onCommand(PlayerCommand.ToggleAutoplay) },
            )
        }
    }
}
