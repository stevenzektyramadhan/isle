package io.github.stevenzektyramadhan.isle.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import io.github.stevenzektyramadhan.isle.IsleApp
import io.github.stevenzektyramadhan.isle.domain.ExtractorError
import io.github.stevenzektyramadhan.isle.domain.SharedInput
import io.github.stevenzektyramadhan.isle.model.PlayerCommand
import io.github.stevenzektyramadhan.isle.model.PlayerStatus
import io.github.stevenzektyramadhan.isle.model.TrackItem
import io.github.stevenzektyramadhan.isle.model.classifyPlayerStatus
import io.github.stevenzektyramadhan.isle.player.PlayerEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val incomingSharedInput: MutableState<Pair<Int, String>?> = mutableStateOf(null)
    private var sharedInputId = 0
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }
    private val playerViewModel: PlayerViewModel by viewModels {
        PlayerViewModel.Factory((application as IsleApp).playerEngine)
    }
    private val appUpdateViewModel: AppUpdateViewModel by viewModels {
        AppUpdateViewModel.Factory(packageManager.getPackageInfo(packageName, 0).versionName.orEmpty())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SharedInput.coldStart(intent.action, intent.type, intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(), savedInstanceState != null)?.let {
            incomingSharedInput.value = ++sharedInputId to it
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            val playerState by playerViewModel.state.collectAsStateWithLifecycle()
            val searchState by playerViewModel.searchState.collectAsStateWithLifecycle()
            var notificationPrompted by rememberSaveable { mutableStateOf(false) }
            LaunchedEffect(playerState.isLoading, playerState.isPlaying) {
                if ((playerState.isLoading || playerState.isPlaying) && !notificationPrompted) {
                    notificationPrompted = true
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }
            val appUpdate = appUpdateViewModel
            var input by rememberSaveable { mutableStateOf("") }
            var activeScreen by rememberSaveable { mutableStateOf(ActiveScreen.Home) }
            var queueOpen by rememberSaveable { mutableStateOf(false) }
            var submitCount by rememberSaveable { mutableIntStateOf(0) }
            var dismissedStatusKey by rememberSaveable { mutableStateOf("") }
            val statusKey = "${playerState.statusMessage.orEmpty()}|${playerState.statusDetail.orEmpty()}#$submitCount"

            LaunchedEffect(incomingSharedInput.value) {
                incomingSharedInput.value?.let { (id, shared) ->
                    input = shared
                    submitCount++
                    dismissedStatusKey = ""
                    playerViewModel.submit(shared)
                    if (incomingSharedInput.value?.first == id) incomingSharedInput.value = null
                }
            }

            LaunchedEffect(playerState.currentTrack) {
                if (playerState.currentTrack == null && activeScreen == ActiveScreen.Player) {
                    activeScreen = ActiveScreen.Home
                }
            }

            BackHandler(queueOpen || activeScreen != ActiveScreen.Home) {
                when {
                    queueOpen -> queueOpen = false
                    activeScreen != ActiveScreen.Home -> activeScreen = ActiveScreen.Home
                }
            }

            IsleTheme {
                val motionAllowed = LocalMotionEnabled.current
                val showPlayer = activeScreen == ActiveScreen.Player && playerState.currentTrack != null
                val settingsOpen = activeScreen == ActiveScreen.Settings
                val overlayActive = showPlayer || settingsOpen
                val depthSpec = if (motionAllowed) tween<Float>(260, easing = FastOutSlowInEasing) else snap()
                val baseScale by animateFloatAsState(
                    targetValue = if (overlayActive) 0.96f else 1f,
                    animationSpec = depthSpec,
                    label = "home-depth-scale",
                )
                val baseAlpha by animateFloatAsState(
                    targetValue = if (overlayActive) 0.7f else 1f,
                    animationSpec = depthSpec,
                    label = "home-depth-alpha",
                )

                Box(Modifier.fillMaxSize()) {
                    HomeScreen(
                        state = HomeUiState(
                            input = input,
                            isLoading = playerState.isLoading,
                            statusMessage = playerState.statusMessage,
                            statusDetail = playerState.statusDetail,
                            status = playerState.status,
                            statusDismissed = dismissedStatusKey == statusKey,
                            player = playerState,
                        ),
                        searchState = searchState,
                        onClearSearch = playerViewModel::clearSearch,
                        onInputChange = { input = it },
                        onSubmit = { submitCount++; dismissedStatusKey = ""; playerViewModel.submitQueryOrUrl(input) },
                        onTogglePlayback = playerViewModel::togglePlayback,
                        onNext = { playerViewModel.dispatch(PlayerCommand.Next) },
                        onPrevious = { playerViewModel.dispatch(PlayerCommand.Previous) },
                        onOpenPlayer = { activeScreen = ActiveScreen.Player },
                        onOpenQueue = { queueOpen = true },
                        onOpenSettings = { activeScreen = ActiveScreen.Settings },
                        updateNotice = { AppUpdateNotice(appUpdate, this@MainActivity, Modifier.fillMaxWidth().padding(bottom = 12.dp)) },
                        onDismissStatus = { dismissedStatusKey = statusKey },
                        onCommand = playerViewModel::dispatch,
                        onPlayTrack = { track -> playerViewModel.dispatch(PlayerCommand.PlayTrack(track)) },
                        positionFlow = playerViewModel.position,
                        modifier = Modifier
                            .fillMaxSize()
                            .focusProperties { canFocus = !overlayActive }
                            .then(if (overlayActive) Modifier.clearAndSetSemantics {} else Modifier)
                            .graphicsLayer {
                                scaleX = baseScale
                                scaleY = baseScale
                                alpha = baseAlpha
                            },
                    )

                    AnimatedVisibility(
                        visible = showPlayer,
                        enter = if (motionAllowed) {
                            slideInVertically(tween(280, easing = FastOutSlowInEasing)) { it } + fadeIn(tween(220))
                        } else {
                            EnterTransition.None
                        },
                        exit = if (motionAllowed) {
                            slideOutVertically(tween(240, easing = FastOutSlowInEasing)) { it } + fadeOut(tween(180))
                        } else {
                            ExitTransition.None
                        },
                    ) {
                        PlayerScreen(
                            state = playerState,
                            positionFlow = playerViewModel.position,
                            onCommand = playerViewModel::dispatch,
                            onClose = { activeScreen = ActiveScreen.Home },
                            onOpenQueue = { queueOpen = true },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    AnimatedVisibility(
                        visible = settingsOpen,
                        enter = if (motionAllowed) {
                            slideInHorizontally(tween(260, easing = FastOutSlowInEasing)) { it } + fadeIn(tween(200))
                        } else {
                            EnterTransition.None
                        },
                        exit = if (motionAllowed) {
                            slideOutHorizontally(tween(220, easing = FastOutSlowInEasing)) { it } + fadeOut(tween(180))
                        } else {
                            ExitTransition.None
                        },
                    ) {
                        SettingsScreen(
                            playerState = playerState,
                            appUpdate = appUpdate,
                            onCommand = playerViewModel::dispatch,
                            onBack = { activeScreen = ActiveScreen.Home },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    if (queueOpen) {
                        QueueSheet(playerState, playerViewModel::dispatch) { queueOpen = false }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        sharedInput(intent)?.let { incomingSharedInput.value = ++sharedInputId to it }
    }

    private fun sharedInput(intent: Intent?): String? {
        return SharedInput.warmDelivery(intent?.action, intent?.type, intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())
    }

    override fun onStart() {
        super.onStart()
        playerViewModel.setVisible(true)
    }

    override fun onResume() {
        super.onResume()
        playerViewModel.onForegroundResumed()
    }

    override fun onStop() {
        playerViewModel.setVisible(false)
        super.onStop()
    }
}

private enum class ActiveScreen { Home, Player, Settings }

data class SearchUiState(
    val query: String = "",
    val isSearching: Boolean = false,
    val results: List<TrackItem> = emptyList(),
    val error: PlayerStatus? = null,
)

class PlayerViewModel(private val engine: PlayerEngine) : ViewModel() {
    val state = engine.state
    val position = engine.position
    private val mutableSearchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = mutableSearchState.asStateFlow()
    private var searchJob: Job? = null

    fun dispatch(command: PlayerCommand) = engine.dispatch(command)
    fun submit(input: String) {
        engine.dispatch(PlayerCommand.SubmitInput(input))
    }

    fun submitQueryOrUrl(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("spotify:")) {
            clearSearch()
            engine.dispatch(PlayerCommand.SubmitInput(trimmed))
            return
        }
        searchJob?.cancel()
        mutableSearchState.value = SearchUiState(query = trimmed, isSearching = true)
        searchJob = viewModelScope.launch {
            try {
                val results = engine.searchTracks(trimmed, limit = 10)
                mutableSearchState.value = SearchUiState(query = trimmed, isSearching = false, results = results)
            } catch (error: CancellationException) {
                throw error
            } catch (error: ExtractorError) {
                val status = classifyPlayerStatus(error.message ?: "Extraction failed")
                mutableSearchState.value = SearchUiState(query = trimmed, isSearching = false, error = status)
            } catch (_: Exception) {
                mutableSearchState.value = SearchUiState(
                    query = trimmed,
                    isSearching = false,
                    error = classifyPlayerStatus("Extraction failed"),
                )
            }
        }
    }

    fun clearSearch() {
        searchJob?.cancel()
        searchJob = null
        mutableSearchState.value = SearchUiState()
    }

    fun togglePlayback() {
        engine.dispatch(PlayerCommand.TogglePlayPause)
    }

    fun setVisible(visible: Boolean) = engine.setVisible(visible)
    fun onForegroundResumed() = engine.onForegroundResumed()

    class Factory(private val engine: PlayerEngine) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(PlayerViewModel::class.java))
            return PlayerViewModel(engine) as T
        }
    }
}
