package io.github.stevenzektyramadhan.isle.ui

import android.content.ClipboardManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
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
    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    val showFeedback: (String) -> Unit = { message ->
        snackbarScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    val searchBorder by animateColorAsState(
        targetValue = if (focused) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f) else Color.Transparent,
        animationSpec = tween(180),
        label = "search-border",
    )

    val activeStatus = (state.status ?: state.statusMessage?.let(::classifyPlayerStatus))
        ?.takeUnless { state.statusDismissed }

    val statusKey = when {
        state.isLoading -> "loading"
        activeStatus != null -> "status:${activeStatus.code}:${activeStatus.message}:${state.statusDetail.orEmpty()}"
        else -> "none"
    }

    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            val favorites = state.player.favorites
            val listeningHistory = state.player.listeningHistory
            LazyColumn(
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .imePadding(),
                contentPadding = PaddingValues(
                    start = 20.dp,
                    end = 20.dp,
                    top = 12.dp,
                    bottom = if (state.player.currentTrack == null) 28.dp else 116.dp,
                ),
                verticalArrangement = Arrangement.Top,
            ) {
                item(key = "top-bar") {
                    // Editorial Top Bar
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            stringResource(R.string.home_title),
                            style = MaterialTheme.typography.headlineLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        IsleIconButton(onClick = onOpenSettings, modifier = Modifier.size(48.dp)) {
                            Icon(
                                painterResource(R.drawable.ic_settings),
                                contentDescription = settingsDescription,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                item(key = "update-notice") { updateNotice() }

                item(key = "search-bar") {
                    // Recessed Search / Link Input
                    Column(Modifier.padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = IsleColors.recessed,
                            border = BorderStroke(1.dp, searchBorder),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_search),
                                    contentDescription = null,
                                    tint = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                                BasicTextField(
                                    value = state.input,
                                    onValueChange = onInputChange,
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(horizontal = 12.dp, vertical = 14.dp)
                                        .onFocusChanged { focused = it.isFocused },
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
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
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                                        modifier = Modifier.size(48.dp),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_close),
                                            contentDescription = clearDescription,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp),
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
                                        modifier = Modifier.size(48.dp),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_content_paste),
                                            contentDescription = pasteDescription,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                                val canSubmit = state.input.isNotBlank() && !state.isLoading
                                Surface(
                                    onClick = { if (canSubmit) submitAndHideKeyboard() },
                                    enabled = canSubmit,
                                    modifier = Modifier
                                        .size(44.dp)
                                        .semantics { contentDescription = searchDescription },
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (canSubmit) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        if (state.isLoading) {
                                            CircularProgressIndicator(
                                                Modifier.size(18.dp),
                                                color = MaterialTheme.colorScheme.primary,
                                                strokeWidth = 2.dp,
                                            )
                                        } else {
                                            Icon(
                                                painterResource(R.drawable.ic_arrow_forward),
                                                contentDescription = null,
                                                tint = if (canSubmit) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(20.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        val searchModeActive = searchState.isSearching || searchState.results.isNotEmpty() || searchState.error != null
                        if (!searchModeActive) {
                            Text(
                                stringResource(R.string.home_search_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        }
                    }
                }

                val searchModeActive = searchState.isSearching || searchState.results.isNotEmpty() || searchState.error != null
                if (searchModeActive) {
                    item(key = "search-results") {
                        Box(Modifier.padding(bottom = 12.dp)) {
                            SearchResultsSection(
                                searchState = searchState,
                                showArtwork = state.player.showArtwork,
                                onPlayTrack = { track ->
                                    dismissKeyboard()
                                    onPlayTrack(track)
                                    onClearSearch()
                                },
                                onPlayNext = { track ->
                                    dismissKeyboard()
                                    onCommand(PlayerCommand.PlayNext(track))
                                    showFeedback(resources.getString(R.string.feedback_added_next, track.title))
                                },
                                onEnqueue = { track ->
                                    dismissKeyboard()
                                    onCommand(PlayerCommand.EnqueueTrack(track))
                                    showFeedback(resources.getString(R.string.feedback_added_queue, track.title))
                                },
                                onRetry = submitAndHideKeyboard,
                                onClose = {
                                    dismissKeyboard()
                                    onClearSearch()
                                },
                            )
                        }
                    }
                }

                if (statusKey != "none") {
                    item(key = "status-card") {
                        AnimatedContent(
                            targetState = statusKey,
                            transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(150)) },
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
                                            LinearProgressIndicator(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .clip(CircleShape),
                                                color = MaterialTheme.colorScheme.primary,
                                                trackColor = IsleColors.sliderInactiveTrack,
                                            )
                                        },
                                    )
                                }

                                key.startsWith("status:") && activeStatus != null -> {
                                    val status = mapStatus(activeStatus)
                                    StatusCard(
                                        title = status.title(context),
                                        message = status.message(context),
                                        error = status.severity == StatusSeverity.Error,
                                        detail = status.detail ?: state.statusDetail,
                                        actions = {
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                if (StatusAction.Retry in status.actions && (state.player.currentTrack != null || state.input.isNotBlank())) {
                                                    TextButton(
                                                        onClick = {
                                                            if (state.player.currentTrack != null && (state.input.isBlank() || activeStatus.code == PlayerStatusCode.BACKGROUND_REQUIRED || activeStatus.code == PlayerStatusCode.PLAYBACK_FAILED)) {
                                                                onDismissStatus()
                                                                onCommand(PlayerCommand.Play)
                                                            } else {
                                                                onSubmit()
                                                            }
                                                        },
                                                        modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                                                    ) {
                                                        Text(stringResource(R.string.status_retry))
                                                    }
                                                }
                                                if (StatusAction.Settings in status.actions) {
                                                    TextButton(onClick = onOpenSettings, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) {
                                                        Text(stringResource(R.string.status_settings))
                                                    }
                                                }
                                                TextButton(onClick = onDismissStatus, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) {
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

                if (!searchModeActive) {
                    item(key = "section-tabs") {
                        Box(Modifier.padding(bottom = 12.dp)) {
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
                            Box(Modifier.padding(bottom = 12.dp)) {
                                if (state.player.currentTrack != null) {
                                    HomeActiveSession(
                                        state = state.player,
                                        onOpenPlayer = onOpenPlayer,
                                        onOpenQueue = onOpenQueue,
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
                                        )
                                    }
                                }
                            } else {
                                item(key = "favorites-header") {
                                    Row(
                                        Modifier.fillMaxWidth().padding(bottom = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(stringResource(R.string.favorites_title), style = MaterialTheme.typography.titleLarge)
                                        TextButton(onClick = { onCommand(PlayerCommand.PlayFavorites(0)) }, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) {
                                            Text(stringResource(R.string.favorites_play_all))
                                        }
                                    }
                                }
                                itemsIndexed(
                                    items = favorites,
                                    key = { _, track -> "fav:${track.originalUrl}" },
                                ) { index, track ->
                                    val isFirst = index == 0
                                    val isLast = index == favorites.lastIndex
                                    val shape = groupedCardRowShape(isFirst, isLast)
                                    Surface(
                                        shape = shape,
                                        color = MaterialTheme.colorScheme.surfaceContainer,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .then(if (isLast) Modifier.padding(bottom = 12.dp) else Modifier),
                                    ) {
                                        Column(
                                            Modifier.padding(
                                                top = if (isFirst) 4.dp else 0.dp,
                                                bottom = if (isLast) 4.dp else 0.dp,
                                            ),
                                        ) {
                                            LibraryTrackRow(
                                                track = track,
                                                showArtwork = state.player.showArtwork,
                                                removeLabel = stringResource(R.string.favorite_remove),
                                                onPlay = { onCommand(PlayerCommand.PlayFavorites(index)) },
                                                onPlayNext = {
                                                    onCommand(PlayerCommand.PlayNext(track))
                                                    showFeedback(resources.getString(R.string.feedback_added_next, track.title))
                                                },
                                                onEnqueue = {
                                                    onCommand(PlayerCommand.EnqueueTrack(track))
                                                    showFeedback(resources.getString(R.string.feedback_added_queue, track.title))
                                                },
                                                onRemove = { onCommand(PlayerCommand.ToggleFavorite(track)) },
                                            )
                                            if (!isLast) {
                                                HorizontalDivider(
                                                    color = IsleColors.divider,
                                                    modifier = Modifier.padding(horizontal = 12.dp),
                                                )
                                            }
                                        }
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
                                        )
                                    }
                                }
                            } else {
                                item(key = "history-header") {
                                    Row(
                                        Modifier.fillMaxWidth().padding(bottom = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(stringResource(R.string.history_title), style = MaterialTheme.typography.titleLarge)
                                        TextButton(onClick = { onCommand(PlayerCommand.ClearListeningHistory) }, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) {
                                            Text(stringResource(R.string.history_clear))
                                        }
                                    }
                                }
                                itemsIndexed(
                                    items = listeningHistory,
                                    key = { _, track -> "hist:${track.originalUrl}" },
                                ) { index, track ->
                                    val isFirst = index == 0
                                    val isLast = index == listeningHistory.lastIndex
                                    val shape = groupedCardRowShape(isFirst, isLast)
                                    Surface(
                                        shape = shape,
                                        color = MaterialTheme.colorScheme.surfaceContainer,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .then(if (isLast) Modifier.padding(bottom = 12.dp) else Modifier),
                                    ) {
                                        Column(
                                            Modifier.padding(
                                                top = if (isFirst) 4.dp else 0.dp,
                                                bottom = if (isLast) 4.dp else 0.dp,
                                            ),
                                        ) {
                                            LibraryTrackRow(
                                                track = track,
                                                showArtwork = state.player.showArtwork,
                                                onPlay = { onPlayTrack(track) },
                                                onPlayNext = {
                                                    onCommand(PlayerCommand.PlayNext(track))
                                                    showFeedback(resources.getString(R.string.feedback_added_next, track.title))
                                                },
                                                onEnqueue = {
                                                    onCommand(PlayerCommand.EnqueueTrack(track))
                                                    showFeedback(resources.getString(R.string.feedback_added_queue, track.title))
                                                },
                                            )
                                            if (!isLast) {
                                                HorizontalDivider(
                                                    color = IsleColors.divider,
                                                    modifier = Modifier.padding(horizontal = 12.dp),
                                                )
                                            }
                                        }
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
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = if (state.player.currentTrack != null) 96.dp else 16.dp),
            ) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    shape = MaterialTheme.shapes.medium,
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
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    }
}

private fun groupedCardRowShape(isFirst: Boolean, isLast: Boolean) = when {
    isFirst && isLast -> RoundedCornerShape(22.dp)
    isFirst -> RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
    isLast -> RoundedCornerShape(bottomStart = 22.dp, bottomEnd = 22.dp)
    else -> RectangleShape
}

private enum class HomeSection { Session, Favorites, History }

@Composable
private fun HomeSectionTabs(
    selected: HomeSection,
    favoritesCount: Int,
    historyCount: Int,
    onSelect: (HomeSection) -> Unit,
) {
    val tabs = listOf(
        HomeSection.Session to stringResource(R.string.home_tab_session),
        HomeSection.Favorites to if (favoritesCount > 0) "${stringResource(R.string.home_tab_favorites)} · $favoritesCount" else stringResource(R.string.home_tab_favorites),
        HomeSection.History to if (historyCount > 0) "${stringResource(R.string.home_tab_history)} · $historyCount" else stringResource(R.string.home_tab_history),
    )
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = IsleColors.recessed,
        border = BorderStroke(1.dp, IsleColors.subtleBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(4.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEach { (section, label) ->
                val active = selected == section
                val containerColor by animateColorAsState(
                    targetValue = if (active) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
                    animationSpec = tween(160),
                    label = "home-tab-bg",
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = containerColor,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .selectable(
                            selected = active,
                            role = Role.Tab,
                            onClick = { onSelect(section) },
                        ),
                ) {
                    Box(Modifier.padding(horizontal = 8.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryEmptyState(icon: Int, title: String, message: String) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 24.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.size(44.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painterResource(icon),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onBackground)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SearchResultsSection(
    searchState: SearchUiState,
    showArtwork: Boolean,
    onPlayTrack: (TrackItem) -> Unit,
    onPlayNext: (TrackItem) -> Unit,
    onEnqueue: (TrackItem) -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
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
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            IsleIconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                Icon(
                    painterResource(R.drawable.ic_close),
                    contentDescription = stringResource(R.string.search_results_close),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        when {
            searchState.isSearching -> {
                LinearProgressIndicator(
                    Modifier.fillMaxWidth().clip(CircleShape),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = IsleColors.sliderInactiveTrack,
                )
            }
            searchState.error != null -> {
                val mapped = mapStatus(searchState.error)
                StatusCard(
                    title = mapped.title(context),
                    message = mapped.message(context),
                    error = mapped.severity == StatusSeverity.Error,
                    actions = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = onRetry, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) {
                                Text(stringResource(R.string.status_retry))
                            }
                            TextButton(onClick = onClose, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) {
                                Text(stringResource(R.string.status_dismiss))
                            }
                        }
                    },
                )
            }
            searchState.results.isNotEmpty() -> {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        searchState.results.forEachIndexed { index, track ->
                            TrackPickerRow(
                                track = track,
                                showArtwork = showArtwork,
                                onPlay = { onPlayTrack(track) },
                                onPlayNext = { onPlayNext(track) },
                                onEnqueue = { onEnqueue(track) },
                            )
                            if (index < searchState.results.lastIndex) {
                                HorizontalDivider(
                                    color = IsleColors.divider,
                                    modifier = Modifier.padding(horizontal = 12.dp),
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
        ) {
            Icon(
                painterResource(R.drawable.ic_music_note),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                track.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val subtitle = listOfNotNull(
                track.artist?.takeIf(String::isNotBlank),
                track.durationSecs?.let(::formatPlayerTime),
            ).joinToString(" · ")
            if (subtitle.isNotEmpty()) {
                Text(
                    subtitle,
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
    removeLabel: String? = null,
    onPlay: () -> Unit,
    onPlayNext: () -> Unit = {},
    onEnqueue: () -> Unit = {},
    onRemove: (() -> Unit)? = null,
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
            modifier = Modifier.size(40.dp),
            cornerRadius = 10.dp,
        ) {
            Icon(
                painterResource(R.drawable.ic_music_note),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(track.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            track.artist?.takeIf(String::isNotBlank)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.size(44.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painterResource(R.drawable.ic_music_note),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Text(
            stringResource(R.string.home_idle_title),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            stringResource(R.string.home_idle_message),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun HomeActiveSession(
    state: PlayerState,
    onOpenPlayer: () -> Unit,
    onOpenQueue: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (state.autoplayEnabled && state.autoplayAnchor != null) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_autoplay),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        stringResource(R.string.home_autoplay_anchor, state.autoplayAnchor.title),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (state.queue.isNotEmpty()) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(MaterialTheme.shapes.small)
                        .clickable(onClick = onOpenQueue)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        stringResource(R.string.home_up_next, state.queue.size),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        stringResource(R.string.home_view_queue),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }

                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                        val preview = state.queue.take(4)
                        preview.forEachIndexed { index, item ->
                            TrackRow(
                                index = index + 1,
                                title = item.title,
                                artist = item.artist,
                                duration = item.durationSecs?.let(::formatPlayerTime) ?: "--:--",
                            )
                            if (index < preview.lastIndex) {
                                HorizontalDivider(color = IsleColors.divider)
                            }
                        }
                    }
                }

                if (state.queue.all { it.durationSecs != null }) {
                    Text(
                        stringResource(
                            R.string.home_queue_duration,
                            formatPlayerTime(state.queue.sumOf { it.durationSecs ?: 0L }),
                        ),
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(horizontal = 4.dp),
                        style = IsleTypography.tabularDuration,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        stringResource(R.string.home_session_heading),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        stringResource(R.string.home_session_no_queue),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = onOpenPlayer,
                        modifier = Modifier
                            .align(Alignment.Start)
                            .defaultMinSize(minHeight = 48.dp),
                    ) {
                        Text(stringResource(R.string.home_session_open_player))
                    }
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
            MaterialTheme.colorScheme.background.copy(alpha = 0.92f),
            MaterialTheme.colorScheme.background,
        ),
    )

    Box(
        modifier
            .fillMaxWidth()
            .background(scrimBrush)
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { translationX = offsetX.value }
                .pointerInput(Unit) {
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
                                offsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow))
                            }
                        },
                        onDragCancel = {
                            scope.launch { offsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
                        },
                    )
                },
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 2.dp,
            shadowElevation = 6.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 70.dp)
                        .clickable(onClick = onOpenPlayer)
                        .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TrackThumbnail(
                        artworkUrl = track.effectiveArtworkUrl(),
                        showArtwork = state.showArtwork,
                        modifier = Modifier.size(44.dp),
                        cornerRadius = 12.dp,
                    ) {
                        if (state.isPlaying) {
                            EqualizerBars(playing = true)
                        } else {
                            Icon(
                                painterResource(R.drawable.ic_music_note),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            track.title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            track.artist?.takeIf(String::isNotBlank) ?: trackSourceLabel(track.originalUrl).orEmpty(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    PlayPauseButton(
                        playing = state.isPlaying,
                        onClick = onTogglePlayback,
                        modifier = Modifier.size(48.dp),
                        description = stringResource(if (state.isPlaying) R.string.pause else R.string.play),
                        iconSize = 24.dp,
                    )
                    IsleIconButton(onClick = onNext, modifier = Modifier.size(48.dp)) {
                        Icon(
                            painterResource(R.drawable.ic_skip_next),
                            contentDescription = nextDescription,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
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
            .height(2.5.dp)
            .background(IsleColors.sliderInactiveTrack),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(progress)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}
