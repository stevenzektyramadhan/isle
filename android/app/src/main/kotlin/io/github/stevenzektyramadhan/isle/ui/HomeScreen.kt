package io.github.stevenzektyramadhan.isle.ui

import android.content.ClipboardManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.stevenzektyramadhan.isle.R
import io.github.stevenzektyramadhan.isle.model.PlaybackPosition
import io.github.stevenzektyramadhan.isle.model.PlayerCommand
import io.github.stevenzektyramadhan.isle.model.PlayerState
import io.github.stevenzektyramadhan.isle.model.PlayerStatus
import io.github.stevenzektyramadhan.isle.model.PlayerStatusCode
import io.github.stevenzektyramadhan.isle.model.TrackItem
import io.github.stevenzektyramadhan.isle.model.classifyPlayerStatus
import io.github.stevenzektyramadhan.isle.model.effectiveArtworkUrl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    state: HomeUiState,
    searchState: SearchUiState = SearchUiState(),
    onClearSearch: () -> Unit = {},
    onInputChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onTogglePlayback: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onOpenPlayer: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenQueue: () -> Unit,
    updateNotice: @Composable () -> Unit,
    onDismissStatus: () -> Unit,
    onCommand: (PlayerCommand) -> Unit = {},
    onPlayTrack: (TrackItem) -> Unit = {},
    positionFlow: StateFlow<PlaybackPosition> = remember { MutableStateFlow(PlaybackPosition()) },
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val motionAllowed = LocalMotionEnabled.current
    val searchFocusRequester = remember { FocusRequester() }
    val focusSearchInput = {
        searchFocusRequester.requestFocus()
        keyboardController?.show()
        Unit
    }
    val dismissKeyboard = {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        Unit
    }
    val submitAndHideKeyboard = {
        dismissKeyboard()
        onSubmit()
    }
    val settingsDescription = stringResource(R.string.settings)
    val clearDescription = stringResource(R.string.home_clear)
    val pasteDescription = stringResource(R.string.home_paste)
    val searchDescription = stringResource(R.string.search)
    var focused by rememberSaveable { mutableStateOf(false) }
    var selectedSection by rememberSaveable { mutableStateOf(HomeSection.Session) }
    var confirmClearHistory by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    val showFeedback: (String) -> Unit = { message ->
        snackbarScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    val searchBorder by animateColorAsState(
        targetValue = if (focused) IsleColors.focusBorder else IsleColors.border,
        animationSpec = if (motionAllowed) tween(160) else snap(),
        label = "search-border",
    )

    val activeStatus = (state.status ?: state.statusMessage?.let(::classifyPlayerStatus))
        ?.takeUnless { state.statusDismissed }

    val statusKey = when {
        state.isLoading -> "loading"
        activeStatus != null -> "status:${activeStatus.code}:${activeStatus.message}:${state.statusDetail.orEmpty()}"
        else -> "none"
    }

    Surface(modifier.fillMaxSize(), color = IsleColors.background) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val favorites = state.player.favorites
            val listeningHistory = state.player.listeningHistory
            val currentTrackUrl = state.player.currentTrack?.originalUrl
            val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val searchModeActive = searchState.isSearching ||
                searchState.query.isNotBlank() ||
                searchState.results.isNotEmpty() ||
                searchState.error != null

            LazyColumn(
                Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxSize()
                    .statusBarsPadding()
                    .imePadding(),
                contentPadding = PaddingValues(
                    start = IsleSpacing.lg,
                    end = IsleSpacing.lg,
                    top = IsleSpacing.md,
                    bottom = navBarBottom + if (state.player.currentTrack == null) IsleSpacing.xl else 112.dp,
                ),
                verticalArrangement = Arrangement.Top,
            ) {
                item(key = "top-bar") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = IsleSpacing.lg),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            stringResource(R.string.home_title),
                            style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold),
                            color = IsleColors.textPrimary,
                        )
                        IsleIconButton(onClick = onOpenSettings, modifier = Modifier.size(IsleSpacing.minTouchTarget)) {
                            Icon(
                                painterResource(R.drawable.ic_settings),
                                contentDescription = settingsDescription,
                                tint = IsleColors.textSecondary,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }

                item(key = "update-notice") { updateNotice() }

                item(key = "search-bar") {
                    Column(Modifier.padding(bottom = IsleSpacing.lg), verticalArrangement = Arrangement.spacedBy(IsleSpacing.sm)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(IsleSpacing.sm),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = IsleColors.surface,
                                border = BorderStroke(1.5.dp, searchBorder),
                                modifier = Modifier.weight(1f),
                            ) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = IsleSpacing.md, end = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        painterResource(R.drawable.ic_search),
                                        contentDescription = null,
                                        tint = if (focused) IsleColors.textPrimary else IsleColors.textSecondary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                    BasicTextField(
                                        value = state.input,
                                        onValueChange = onInputChange,
                                        modifier = Modifier
                                            .weight(1f)
                                            .focusRequester(searchFocusRequester)
                                            .padding(horizontal = IsleSpacing.sm, vertical = 14.dp)
                                            .onFocusChanged { focused = it.isFocused },
                                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = IsleColors.textPrimary),
                                        cursorBrush = SolidColor(IsleColors.accentInteractive),
                                        singleLine = true,
                                        readOnly = state.isLoading,
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                        keyboardActions = KeyboardActions(
                                            onSearch = { if (state.input.isNotBlank() && !state.isLoading) submitAndHideKeyboard() },
                                        ),
                                        decorationBox = { inner ->
                                            Box(contentAlignment = Alignment.CenterStart) {
                                                if (state.input.isEmpty()) {
                                                    Text(
                                                        stringResource(R.string.home_search_placeholder),
                                                        color = IsleColors.textSecondary,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                                inner()
                                            }
                                        },
                                    )
                                    if (state.input.isNotEmpty()) {
                                        IsleIconButton(
                                            onClick = {
                                                onInputChange("")
                                                onClearSearch()
                                            },
                                            modifier = Modifier.size(IsleSpacing.minTouchTarget),
                                        ) {
                                            Icon(
                                                painterResource(R.drawable.ic_close),
                                                contentDescription = clearDescription,
                                                tint = IsleColors.textSecondary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    } else if (!state.isLoading) {
                                        IsleIconButton(
                                            onClick = {
                                                val clipboard = context.getSystemService(ClipboardManager::class.java)
                                                val pasted = clipboard?.primaryClip
                                                    ?.takeIf { it.itemCount > 0 }
                                                    ?.getItemAt(0)
                                                    ?.coerceToText(context)
                                                    ?.toString()
                                                    ?.replace(Regex("[\\r\\n]+"), " ")
                                                    ?.trim()
                                                    ?.takeIf { it.isNotEmpty() }
                                                if (pasted != null) onInputChange(pasted)
                                            },
                                            modifier = Modifier.size(IsleSpacing.minTouchTarget),
                                        ) {
                                            Icon(
                                                painterResource(R.drawable.ic_content_paste),
                                                contentDescription = pasteDescription,
                                                tint = IsleColors.textSecondary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                            }
                            val canSubmit = state.input.isNotBlank() && !state.isLoading
                            Surface(
                                onClick = { if (canSubmit) submitAndHideKeyboard() },
                                enabled = canSubmit,
                                modifier = Modifier
                                    .size(IsleSpacing.minTouchTarget)
                                    .semantics { contentDescription = searchDescription },
                                shape = RoundedCornerShape(14.dp),
                                color = if (canSubmit) IsleColors.accentSurface else IsleColors.surfaceStrong,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    if (state.isLoading) {
                                        CircularProgressIndicator(
                                            Modifier.size(18.dp),
                                            color = if (canSubmit) IsleColors.onAccentSurface else IsleColors.accentInteractive,
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Icon(
                                            painterResource(R.drawable.ic_arrow_forward),
                                            contentDescription = null,
                                            tint = if (canSubmit) IsleColors.onAccentSurface else IsleColors.textSecondary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                        }
                        if (!searchModeActive) {
                            Text(
                                stringResource(R.string.home_search_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = IsleColors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        }
                    }
                }

                if (statusKey != "none") {
                    item(key = "status-card") {
                        AnimatedContent(
                            targetState = statusKey,
                            transitionSpec = {
                                if (motionAllowed) {
                                    fadeIn(tween(200)) togetherWith fadeOut(tween(150))
                                } else {
                                    EnterTransition.None togetherWith ExitTransition.None
                                }
                            },
                            label = "home-status-state",
                            modifier = Modifier.padding(bottom = 12.dp),
                        ) { key ->
                            when {
                                key == "loading" -> {
                                    val isSearching = state.statusMessage == "Searching…" && state.input.isNotBlank()
                                    StatusCard(
                                        title = stringResource(if (isSearching) R.string.home_searching_title else R.string.home_loading_title),
                                        message = if (isSearching) {
                                            resources.getString(R.string.home_searching_message, state.input.trim())
                                        } else {
                                            stringResource(R.string.home_loading_message)
                                        },
                                        error = false,
                                        actions = {
                                            androidx.compose.material3.LinearProgressIndicator(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .clip(CircleShape),
                                                color = IsleColors.accentInteractive,
                                                trackColor = IsleColors.sliderInactiveTrack,
                                            )
                                        },
                                    )
                                }

                                key.startsWith("status:") && activeStatus != null -> {
                                    val status = mapStatus(activeStatus)
                                    val isError = status.severity == StatusSeverity.Error
                                    val actionColor = if (isError) MaterialTheme.colorScheme.onErrorContainer else IsleColors.accentMuted
                                    StatusCard(
                                        title = status.title(context),
                                        message = status.message(context),
                                        error = isError,
                                        detail = status.detail ?: state.statusDetail,
                                        actions = {
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                if (StatusAction.Retry in status.actions && (state.player.currentTrack != null || state.input.isNotBlank())) {
                                                    IsleTextButton(
                                                        onClick = {
                                                            if (state.player.currentTrack != null && (state.input.isBlank() || activeStatus.code in setOf(
                                                                    PlayerStatusCode.BACKGROUND_REQUIRED,
                                                                    PlayerStatusCode.PLAYBACK_FAILED,
                                                                    PlayerStatusCode.CONTENT_UNAVAILABLE,
                                                                    PlayerStatusCode.BOT_BLOCKED,
                                                                ))) {
                                                                onDismissStatus()
                                                                onCommand(PlayerCommand.Play)
                                                            } else {
                                                                onSubmit()
                                                            }
                                                        },
                                                        contentColor = actionColor,
                                                    ) {
                                                        Text(stringResource(R.string.status_retry))
                                                    }
                                                }
                                                if (StatusAction.Settings in status.actions) {
                                                    IsleTextButton(onClick = onOpenSettings, contentColor = actionColor) {
                                                        Text(stringResource(R.string.status_settings))
                                                    }
                                                }
                                                IsleTextButton(onClick = onDismissStatus, contentColor = actionColor) {
                                                    Text(stringResource(R.string.status_dismiss))
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                if (searchModeActive) {
                    item(key = "search-header") {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = if (searchState.isSearching) {
                                    stringResource(R.string.search_results_searching)
                                } else {
                                    stringResource(R.string.search_results_title, searchState.query)
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = IsleColors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                            )
                            IsleIconButton(
                                onClick = {
                                    dismissKeyboard()
                                    onClearSearch()
                                },
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_close),
                                    contentDescription = stringResource(R.string.search_results_close),
                                    tint = IsleColors.textSecondary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }

                    when {
                        searchState.isSearching -> {
                            items(5, key = { "search-skel-$it" }) { idx ->
                                SkeletonTrackRow()
                                if (idx < 4) {
                                    HorizontalDivider(color = IsleColors.divider, modifier = Modifier.padding(horizontal = 4.dp))
                                }
                            }
                        }
                        searchState.error != null -> {
                            item(key = "search-error") {
                                val mapped = mapStatus(searchState.error)
                                val isError = mapped.severity == StatusSeverity.Error
                                val actionColor = if (isError) MaterialTheme.colorScheme.onErrorContainer else IsleColors.accentMuted
                                StatusCard(
                                    title = mapped.title(context),
                                    message = mapped.message(context),
                                    error = isError,
                                    actions = {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            IsleTextButton(onClick = submitAndHideKeyboard, contentColor = actionColor) {
                                                Text(stringResource(R.string.status_retry))
                                            }
                                            IsleTextButton(
                                                onClick = {
                                                    dismissKeyboard()
                                                    onClearSearch()
                                                },
                                                contentColor = actionColor,
                                            ) {
                                                Text(stringResource(R.string.status_dismiss))
                                            }
                                        }
                                    },
                                )
                            }
                        }
                        searchState.results.isEmpty() -> {
                            item(key = "search-empty") {
                                LibraryEmptyState(
                                    icon = R.drawable.ic_search,
                                    title = stringResource(R.string.search_results_empty_title, searchState.query),
                                    message = stringResource(R.string.search_results_empty_message),
                                    actionLabel = stringResource(R.string.empty_action_search),
                                    onAction = focusSearchInput,
                                )
                            }
                        }
                        else -> {
                            itemsIndexed(
                                items = searchState.results,
                                key = { idx, track -> "search:${track.originalUrl}#$idx" },
                            ) { index, track ->
                                TrackPickerRow(
                                    track = track,
                                    showArtwork = state.player.showArtwork,
                                    onPlay = {
                                        dismissKeyboard()
                                        onPlayTrack(track)
                                        onClearSearch()
                                    },
                                    onPlayNext = {
                                        dismissKeyboard()
                                        onCommand(PlayerCommand.PlayNext(track))
                                        showFeedback(resources.getString(R.string.feedback_added_next, cleanDisplayTitle(track.title)))
                                    },
                                    onEnqueue = {
                                        dismissKeyboard()
                                        onCommand(PlayerCommand.EnqueueTrack(track))
                                        showFeedback(resources.getString(R.string.feedback_added_queue, cleanDisplayTitle(track.title)))
                                    },
                                )
                                if (index < searchState.results.lastIndex) {
                                    HorizontalDivider(color = IsleColors.divider, modifier = Modifier.padding(horizontal = 4.dp))
                                }
                            }
                        }
                    }
                }

                if (!searchModeActive) {
                    item(key = "section-tabs") {
                        Box(Modifier.padding(bottom = IsleSpacing.lg)) {
                            HomeSectionTabs(
                                selected = selectedSection,
                                favoritesCount = favorites.size,
                                historyCount = listeningHistory.size,
                                onSelect = { selectedSection = it },
                            )
                        }
                    }

                    when (selectedSection) {
                        HomeSection.Session -> item(key = "session-body") {
                            Box(Modifier.padding(bottom = IsleSpacing.md)) {
                                if (state.player.currentTrack != null) {
                                    HomeActiveSession(
                                        state = state.player,
                                        onOpenPlayer = onOpenPlayer,
                                        onOpenQueue = onOpenQueue,
                                        onToggleAutoplay = { onCommand(PlayerCommand.ToggleAutoplay) },
                                        onPlayQueueItem = { index -> onCommand(PlayerCommand.PlayQueueItem(index)) },
                                        onFocusSearch = focusSearchInput,
                                    )
                                } else {
                                    HomeIdleState()
                                }
                            }
                        }

                        HomeSection.Favorites -> {
                            if (favorites.isEmpty()) {
                                item(key = "favorites-empty") {
                                    Box(Modifier.padding(bottom = 12.dp)) {
                                        LibraryEmptyState(
                                            icon = R.drawable.ic_favorite_border,
                                            title = stringResource(R.string.favorites_empty_title),
                                            message = stringResource(R.string.favorites_empty_message),
                                            actionLabel = stringResource(R.string.empty_action_search),
                                            onAction = focusSearchInput,
                                        )
                                    }
                                }
                            } else {
                                item(key = "favorites-header") {
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(bottom = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            stringResource(R.string.favorites_title),
                                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                            color = IsleColors.textPrimary,
                                        )
                                        Surface(
                                            onClick = { onCommand(PlayerCommand.PlayFavorites(0)) },
                                            shape = CircleShape,
                                            color = IsleColors.accentSurface,
                                            modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                                        ) {
                                            Row(
                                                Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Icon(
                                                    painterResource(R.drawable.ic_play),
                                                    contentDescription = null,
                                                    tint = IsleColors.onAccentSurface,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                                Text(
                                                    stringResource(R.string.favorites_play_all),
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = IsleColors.onAccentSurface,
                                                )
                                            }
                                        }
                                    }
                                }
                                itemsIndexed(
                                    items = favorites,
                                    key = { _, track -> "fav:${track.originalUrl}" },
                                ) { index, track ->
                                    val isCurrent = track.originalUrl == currentTrackUrl
                                    val isLast = index == favorites.lastIndex
                                    LibraryTrackItemContainer(
                                        isCurrent = isCurrent,
                                        isLast = isLast,
                                    ) {
                                        LibraryTrackRow(
                                            track = track,
                                            showArtwork = state.player.showArtwork,
                                            isCurrent = isCurrent,
                                            isPlaying = state.player.isPlaying,
                                            removeLabel = stringResource(R.string.favorite_remove),
                                            onPlay = { onCommand(PlayerCommand.PlayFavorites(index)) },
                                            onPlayNext = {
                                                onCommand(PlayerCommand.PlayNext(track))
                                                showFeedback(resources.getString(R.string.feedback_added_next, cleanDisplayTitle(track.title)))
                                            },
                                            onEnqueue = {
                                                onCommand(PlayerCommand.EnqueueTrack(track))
                                                showFeedback(resources.getString(R.string.feedback_added_queue, cleanDisplayTitle(track.title)))
                                            },
                                            onRemove = { onCommand(PlayerCommand.ToggleFavorite(track)) },
                                        )
                                    }
                                }
                            }
                        }

                        HomeSection.History -> {
                            if (listeningHistory.isEmpty()) {
                                item(key = "history-empty") {
                                    Box(Modifier.padding(bottom = 12.dp)) {
                                        LibraryEmptyState(
                                            icon = R.drawable.ic_music_note,
                                            title = stringResource(R.string.history_empty_title),
                                            message = stringResource(R.string.history_empty_message),
                                            actionLabel = stringResource(R.string.empty_action_search),
                                            onAction = focusSearchInput,
                                        )
                                    }
                                }
                            } else {
                                item(key = "history-header") {
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(bottom = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            stringResource(R.string.history_title),
                                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                            color = IsleColors.textPrimary,
                                        )
                                        IsleTextButton(
                                            onClick = { confirmClearHistory = true },
                                            contentColor = IsleColors.textSecondary,
                                        ) {
                                            Text(stringResource(R.string.history_clear))
                                        }
                                    }
                                }
                                itemsIndexed(
                                    items = listeningHistory,
                                    key = { _, track -> "hist:${track.originalUrl}" },
                                ) { index, track ->
                                    val isCurrent = track.originalUrl == currentTrackUrl
                                    val isLast = index == listeningHistory.lastIndex
                                    LibraryTrackItemContainer(
                                        isCurrent = isCurrent,
                                        isLast = isLast,
                                    ) {
                                        LibraryTrackRow(
                                            track = track,
                                            showArtwork = state.player.showArtwork,
                                            isCurrent = isCurrent,
                                            isPlaying = state.player.isPlaying,
                                            onPlay = { onPlayTrack(track) },
                                            onPlayNext = {
                                                onCommand(PlayerCommand.PlayNext(track))
                                                showFeedback(resources.getString(R.string.feedback_added_next, cleanDisplayTitle(track.title)))
                                            },
                                            onEnqueue = {
                                                onCommand(PlayerCommand.EnqueueTrack(track))
                                                showFeedback(resources.getString(R.string.feedback_added_queue, cleanDisplayTitle(track.title)))
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = 640.dp)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = if (state.player.currentTrack != null) 100.dp else 16.dp),
            ) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = IsleColors.surfaceStrong,
                    contentColor = IsleColors.textPrimary,
                    shape = RoundedCornerShape(14.dp),
                )
            }

            if (state.player.currentTrack != null) {
                MiniPlayer(
                    state = state.player,
                    positionFlow = positionFlow,
                    onTogglePlayback = onTogglePlayback,
                    onNext = onNext,
                    onPrevious = onPrevious,
                    onOpenPlayer = onOpenPlayer,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .widthIn(max = 640.dp),
                )
            }
        }
    }

    if (confirmClearHistory) {
        IsleConfirmDialog(
            title = stringResource(R.string.confirm_clear_history_title),
            message = stringResource(R.string.confirm_clear_history_message),
            confirmLabel = stringResource(R.string.history_clear),
            cancelLabel = stringResource(R.string.confirm_cancel),
            onConfirm = {
                confirmClearHistory = false
                onCommand(PlayerCommand.ClearListeningHistory)
            },
            onDismiss = { confirmClearHistory = false },
        )
    }
}

@Composable
private fun LibraryTrackItemContainer(
    isCurrent: Boolean,
    isLast: Boolean,
    content: @Composable () -> Unit,
) {
    if (isCurrent) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = IsleColors.accentSurface,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = if (isLast) 12.dp else 4.dp),
        ) {
            content()
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            content()
            if (!isLast) {
                HorizontalDivider(
                    color = IsleColors.divider,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            } else {
                Box(Modifier.height(12.dp))
            }
        }
    }
}

private enum class HomeSection { Session, Favorites, History }

@Composable
private fun HomeSectionTabs(
    selected: HomeSection,
    favoritesCount: Int,
    historyCount: Int,
    onSelect: (HomeSection) -> Unit,
) {
    val motionAllowed = LocalMotionEnabled.current
    val tabs = listOf(
        Triple(HomeSection.Session, stringResource(R.string.home_tab_session), 0),
        Triple(HomeSection.Favorites, stringResource(R.string.home_tab_favorites), favoritesCount),
        Triple(HomeSection.History, stringResource(R.string.home_tab_history), historyCount),
    )
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = IsleColors.recessed,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(4.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEach { (section, label, count) ->
                val active = selected == section
                val containerColor by animateColorAsState(
                    targetValue = if (active) IsleColors.accentSurface else Color.Transparent,
                    animationSpec = if (motionAllowed) tween(160) else snap(),
                    label = "home-tab-bg",
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = containerColor,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = IsleSpacing.minTouchTarget)
                        .clip(RoundedCornerShape(10.dp))
                        .selectable(
                            selected = active,
                            role = Role.Tab,
                            onClick = { onSelect(section) },
                        ),
                ) {
                    Row(
                        Modifier.padding(horizontal = 6.dp, vertical = IsleSpacing.md),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold,
                            ),
                            color = if (active) IsleColors.onAccentSurface else IsleColors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (count > 0) {
                            Surface(
                                shape = CircleShape,
                                color = if (active) IsleColors.tabBadgeActiveBg else IsleColors.tabBadgeBg,
                            ) {
                                Text(
                                    text = "$count",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (active) IsleColors.onAccentSurface else IsleColors.textSecondary,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryEmptyState(
    icon: Int,
    title: String,
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 24.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                tint = IsleColors.textPrimary,
                modifier = Modifier.size(22.dp),
            )
            Text(title, style = MaterialTheme.typography.titleMedium, color = IsleColors.textPrimary)
        }
        Text(message, style = MaterialTheme.typography.bodyMedium, color = IsleColors.textSecondary)
        if (actionLabel != null && onAction != null) {
            IsleTextButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
private fun TrackPickerRow(
    track: TrackItem,
    showArtwork: Boolean,
    onPlay: () -> Unit,
    onPlayNext: () -> Unit,
    onEnqueue: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 60.dp)
            .clickable(onClick = onPlay)
            .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TrackThumbnail(
            artworkUrl = track.effectiveArtworkUrl(),
            showArtwork = showArtwork,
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
                cleanDisplayTitle(track.title),
                style = MaterialTheme.typography.titleSmall,
                color = IsleColors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            cleanDisplayArtist(track.artist)?.let { artist ->
                Text(
                    artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = IsleColors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        track.durationSecs?.let { secs ->
            Text(
                formatPlayerTime(secs),
                style = IsleTypography.tabularDuration,
                color = IsleColors.textSecondary,
            )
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
                    onClick = { menuExpanded = false; onPlay() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_play_next)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_playlist_play), null) },
                    onClick = { menuExpanded = false; onPlayNext() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_add_to_queue)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_queue_add), null) },
                    onClick = { menuExpanded = false; onEnqueue() },
                )
            }
        }
    }
}

@Composable
private fun LibraryTrackRow(
    track: TrackItem,
    showArtwork: Boolean = true,
    isCurrent: Boolean = false,
    isPlaying: Boolean = false,
    removeLabel: String? = null,
    onPlay: () -> Unit,
    onPlayNext: () -> Unit = {},
    onEnqueue: () -> Unit = {},
    onRemove: (() -> Unit)? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var artworkLoaded by remember(track.originalUrl, showArtwork) { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 60.dp)
            .clickable(onClick = onPlay)
            .padding(start = if (isCurrent) 12.dp else 4.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TrackThumbnail(
            artworkUrl = track.effectiveArtworkUrl(),
            showArtwork = showArtwork,
            modifier = Modifier.size(44.dp),
            cornerRadius = 10.dp,
            borderColor = IsleColors.subtleBorder,
            containerColor = IsleColors.recessed,
            onBitmapLoaded = { artworkLoaded = it },
        ) {
            if (isCurrent) {
                EqualizerBars(playing = isPlaying, color = IsleColors.accentInteractive)
            } else {
                Icon(
                    painterResource(R.drawable.ic_music_note),
                    contentDescription = null,
                    tint = IsleColors.textSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                cleanDisplayTitle(track.title),
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold,
                ),
                color = if (isCurrent) IsleColors.onAccentSurface else IsleColors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            cleanDisplayArtist(track.artist)?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isCurrent) IsleColors.onAccentSurfaceMuted else IsleColors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (isCurrent && artworkLoaded) {
            EqualizerBars(playing = isPlaying, color = IsleColors.accentInteractive)
        }
        Box {
            IsleIconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(48.dp)) {
                Icon(
                    painterResource(R.drawable.ic_more_vert),
                    contentDescription = stringResource(R.string.queue_item_actions),
                    tint = if (isCurrent) IsleColors.onAccentSurfaceMuted else IsleColors.textSecondary,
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
                    onClick = { menuExpanded = false; onPlay() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_play_next)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_playlist_play), null) },
                    onClick = { menuExpanded = false; onPlayNext() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_add_to_queue)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_queue_add), null) },
                    onClick = { menuExpanded = false; onEnqueue() },
                )
                if (onRemove != null && removeLabel != null) {
                    DropdownMenuItem(
                        text = { Text(removeLabel, color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_close), null, tint = MaterialTheme.colorScheme.error) },
                        onClick = { menuExpanded = false; onRemove() },
                    )
                }
            }
        }
    }
}

data class HomeUiState(
    val input: String = "",
    val isLoading: Boolean = false,
    val statusMessage: String? = null,
    val status: PlayerStatus? = null,
    val statusDismissed: Boolean = false,
    val player: PlayerState = PlayerState(),
    val statusDetail: String? = null,
)

@Composable
private fun HomeIdleState() {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 28.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                painterResource(R.drawable.ic_music_note),
                contentDescription = null,
                tint = IsleColors.textPrimary,
                modifier = Modifier.size(24.dp),
            )
            Text(
                stringResource(R.string.home_idle_title),
                style = MaterialTheme.typography.headlineMedium,
                color = IsleColors.textPrimary,
            )
        }
        Text(
            stringResource(R.string.home_idle_message),
            style = MaterialTheme.typography.bodyMedium,
            color = IsleColors.textSecondary,
        )
    }
}

@Composable
private fun HomeActiveSession(
    state: PlayerState,
    onOpenPlayer: () -> Unit,
    onOpenQueue: () -> Unit,
    onToggleAutoplay: () -> Unit,
    onPlayQueueItem: (Int) -> Unit,
    onFocusSearch: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(IsleSpacing.lg)) {
        state.currentTrack?.let { currentTrack ->
            Surface(
                onClick = onOpenPlayer,
                shape = RoundedCornerShape(16.dp),
                color = IsleColors.surface,
                border = BorderStroke(0.75.dp, IsleColors.subtleBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    Modifier.padding(IsleSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(IsleSpacing.md),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(IsleSpacing.sm),
                        ) {
                            EqualizerBars(
                                playing = state.isPlaying,
                                color = if (state.isPlaying) IsleColors.accentInteractive else IsleColors.textSecondary,
                            )
                            Text(
                                text = stringResource(if (state.isPlaying) R.string.player_live else R.string.player_paused),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (state.isPlaying) IsleColors.accentMuted else IsleColors.textSecondary,
                            )
                        }
                        currentTrack.durationSecs?.let { secs ->
                            Text(
                                text = formatPlayerTime(secs),
                                style = IsleTypography.tabularDuration,
                                color = IsleColors.textSecondary,
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(IsleSpacing.md),
                    ) {
                        TrackThumbnail(
                            artworkUrl = currentTrack.effectiveArtworkUrl(),
                            showArtwork = state.showArtwork,
                            modifier = Modifier.size(56.dp),
                            cornerRadius = 12.dp,
                            borderColor = IsleColors.subtleBorder,
                            containerColor = IsleColors.recessed,
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_music_note),
                                contentDescription = null,
                                tint = IsleColors.textSecondary,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = cleanDisplayTitle(currentTrack.title),
                                style = MaterialTheme.typography.titleSmall,
                                color = IsleColors.textPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            cleanDisplayArtist(currentTrack.artist)?.let { artist ->
                                Text(
                                    text = artist,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = IsleColors.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(IsleSpacing.sm)) {
            Surface(
                onClick = onToggleAutoplay,
                shape = CircleShape,
                color = if (state.autoplayEnabled) IsleColors.accentSurface else IsleColors.surface,
                modifier = Modifier.defaultMinSize(minHeight = IsleSpacing.minTouchTarget),
            ) {
                Row(
                    Modifier.padding(horizontal = IsleSpacing.lg, vertical = IsleSpacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(IsleSpacing.sm),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_autoplay),
                        contentDescription = null,
                        tint = if (state.autoplayEnabled) IsleColors.accentMuted else IsleColors.textSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        stringResource(
                            if (state.autoplayEnabled) R.string.home_autoplay_status_on else R.string.home_autoplay_status_off,
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (state.autoplayEnabled) IsleColors.onAccentSurface else IsleColors.textSecondary,
                        maxLines = 1,
                    )
                }
            }
            if (state.autoplayEnabled && state.autoplayAnchor != null) {
                Text(
                    text = stringResource(R.string.home_autoplay_source, cleanDisplayTitle(state.autoplayAnchor.title)),
                    style = MaterialTheme.typography.bodySmall,
                    color = IsleColors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }

        if (state.queue.isNotEmpty()) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(IsleSpacing.sm)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = IsleSpacing.minTouchTarget)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        stringResource(R.string.home_up_next, state.queue.size),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = IsleColors.textPrimary,
                    )
                    if (state.queue.size > 3) {
                        IsleTextButton(onClick = onOpenQueue) {
                            Text(stringResource(R.string.home_view_queue))
                        }
                    }
                }

                Column(Modifier.fillMaxWidth()) {
                    val preview = state.queue.take(3)
                    preview.forEachIndexed { index, item ->
                        TrackRow(
                            index = index + 1,
                            title = item.title,
                            artist = item.artist,
                            duration = item.durationSecs?.let(::formatPlayerTime) ?: "--:--",
                            artworkUrl = item.effectiveArtworkUrl(),
                            showArtwork = state.showArtwork,
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable { onPlayQueueItem(index) },
                        )
                        if (index < preview.lastIndex) {
                            HorizontalDivider(color = IsleColors.divider, modifier = Modifier.padding(horizontal = 4.dp))
                        }
                    }
                }

                if (state.queue.size > 1 && state.queue.all { it.durationSecs != null }) {
                    Text(
                        stringResource(
                            R.string.home_queue_duration,
                            formatPlayerTime(state.queue.sumOf { it.durationSecs ?: 0L }),
                        ),
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        style = IsleTypography.tabularDuration,
                        color = IsleColors.textSecondary,
                    )
                }

                if (state.queue.size <= 2) {
                    Surface(
                        onClick = onFocusSearch,
                        shape = RoundedCornerShape(12.dp),
                        color = IsleColors.recessed,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = IsleSpacing.minTouchTarget),
                    ) {
                        Row(
                            Modifier.padding(horizontal = IsleSpacing.md, vertical = IsleSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(IsleSpacing.sm),
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_link),
                                contentDescription = null,
                                tint = IsleColors.accentMuted,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = stringResource(R.string.home_session_no_queue),
                                style = MaterialTheme.typography.bodySmall,
                                color = IsleColors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        } else {
            Surface(
                onClick = onFocusSearch,
                shape = RoundedCornerShape(16.dp),
                color = IsleColors.recessed,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = IsleSpacing.minTouchTarget),
            ) {
                Row(
                    Modifier.padding(IsleSpacing.lg),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(IsleSpacing.md),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_link),
                        contentDescription = null,
                        tint = IsleColors.accentMuted,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.home_session_no_queue),
                        style = MaterialTheme.typography.bodyMedium,
                        color = IsleColors.textSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniPlayer(
    state: PlayerState,
    positionFlow: StateFlow<PlaybackPosition>,
    onTogglePlayback: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val nextDescription = stringResource(R.string.home_next_track)
    val track = state.currentTrack ?: return
    val motionAllowed = LocalMotionEnabled.current
    val density = LocalDensity.current
    val swipeThresholdPx = with(density) { 64.dp.toPx() }
    val offsetX = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val currentOnNext by rememberUpdatedState(onNext)
    val currentOnPrevious by rememberUpdatedState(onPrevious)

    val scrimBrush = Brush.verticalGradient(
        colors = listOf(
            Color.Transparent,
            IsleColors.background.copy(alpha = 0.94f),
            IsleColors.background,
        ),
    )

    Box(
        modifier
            .fillMaxWidth()
            .background(scrimBrush)
            .navigationBarsPadding()
            .padding(horizontal = IsleSpacing.md, vertical = IsleSpacing.sm),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { translationX = offsetX.value }
                .pointerInput(motionAllowed) {
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { _, dragAmount ->
                            scope.launch {
                                val nextOffset = (offsetX.value + dragAmount).coerceIn(-swipeThresholdPx * 1.4f, swipeThresholdPx * 1.4f)
                                offsetX.snapTo(nextOffset)
                            }
                        },
                        onDragEnd = {
                            scope.launch {
                                when {
                                    offsetX.value <= -swipeThresholdPx -> {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        currentOnNext()
                                    }
                                    offsetX.value >= swipeThresholdPx -> {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        currentOnPrevious()
                                    }
                                }
                                if (motionAllowed) {
                                    offsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                                } else {
                                    offsetX.snapTo(0f)
                                }
                            }
                        },
                        onDragCancel = {
                            scope.launch {
                                if (motionAllowed) {
                                    offsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                                } else {
                                    offsetX.snapTo(0f)
                                }
                            }
                        },
                    )
                },
            shape = RoundedCornerShape(18.dp),
            color = IsleColors.miniPlayerBg,
            border = BorderStroke(0.75.dp, IsleColors.miniPlayerBorder),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 68.dp)
                        .clickable(onClick = onOpenPlayer)
                        .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TrackThumbnail(
                        artworkUrl = track.effectiveArtworkUrl(),
                        showArtwork = state.showArtwork,
                        modifier = Modifier.size(44.dp),
                        cornerRadius = 12.dp,
                        borderColor = IsleColors.miniPlayerBorder,
                        containerColor = IsleColors.miniPlayerThumbBg,
                    ) {
                        if (state.isPlaying) {
                            EqualizerBars(playing = true, color = IsleColors.accentInteractive)
                        } else {
                            Icon(
                                painterResource(R.drawable.ic_music_note),
                                contentDescription = null,
                                tint = IsleColors.textSecondary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            cleanDisplayTitle(track.title),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleSmall,
                            color = IsleColors.textPrimary,
                        )
                        Text(
                            cleanDisplayArtist(track.artist) ?: trackSourceLabel(track.originalUrl).orEmpty(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = IsleColors.textSecondary,
                        )
                    }

                    PlayPauseButton(
                        playing = state.isPlaying,
                        onClick = onTogglePlayback,
                        modifier = Modifier.size(IsleSpacing.minTouchTarget),
                        description = stringResource(if (state.isPlaying) R.string.pause else R.string.play),
                        iconSize = 22.dp,
                        containerColor = IsleColors.accent,
                        contentColor = IsleColors.onAccent,
                        shape = CircleShape,
                    )
                    IsleIconButton(onClick = onNext, modifier = Modifier.size(IsleSpacing.minTouchTarget)) {
                        Icon(
                            painterResource(R.drawable.ic_skip_next),
                            contentDescription = nextDescription,
                            tint = IsleColors.textPrimary,
                        )
                    }
                }

                MiniPlayerProgressBar(positionFlow = positionFlow, fallbackDurationSecs = track.durationSecs)
            }
        }
    }
}

@Composable
private fun MiniPlayerProgressBar(
    positionFlow: StateFlow<PlaybackPosition>,
    fallbackDurationSecs: Long?,
) {
    val position by positionFlow.collectAsStateWithLifecycle()
    val duration = (position.durationSecs ?: fallbackDurationSecs)?.takeIf { it > 0 } ?: return
    val progress = (position.elapsedSecs.toFloat() / duration).coerceIn(0f, 1f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(2.dp)
            .background(IsleColors.miniPlayerTrackBg),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(progress)
                .fillMaxHeight()
                .background(IsleColors.accentInteractive),
        )
    }
}
