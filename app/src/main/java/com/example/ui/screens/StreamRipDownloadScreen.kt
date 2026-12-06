package com.example.ui.screens

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.data.model.MediaItem
import com.example.data.model.StreamRipUrlPolicy
import com.example.ui.components.PlayerControlsPolicy
import com.example.ui.components.WebViewFullscreenHost
import com.example.ui.theme.CinetraTheme

/**
 * In-app StreamRip download-page browser screen.
 *
 * Rules:
 * - Movies & TV pass TMDB ID (+ season & episode for TV)
 * - Anime passes AniList ID (+ episode), NEVER TMDB ID
 * - Opening this screen does NOT mark anything as downloaded
 * - Only real video binary downloads (validated by [StreamRipUrlPolicy.isDownloadableVideoUrl])
 *   are forwarded to [onEnqueueVideoDownload].
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun StreamRipDownloadScreen(
    media: MediaItem,
    season: Int,
    episode: Int,
    episodeTitle: String,
    resolvedAnilistId: Long?,
    isResolvingAnilistId: Boolean,
    anilistResolveError: String?,
    activeDownloadsCount: Int,
    onRetryAnilistLookup: () -> Unit,
    onEnqueueVideoDownload: (
        url: String,
        fileName: String,
        mimeType: String,
        contentDisposition: String,
        contentLength: Long,
        referer: String,
        userAgent: String,
        cookie: String
    ) -> Boolean,
    onOpenMyDownloads: () -> Unit,
    onOpenMovieBoxFallback: () -> Unit,
    onBack: () -> Unit
) {
    val colors = CinetraTheme.colors
    val context = LocalContext.current

    val isAnime = media.isAnimeContent()
    val targetPageUrl = remember(media.id, season, episode, isAnime, resolvedAnilistId, media.tmdbId, media.vidlyId) {
        media.getStreamRipDownloadUrl(
            season = season,
            episode = episode,
            overrideAnilistId = resolvedAnilistId
        )
    }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var pendingPopupWebView by remember { mutableStateOf<WebView?>(null) }
    var lastPopupCreatedAtMs by remember { mutableLongStateOf(0L) }
    val popupCleanupHandler = remember { Handler(Looper.getMainLooper()) }
    var webViewSlotKey by remember(targetPageUrl) { mutableIntStateOf(0) }
    var rendererCrashed by remember(targetPageUrl) { mutableStateOf(false) }
    var canWebGoBack by remember { mutableStateOf(false) }
    var pageProgress by remember { mutableIntStateOf(0) }
    var isPageLoading by remember { mutableStateOf(true) }
    var pageErrorMessage by remember { mutableStateOf<String?>(null) }
    var statusNotice by remember { mutableStateOf<Pair<Boolean, String>?>(null) } // (isSuccess, text)
    var currentLoadedUrl by remember { mutableStateOf(targetPageUrl) }

    BackHandler {
        val wv = webViewRef
        if (!rendererCrashed &&
            !WebViewFullscreenHost.isDestroyed(wv) &&
            wv != null &&
            wv.canGoBack() &&
            canWebGoBack
        ) {
            wv.goBack()
        } else {
            onBack()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            popupCleanupHandler.removeCallbacksAndMessages(null)
            WebViewFullscreenHost.safelyDestroyWebView(pendingPopupWebView)
            pendingPopupWebView = null
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, webViewRef, rendererCrashed) {
        val observer = LifecycleEventObserver { _, event ->
            val activeWebView = webViewRef
            if (!rendererCrashed && !WebViewFullscreenHost.isDestroyed(activeWebView)) {
                when (event) {
                    Lifecycle.Event.ON_RESUME -> {
                        WebViewFullscreenHost.updateRendererPriority(activeWebView, isForeground = true)
                        runCatching { activeWebView?.onResume() }
                    }
                    Lifecycle.Event.ON_PAUSE -> {
                        WebViewFullscreenHost.updateRendererPriority(activeWebView, isForeground = false)
                        runCatching { activeWebView?.onPause() }
                    }
                    else -> Unit
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val subtitleLabel = remember(media.mediaType, season, episode, episodeTitle, isAnime) {
        when {
            media.mediaType.equals("tv", ignoreCase = true) -> {
                val epSuffix = if (episodeTitle.isNotBlank()) " • $episodeTitle" else ""
                "S$season:E$episode$epSuffix"
            }
            isAnime -> {
                val epSuffix = if (episodeTitle.isNotBlank()) " • $episodeTitle" else ""
                "Anime • Episode $episode$epSuffix"
            }
            else -> "Movie Download Page"
        }
    }

    val idBadgeLabel = remember(isAnime, resolvedAnilistId, media.tmdbId, media.vidlyId) {
        if (isAnime) {
            resolvedAnilistId?.takeIf { it > 0L }?.let { "AniList #$it" } ?: "AniList"
        } else {
            media.resolvedTmdbId()?.let { "TMDB #$it" } ?: "StreamRip"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .testTag("streamrip_download_screen")
    ) {
        // Header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.surface)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    val wv = webViewRef
                    if (!rendererCrashed &&
                        !WebViewFullscreenHost.isDestroyed(wv) &&
                        wv != null &&
                        wv.canGoBack() &&
                        canWebGoBack
                    ) {
                        wv.goBack()
                    } else {
                        onBack()
                    }
                },
                modifier = Modifier
                    .size(48.dp)
                    .testTag("streamrip_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = colors.textPrimary
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = media.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Surface(
                        color = colors.primary.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = idBadgeLabel,
                            color = colors.primary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = subtitleLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(
                onClick = {
                    pageErrorMessage = null
                    statusNotice = null
                    val wv = webViewRef
                    if (rendererCrashed || WebViewFullscreenHost.isDestroyed(wv)) {
                        rendererCrashed = false
                        isPageLoading = true
                        webViewSlotKey += 1
                    } else {
                        wv?.reload()
                    }
                },
                modifier = Modifier
                    .size(44.dp)
                    .testTag("streamrip_reload_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = "Reload page",
                    tint = colors.textPrimary
                )
            }

            Surface(
                onClick = onOpenMyDownloads,
                color = colors.primary.copy(alpha = 0.18f),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .padding(end = 4.dp)
                    .testTag("streamrip_open_downloads_button")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Download,
                        contentDescription = "My Downloads",
                        tint = colors.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = if (activeDownloadsCount > 0) "My Downloads ($activeDownloadsCount)" else "My Downloads",
                        color = colors.primary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                }
            }
        }

        if (isPageLoading && targetPageUrl.isNotBlank()) {
            LinearProgressIndicator(
                progress = { (pageProgress.coerceIn(5, 100)) / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
                color = colors.primary,
                trackColor = colors.border
            )
        }

        // Non-blocking status notice when a file is queued OR a non-video link was ignored
        statusNotice?.let { (isSuccess, msg) ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (isSuccess) colors.primary.copy(alpha = 0.14f)
                        else Color(0xFFF59E0B).copy(alpha = 0.16f)
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = if (isSuccess) Icons.Filled.CloudDownload else Icons.Filled.WarningAmber,
                    contentDescription = null,
                    tint = if (isSuccess) colors.primary else Color(0xFFFBBF24),
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                if (isSuccess) {
                    TextButton(onClick = onOpenMyDownloads) {
                        Text("Open", color = colors.primary, fontWeight = FontWeight.Bold)
                    }
                } else {
                    TextButton(onClick = { statusNotice = null }) {
                        Text("Dismiss", color = colors.textSecondary)
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            when {
                isAnime && isResolvingAnilistId && targetPageUrl.isBlank() -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(color = colors.primary)
                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = "Resolving AniList ID for StreamRip...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textPrimary
                        )
                    }
                }

                targetPageUrl.isBlank() -> {
                    StreamRipErrorOverlay(
                        title = if (isAnime) "AniList ID Required" else "TMDB ID Required",
                        message = anilistResolveError
                            ?: if (isAnime) {
                                "StreamRip requires a valid AniList ID for anime downloads. Unable to match \"${media.title}\" right now."
                            } else {
                                "This title does not have a valid TMDB ID for StreamRip downloads."
                            },
                        showRetryId = isAnime,
                        onRetry = {
                            if (isAnime) onRetryAnilistLookup()
                        },
                        onOpenMovieBoxFallback = onOpenMovieBoxFallback,
                        onBack = onBack
                    )
                }

                else -> {
                    if (!rendererCrashed) {
                        key(webViewSlotKey) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { ctx ->
                                    WebViewFullscreenHost.trimHostMemoryForWebView(ctx)
                                    WebView(ctx).apply {
                                        layoutParams = ViewGroup.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.MATCH_PARENT
                                        )
                                        WebViewFullscreenHost.configureVideoWebViewBasics(this)

                                        settings.apply {
                                            javaScriptEnabled = true
                                            domStorageEnabled = true
                                            loadWithOverviewMode = true
                                            useWideViewPort = true
                                            builtInZoomControls = false
                                            displayZoomControls = false
                                            setSupportMultipleWindows(true)
                                            javaScriptCanOpenWindowsAutomatically = false
                                            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                                            mediaPlaybackRequiresUserGesture = false
                                        }

                                        setDownloadListener { dlUrl, userAgent, contentDisposition, mimeType, contentLength ->
                                            if (rendererCrashed || WebViewFullscreenHost.isDestroyed(this)) {
                                                return@setDownloadListener
                                            }
                                            val cookies = runCatching {
                                                CookieManager.getInstance().getCookie(dlUrl).orEmpty()
                                            }.getOrDefault("")
                                            val referer = currentLoadedUrl.ifBlank { targetPageUrl }
                                            val guessedName = URLUtil.guessFileName(dlUrl, contentDisposition, mimeType)

                                            if (!StreamRipUrlPolicy.isDownloadableVideoUrl(dlUrl, mimeType, contentDisposition)) {
                                                statusNotice = false to
                                                    "Ignored non-video link. Please pick an authorized MP4 or MKV mirror on the page."
                                                return@setDownloadListener
                                            }

                                            val accepted = onEnqueueVideoDownload(
                                                dlUrl,
                                                guessedName,
                                                mimeType.orEmpty(),
                                                contentDisposition.orEmpty(),
                                                contentLength,
                                                referer,
                                                userAgent.orEmpty(),
                                                cookies
                                            )
                                            statusNotice = if (accepted) {
                                                true to "Download started for \"$guessedName\". Check My Downloads for progress."
                                            } else {
                                                false to "Unable to queue this link. Select a direct video download mirror."
                                            }
                                        }

                                        webChromeClient = object : WebChromeClient() {
                                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                                if (rendererCrashed || WebViewFullscreenHost.isDestroyed(view)) return
                                                pageProgress = newProgress
                                                isPageLoading = newProgress < 100
                                            }

                                            override fun onJsAlert(
                                                view: WebView?,
                                                url: String?,
                                                message: String?,
                                                result: JsResult?
                                            ): Boolean {
                                                result?.cancel()
                                                return true
                                            }

                                            override fun onJsConfirm(
                                                view: WebView?,
                                                url: String?,
                                                message: String?,
                                                result: JsResult?
                                            ): Boolean {
                                                result?.cancel()
                                                return true
                                            }

                                            override fun onJsPrompt(
                                                view: WebView?,
                                                url: String?,
                                                message: String?,
                                                defaultValue: String?,
                                                result: JsPromptResult?
                                            ): Boolean {
                                                result?.cancel()
                                                return true
                                            }

                                            override fun onCreateWindow(
                                                view: WebView?,
                                                isDialog: Boolean,
                                                isUserGesture: Boolean,
                                                resultMsg: Message?
                                            ): Boolean {
                                                val host = this@apply
                                                if (rendererCrashed || WebViewFullscreenHost.isDestroyed(host)) {
                                                    return false
                                                }
                                                val nowMs = SystemClock.elapsedRealtime()
                                                if (pendingPopupWebView != null && (nowMs - lastPopupCreatedAtMs) < 1200L) {
                                                    return false
                                                }
                                                lastPopupCreatedAtMs = nowMs
                                                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                                                popupCleanupHandler.removeCallbacksAndMessages(null)
                                                WebViewFullscreenHost.safelyDestroyWebView(pendingPopupWebView)
                                                pendingPopupWebView = null

                                                val temp = WebView(host.context).apply {
                                                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                                                    settings.apply {
                                                        javaScriptEnabled = false
                                                        loadsImagesAutomatically = false
                                                        blockNetworkImage = true
                                                        domStorageEnabled = false
                                                        databaseEnabled = false
                                                        allowFileAccess = false
                                                        allowContentAccess = false
                                                        mediaPlaybackRequiresUserGesture = true
                                                        setSupportMultipleWindows(false)
                                                    }
                                                }
                                                pendingPopupWebView = temp
                                                fun dismissTempPopup() {
                                                    popupCleanupHandler.removeCallbacksAndMessages(null)
                                                    if (pendingPopupWebView === temp) {
                                                        pendingPopupWebView = null
                                                    }
                                                    WebViewFullscreenHost.safelyDestroyWebView(temp)
                                                }

                                                temp.webViewClient = object : WebViewClient() {
                                                    override fun shouldOverrideUrlLoading(
                                                        v: WebView?,
                                                        req: WebResourceRequest?
                                                    ): Boolean {
                                                        val popupUrl = req?.url?.toString().orEmpty()
                                                        if (!rendererCrashed &&
                                                            !WebViewFullscreenHost.isDestroyed(host) &&
                                                            PlayerControlsPolicy.shouldAllowDownloadPageNavigation(
                                                                url = popupUrl,
                                                                isForMainFrame = true
                                                            )
                                                        ) {
                                                            host.loadUrl(popupUrl)
                                                        }
                                                        popupCleanupHandler.postDelayed({ dismissTempPopup() }, 80L)
                                                        return true
                                                    }

                                                    @TargetApi(Build.VERSION_CODES.O)
                                                    override fun onRenderProcessGone(
                                                        v: WebView?,
                                                        detail: RenderProcessGoneDetail?
                                                    ): Boolean {
                                                        popupCleanupHandler.removeCallbacksAndMessages(null)
                                                        if (pendingPopupWebView === v) {
                                                            pendingPopupWebView = null
                                                        }
                                                        WebViewFullscreenHost.safelyDestroyWebView(
                                                            v,
                                                            rendererAlreadyGone = true
                                                        )
                                                        return true
                                                    }
                                                }
                                                popupCleanupHandler.postDelayed({ dismissTempPopup() }, 1000L)
                                                transport.webView = temp
                                                resultMsg.sendToTarget()
                                                return true
                                            }
                                        }

                                        webViewClient = object : WebViewClient() {
                                            override fun shouldInterceptRequest(
                                                view: WebView?,
                                                request: WebResourceRequest?
                                            ): WebResourceResponse? {
                                                val reqUrl = request?.url?.toString().orEmpty()
                                                if (PlayerControlsPolicy.shouldBlockPlayerSubresource(reqUrl)) {
                                                    return WebViewFullscreenHost.emptyBlockedResponse()
                                                }
                                                return super.shouldInterceptRequest(view, request)
                                            }

                                            override fun shouldOverrideUrlLoading(
                                                view: WebView?,
                                                request: WebResourceRequest?
                                            ): Boolean {
                                                val url = request?.url?.toString().orEmpty()
                                                val isMain = request?.isForMainFrame ?: true
                                                return !PlayerControlsPolicy.shouldAllowDownloadPageNavigation(
                                                    url = url,
                                                    isForMainFrame = isMain
                                                )
                                            }

                                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                                if (rendererCrashed || WebViewFullscreenHost.isDestroyed(view)) return
                                                pageErrorMessage = null
                                                isPageLoading = true
                                                if (!url.isNullOrBlank()) {
                                                    currentLoadedUrl = url
                                                }
                                                canWebGoBack = view?.canGoBack() == true
                                            }

                                            override fun onPageFinished(view: WebView?, url: String?) {
                                                if (rendererCrashed || WebViewFullscreenHost.isDestroyed(view)) return
                                                isPageLoading = false
                                                if (!url.isNullOrBlank()) {
                                                    currentLoadedUrl = url
                                                }
                                                canWebGoBack = view?.canGoBack() == true
                                            }

                                            override fun onReceivedError(
                                                view: WebView?,
                                                request: WebResourceRequest?,
                                                error: WebResourceError?
                                            ) {
                                                if (rendererCrashed || WebViewFullscreenHost.isDestroyed(view)) return
                                                if (request?.isForMainFrame == true) {
                                                    isPageLoading = false
                                                    val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                                        error?.description?.toString().orEmpty()
                                                    } else {
                                                        ""
                                                    }
                                                    pageErrorMessage = desc.ifBlank {
                                                        "Unable to load StreamRip download page."
                                                    }
                                                }
                                            }

                                            override fun onReceivedHttpError(
                                                view: WebView?,
                                                request: WebResourceRequest?,
                                                errorResponse: WebResourceResponse?
                                            ) {
                                                if (rendererCrashed || WebViewFullscreenHost.isDestroyed(view)) return
                                                if (request?.isForMainFrame == true) {
                                                    val code = errorResponse?.statusCode ?: 0
                                                    if (code >= 400) {
                                                        isPageLoading = false
                                                        pageErrorMessage = "StreamRip returned HTTP $code for this title."
                                                    }
                                                }
                                            }

                                            @TargetApi(Build.VERSION_CODES.O)
                                            override fun onRenderProcessGone(
                                                view: WebView?,
                                                detail: RenderProcessGoneDetail?
                                            ): Boolean {
                                                if (webViewRef === view) {
                                                    webViewRef = null
                                                }
                                                popupCleanupHandler.removeCallbacksAndMessages(null)
                                                WebViewFullscreenHost.safelyDestroyWebView(
                                                    pendingPopupWebView,
                                                    rendererAlreadyGone = true
                                                )
                                                pendingPopupWebView = null
                                                WebViewFullscreenHost.trimHostMemoryForWebView(view?.context ?: context)
                                                WebViewFullscreenHost.safelyDestroyWebView(view, rendererAlreadyGone = true)
                                                isPageLoading = false
                                                rendererCrashed = true
                                                return true
                                            }
                                        }

                                        tag = targetPageUrl
                                        loadUrl(targetPageUrl)
                                        webViewRef = this
                                    }
                                },
                                update = { wv ->
                                    if (rendererCrashed || WebViewFullscreenHost.isDestroyed(wv)) {
                                        return@AndroidView
                                    }
                                    if (wv.tag != targetPageUrl && targetPageUrl.isNotBlank()) {
                                        wv.tag = targetPageUrl
                                        pageErrorMessage = null
                                        currentLoadedUrl = targetPageUrl
                                        wv.loadUrl(targetPageUrl)
                                    }
                                },
                                onRelease = { wv ->
                                    if (webViewRef === wv) {
                                        webViewRef = null
                                    }
                                    popupCleanupHandler.removeCallbacksAndMessages(null)
                                    WebViewFullscreenHost.safelyDestroyWebView(pendingPopupWebView)
                                    pendingPopupWebView = null
                                    WebViewFullscreenHost.safelyDestroyWebView(wv)
                                }
                            )
                        }
                    }

                    if (rendererCrashed) {
                        StreamRipErrorOverlay(
                            title = "Page Stopped Unexpectedly",
                            message = "The StreamRip page renderer stopped to keep the app stable. Tap Reload Page to continue.",
                            showRetryId = false,
                            onRetry = {
                                rendererCrashed = false
                                pageErrorMessage = null
                                isPageLoading = true
                                webViewSlotKey += 1
                            },
                            onOpenMovieBoxFallback = onOpenMovieBoxFallback,
                            onBack = onBack,
                            extraActionLabel = "Open in Browser",
                            onExtraAction = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(currentLoadedUrl.ifBlank { targetPageUrl }))
                                    )
                                }
                            }
                        )
                    } else {
                        pageErrorMessage?.let { errMsg ->
                            StreamRipErrorOverlay(
                                title = "StreamRip Page Unavailable",
                                message = errMsg,
                                showRetryId = false,
                                onRetry = {
                                    pageErrorMessage = null
                                    webViewRef?.loadUrl(targetPageUrl)
                                },
                                onOpenMovieBoxFallback = onOpenMovieBoxFallback,
                                onBack = onBack,
                                extraActionLabel = "Open in Browser",
                                onExtraAction = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(currentLoadedUrl.ifBlank { targetPageUrl }))
                                        )
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StreamRipErrorOverlay(
    title: String,
    message: String,
    showRetryId: Boolean,
    onRetry: () -> Unit,
    onOpenMovieBoxFallback: () -> Unit,
    onBack: () -> Unit,
    extraActionLabel: String? = null,
    onExtraAction: (() -> Unit)? = null
) {
    val colors = CinetraTheme.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background.copy(alpha = 0.96f))
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(colors.surface)
                .border(1.dp, colors.border, RoundedCornerShape(20.dp))
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFEF4444).copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.ErrorOutline,
                    contentDescription = null,
                    tint = Color(0xFFEF4444),
                    modifier = Modifier.size(30.dp)
                )
            }

            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = colors.textPrimary
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary
            )

            Button(
                onClick = onRetry,
                colors = ButtonDefaults.buttonColors(containerColor = colors.primary),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(if (showRetryId) "Retry AniList ID Lookup" else "Retry Page")
            }

            OutlinedButton(
                onClick = onOpenMovieBoxFallback,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Try MovieBox Mirrors")
            }

            if (extraActionLabel != null && onExtraAction != null) {
                TextButton(onClick = onExtraAction, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(extraActionLabel, color = colors.textSecondary)
                }
            }

            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                Text("Go Back", color = colors.textSecondary)
            }
        }
    }
}
