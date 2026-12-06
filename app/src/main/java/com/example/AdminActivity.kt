package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.local.AppDatabase
import com.example.data.local.DownloadPreferences
import com.example.data.local.UserPreferences
import com.example.data.model.MediaItem
import com.example.data.model.MovieBoxDownloadBundle
import com.example.data.model.MovieBoxDownloadOption
import com.example.data.model.MovieBoxLanguageGroup
import com.example.data.model.PlayerServer
import com.example.data.repository.MovieRepository
import com.example.ui.components.StreamPlayerView
import com.example.ui.player.MovieBoxStreamPolicy
import com.example.ui.screens.AdminScreen
import com.example.ui.screens.DirectMediaPlayerScreen
import com.example.ui.theme.AccentColorOption
import com.example.ui.theme.CineTheme
import com.example.ui.theme.DarkThemePalette
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.ThemeMode
import com.example.ui.viewmodel.AdminViewModel
import com.example.ui.viewmodel.AdminViewModelFactory

class AdminActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CinetraAdminApp(
                onExit = { finish() },
                onOpenMainApp = {
                    val intent = Intent(this, MainActivity::class.java)
                    startActivity(intent)
                }
            )
        }
    }
}

@Composable
fun CinetraAdminApp(
    onExit: () -> Unit,
    onOpenMainApp: () -> Unit
) {
    val context = LocalContext.current
    val repository = remember(context) {
        val database = AppDatabase.getDatabase(context.applicationContext)
        MovieRepository(database.mediaDao(), context.applicationContext)
    }
    val userPreferences = remember(context) {
        UserPreferences(context.applicationContext)
    }
    val selectedPalette by userPreferences.darkThemePaletteFlow.collectAsState(
        initial = DarkThemePalette.VELVET_CINEMA
    )
    val themeMode by userPreferences.themeModeFlow.collectAsState(
        initial = ThemeMode.DARK
    )
    val accentColor by userPreferences.accentColorFlow.collectAsState(
        initial = AccentColorOption.VELVET_ROSE
    )
    val downloadPrefs by userPreferences.downloadPreferencesFlow.collectAsState(
        initial = DownloadPreferences()
    )

    val adminViewModel: AdminViewModel = viewModel(
        factory = AdminViewModelFactory(repository)
    )

    val adminState by adminViewModel.uiState.collectAsState()
    val cloudSyncStatus by adminViewModel.cloudSyncStatus.collectAsState()
    val customMediaList by adminViewModel.customMediaList.collectAsState()
    val announcementsList by adminViewModel.announcementsList.collectAsState()
    val watchlistCount by adminViewModel.watchlistCount.collectAsState()
    val continueWatchingCount by adminViewModel.continueWatchingCount.collectAsState()

    var previewMediaItem by remember { mutableStateOf<MediaItem?>(null) }
    var previewServer by remember { mutableStateOf(PlayerServer.HDHUB_STREAM) }
    var previewSeason by remember { mutableStateOf(1) }
    var previewEpisode by remember { mutableStateOf(1) }
    var previewResolveNonce by remember { mutableIntStateOf(0) }
    var previewDirectUrl by remember { mutableStateOf("") }
    var previewResolving by remember { mutableStateOf(false) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewBundle by remember { mutableStateOf<MovieBoxDownloadBundle?>(null) }
    var previewLanguageGroup by remember { mutableStateOf<MovieBoxLanguageGroup?>(null) }
    var previewOption by remember { mutableStateOf<MovieBoxDownloadOption?>(null) }

    val activePreviewItem = previewMediaItem
    val isPreviewTorrent = activePreviewItem?.isWebTorrentStream() == true

    LaunchedEffect(activePreviewItem?.id, previewSeason, previewEpisode, previewServer, previewResolveNonce) {
        val item = activePreviewItem ?: return@LaunchedEffect
        if (item.isWebTorrentStream()) return@LaunchedEffect

        val directUrl = item.effectiveStreamUrl()
        if (directUrl.isNotBlank()) {
            previewDirectUrl = directUrl
            previewResolving = false
            previewError = null
            previewBundle = null
            previewLanguageGroup = null
            previewOption = null
            return@LaunchedEffect
        }

        previewDirectUrl = ""
        previewResolving = true
        previewError = null
        val addonUrl = MovieBoxStreamPolicy.resolveCustomHostForServer(
            server = previewServer,
            configuredHostUrl = downloadPrefs.movieBoxHostUrl
        )
        val result = repository.resolvePlaybackStreamBundle(
            media = item,
            season = previewSeason,
            episode = previewEpisode,
            addonUrlOverride = addonUrl
        )
        result.fold(
            onSuccess = { bundle ->
                val group = MovieBoxStreamPolicy.pickInitialLanguageGroup(bundle)
                val opts = MovieBoxStreamPolicy.optionsForLanguageGroup(bundle, group)
                val best = MovieBoxStreamPolicy.pickPreferredOption(opts, downloadPrefs.preferredQuality)
                previewBundle = bundle
                previewLanguageGroup = group
                previewOption = best
                previewDirectUrl = best?.downloadUrl.orEmpty()
                previewResolving = false
                if (best == null) {
                    previewError = "No playable video stream returned by ${previewServer.displayName}."
                }
            },
            onFailure = { err ->
                previewResolving = false
                previewError = err.localizedMessage ?: "Failed to resolve stream from ${previewServer.displayName}."
            }
        )
    }

    BackHandler {
        if (previewMediaItem != null) {
            previewMediaItem = null
        } else {
            onExit()
        }
    }

    MyApplicationTheme(
        palette = selectedPalette,
        themeMode = themeMode,
        accentColor = accentColor
    ) {
        val colors = CineTheme.colors

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = colors.background,
            contentWindowInsets = WindowInsets.statusBars
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .background(colors.background)
            ) {
                if (activePreviewItem != null) {
                    if (isPreviewTorrent) {
                        StreamPlayerView(
                            media = activePreviewItem,
                            currentSeason = previewSeason,
                            currentEpisode = previewEpisode,
                            selectedServer = PlayerServer.WEBTORRENT,
                            onServerSelect = { previewServer = it },
                            onEpisodeSelect = { s, ep ->
                                previewSeason = s
                                previewEpisode = ep
                            },
                            onBack = { previewMediaItem = null }
                        )
                    } else {
                        DirectMediaPlayerScreen(
                            media = activePreviewItem,
                            season = previewSeason,
                            episode = previewEpisode,
                            sourceUrl = previewDirectUrl,
                            isLocalFile = false,
                            onSavePosition = { _, _ -> },
                            onBack = { previewMediaItem = null },
                            directSubtitleUrl = activePreviewItem.subtitleUrl.trim(),
                            directSubtitleLabel = activePreviewItem.subtitleLabel.trim(),
                            isResolvingStream = previewResolving,
                            streamResolutionError = previewError,
                            streamBundle = previewBundle,
                            activeStreamOption = previewOption,
                            activeLanguageGroup = previewLanguageGroup,
                            activeServer = previewServer,
                            onSelectStreamOption = { option ->
                                previewOption = option
                                previewDirectUrl = option.downloadUrl
                                previewError = null
                            },
                            onSelectLanguageGroup = { group ->
                                val opts = MovieBoxStreamPolicy.optionsForLanguageGroup(previewBundle, group)
                                val next = MovieBoxStreamPolicy.pickPreferredOption(opts, downloadPrefs.preferredQuality)
                                if (next != null) {
                                    previewLanguageGroup = group
                                    previewOption = next
                                    previewDirectUrl = next.downloadUrl
                                    previewError = null
                                }
                            },
                            onSwitchStreamServer = { server ->
                                previewServer = server
                            },
                            onRetryResolveStream = {
                                previewResolveNonce++
                            }
                        )
                    }
                } else {
                    AdminScreen(
                        viewModel = adminViewModel,
                        adminState = adminState,
                        cloudSyncStatus = cloudSyncStatus,
                        customMediaList = customMediaList,
                        announcementsList = announcementsList,
                        totalCatalogCount = adminState.liveCatalogCount + customMediaList.size,
                        watchlistCount = watchlistCount,
                        continueWatchingCount = continueWatchingCount,
                        onPreviewMedia = { item ->
                            previewMediaItem = item
                            previewServer = if (item.isWebTorrentStream()) {
                                PlayerServer.WEBTORRENT
                            } else {
                                PlayerServer.HDHUB_STREAM
                            }
                            previewSeason = 1
                            previewEpisode = 1
                            previewDirectUrl = ""
                            previewBundle = null
                            previewOption = null
                            previewLanguageGroup = null
                            previewError = null
                        },
                        onOpenMainApp = onOpenMainApp,
                        onExitAdmin = onExit
                    )
                }
            }
        }
    }
}
