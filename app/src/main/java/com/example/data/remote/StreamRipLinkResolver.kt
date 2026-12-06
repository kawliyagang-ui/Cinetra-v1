package com.example.data.remote

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.data.model.MovieBoxDownloadOption
import com.example.data.model.PreferredDownloadQuality
import com.example.data.model.StreamRipUrlPolicy
import com.example.ui.components.PlayerControlsPolicy
import com.example.ui.components.WebViewFullscreenHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Thrown when StreamRip serves a webpage without any accessible direct downloadable video URL.
 */
class StreamRipWebpageOnlyException(message: String) : IOException(message)

data class ResolvedStreamRipOption(
    val downloadUrl: String,
    val resolution: Int = 720,
    val qualityLabel: String = "StreamRip HD",
    val format: String = "MP4",
    val sizeBytes: Long = 0L,
    val mimeType: String = "",
    val contentDisposition: String = "",
    val refererHeader: String = StreamRipUrlPolicy.WEBSITE_URL,
    val userAgentHeader: String = MovieBoxDownloadOption.DEFAULT_USER_AGENT,
    val cookieHeader: String = ""
)

/**
 * Resolves actual downloadable binary video file URLs from StreamRip episode/movie pages
 * (`https://streamrip.fun/...`) without falsely treating HTML pages or streaming playlists
 * as completed video files.
 */
object StreamRipLinkResolver {

    private val webViewProbeMutex = Mutex()

    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val urlRegex = Regex(
        """(https?://[^\s"'<>\\`]+|//[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}/[^\s"'<>\\`]+)"""
    )
    private val resolutionRegex = Regex("""(?:^|[^0-9])(2160|1440|1080|720|480|360)p?(?:[^0-9]|$)""", RegexOption.IGNORE_CASE)
    private val endpointHintRegex = Regex(
        """["']((?:https?://|/)[^"'\s<>]*(?:api|download|mirror|source|stream|links|file)[^"'\s<>]*)["']""",
        RegexOption.IGNORE_CASE
    )

    fun isStreamRipPageUrl(url: String): Boolean {
        val clean = url.trim()
        if (clean.isBlank()) return false
        val uri = runCatching { URI(clean) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host != "streamrip.fun" && !host.endsWith(".streamrip.fun")) return false
        return !StreamRipUrlPolicy.isDownloadableVideoUrl(clean)
    }

    fun extractCandidateVideoUrls(
        payload: String,
        baseUrl: String = StreamRipUrlPolicy.WEBSITE_URL
    ): List<ResolvedStreamRipOption> {
        if (payload.isBlank()) return emptyList()
        val unescaped = payload
            .replace("\\/", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("&amp;", "&")

        val seen = linkedSetOf<String>()
        val results = mutableListOf<ResolvedStreamRipOption>()

        for (match in urlRegex.findAll(unescaped)) {
            var candidate = match.groupValues[1]
                .trim()
                .trimEnd('.', ',', ';', ')', ']', '}')
            if (candidate.startsWith("//")) {
                val baseScheme = runCatching { URI(baseUrl).scheme }.getOrNull().orEmpty().ifBlank { "https" }
                candidate = "$baseScheme:$candidate"
            }
            if (candidate in seen) continue
            if (!StreamRipUrlPolicy.isDownloadableVideoUrl(candidate)) continue
            if (PlayerControlsPolicy.shouldBlockPlayerSubresource(candidate)) continue

            seen.add(candidate)
            val res = inferResolution(candidate)
            val label = if (res != null) "${res}p" else "StreamRip HD"
            val ext = inferVideoExtension(candidate)
            results.add(
                ResolvedStreamRipOption(
                    downloadUrl = candidate,
                    resolution = res ?: 720,
                    qualityLabel = label,
                    format = ext.uppercase(Locale.US),
                    refererHeader = baseUrl.ifBlank { StreamRipUrlPolicy.WEBSITE_URL }
                )
            )
        }
        return results
    }

    fun pickBestVideoCandidate(
        candidates: List<ResolvedStreamRipOption>,
        preferredQuality: PreferredDownloadQuality = PreferredDownloadQuality.Q720P
    ): ResolvedStreamRipOption? {
        if (candidates.isEmpty()) return null
        val sorted = candidates.sortedWith(
            compareByDescending<ResolvedStreamRipOption> { it.resolution }
                .thenByDescending { it.format.equals("MP4", ignoreCase = true) }
        )
        if (preferredQuality == PreferredDownloadQuality.AUTO) {
            return sorted.firstOrNull()
        }
        return sorted.firstOrNull { it.resolution == preferredQuality.targetResolution }
            ?: sorted.minByOrNull { abs(it.resolution - preferredQuality.targetResolution) }
            ?: sorted.firstOrNull()
    }

    suspend fun resolveDirectDownloadOption(
        context: Context,
        pageUrl: String,
        preferredQuality: PreferredDownloadQuality = PreferredDownloadQuality.Q720P
    ): Result<ResolvedStreamRipOption> = withContext(Dispatchers.IO) {
        val cleanPageUrl = pageUrl.trim()
        if (!cleanPageUrl.startsWith("http://", ignoreCase = true) &&
            !cleanPageUrl.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext Result.failure(
                StreamRipWebpageOnlyException("Invalid StreamRip URL.")
            )
        }

        // Step A: Direct OkHttp probe + follow redirects + HTML/JSON endpoint extraction
        val httpCandidates = mutableListOf<ResolvedStreamRipOption>()
        var lastHttpError: Throwable? = null
        val subEndpoints = linkedSetOf<String>()

        try {
            probeUrlForCandidates(cleanPageUrl, cleanPageUrl)?.let { probeResult ->
                if (probeResult.directOption != null) {
                    return@withContext Result.success(probeResult.directOption)
                }
                httpCandidates += probeResult.embeddedOptions
                subEndpoints += probeResult.discoveredEndpoints
            }
        } catch (err: Throwable) {
            lastHttpError = err
        }

        if (httpCandidates.isEmpty() && subEndpoints.isNotEmpty()) {
            val baseOrigin = originOf(cleanPageUrl)
            val resolvedEndpoints = subEndpoints
                .map { raw -> resolveRelativeUrl(raw, baseOrigin, cleanPageUrl) }
                .filter { url ->
                    url.startsWith("http", ignoreCase = true) &&
                        !PlayerControlsPolicy.shouldBlockPlayerSubresource(url)
                }
                .distinct()
                .take(4)

            for (endpoint in resolvedEndpoints) {
                runCatching {
                    probeUrlForCandidates(endpoint, cleanPageUrl)?.let { nested ->
                        if (nested.directOption != null) {
                            return@withContext Result.success(nested.directOption)
                        }
                        httpCandidates += nested.embeddedOptions
                    }
                }
                if (httpCandidates.isNotEmpty()) break
            }
        }

        pickBestVideoCandidate(httpCandidates, preferredQuality)?.let { chosen ->
            return@withContext Result.success(chosen)
        }

        // Step B: Headless WebView probe (captures JS-generated mirrors & download triggers)
        val webViewOption = runCatching {
            probeViaWebView(
                context = context.applicationContext,
                pageUrl = cleanPageUrl,
                preferredQuality = preferredQuality
            )
        }.getOrNull()
        if (webViewOption != null) {
            return@withContext Result.success(webViewOption)
        }

        val message = if (lastHttpError != null) {
            "Unable to load StreamRip page (${lastHttpError.localizedMessage ?: "network error"})."
        } else {
            "StreamRip only provided a webpage with no accessible direct video file URL. Open the StreamRip page manually to pick a mirror."
        }
        Result.failure(StreamRipWebpageOnlyException(message))
    }

    private data class HttpProbeResult(
        val directOption: ResolvedStreamRipOption? = null,
        val embeddedOptions: List<ResolvedStreamRipOption> = emptyList(),
        val discoveredEndpoints: List<String> = emptyList()
    )

    private fun probeUrlForCandidates(url: String, referer: String): HttpProbeResult? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", MovieBoxDownloadOption.DEFAULT_USER_AGENT)
            .header("Referer", referer)
            .header("Accept", "*/*")
            .get()
            .build()

        probeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("StreamRip returned HTTP ${resp.code}")
            }
            val finalUrl = resp.request.url.toString()
            val contentType = resp.header("Content-Type").orEmpty()
            val contentDisposition = resp.header("Content-Disposition").orEmpty()
            val bodyLen = resp.body?.contentLength() ?: 0L

            if (StreamRipUrlPolicy.isDownloadableVideoUrl(finalUrl, contentType, contentDisposition) &&
                !contentType.contains("html", ignoreCase = true)
            ) {
                val res = inferResolution(finalUrl)
                val ext = inferVideoExtension(finalUrl, contentType, contentDisposition)
                return HttpProbeResult(
                    directOption = ResolvedStreamRipOption(
                        downloadUrl = finalUrl,
                        resolution = res ?: 720,
                        qualityLabel = if (res != null) "${res}p" else "StreamRip HD",
                        format = ext.uppercase(Locale.US),
                        sizeBytes = bodyLen.coerceAtLeast(0L),
                        mimeType = contentType,
                        contentDisposition = contentDisposition,
                        refererHeader = referer
                    )
                )
            }

            val body = resp.body ?: return null
            val bytes = body.byteStream().use { input ->
                val out = ByteArray(1024 * 1024)
                var total = 0
                while (total < out.size) {
                    val read = input.read(out, total, out.size - total)
                    if (read <= 0) break
                    total += read
                }
                out.copyOf(total)
            }
            if (bytes.isEmpty()) return null
            val text = bytes.toString(Charsets.UTF_8)
            val embedded = extractCandidateVideoUrls(text, finalUrl)
            val endpoints = endpointHintRegex.findAll(text)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotBlank() && !it.endsWith(".css", true) && !it.endsWith(".png", true) }
                .distinct()
                .take(6)
                .toList()
            return HttpProbeResult(
                directOption = null,
                embeddedOptions = embedded,
                discoveredEndpoints = endpoints
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun probeViaWebView(
        context: Context,
        pageUrl: String,
        preferredQuality: PreferredDownloadQuality
    ): ResolvedStreamRipOption? = webViewProbeMutex.withLock {
        withTimeoutOrNull(11_000L) {
            val deferred = CompletableDeferred<ResolvedStreamRipOption?>()
            val holder = arrayOfNulls<WebView>(1)
            val rendererGone = AtomicBoolean(false)

            withContext(Dispatchers.Main.immediate) {
                runCatching {
                    WebViewFullscreenHost.trimHostMemoryForWebView(context)
                    val wv = WebView(context.applicationContext)
                    holder[0] = wv
                    WebViewFullscreenHost.configureHeadlessScraperWebView(wv)
                    CookieManager.getInstance().apply {
                        setAcceptCookie(true)
                        setAcceptThirdPartyCookies(wv, true)
                    }
                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        loadWithOverviewMode = true
                        useWideViewPort = true
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        userAgentString = MovieBoxDownloadOption.DEFAULT_USER_AGENT
                    }

                    wv.setDownloadListener { dlUrl, ua, contentDisposition, mimeType, contentLength ->
                        if (!rendererGone.get() &&
                            !deferred.isCompleted &&
                            StreamRipUrlPolicy.isDownloadableVideoUrl(dlUrl, mimeType, contentDisposition)
                        ) {
                            val cookies = runCatching {
                                CookieManager.getInstance().getCookie(dlUrl).orEmpty()
                            }.getOrDefault("")
                            val res = inferResolution(dlUrl)
                            val ext = inferVideoExtension(dlUrl, mimeType.orEmpty(), contentDisposition.orEmpty())
                            deferred.complete(
                                ResolvedStreamRipOption(
                                    downloadUrl = dlUrl,
                                    resolution = res ?: 720,
                                    qualityLabel = if (res != null) "${res}p" else "StreamRip HD",
                                    format = ext.uppercase(Locale.US),
                                    sizeBytes = contentLength.coerceAtLeast(0L),
                                    mimeType = mimeType.orEmpty(),
                                    contentDisposition = contentDisposition.orEmpty(),
                                    refererHeader = pageUrl,
                                    userAgentHeader = ua?.takeIf { it.isNotBlank() } ?: MovieBoxDownloadOption.DEFAULT_USER_AGENT,
                                    cookieHeader = cookies
                                )
                            )
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString().orEmpty()
                            if (PlayerControlsPolicy.shouldBlockPlayerSubresource(reqUrl)) {
                                return WebViewFullscreenHost.emptyBlockedResponse()
                            }
                            if (!rendererGone.get() &&
                                !deferred.isCompleted &&
                                StreamRipUrlPolicy.isDownloadableVideoUrl(reqUrl)
                            ) {
                                val cookies = runCatching {
                                    CookieManager.getInstance().getCookie(reqUrl).orEmpty()
                                }.getOrDefault("")
                                val res = inferResolution(reqUrl)
                                val ext = inferVideoExtension(reqUrl)
                                deferred.complete(
                                    ResolvedStreamRipOption(
                                        downloadUrl = reqUrl,
                                        resolution = res ?: 720,
                                        qualityLabel = if (res != null) "${res}p" else "StreamRip HD",
                                        format = ext.uppercase(Locale.US),
                                        refererHeader = pageUrl,
                                        cookieHeader = cookies
                                    )
                                )
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (rendererGone.get() ||
                                deferred.isCompleted ||
                                WebViewFullscreenHost.isDestroyed(view)
                            ) {
                                return
                            }
                            view?.evaluateJavascript(
                                """
                                (function(){
                                  try {
                                    var out = [];
                                    document.querySelectorAll('a[href],video,video source,[data-url],[data-href]').forEach(function(el){
                                      var u = el.href || el.src || el.getAttribute('data-url') || el.getAttribute('data-href') || '';
                                      if(u) out.push(u);
                                    });
                                    return JSON.stringify(out);
                                  } catch(e){ return '[]'; }
                                })();
                                """.trimIndent()
                            ) { jsonRaw ->
                                if (!rendererGone.get() &&
                                    !deferred.isCompleted &&
                                    !jsonRaw.isNullOrBlank() &&
                                    jsonRaw != "null"
                                ) {
                                    val candidates = extractCandidateVideoUrls(jsonRaw, url ?: pageUrl)
                                    pickBestVideoCandidate(candidates, preferredQuality)?.let { best ->
                                        val cookies = runCatching {
                                            CookieManager.getInstance().getCookie(best.downloadUrl).orEmpty()
                                        }.getOrDefault("")
                                        deferred.complete(best.copy(cookieHeader = cookies))
                                    }
                                }
                            }
                        }

                        @TargetApi(Build.VERSION_CODES.O)
                        override fun onRenderProcessGone(
                            view: WebView?,
                            detail: RenderProcessGoneDetail?
                        ): Boolean {
                            rendererGone.set(true)
                            holder[0] = null
                            WebViewFullscreenHost.trimHostMemoryForWebView(view?.context ?: context)
                            WebViewFullscreenHost.safelyDestroyWebView(view, rendererAlreadyGone = true)
                            if (!deferred.isCompleted) {
                                deferred.complete(null)
                            }
                            return true
                        }
                    }

                    wv.loadUrl(pageUrl)
                }.onFailure {
                    if (!deferred.isCompleted) deferred.complete(null)
                }
            }

            try {
                // Poll briefly if JS renders asynchronously after initial page load
                for (step in 0 until 10) {
                    if (deferred.isCompleted || rendererGone.get()) break
                    delay(900L)
                }
                if (deferred.isCompleted) deferred.await() else null
            } finally {
                withContext(Dispatchers.Main.immediate) {
                    val wv = holder[0]
                    holder[0] = null
                    WebViewFullscreenHost.safelyDestroyWebView(wv, rendererAlreadyGone = rendererGone.get())
                }
            }
        }
    }

    private fun inferResolution(url: String): Int? {
        return resolutionRegex.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun inferVideoExtension(
        url: String,
        mimeType: String = "",
        contentDisposition: String = ""
    ): String {
        val dispName = StreamRipUrlPolicy.extractFilenameFromContentDisposition(contentDisposition).orEmpty()
            .lowercase(Locale.US)
        val cleanPath = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        val cleanMime = mimeType.substringBefore(';').trim().lowercase(Locale.US)
        return when {
            dispName.endsWith(".mkv") || cleanPath.endsWith(".mkv") || cleanMime.contains("matroska") -> "mkv"
            dispName.endsWith(".webm") || cleanPath.endsWith(".webm") || cleanMime.contains("webm") -> "webm"
            dispName.endsWith(".mov") || cleanPath.endsWith(".mov") || cleanMime.contains("quicktime") -> "mov"
            dispName.endsWith(".avi") || cleanPath.endsWith(".avi") || cleanMime.contains("msvideo") -> "avi"
            else -> "mp4"
        }
    }

    private fun originOf(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return StreamRipUrlPolicy.WEBSITE_URL.trimEnd('/')
        val scheme = uri.scheme ?: "https"
        val host = uri.host ?: return StreamRipUrlPolicy.WEBSITE_URL.trimEnd('/')
        val port = if (uri.port > 0 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
        return "$scheme://$host$port"
    }

    private fun resolveRelativeUrl(raw: String, origin: String, baseUrl: String): String {
        return when {
            raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true) -> raw
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "$origin$raw"
            else -> baseUrl.substringBeforeLast('/') + "/" + raw
        }
    }
}
