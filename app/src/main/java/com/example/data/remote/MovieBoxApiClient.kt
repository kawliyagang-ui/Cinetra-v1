package com.example.data.remote

import com.example.data.model.EpisodeInfo
import com.example.data.model.MediaItem
import com.example.data.model.MovieBoxDownloadBundle
import com.example.data.model.MovieBoxDownloadOption
import com.example.data.model.MovieBoxLanguageGroup
import com.example.data.model.MovieBoxSubject
import com.example.data.model.MovieBoxSubjectDetail
import com.example.data.model.MovieBoxSubtitleOption
import com.example.data.model.PreferredDownloadQuality
import com.example.data.model.SeasonInfo
import com.example.data.model.TmdbCanonicalMetadata
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

object MovieBoxApiClient {
    const val DEFAULT_HOST = "https://api6.aoneroom.com"

    val MOBILE_BACKEND_HOSTS = listOf(
        "https://api6.aoneroom.com",
        "https://api4.aoneroom.com",
        "https://api4sg.aoneroom.com",
        "https://api5.aoneroom.com",
        "https://api.inmoviebox.com",
        "https://api3.aoneroom.com",
        "https://api7.aoneroom.com"
    )

    val H5_MIRROR_HOSTS = listOf(
        "https://h5.inmoviebox.com",
        "https://123movienow.cc",
        "https://fmoviesunblocked.net",
        "https://movieboxapp.in",
        "https://themoviebox.xyz",
        "https://movie-box.co",
        "https://moviebox.ph"
    )

    val MIRROR_HOSTS = MOBILE_BACKEND_HOSTS + listOf(
        "https://h5.inmoviebox.com",
        "https://123movienow.cc"
    )

    private val LEGACY_BROKEN_HOSTS = setOf(
        "https://h5-api.aoneroom.com",
        "https://h5.aoneroom.com",
        "https://moviebox.ng"
    )

    private val BAIT_URL_MARKERS = listOf(
        "b164fbfb4347792950bdfbfb563d39d9",
        "80da52722ee7de7a4303290af6783424",
        "2022/08/11/5970c1ffed2920c3b2d80da029fe3944",
        "fzmovies",
        "macdn.aoneroom.com",
        "/other/"
    )

    private const val GSLB_CONVERT_URL = "https://gslb.shalltry.com/gslb/domain/convert"
    private const val H5_UNLOCK_API_HOST = "https://h5-api.aoneroom.com"
    private const val VIDEODOWNLOADER_REFERER = MovieBoxDownloadOption.DEFAULT_REFERER
    private const val VIDEODOWNLOADER_ORIGIN = "https://videodownloader.site"
    private const val H5_UNLOCK_CLIENT_INFO = "{\"timezone\":\"Africa/Nairobi\"}"
    private const val H5_SESSION_CLIENT_INFO = "{\"timezone\":\"UTC\"}"
    private const val H5_DESKTOP_USER_AGENT = MovieBoxDownloadOption.DEFAULT_USER_AGENT

    private const val MOBILE_CLIENT_BUILD = "50020117"
    const val MOBILE_USER_AGENT_VALUE =
        "com.community.oneroom/50020117 (Linux; U; Android 13; en_US; 23078RKD5C; Build/TQ2A.230405.003; Cronet/135.0.7012.3)"
    private const val MOBILE_USER_AGENT = MOBILE_USER_AGENT_VALUE
    private const val HMAC_SECRET_BASE64 = "76iRl07s0xSN9jqmEWAt79EBJZulIQIsV64FZr2O"
    private val hmacSecretBytes: ByteArray by lazy {
        HMAC_SECRET_BASE64.decodeBase64()?.toByteArray()
            ?: HMAC_SECRET_BASE64.toByteArray(Charsets.UTF_8)
    }

    private val mobileClientInfoHeader: String by lazy {
        val randomBytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val deviceId = randomBytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
        val gaid = UUID.randomUUID().toString()
        "{\"package_name\":\"com.community.oneroom\",\"version_name\":\"4.0.01.0813.03\",\"version_code\":50020117,\"os\":\"android\",\"os_version\":\"13\",\"install_ch\":\"ps\",\"device_id\":\"$deviceId\",\"install_store\":\"ps\",\"gaid\":\"$gaid\",\"brand\":\"Redmi\",\"model\":\"23078RKD5C\",\"system_language\":\"en\",\"net\":\"NETWORK_WIFI\",\"region\":\"US\",\"timezone\":\"Asia/Kolkata\",\"sp_code\":\"40401\",\"X-Play-Mode\":\"2\"}"
    }

    private val JSON_MEDIA_TYPE = "application/json".toMediaType()

    private val moshi: Moshi = Moshi.Builder()
        .add(KotlinJsonAdapterFactory())
        .build()

    private val mapAdapter = moshi.adapter<Map<String, Any?>>(
        Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
    )

    private const val HOST_FAILURE_COOLDOWN_MS = 90_000L
    private const val RESOLVED_SUBJECT_CACHE_TTL_MS = 15L * 60_000L

    private data class CachedResolvedSubject(
        val subject: MovieBoxSubject,
        val cachedAtMs: Long
    )

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gslbWarmupStarted = AtomicBoolean(false)
    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()
    private val h5TokenByHost = ConcurrentHashMap<String, String>()
    private val mobileTokenByHost = ConcurrentHashMap<String, String>()
    private val subjectDetailCache = ConcurrentHashMap<String, MovieBoxSubject>()
    private val subjectFullDetailCache = ConcurrentHashMap<String, MovieBoxSubjectDetail>()
    private val subjectDubsCache = ConcurrentHashMap<String, List<MovieBoxSubject>>()
    private val resolvedSubjectCache = ConcurrentHashMap<String, CachedResolvedSubject>()
    private val hostFailedUntilMs = ConcurrentHashMap<String, Long>()
    @Volatile
    private var lastWorkingMobileHost: String = ""
    @Volatile
    private var lastWorkingH5Host: String = ""
    @Volatile
    private var cachedGslbHosts: List<String> = emptyList()
    @Volatile
    private var lastGslbRefreshMs: Long = 0L

    private val inMemoryCookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val hostCookies = cookieStore.getOrPut(url.host) { mutableListOf() }
            synchronized(hostCookies) {
                for (cookie in cookies) {
                    hostCookies.removeAll { it.name == cookie.name }
                    if (cookie.expiresAt >= System.currentTimeMillis()) {
                        hostCookies.add(cookie)
                    }
                    if (cookie.name == "token" && cookie.value.isNotBlank()) {
                        val origin = "${url.scheme}://${url.host}"
                        h5TokenByHost.putIfAbsent(origin, cookie.value)
                    }
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val hostCookies = cookieStore[url.host] ?: return emptyList()
            val now = System.currentTimeMillis()
            synchronized(hostCookies) {
                hostCookies.removeAll { it.expiresAt < now }
                return hostCookies.filter { it.matches(url) }
            }
        }
    }

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(inMemoryCookieJar)
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 48
                maxRequestsPerHost = 12
            }
        )
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .build()

    fun normalizeHostUrl(raw: String?): String {
        val trimmed = raw?.trim().orEmpty().trimEnd('/')
        if (trimmed.isBlank()) return DEFAULT_HOST
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
        return withScheme.trimEnd('/')
    }

    fun upgradeLegacyHostIfNeeded(raw: String?): String {
        val normalized = normalizeHostUrl(raw)
        return if (normalized in LEGACY_BROKEN_HOSTS) DEFAULT_HOST else normalized
    }

    fun isMobileBackendHost(hostUrl: String): Boolean {
        val hostOnly = runCatching { URI(normalizeHostUrl(hostUrl)).host.orEmpty() }
            .getOrDefault("")
            .lowercase(Locale.ROOT)
        if (hostOnly.isBlank()) return false
        if (hostOnly.startsWith("h5.") || hostOnly.startsWith("h5-")) return false
        return hostOnly.endsWith("aoneroom.com") || hostOnly.endsWith("inmoviebox.com")
    }

    fun isBaitOrBlockedUrl(url: String): Boolean {
        val clean = url.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return true
        return BAIT_URL_MARKERS.any { clean.contains(it) }
    }

    fun isUnhostedHlsUrl(url: String): Boolean {
        val clean = url.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return false
        val pathOnly = clean.substringBefore('?')
        val isMovieBoxCdn = clean.contains("hakunaymatata.com") || clean.contains("aoneroom.com")
        return isMovieBoxCdn && (pathOnly.contains("/hls/") || pathOnly.endsWith(".m3u8"))
    }

    fun decodeEdgeCacheUrlPrefix(cookieHeader: String): String? {
        if (cookieHeader.isBlank()) return null
        val match = Regex("urlprefix=([^;:&,\\s]+)", RegexOption.IGNORE_CASE).find(cookieHeader)
            ?: return null
        val encoded = match.groupValues[1].trim()
        if (encoded.isBlank()) return null
        val normalizedB64 = encoded.replace('-', '+').replace('_', '/').let { b64 ->
            val rem = b64.length % 4
            if (rem == 0) b64 else b64 + "=".repeat(4 - rem)
        }
        val decoded = normalizedB64.decodeBase64()?.utf8()?.trim().orEmpty()
        return decoded.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        }
    }

    data class FailedResourceHint(
        val resourceId: String,
        val failUrl: String
    )

    fun markHostSuccess(hostUrl: String) {
        val norm = normalizeHostUrl(hostUrl)
        if (norm.isBlank() || norm in LEGACY_BROKEN_HOSTS) return
        hostFailedUntilMs.remove(norm)
        if (isMobileBackendHost(norm)) {
            lastWorkingMobileHost = norm
        } else {
            lastWorkingH5Host = norm
        }
    }

    fun markHostFailure(hostUrl: String, nowMs: Long = System.currentTimeMillis()) {
        val norm = normalizeHostUrl(hostUrl)
        if (norm.isBlank()) return
        hostFailedUntilMs[norm] = nowMs + HOST_FAILURE_COOLDOWN_MS
        if (lastWorkingMobileHost == norm) lastWorkingMobileHost = ""
        if (lastWorkingH5Host == norm) lastWorkingH5Host = ""
    }

    fun orderCandidateHosts(
        baseHosts: List<String>,
        explicitCustomHost: String = "",
        lastWorkingMobileHost: String = this.lastWorkingMobileHost,
        lastWorkingH5Host: String = this.lastWorkingH5Host,
        failedUntilByHost: Map<String, Long> = hostFailedUntilMs,
        nowMs: Long = System.currentTimeMillis()
    ): List<String> {
        val distinct = baseHosts.distinct()
        val explicitNorm = explicitCustomHost.trim().takeIf { it.isNotBlank() }?.let { normalizeHostUrl(it) }
        val stickyMobile = lastWorkingMobileHost.trim().takeIf { it.isNotBlank() }?.let { normalizeHostUrl(it) }
        val stickyH5 = lastWorkingH5Host.trim().takeIf { it.isNotBlank() }?.let { normalizeHostUrl(it) }

        return distinct.sortedWith(
            compareBy<String>(
                { host ->
                    when {
                        explicitNorm != null && host == explicitNorm && host !in LEGACY_BROKEN_HOSTS -> 0
                        isMobileBackendHost(host) -> 1
                        host !in LEGACY_BROKEN_HOSTS -> 2
                        else -> 3
                    }
                },
                { host ->
                    val failedUntil = failedUntilByHost[host] ?: 0L
                    if (failedUntil > nowMs && host != explicitNorm) 1 else 0
                },
                { host ->
                    when {
                        host == stickyMobile || host == stickyH5 -> 0
                        else -> 1
                    }
                }
            )
        )
    }

    fun candidateHosts(customHost: String?): List<String> {
        val custom = customHost?.trim().orEmpty()
        val raw = buildList {
            if (custom.isNotBlank()) {
                val normalized = normalizeHostUrl(custom)
                if (normalized !in LEGACY_BROKEN_HOSTS) {
                    add(normalized)
                }
            }
            addAll(MOBILE_BACKEND_HOSTS)
            addAll(cachedGslbHosts)
            addAll(H5_MIRROR_HOSTS)
            if (custom.isNotBlank()) {
                val normalized = normalizeHostUrl(custom)
                if (normalized in LEGACY_BROKEN_HOSTS) {
                    add(normalized)
                }
            }
        }
        return orderCandidateHosts(baseHosts = raw, explicitCustomHost = custom)
    }

    private fun triggerGslbWarmupAsync() {
        val now = System.currentTimeMillis()
        if (cachedGslbHosts.isNotEmpty() && now - lastGslbRefreshMs < 15 * 60_000L) return
        if (!gslbWarmupStarted.compareAndSet(false, true)) return
        backgroundScope.launch {
            runCatching { refreshGslbHostsIfNeeded(force = false) }
            gslbWarmupStarted.set(false)
        }
    }

    fun computeClientToken(timestampMillis: Long): String {
        val reversedMd5 = md5Hex(timestampMillis.toString().reversed().toByteArray(Charsets.UTF_8))
        return "$timestampMillis,$reversedMd5"
    }

    fun computeTrSignature(
        method: String,
        url: String,
        body: String? = null,
        timestampMillis: Long
    ): String {
        val uri = runCatching { URI(url) }.getOrNull()
        val rawPath = uri?.rawPath?.takeIf { it.isNotBlank() } ?: run {
            val noScheme = url.substringAfter("://", url)
            val idx = noScheme.indexOf('/')
            if (idx >= 0) noScheme.substring(idx).substringBefore('?') else "/"
        }
        val rawQuery = uri?.rawQuery
            ?: url.substringAfter('?', "").takeIf { url.contains('?') && it.isNotBlank() }

        val canonicalPathAndQuery = if (!rawQuery.isNullOrBlank()) {
            val sortedParams = TreeMap<String, MutableList<String>>()
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val eqIdx = pair.indexOf('=')
                val kRaw = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
                val vRaw = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
                val k = runCatching { URLDecoder.decode(kRaw, "UTF-8") }.getOrDefault(kRaw)
                val v = runCatching { URLDecoder.decode(vRaw, "UTF-8") }.getOrDefault(vRaw)
                sortedParams.getOrPut(k) { mutableListOf() }.add(v)
            }
            val joined = buildList {
                for ((k, values) in sortedParams) {
                    for (v in values) {
                        add("$k=$v")
                    }
                }
            }.joinToString("&")
            if (joined.isNotEmpty()) "$rawPath?$joined" else rawPath
        } else {
            rawPath
        }

        val bodyBytes = if (!body.isNullOrEmpty()) body.toByteArray(Charsets.UTF_8) else ByteArray(0)
        val lenStr = if (bodyBytes.isNotEmpty()) bodyBytes.size.toString() else ""
        val bodyMd5Hex = if (bodyBytes.isNotEmpty()) {
            val capped = minOf(bodyBytes.size, 102_400)
            md5Hex(bodyBytes, 0, capped)
        } else {
            ""
        }

        val canonicalString = listOf(
            method.uppercase(Locale.ROOT),
            "application/json",
            "application/json",
            lenStr,
            timestampMillis.toString(),
            bodyMd5Hex,
            canonicalPathAndQuery
        ).joinToString("\n")

        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(hmacSecretBytes, "HmacMD5"))
        val digestBytes = mac.doFinal(canonicalString.toByteArray(Charsets.UTF_8))
        val sigBase64 = digestBytes.toByteString().base64()
        return "$timestampMillis|2|$sigBase64"
    }

    suspend fun searchSubjects(
        query: String,
        mediaType: String = "all",
        page: Int = 1,
        perPage: Int = 20,
        customHost: String = ""
    ): Result<List<MovieBoxSubject>> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) {
            return@withContext Result.failure(
                IllegalArgumentException("Enter a movie or series title to search.")
            )
        }
        val subjectType = when {
            mediaType.equals("movie", ignoreCase = true) -> 1
            mediaType.equals("tv", ignoreCase = true) -> 2
            else -> 0
        }
        val payloadJson = mapAdapter.toJson(
            mapOf(
                "keyword" to cleanQuery,
                "page" to page.coerceAtLeast(1),
                "perPage" to perPage.coerceIn(1, 30),
                "subjectType" to subjectType
            )
        )
        val encodedQuery = URLEncoder.encode(cleanQuery, "UTF-8")
        var lastError: Throwable? = null

        triggerGslbWarmupAsync()

        val initialHosts = candidateHosts(customHost)
        suspend fun tryHostList(hostsToTry: List<String>): Result<List<MovieBoxSubject>>? {
            for (host in hostsToTry) {
                if (isMobileBackendHost(host)) {
                    val mobileEndpoint = "$host/wefeed-mobile-bff/subject-api/search"
                    runCatching {
                        val (code, body) = executeMobileSigned(
                            host = host,
                            url = mobileEndpoint,
                            postJson = payloadJson
                        )
                        if (code !in 200..299) {
                            throw IllegalStateException("HTTP $code from $host")
                        }
                        val parsed = parseSearchResponseJson(body, host)
                        if (parsed.isNotEmpty() || isSuccessfulApiPayload(body)) {
                            markHostSuccess(host)
                            return Result.success(deduplicateSearchSubjects(parsed))
                        }
                    }.onFailure {
                        markHostFailure(host)
                        lastError = it
                    }
                    continue
                }

                val postEndpoints = listOf(
                    "$host/wefeed-h5api-bff/subject/search",
                    "$host/wefeed-h5-api/subject/search"
                )
                for (endpoint in postEndpoints) {
                    runCatching {
                        val (code, body) = executeH5WithSession(
                            host = host,
                            url = endpoint,
                            referer = "$host/",
                            postJson = payloadJson
                        )
                        if (code !in 200..299) {
                            throw IllegalStateException("HTTP $code from $host")
                        }
                        val parsed = parseSearchResponseJson(body, host)
                        if (parsed.isNotEmpty() || isSuccessfulApiPayload(body)) {
                            markHostSuccess(host)
                            return Result.success(deduplicateSearchSubjects(parsed))
                        }
                    }.onFailure {
                        markHostFailure(host)
                        lastError = it
                    }
                }

                val getEndpoints = listOf(
                    "$host/api/search?keyword=$encodedQuery&q=$encodedQuery&page=${page.coerceAtLeast(1)}",
                    "$host/search?keyword=$encodedQuery"
                )
                for (endpoint in getEndpoints) {
                    runCatching {
                        val (code, body) = executeH5WithSession(
                            host = host,
                            url = endpoint,
                            referer = "$host/"
                        )
                        if (code !in 200..299) {
                            throw IllegalStateException("HTTP $code from $host")
                        }
                        val parsed = parseSearchResponseJson(body, host)
                        if (parsed.isNotEmpty()) {
                            markHostSuccess(host)
                            return Result.success(deduplicateSearchSubjects(parsed))
                        }
                    }.onFailure {
                        markHostFailure(host)
                        lastError = it
                    }
                }
            }
            return null
        }

        tryHostList(initialHosts)?.let { return@withContext it }

        // Only block on GSLB discovery as fallback if all primary hosts failed
        refreshGslbHostsIfNeeded(force = true)
        val extraGslbHosts = cachedGslbHosts.filterNot { it in initialHosts }
        if (extraGslbHosts.isNotEmpty()) {
            tryHostList(extraGslbHosts)?.let { return@withContext it }
        }

        Result.failure(
            lastError ?: IllegalStateException(
                "Download server unreachable. Check your network and try again."
            )
        )
    }

    data class CandidateVerificationResult(
        val isVerifiedCompatible: Boolean,
        val isIdVerified: Boolean,
        val score: Int,
        val rejectionReason: String = ""
    )

    suspend fun resolveSubjectForMedia(
        media: MediaItem,
        customHost: String = "",
        season: Int = 1,
        canonicalMetadata: TmdbCanonicalMetadata? = null
    ): Result<MovieBoxSubject> = withContext(Dispatchers.IO) {
        val safeSeason = if (media.mediaType.equals("tv", ignoreCase = true)) {
            season.coerceAtLeast(1)
        } else {
            1
        }
        val directId = media.vidlyId.trim().takeIf {
            it.isNotBlank() &&
                !it.startsWith("http://", ignoreCase = true) &&
                !it.startsWith("https://", ignoreCase = true) &&
                it != media.resolvedTmdbId()?.toString()
        } ?: media.resolvedSubjectId()?.takeIf { it != media.resolvedTmdbId()?.toString() }
        val subjectCacheKey = buildString {
            append(directId ?: media.resolvedTmdbId()?.toString() ?: media.id)
            append('_')
            append(if (media.mediaType.equals("tv", ignoreCase = true)) "tv" else "movie")
            append("_s").append(safeSeason)
            append('_').append(customHost.trim())
        }
        val now = System.currentTimeMillis()
        resolvedSubjectCache[subjectCacheKey]?.let { cached ->
            if (now - cached.cachedAtMs <= RESOLVED_SUBJECT_CACHE_TTL_MS) {
                return@withContext Result.success(cached.subject)
            } else {
                resolvedSubjectCache.remove(subjectCacheKey)
            }
        }

        if (directId != null) {
            val directCandidate = buildSubjectFromMedia(media, directId)
            val detailedDirect = fetchSubjectDetailMetadata(directCandidate, customHost)
            val seasonAvailable = !media.mediaType.equals("tv", ignoreCase = true) ||
                detailedDirect.availableSeasons.isEmpty() ||
                safeSeason in detailedDirect.availableSeasons
            if (seasonAvailable && (detailedDirect.detailPath.isNotBlank() || detailedDirect.imdbId.isNotBlank())) {
                resolvedSubjectCache[subjectCacheKey] = CachedResolvedSubject(detailedDirect, now)
                return@withContext Result.success(detailedDirect)
            }
        }

        val resolution = searchAndVerifyCandidates(
            media = media,
            season = safeSeason,
            customHost = customHost,
            canonicalMetadata = canonicalMetadata
        )
        val best = resolution.bestSubject
        if (best != null) {
            resolvedSubjectCache[subjectCacheKey] = CachedResolvedSubject(best, now)
            return@withContext Result.success(best)
        }
        Result.failure(
            resolution.error ?: NoSuchElementException(
                buildNotFoundMessage(media, safeSeason)
            )
        )
    }

    suspend fun resolveMultiLanguageDownloadBundle(
        media: MediaItem,
        season: Int = 1,
        episode: Int = 1,
        customHost: String = ""
    ): Result<MovieBoxDownloadBundle> = withContext(Dispatchers.IO) {
        val isTv = media.mediaType.equals("tv", ignoreCase = true)
        val safeSeason = if (isTv) season.coerceAtLeast(1) else 1
        val safeEpisode = if (isTv) episode.coerceAtLeast(1) else 1

        val directId = media.resolvedSubjectId()?.takeIf { it != media.resolvedTmdbId()?.toString() }
        if (directId != null) {
            val directCandidate = buildSubjectFromMedia(media, directId)
            val directDetailed = fetchSubjectDetailMetadata(directCandidate, customHost)
            val seasonAvailable = !isTv ||
                directDetailed.availableSeasons.isEmpty() ||
                safeSeason in directDetailed.availableSeasons
            if (seasonAvailable) {
                val directBundleRes = fetchMultiLanguageDownloadBundleForSubject(
                    subject = directDetailed,
                    season = safeSeason,
                    episode = safeEpisode,
                    isTv = isTv || directDetailed.subjectType == 2,
                    customHost = customHost
                )
                if (directBundleRes.isSuccess && directBundleRes.getOrNull()?.options?.isNotEmpty() == true) {
                    return@withContext directBundleRes
                }
            }
        }

        val resolution = searchAndVerifyCandidates(
            media = media,
            season = safeSeason,
            customHost = customHost
        )
        val bestSubject = resolution.bestSubject
            ?: return@withContext Result.failure(
                resolution.error ?: NoSuchElementException(
                    buildNotFoundMessage(media, safeSeason)
                )
            )

        val resolvedIsTv = isTv || bestSubject.subjectType == 2
        val matchingVariants = collectSameTitleLanguageVariants(
            media = media,
            primarySubject = bestSubject,
            candidates = resolution.candidates,
            targetSeason = safeSeason
        )
        val detailDubs = fetchSubjectDetailDubs(bestSubject, customHost)

        val combinedSubjects = buildList {
            add(bestSubject)
            addAll(detailDubs)
            addAll(matchingVariants)
        }.distinctBy { it.subjectId }.take(6)

        if (combinedSubjects.size <= 1) {
            return@withContext fetchDownloadBundle(
                subject = bestSubject,
                season = safeSeason,
                episode = safeEpisode,
                isTv = resolvedIsTv,
                customHost = customHost
            )
        }

        val results = coroutineScope {
            combinedSubjects.map { subj ->
                async {
                    subj to fetchDownloadBundle(
                        subject = subj,
                        season = safeSeason,
                        episode = safeEpisode,
                        isTv = resolvedIsTv,
                        customHost = customHost
                    ).getOrNull()
                }
            }.awaitAll()
        }

        val successfulBundles = results.mapNotNull { (subj, bundle) ->
            bundle?.takeIf { it.options.isNotEmpty() }?.let { subj to it }
        }
        if (successfulBundles.isEmpty()) {
            return@withContext fetchDownloadBundle(
                subject = bestSubject,
                season = safeSeason,
                episode = safeEpisode,
                isTv = resolvedIsTv,
                customHost = customHost
            )
        }

        return@withContext Result.success(
            mergeLanguageBundles(
                primarySubject = bestSubject,
                bundlesWithSubjects = successfulBundles,
                season = if (resolvedIsTv) safeSeason else 1,
                episode = if (resolvedIsTv) safeEpisode else 1
            )
        )
    }

    private fun buildSubjectFromMedia(media: MediaItem, subjectId: String): MovieBoxSubject {
        val isTv = media.mediaType.equals("tv", ignoreCase = true)
        return MovieBoxSubject(
            subjectId = subjectId,
            subjectType = if (isTv) 2 else 1,
            title = media.title,
            description = media.overview,
            releaseDate = media.releaseDate,
            imdbRating = if (media.voteAverage > 0.0) String.format(Locale.US, "%.1f", media.voteAverage) else "",
            detailPath = media.detailPath,
            coverUrl = media.fullPosterUrl.ifBlank { media.posterPath },
            backdropUrl = media.fullBackdropUrl.ifBlank { media.backdropPath },
            hasResource = true,
            sourceHost = media.sourceHost,
            language = media.originalLanguage,
            imdbId = media.imdbId,
            originalTitle = media.originalTitle,
            availableSeasons = media.seasons.map { it.seasonNumber }.filter { it > 0 }.distinct().sorted(),
            genres = media.genres,
            originCountry = media.originCountry,
            certification = media.certification,
            popularity = media.popularity,
            trailerYoutubeKey = media.trailerYoutubeKey,
            numberOfSeasons = media.numberOfSeasons,
            episodesPerSeason = media.episodesPerSeason,
            seasons = media.seasons
        )
    }

    private data class CandidateResolutionOutcome(
        val bestSubject: MovieBoxSubject? = null,
        val candidates: List<MovieBoxSubject> = emptyList(),
        val error: Throwable? = null
    )

    private suspend fun searchAndVerifyCandidates(
        media: MediaItem,
        season: Int,
        customHost: String,
        canonicalMetadata: TmdbCanonicalMetadata? = null
    ): CandidateResolutionOutcome = coroutineScope {
        val isTv = media.mediaType.equals("tv", ignoreCase = true)
        val primaryQueries = buildPrimarySearchQueries(media)
        val allCandidates = linkedMapOf<String, MovieBoxSubject>()
        var lastError: Throwable? = null

        suspend fun runQueryAndCollect(query: String, mediaTypeFilter: String) {
            val res = searchSubjects(
                query = query,
                mediaType = mediaTypeFilter,
                customHost = customHost
            )
            val found = res.getOrNull().orEmpty()
            if (found.isNotEmpty()) {
                found.forEach { subj ->
                    val existing = allCandidates[subj.subjectId]
                    allCandidates[subj.subjectId] = if (existing != null) mergeSubjectMetadata(existing, subj) else subj
                }
            } else if (lastError == null) {
                lastError = res.exceptionOrNull()
            }
        }

        for (query in primaryQueries) {
            runQueryAndCollect(query, media.mediaType)
            val preliminary = pickBestVerifiedSubjectCandidate(
                media = media,
                candidates = allCandidates.values.toList(),
                targetSeason = season,
                canonical = canonicalMetadata
            )
            if (preliminary != null && (preliminary.subjectId == media.resolvedSubjectId() || preliminary.imdbId.isNotBlank() || preliminary.tmdbId != null)) {
                break
            }
            if (preliminary != null && query == primaryQueries.first()) {
                break
            }
        }

        // For TV season > 1, if no candidate matches that specific season or is unified, also try "Title S2" / "Title Season 2"
        if (isTv && season > 1) {
            val hasSeasonMatchedOrUnified = allCandidates.values.any { cand ->
                val eval = evaluateSubjectCandidate(media, cand, season, canonicalMetadata)
                if (!eval.isVerifiedCompatible) return@any false
                val explicitSeason = extractSeasonNumberFromTitle(cand.title)
                val range = extractSeasonRangeFromTitle(cand.title)
                explicitSeason == season ||
                    (range != null && season in range) ||
                    season in cand.availableSeasons ||
                    (explicitSeason == null && range == null)
            }
            if (!hasSeasonMatchedOrUnified) {
                val baseTitle = media.title.trim()
                if (baseTitle.isNotBlank()) {
                    for (seasonQuery in listOf("$baseTitle S$season", "$baseTitle Season $season")) {
                        runQueryAndCollect(seasonQuery, "tv")
                        val matched = allCandidates.values.any { cand ->
                            val eval = evaluateSubjectCandidate(media, cand, season, canonicalMetadata)
                            eval.isVerifiedCompatible &&
                                (extractSeasonNumberFromTitle(cand.title) == season || season in cand.availableSeasons)
                        }
                        if (matched) break
                    }
                }
            }
        }

        // Broaden search type to "all" only if typed search yielded nothing, still keeping strict verification
        if (allCandidates.isEmpty() && !media.mediaType.equals("all", ignoreCase = true)) {
            for (query in primaryQueries.take(2)) {
                runQueryAndCollect(query, "all")
                if (allCandidates.isNotEmpty()) break
            }
        }

        if (allCandidates.isEmpty()) {
            return@coroutineScope CandidateResolutionOutcome(
                bestSubject = null,
                candidates = emptyList(),
                error = lastError
            )
        }

        // Inspect top plausible candidates via detail endpoints to verify imdbId / releaseDate / seasons
        val rankedForDetailCheck = allCandidates.values
            .map { cand -> cand to evaluateSubjectCandidate(media, cand, season, canonicalMetadata) }
            .filter { (_, eval) -> eval.isVerifiedCompatible }
            .sortedByDescending { (_, eval) -> eval.score }
            .take(3)
            .map { (cand, _) -> cand }

        if (rankedForDetailCheck.isNotEmpty()) {
            val enrichedTop = rankedForDetailCheck.map { cand ->
                async { fetchSubjectDetailMetadata(cand, customHost) }
            }.awaitAll()
            enrichedTop.forEach { enriched ->
                val prev = allCandidates[enriched.subjectId]
                allCandidates[enriched.subjectId] = if (prev != null) mergeSubjectMetadata(prev, enriched) else enriched
            }
        }

        val finalList = allCandidates.values.toList()
        val bestVerified = pickBestVerifiedSubjectCandidate(
            media = media,
            candidates = finalList,
            targetSeason = season,
            canonical = canonicalMetadata
        )
        CandidateResolutionOutcome(
            bestSubject = bestVerified,
            candidates = finalList,
            error = if (bestVerified == null) {
                NoSuchElementException(buildNotFoundMessage(media, season))
            } else {
                null
            }
        )
    }

    private fun buildPrimarySearchQueries(media: MediaItem): List<String> {
        return buildList {
            media.title.trim().takeIf { it.isNotBlank() }?.let { add(it) }
            media.originalTitle.trim().takeIf { it.isNotBlank() }?.let { add(it) }
        }.distinctBy { it.lowercase(Locale.ROOT) }
    }

    private fun buildNotFoundMessage(media: MediaItem, season: Int): String {
        val displayTitle = media.title.ifBlank { "this title" }
        val seasonSuffix = if (media.mediaType.equals("tv", ignoreCase = true) && season > 0) " (S$season)" else ""
        val subjectId = media.resolvedSubjectId()
        return if (subjectId != null) {
            "No downloadable stream found on MovieBox-TUI (#$subjectId) for \"$displayTitle\"$seasonSuffix."
        } else {
            "No downloadable source found for \"$displayTitle\"$seasonSuffix."
        }
    }

    suspend fun fetchMultiLanguageDownloadBundleForSubject(
        subject: MovieBoxSubject,
        season: Int = 1,
        episode: Int = 1,
        isTv: Boolean = subject.subjectType == 2,
        customHost: String = ""
    ): Result<MovieBoxDownloadBundle> = withContext(Dispatchers.IO) {
        val detailDubs = fetchSubjectDetailDubs(subject, customHost)
        val subjects = (listOf(subject) + detailDubs).distinctBy { it.subjectId }.take(6)
        if (subjects.size <= 1) {
            return@withContext fetchDownloadBundle(
                subject = subject,
                season = season,
                episode = episode,
                isTv = isTv,
                customHost = customHost
            )
        }

        val results = coroutineScope {
            subjects.map { subj ->
                async {
                    subj to fetchDownloadBundle(
                        subject = subj,
                        season = season,
                        episode = episode,
                        isTv = isTv,
                        customHost = customHost
                    ).getOrNull()
                }
            }.awaitAll()
        }

        val successful = results.mapNotNull { (subj, b) ->
            b?.takeIf { it.options.isNotEmpty() }?.let { subj to it }
        }
        if (successful.isEmpty()) {
            return@withContext fetchDownloadBundle(
                subject = subject,
                season = season,
                episode = episode,
                isTv = isTv,
                customHost = customHost
            )
        }

        Result.success(
            mergeLanguageBundles(
                primarySubject = subject,
                bundlesWithSubjects = successful,
                season = if (isTv) season.coerceAtLeast(1) else 1,
                episode = if (isTv) episode.coerceAtLeast(1) else 1
            )
        )
    }

    suspend fun fetchDownloadBundle(
        subject: MovieBoxSubject,
        season: Int = 1,
        episode: Int = 1,
        isTv: Boolean = subject.subjectType == 2,
        customHost: String = ""
    ): Result<MovieBoxDownloadBundle> = withContext(Dispatchers.IO) {
        val safeSeason = if (isTv) season.coerceAtLeast(1) else 0
        val safeEpisode = if (isTv) episode.coerceAtLeast(1) else 0
        if (isTv && subject.availableSeasons.isNotEmpty() && safeSeason !in subject.availableSeasons) {
            return@withContext Result.failure(
                NoSuchElementException("Season $safeSeason is not available for \"${subject.title}\".")
            )
        }
        var resolvedDetailPath = subject.detailPath
        val encodedId = URLEncoder.encode(subject.subjectId, "UTF-8")

        val rawHosts = buildList {
            if (subject.sourceHost.isNotBlank()) {
                val norm = normalizeHostUrl(subject.sourceHost)
                if (norm !in LEGACY_BROKEN_HOSTS) add(norm)
            }
            addAll(candidateHosts(customHost))
        }.distinct()
        val hosts = orderCandidateHosts(
            baseHosts = rawHosts,
            explicitCustomHost = customHost.ifBlank { subject.sourceHost }
        )

        val mergedOptions = mutableListOf<MovieBoxDownloadOption>()
        val mergedSubtitles = mutableListOf<MovieBoxSubtitleOption>()
        val discoveredResourceIds = linkedSetOf<String>()
        val discoveredStreamIds = linkedSetOf<String>()
        var winningSourceHost = ""
        var lastError: Throwable? = null

        fun hasPlayableHighResMp4(): Boolean = mergedOptions.any {
            it.resolution >= 720 &&
                !isBaitOrBlockedUrl(it.downloadUrl) &&
                !isUnhostedHlsUrl(it.downloadUrl) &&
                !it.format.equals("DASH", ignoreCase = true)
        }

        // Phase 1: MovieBox-TUI / OpenStream Mobile BFF (/wefeed-mobile-bff/subject-api/*)
        for (host in hosts.filter { isMobileBackendHost(it) }) {
            val primaryEndpoints = listOf(
                "$host/wefeed-mobile-bff/subject-api/resource/v2?subjectId=$encodedId&se=$safeSeason&ep=$safeEpisode&isVip=true",
                "$host/wefeed-mobile-bff/subject-api/play-info?subjectId=$encodedId&se=$safeSeason&ep=$safeEpisode"
            )
            val secondaryEndpoints = listOf(
                "$host/wefeed-mobile-bff/subject-api/resource?subjectId=$encodedId&se=$safeSeason&ep=$safeEpisode&isVip=true",
                "$host/wefeed-mobile-bff/subject-api/play-info/v2?subjectId=$encodedId&se=$safeSeason&ep=$safeEpisode"
            )

            var hostHadSuccess = false
            val failedHints = linkedSetOf<FailedResourceHint>()

            suspend fun fetchEndpointBatch(endpoints: List<String>) {
                val responses = coroutineScope {
                    endpoints.map { endpoint ->
                        async {
                            runCatching { executeMobileSigned(host = host, url = endpoint) }
                        }
                    }.awaitAll()
                }
                for (callRes in responses) {
                    callRes.fold(
                        onSuccess = { (code, body) ->
                            if (code !in 200..299) {
                                lastError = IllegalStateException("HTTP $code from $host")
                            } else {
                                hostHadSuccess = true
                                collectIdsFromJson(body, discoveredResourceIds, discoveredStreamIds)
                                failedHints.addAll(extractFailedResourceHints(body))
                                val parsed = parseDownloadResponseJson(
                                    json = body,
                                    subject = subject.copy(detailPath = resolvedDetailPath),
                                    sourceHost = host,
                                    season = if (isTv) safeSeason else 1,
                                    episode = if (isTv) safeEpisode else 1,
                                    refererOverride = "",
                                    userAgentOverride = H5_DESKTOP_USER_AGENT
                                )
                                if (parsed.options.isNotEmpty() && winningSourceHost.isBlank()) {
                                    winningSourceHost = host
                                }
                                mergedOptions.addAll(parsed.options)
                                mergedSubtitles.addAll(parsed.subtitles)
                            }
                        },
                        onFailure = { lastError = it }
                    )
                }
            }

            fetchEndpointBatch(primaryEndpoints)
            if (!hasPlayableHighResMp4()) {
                fetchEndpointBatch(secondaryEndpoints)
            }

            // MovieBox-TUI v0.1.27 failover: when deprecation/bait clips or unhosted /hls/ URLs are returned,
            // query /resource-position/v2 with scoped season/episode + failUrl to recover genuine signed MP4s.
            if (!hasPlayableHighResMp4() && (failedHints.isNotEmpty() || hostHadSuccess)) {
                val failoverUrls = buildList {
                    for (hint in failedHints.take(3)) {
                        val encRid = URLEncoder.encode(hint.resourceId, "UTF-8")
                        val encFail = URLEncoder.encode(hint.failUrl, "UTF-8")
                        add(
                            "$host/wefeed-mobile-bff/subject-api/resource-position/v2" +
                                "?subjectId=$encodedId&resourceId=$encRid&failUrl=$encFail" +
                                "&failCode=404&resourceNum=0&isVip=true&se=$safeSeason&ep=$safeEpisode"
                        )
                    }
                    if (failedHints.isEmpty()) {
                        add(
                            "$host/wefeed-mobile-bff/subject-api/resource-position/v2" +
                                "?subjectId=$encodedId&se=$safeSeason&ep=$safeEpisode&resourceNum=0&isVip=true"
                        )
                    }
                }
                val recoveredList = coroutineScope {
                    failoverUrls.map { failoverUrl ->
                        async {
                            runCatching { executeMobileSigned(host = host, url = failoverUrl) }
                        }
                    }.awaitAll()
                }
                for (res in recoveredList) {
                    res.fold(
                        onSuccess = { (code, body) ->
                            if (code in 200..299) {
                                collectIdsFromJson(body, discoveredResourceIds, discoveredStreamIds)
                                val recovered = parseDownloadResponseJson(
                                    json = body,
                                    subject = subject.copy(detailPath = resolvedDetailPath),
                                    sourceHost = host,
                                    season = if (isTv) safeSeason else 1,
                                    episode = if (isTv) safeEpisode else 1,
                                    refererOverride = "",
                                    userAgentOverride = H5_DESKTOP_USER_AGENT
                                )
                                if (recovered.options.isNotEmpty() && winningSourceHost.isBlank()) {
                                    winningSourceHost = host
                                }
                                mergedOptions.addAll(recovered.options)
                                mergedSubtitles.addAll(recovered.subtitles)
                            }
                        },
                        onFailure = { lastError = it }
                    )
                }
            }

            // MovieBox-TUI v0.1.28: extract signed CDN MP4 streams from /subject-api/get detector/resource fields
            if (mergedOptions.none { !isBaitOrBlockedUrl(it.downloadUrl) && !isUnhostedHlsUrl(it.downloadUrl) }) {
                val subjectGetUrl = "$host/wefeed-mobile-bff/subject-api/get?subjectId=$encodedId"
                runCatching {
                    val (code, body) = executeMobileSigned(host = host, url = subjectGetUrl)
                    if (code in 200..299) {
                        hostHadSuccess = true
                        collectIdsFromJson(body, discoveredResourceIds, discoveredStreamIds)
                        val fromGet = parseDownloadResponseJson(
                            json = body,
                            subject = subject.copy(detailPath = resolvedDetailPath),
                            sourceHost = host,
                            season = if (isTv) safeSeason else 1,
                            episode = if (isTv) safeEpisode else 1,
                            refererOverride = "",
                            userAgentOverride = H5_DESKTOP_USER_AGENT
                        )
                        if (fromGet.options.isNotEmpty() && winningSourceHost.isBlank()) {
                            winningSourceHost = host
                        }
                        mergedOptions.addAll(fromGet.options)
                        mergedSubtitles.addAll(fromGet.subtitles)
                    }
                }.onFailure { lastError = it }
            }

            // Fetch real subtitles concurrently from Mobile BFF caption endpoints
            if (hostHadSuccess || mergedSubtitles.isEmpty()) {
                val captionEndpoints = buildList {
                    add("$host/wefeed-mobile-bff/subject-api/subtitle-search?subjectId=$encodedId&se=$safeSeason&ep=$safeEpisode")
                    for (rid in discoveredResourceIds.take(3)) {
                        val encRid = URLEncoder.encode(rid, "UTF-8")
                        add("$host/wefeed-mobile-bff/subject-api/get-ext-captions?subjectId=$encodedId&resourceId=$encRid")
                    }
                    for (sid in discoveredStreamIds.take(2)) {
                        val encSid = URLEncoder.encode(sid, "UTF-8")
                        add("$host/wefeed-mobile-bff/subject-api/get-stream-captions?subjectId=$encodedId&streamId=$encSid")
                    }
                }
                val captionResults = coroutineScope {
                    captionEndpoints.map { capUrl ->
                        async {
                            runCatching {
                                val (code, body) = executeMobileSigned(host = host, url = capUrl)
                                if (code in 200..299) {
                                    parseDownloadResponseJson(
                                        json = body,
                                        subject = subject.copy(detailPath = resolvedDetailPath),
                                        sourceHost = host,
                                        season = if (isTv) safeSeason else 1,
                                        episode = if (isTv) safeEpisode else 1
                                    ).subtitles
                                } else {
                                    emptyList()
                                }
                            }.getOrDefault(emptyList())
                        }
                    }.awaitAll()
                }
                captionResults.forEach { mergedSubtitles.addAll(it) }
            }

            if (hostHadSuccess && mergedOptions.isNotEmpty()) {
                markHostSuccess(host)
                break
            } else if (!hostHadSuccess) {
                markHostFailure(host)
            }
        }

        // Phase 2: OpenStream x84.u H5 Unlock Bridge (h5-api.aoneroom.com with videodownloader.site referer)
        if (!hasPlayableHighResMp4()) {
            if (resolvedDetailPath.isBlank()) {
                val firstMobileHost = hosts.firstOrNull { isMobileBackendHost(it) }
                if (firstMobileHost != null) {
                    resolvedDetailPath = fetchMobileDetailPath(firstMobileHost, subject).orEmpty()
                }
            }
            val encodedPath = URLEncoder.encode(resolvedDetailPath, "UTF-8")
            val querySuffix = if (encodedPath.isNotBlank()) "&detailPath=$encodedPath" else ""
            val h5Queries = buildList {
                add("subjectId=$encodedId&se=$safeSeason&ep=$safeEpisode$querySuffix")
                if (!isTv) {
                    add("subjectId=$encodedId&se=1&ep=1$querySuffix")
                } else if (safeSeason > 1 && subjectMatchesSingleSeasonOnly(subject, safeSeason)) {
                    // Only remap se=1 when this subject itself represents that exact standalone season (e.g. "Show S2")
                    add("subjectId=$encodedId&se=1&ep=$safeEpisode$querySuffix")
                }
            }

            for (q in h5Queries) {
                val bridgeResults = coroutineScope {
                    listOf("play", "download").map { path ->
                        async {
                            val url = "$H5_UNLOCK_API_HOST/wefeed-h5api-bff/subject/$path?$q"
                            runCatching { executeH5UnlockRequest(url) }
                        }
                    }.awaitAll()
                }
                var gotOptionsThisQuery = false
                for (res in bridgeResults) {
                    res.fold(
                        onSuccess = { (code, body) ->
                            if (code !in 200..299) {
                                lastError = IllegalStateException("HTTP $code from $H5_UNLOCK_API_HOST")
                            } else {
                                val parsed = parseDownloadResponseJson(
                                    json = body,
                                    subject = subject.copy(detailPath = resolvedDetailPath),
                                    sourceHost = H5_UNLOCK_API_HOST,
                                    season = if (isTv) safeSeason else 1,
                                    episode = if (isTv) safeEpisode else 1,
                                    refererOverride = VIDEODOWNLOADER_REFERER,
                                    userAgentOverride = H5_DESKTOP_USER_AGENT
                                )
                                if (parsed.options.isNotEmpty()) {
                                    gotOptionsThisQuery = true
                                    if (winningSourceHost.isBlank()) winningSourceHost = H5_UNLOCK_API_HOST
                                }
                                mergedOptions.addAll(parsed.options)
                                mergedSubtitles.addAll(parsed.subtitles)
                            }
                        },
                        onFailure = { lastError = it }
                    )
                }
                if (gotOptionsThisQuery) break
            }
        }

        // Phase 3: H5 Mirror & Custom Proxy fallback (if Mobile BFF + h5-api bridge didn't yield options)
        if (mergedOptions.isEmpty()) {
            for (host in hosts.filter { !isMobileBackendHost(it) }) {
                if (resolvedDetailPath.isBlank()) {
                    resolvedDetailPath = fetchH5DetailPath(host, subject).orEmpty()
                }
                val encodedPath = URLEncoder.encode(resolvedDetailPath, "UTF-8")
                val playReferer = buildPlayPageReferer(host, subject.subjectId, resolvedDetailPath)
                val querySuffix = if (encodedPath.isNotBlank()) "&detailPath=$encodedPath" else ""
                val primaryQuery = "subjectId=$encodedId&se=$safeSeason&ep=$safeEpisode$querySuffix"

                val mirrorEndpoints = buildList {
                    add("$host/wefeed-h5api-bff/subject/download?$primaryQuery")
                    add("$host/wefeed-h5api-bff/subject/play?$primaryQuery")
                    if (!isTv) {
                        val altMovieQuery = "subjectId=$encodedId&se=1&ep=1$querySuffix"
                        add("$host/wefeed-h5api-bff/subject/download?$altMovieQuery")
                        add("$host/wefeed-h5api-bff/subject/play?$altMovieQuery")
                    } else if (safeSeason > 1 && subjectMatchesSingleSeasonOnly(subject, safeSeason)) {
                        val seasonOneQuery = "subjectId=$encodedId&se=1&ep=$safeEpisode$querySuffix"
                        add("$host/wefeed-h5api-bff/subject/download?$seasonOneQuery")
                        add("$host/wefeed-h5api-bff/subject/play?$seasonOneQuery")
                    }
                    add("$host/wefeed-h5-api/subject/download?$primaryQuery")
                    add("$host/wefeed-h5-api/subject/play?$primaryQuery")
                    add("$host/api/download?subjectId=$encodedId&id=$encodedId&se=$safeSeason&ep=$safeEpisode&detailPath=$encodedPath")
                    add("$host/api/sources?subjectId=$encodedId&id=$encodedId&se=$safeSeason&ep=$safeEpisode&detailPath=$encodedPath")
                }

                for (endpoint in mirrorEndpoints) {
                    runCatching {
                        val (code, body) = executeH5WithSession(
                            host = host,
                            url = endpoint,
                            referer = playReferer
                        )
                        if (code !in 200..299) {
                            throw IllegalStateException("HTTP $code from $host")
                        }
                        val parsed = parseDownloadResponseJson(
                            json = body,
                            subject = subject.copy(detailPath = resolvedDetailPath),
                            sourceHost = host,
                            season = if (isTv) safeSeason else 1,
                            episode = if (isTv) safeEpisode else 1
                        )
                        if (parsed.options.isNotEmpty() && winningSourceHost.isBlank()) {
                            winningSourceHost = host
                        }
                        mergedOptions.addAll(parsed.options)
                        mergedSubtitles.addAll(parsed.subtitles)
                    }.onFailure { lastError = it }
                    if (mergedOptions.isNotEmpty() && mergedSubtitles.isNotEmpty()) break
                }

                if (mergedOptions.isNotEmpty()) break
            }
        }

        val cleanOptions = finalizeOptions(mergedOptions)
        if (cleanOptions.isNotEmpty()) {
            val cleanSubtitles = finalizeSubtitles(mergedSubtitles)
            val updatedSubject = subject.copy(detailPath = resolvedDetailPath)
            val groups = buildLanguageGroupsFromOptions(
                primarySubject = updatedSubject,
                options = cleanOptions,
                subtitles = cleanSubtitles
            )
            return@withContext Result.success(
                MovieBoxDownloadBundle(
                    subject = updatedSubject,
                    options = cleanOptions,
                    subtitles = cleanSubtitles,
                    sourceHost = winningSourceHost.ifBlank { DEFAULT_HOST },
                    season = if (isTv) safeSeason else 1,
                    episode = if (isTv) safeEpisode else 1,
                    languageGroups = groups
                )
            )
        }

        Result.failure(
            lastError ?: IllegalStateException(
                "No downloadable video files available for \"${subject.title}\"."
            )
        )
    }

    suspend fun testHostConnection(hostUrl: String): Result<String> = withContext(Dispatchers.IO) {
        val normalized = normalizeHostUrl(hostUrl)
        runCatching {
            val searchPayload = mapAdapter.toJson(
                mapOf("keyword" to "Inception", "page" to 1, "perPage" to 5, "subjectType" to 0)
            )

            if (isMobileBackendHost(normalized)) {
                val token = ensureMobileSessionToken(normalized, forceRefresh = true)
                val (code, body) = executeMobileSigned(
                    host = normalized,
                    url = "$normalized/wefeed-mobile-bff/subject-api/search",
                    postJson = searchPayload
                )
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code from $normalized")
                }
                val items = parseSearchResponseJson(body, normalized)
                if (items.isNotEmpty()) {
                    val first = items.first()
                    val bundleRes = fetchDownloadBundle(
                        subject = first,
                        season = if (first.subjectType == 2) 1 else 0,
                        episode = if (first.subjectType == 2) 1 else 0,
                        isTv = first.subjectType == 2,
                        customHost = normalized
                    )
                    val dlCount = bundleRes.getOrNull()?.options?.size ?: 0
                    val subCount = bundleRes.getOrNull()?.subtitles?.size ?: 0
                    if (dlCount > 0) {
                        "Connected to $normalized (${items.size} results, $dlCount stream/download links + $subCount subtitles verified)"
                    } else if (token.isNotBlank()) {
                        "Connected to $normalized (${items.size} results, signed session active)"
                    } else {
                        "Reachable ($normalized • HTTP $code)"
                    }
                } else if (isSuccessfulApiPayload(body)) {
                    "Reachable ($normalized • HTTP $code)"
                } else {
                    throw IllegalStateException("Unexpected response from $normalized")
                }
            } else {
                val token = ensureH5SessionToken(normalized, forceRefresh = true)
                val (code, body) = executeH5WithSession(
                    host = normalized,
                    url = "$normalized/wefeed-h5api-bff/subject/search",
                    referer = "$normalized/",
                    postJson = searchPayload
                )
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val items = parseSearchResponseJson(body, normalized)
                if (items.isNotEmpty()) {
                    val first = items.first()
                    val dlCheck = if (first.detailPath.isNotBlank()) {
                        val encodedId = URLEncoder.encode(first.subjectId, "UTF-8")
                        val encodedPath = URLEncoder.encode(first.detailPath, "UTF-8")
                        val se = if (first.subjectType == 2) 1 else 0
                        val ep = if (first.subjectType == 2) 1 else 0
                        val ref = buildPlayPageReferer(normalized, first.subjectId, first.detailPath)
                        runCatching {
                            val (dlCode, dlBody) = executeH5WithSession(
                                host = normalized,
                                url = "$normalized/wefeed-h5api-bff/subject/download?subjectId=$encodedId&se=$se&ep=$ep&detailPath=$encodedPath",
                                referer = ref
                            )
                            if (dlCode in 200..299) {
                                parseDownloadResponseJson(dlBody, first, normalized).options.size
                            } else {
                                0
                            }
                        }.getOrDefault(0)
                    } else {
                        0
                    }
                    if (dlCheck > 0) {
                        "Connected to $normalized (${items.size} results, $dlCheck download links verified)"
                    } else if (token.isNotBlank()) {
                        "Connected to $normalized (${items.size} results)"
                    } else {
                        "Reachable ($normalized • HTTP $code)"
                    }
                } else if (isSuccessfulApiPayload(body)) {
                    "Reachable ($normalized • HTTP $code)"
                } else {
                    throw IllegalStateException("Unexpected response from $normalized")
                }
            }
        }
    }

    private fun refreshGslbHostsIfNeeded(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && cachedGslbHosts.isNotEmpty() && now - lastGslbRefreshMs < 15 * 60_000L) {
            return
        }
        if (!force && lastGslbRefreshMs > 0L && now - lastGslbRefreshMs < 60_000L) {
            return
        }
        lastGslbRefreshMs = now
        val discovered = linkedSetOf<String>()
        for (domain in listOf(
            "api6.aoneroom.com",
            "api4.aoneroom.com",
            "api4sg.aoneroom.com",
            "api5.aoneroom.com",
            "api.inmoviebox.com"
        )) {
            runCatching {
                val ts = System.currentTimeMillis()
                val sign = "$ts${md5Hex(ts.toString().reversed().toByteArray(Charsets.UTF_8))}"
                val payload = mapAdapter.toJson(mapOf("domain" to domain))
                val req = Request.Builder()
                    .url(GSLB_CONVERT_URL)
                    .header("Accept", "*/*")
                    .header("Content-Type", "application/json")
                    .header("User-Agent", MOBILE_USER_AGENT)
                    .header("X-Gslb-Sign", sign)
                    .post(payload.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                okHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body?.string().orEmpty()
                    val root = runCatching { mapAdapter.fromJson(body) }.getOrNull() ?: return@use
                    val data = root["data"]
                    when (data) {
                        is String -> if (data.contains('.')) discovered.add(normalizeHostUrl(data))
                        is Map<*, *> -> {
                            listOf("domain", "host", "url").forEach { key ->
                                val candidate = data[key].asCleanString()
                                if (candidate.contains('.')) discovered.add(normalizeHostUrl(candidate))
                            }
                        }
                    }
                }
            }
        }
        if (discovered.isNotEmpty()) {
            cachedGslbHosts = discovered.toList()
        }
    }

    private fun ensureMobileSessionToken(host: String, forceRefresh: Boolean = false): String {
        if (!forceRefresh) {
            val cached = mobileTokenByHost[host]
            if (!cached.isNullOrBlank()) return cached
        }
        val visitorLoginUrl = "$host/wefeed-mobile-bff/user-api/visitor-login"
        val bodyJson = "{}"
        runCatching {
            val req = buildMobileSignedRequest(
                method = "POST",
                url = visitorLoginUrl,
                body = bodyJson,
                token = ""
            ).post(bodyJson.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE)).build()

            okHttpClient.newCall(req).execute().use { resp ->
                val respBody = resp.body?.string().orEmpty()
                val root = runCatching { mapAdapter.fromJson(respBody) }.getOrNull()
                val dataToken = root?.get("data")?.asMapOrNull()?.get("token").asCleanString()
                val headerToken = extractTokenFromResponse(resp, host, mobileTokenByHost)
                val token = dataToken.ifBlank { headerToken.orEmpty() }
                if (token.isNotBlank()) {
                    mobileTokenByHost[host] = token
                    return token
                }
            }
        }

        // Fallback handshake via tab-operating header
        val tabUrl = "$host/wefeed-mobile-bff/tab-operating?page=1&tabId=0&version="
        runCatching {
            val req = buildMobileSignedRequest(
                method = "GET",
                url = tabUrl,
                body = null,
                token = ""
            ).get().build()
            okHttpClient.newCall(req).execute().use { resp ->
                val token = extractTokenFromResponse(resp, host, mobileTokenByHost)
                if (!token.isNullOrBlank()) {
                    mobileTokenByHost[host] = token
                    return token
                }
            }
        }
        return mobileTokenByHost[host].orEmpty()
    }

    private fun executeMobileSigned(
        host: String,
        url: String,
        postJson: String? = null
    ): Pair<Int, String> {
        var token = ensureMobileSessionToken(host, forceRefresh = false)
        repeat(2) { attempt ->
            val method = if (postJson != null) "POST" else "GET"
            val builder = buildMobileSignedRequest(
                method = method,
                url = url,
                body = postJson,
                token = token
            )
            if (postJson != null) {
                builder.post(postJson.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE))
            } else {
                builder.get()
            }
            val callResult = runCatching {
                okHttpClient.newCall(builder.build()).execute().use { resp ->
                    extractTokenFromResponse(resp, host, mobileTokenByHost)?.let { refreshed ->
                        mobileTokenByHost[host] = refreshed
                        token = refreshed
                    }
                    val body = resp.body?.string().orEmpty()
                    resp.code to body
                }
            }
            val (code, body) = callResult.getOrElse { err ->
                val msg = err.message.orEmpty()
                if (msg.contains("407")) {
                    407 to msg
                } else {
                    throw err
                }
            }
            val tokenError = (code == 400 || code == 401 || code == 403 || code == 407) ||
                body.contains("invalid token", ignoreCase = true) ||
                body.contains("UNAUTHORIZED", ignoreCase = true) ||
                body.contains("token expired", ignoreCase = true)
            if (tokenError && attempt == 0) {
                token = ensureMobileSessionToken(host, forceRefresh = true)
                return@repeat
            }
            return code to body
        }
        return 500 to ""
    }

    private fun buildMobileSignedRequest(
        method: String,
        url: String,
        body: String?,
        token: String,
        timestampMillis: Long = System.currentTimeMillis()
    ): Request.Builder {
        val signature = computeTrSignature(method, url, body, timestampMillis)
        val clientToken = computeClientToken(timestampMillis)
        return Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("User-Agent", MOBILE_USER_AGENT)
            .header("X-Client-Build", MOBILE_CLIENT_BUILD)
            .header("X-Client-Info", mobileClientInfoHeader)
            .header("X-Client-Status", "0")
            .header("X-Client-Token", clientToken)
            .header("X-Request-Lang", "en")
            .header("x-tr-signature", signature)
            .apply {
                if (token.isNotBlank()) {
                    header("Authorization", "Bearer $token")
                }
            }
    }

    private fun executeH5UnlockRequest(url: String): Pair<Int, String> {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("User-Agent", H5_DESKTOP_USER_AGENT)
            .header("Referer", VIDEODOWNLOADER_REFERER)
            .header("Origin", VIDEODOWNLOADER_ORIGIN)
            .header("X-Client-Info", H5_UNLOCK_CLIENT_INFO)
            .header("x-request-lang", "en")
            .get()
            .build()
        okHttpClient.newCall(req).execute().use { resp ->
            return resp.code to resp.body?.string().orEmpty()
        }
    }

    private fun ensureH5SessionToken(host: String, forceRefresh: Boolean = false): String {
        if (!forceRefresh) {
            val cached = h5TokenByHost[host]
            if (!cached.isNullOrBlank()) return cached
        }
        val handshakeUrl = "$host/wefeed-h5api-bff/app/get-latest-app-pkgs?appName=moviebox"
        val req = buildH5BaseRequest(url = handshakeUrl, host = host, referer = "$host/")
            .get()
            .build()
        runCatching {
            okHttpClient.newCall(req).execute().use { resp ->
                extractTokenFromResponse(resp, host, h5TokenByHost)?.let { token ->
                    h5TokenByHost[host] = token
                    return token
                }
            }
        }
        return h5TokenByHost[host].orEmpty()
    }

    private fun executeH5WithSession(
        host: String,
        url: String,
        referer: String,
        postJson: String? = null
    ): Pair<Int, String> {
        var token = ensureH5SessionToken(host, forceRefresh = false)
        repeat(2) { attempt ->
            val builder = buildH5BaseRequest(
                url = url,
                host = host,
                token = token,
                referer = referer
            )
            if (postJson != null) {
                builder.post(postJson.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE))
            } else {
                builder.get()
            }
            okHttpClient.newCall(builder.build()).execute().use { resp ->
                extractTokenFromResponse(resp, host, h5TokenByHost)?.let { refreshed ->
                    h5TokenByHost[host] = refreshed
                    token = refreshed
                }
                val body = resp.body?.string().orEmpty()
                val tokenError = (resp.code == 400 || resp.code == 401) &&
                    (body.contains("invalid token", ignoreCase = true) ||
                        body.contains("UNAUTHORIZED", ignoreCase = true) ||
                        body.contains("PARAMS_ERROR", ignoreCase = true))
                if (tokenError && attempt == 0) {
                    token = ensureH5SessionToken(host, forceRefresh = true)
                    return@repeat
                }
                return resp.code to body
            }
        }
        return 500 to ""
    }

    private fun extractTokenFromResponse(
        response: Response,
        host: String,
        cache: ConcurrentHashMap<String, String>
    ): String? {
        val xUser = response.header("x-user")?.trim().orEmpty()
        if (xUser.isNotBlank()) {
            val fromJson = runCatching { mapAdapter.fromJson(xUser)?.get("token").asCleanString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            if (fromJson != null) return fromJson
            val regexMatch = Regex("\"token\"\\s*:\\s*\"([^\"]+)\"").find(xUser)?.groupValues?.getOrNull(1)
            if (!regexMatch.isNullOrBlank()) return regexMatch
        }
        val cookieToken = cookieStore[response.request.url.host]
            ?.firstOrNull { it.name == "token" && it.value.isNotBlank() }
            ?.value
        if (!cookieToken.isNullOrBlank()) return cookieToken
        return cache[host]?.takeIf { it.isNotBlank() }
    }

    private fun buildPlayPageReferer(host: String, subjectId: String, detailPath: String): String {
        val cleanHost = originForHost(host)
        if (detailPath.isBlank()) return "$cleanHost/"
        return "$cleanHost/spa/videoPlayPage/movies/$detailPath?id=$subjectId&type=/movie/detail"
    }

    private fun originForHost(host: String): String {
        return if (host.contains("h5-api.aoneroom.com", ignoreCase = true)) {
            VIDEODOWNLOADER_ORIGIN
        } else {
            host.trimEnd('/')
        }
    }

    data class PagedSubjectResponse(
        val subjects: List<MovieBoxSubject>,
        val totalResults: Int,
        val hasMore: Boolean,
        val page: Int
    )

    suspend fun fetchTrendingFeed(
        mediaType: String = "all",
        page: Int = 1,
        perPage: Int = 20,
        customHost: String = ""
    ): Result<PagedSubjectResponse> = withContext(Dispatchers.IO) {
        triggerGslbWarmupAsync()
        val subjectType = when {
            mediaType.equals("movie", ignoreCase = true) -> 1
            mediaType.equals("tv", ignoreCase = true) -> 2
            else -> 0
        }
        val safePage = page.coerceAtLeast(1)
        val safePerPage = perPage.coerceIn(1, 30)
        var lastError: Throwable? = null

        val listPayload = mapAdapter.toJson(
            buildMap {
                put("page", safePage)
                put("perPage", safePerPage)
                put("subjectType", subjectType)
                put("sort", "popular")
            }
        )

        for (host in candidateHosts(customHost)) {
            if (isMobileBackendHost(host)) {
                val tabId = when (subjectType) {
                    1 -> 1
                    2 -> 2
                    else -> 0
                }
                val mobileGets = listOf(
                    "$host/wefeed-mobile-bff/subject-api/trending?page=$safePage&perPage=$safePerPage&subjectType=$subjectType",
                    "$host/wefeed-mobile-bff/ugc/operating/tab-rank-list?page=$safePage&perPage=$safePerPage&subjectType=$subjectType",
                    "$host/wefeed-mobile-bff/tab-operating?page=$safePage&tabId=$tabId&version="
                )
                for (url in mobileGets) {
                    val res = runCatching { executeMobileSigned(host = host, url = url) }
                    res.fold(
                        onSuccess = { (code, body) ->
                            if (code in 200..299) {
                                val parsed = parsePagedSubjectResponseJson(body, host, safePage)
                                val filtered = filterSubjectsByMediaType(parsed.subjects, mediaType)
                                if (filtered.isNotEmpty()) {
                                    markHostSuccess(host)
                                    return@withContext Result.success(parsed.copy(subjects = filtered))
                                }
                            } else {
                                lastError = IllegalStateException("HTTP $code from $host")
                            }
                        },
                        onFailure = { lastError = it }
                    )
                }
                runCatching {
                    val (code, body) = executeMobileSigned(
                        host = host,
                        url = "$host/wefeed-mobile-bff/subject-api/list",
                        postJson = listPayload
                    )
                    if (code in 200..299) {
                        val parsed = parsePagedSubjectResponseJson(body, host, safePage)
                        val filtered = filterSubjectsByMediaType(parsed.subjects, mediaType)
                        if (filtered.isNotEmpty()) {
                            markHostSuccess(host)
                            return@withContext Result.success(parsed.copy(subjects = filtered))
                        }
                    } else {
                        lastError = IllegalStateException("HTTP $code from $host")
                    }
                }.onFailure { lastError = it }
            } else {
                val h5Endpoints = buildList {
                    add("$host/wefeed-h5api-bff/subject/trending?page=$safePage&perPage=$safePerPage")
                    add("$host/wefeed-h5-api/subject/trending?page=$safePage&perPage=$safePerPage")
                    if (safePage == 1) {
                        add("$host/wefeed-h5api-bff/home")
                        add("$host/wefeed-h5-api/home")
                    }
                }
                for (url in h5Endpoints) {
                    runCatching {
                        val (code, body) = executeH5WithSession(host = host, url = url, referer = "$host/")
                        if (code in 200..299) {
                            val parsed = parsePagedSubjectResponseJson(body, host, safePage)
                            val filtered = filterSubjectsByMediaType(parsed.subjects, mediaType)
                            if (filtered.isNotEmpty()) {
                                markHostSuccess(host)
                                return@withContext Result.success(parsed.copy(subjects = filtered))
                            }
                        } else {
                            lastError = IllegalStateException("HTTP $code from $host")
                        }
                    }.onFailure { lastError = it }
                }
            }
        }

        val fallbackKeyword = when (subjectType) {
            1 -> "Action"
            2 -> "Series"
            else -> "2025"
        }
        val fallbackSearch = searchSubjects(fallbackKeyword, mediaType, safePage, safePerPage, customHost).getOrNull().orEmpty()
        if (fallbackSearch.isNotEmpty()) {
            return@withContext Result.success(
                PagedSubjectResponse(
                    subjects = fallbackSearch,
                    totalResults = fallbackSearch.size * 10,
                    hasMore = true,
                    page = safePage
                )
            )
        }
        Result.failure(lastError ?: IllegalStateException("MovieBox-TUI catalog feed unreachable."))
    }

    suspend fun fetchSubjectCatalog(
        mediaType: String = "all",
        genre: String = "",
        country: String = "",
        year: Int? = null,
        sortBy: String = "popular",
        page: Int = 1,
        perPage: Int = 20,
        customHost: String = ""
    ): Result<PagedSubjectResponse> = withContext(Dispatchers.IO) {
        triggerGslbWarmupAsync()
        val subjectType = when {
            mediaType.equals("movie", ignoreCase = true) -> 1
            mediaType.equals("tv", ignoreCase = true) -> 2
            else -> 0
        }
        val safePage = page.coerceAtLeast(1)
        val safePerPage = perPage.coerceIn(1, 30)
        val sortField = when (sortBy) {
            "rating" -> "imdbRatingValue"
            "newest" -> "releaseDate"
            else -> "popular"
        }
        val bodyMap = buildMap<String, Any> {
            put("page", safePage)
            put("perPage", safePerPage)
            put("subjectType", subjectType)
            put("sort", sortField)
            if (genre.isNotBlank() && !genre.equals("All", ignoreCase = true)) {
                put("genre", genre)
            }
            if (country.isNotBlank()) {
                put("country", country)
            }
            if (year != null && year > 1900) {
                put("year", year.toString())
            }
        }
        val payloadJson = mapAdapter.toJson(bodyMap)
        var lastError: Throwable? = null

        for (host in candidateHosts(customHost)) {
            if (isMobileBackendHost(host)) {
                val mobileEndpoints = listOf(
                    "$host/wefeed-mobile-bff/subject-api/list",
                    "$host/wefeed-mobile-bff/subject-api/filter-items"
                )
                for (endpoint in mobileEndpoints) {
                    runCatching {
                        val (code, body) = executeMobileSigned(host = host, url = endpoint, postJson = payloadJson)
                        if (code in 200..299) {
                            val parsed = parsePagedSubjectResponseJson(body, host, safePage)
                            val filtered = filterSubjectsLocally(parsed.subjects, mediaType, genre, country, year)
                            if (filtered.isNotEmpty()) {
                                markHostSuccess(host)
                                return@withContext Result.success(parsed.copy(subjects = sortSubjectsLocally(filtered, sortBy)))
                            }
                        } else {
                            lastError = IllegalStateException("HTTP $code from $host")
                        }
                    }.onFailure { lastError = it }
                }
            } else {
                val h5Endpoints = listOf(
                    "$host/wefeed-h5api-bff/subject/filter",
                    "$host/wefeed-h5api-bff/subject/list"
                )
                for (endpoint in h5Endpoints) {
                    runCatching {
                        val (code, body) = executeH5WithSession(
                            host = host,
                            url = endpoint,
                            referer = "$host/",
                            postJson = payloadJson
                        )
                        if (code in 200..299) {
                            val parsed = parsePagedSubjectResponseJson(body, host, safePage)
                            val filtered = filterSubjectsLocally(parsed.subjects, mediaType, genre, country, year)
                            if (filtered.isNotEmpty()) {
                                markHostSuccess(host)
                                return@withContext Result.success(parsed.copy(subjects = sortSubjectsLocally(filtered, sortBy)))
                            }
                        } else {
                            lastError = IllegalStateException("HTTP $code from $host")
                        }
                    }.onFailure { lastError = it }
                }
            }
        }

        // Keyword search fallback if direct filter API returned empty for this filter combination
        val keywordParts = listOfNotNull(
            genre.takeIf { it.isNotBlank() && !it.equals("All", ignoreCase = true) },
            country.takeIf { it.isNotBlank() },
            year?.toString()
        )
        if (keywordParts.isNotEmpty()) {
            val query = keywordParts.joinToString(" ")
            val found = searchSubjects(query, mediaType, safePage, safePerPage, customHost).getOrNull().orEmpty()
            if (found.isNotEmpty()) {
                return@withContext Result.success(
                    PagedSubjectResponse(
                        subjects = sortSubjectsLocally(found, sortBy),
                        totalResults = found.size * 5,
                        hasMore = found.size >= 10,
                        page = safePage
                    )
                )
            }
        }

        fetchTrendingFeed(mediaType, safePage, safePerPage, customHost).map { trending ->
            val filtered = filterSubjectsLocally(trending.subjects, mediaType, genre, country, year)
            val resultList = if (filtered.isNotEmpty()) filtered else trending.subjects
            trending.copy(subjects = sortSubjectsLocally(resultList, sortBy))
        }.recoverCatching { err ->
            throw lastError ?: err
        }
    }

    suspend fun checkCatalogHealth(customHost: String = ""): Pair<Boolean, Int> = withContext(Dispatchers.IO) {
        val trending = fetchTrendingFeed(mediaType = "all", page = 1, perPage = 20, customHost = customHost).getOrNull()
        if (trending != null && trending.subjects.isNotEmpty()) {
            return@withContext true to maxOf(trending.totalResults, trending.subjects.size)
        }
        val search = searchSubjects("Avengers", "all", 1, 20, customHost).getOrNull().orEmpty()
        if (search.isNotEmpty()) {
            true to search.size
        } else {
            false to 0
        }
    }

    suspend fun fetchSubjectDetailFull(
        subjectId: String,
        titleHint: String = "",
        mediaType: String = "movie",
        detailPath: String = "",
        customHost: String = ""
    ): Result<MovieBoxSubjectDetail> = withContext(Dispatchers.IO) {
        val cleanId = subjectId.trim()
        if (cleanId.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Subject ID is blank"))
        }
        subjectFullDetailCache[cleanId]?.let { cached ->
            if (cached.seasons.isNotEmpty() || !mediaType.equals("tv", ignoreCase = true)) {
                return@withContext Result.success(cached)
            }
        }
        val baseSubject = MovieBoxSubject(
            subjectId = cleanId,
            subjectType = if (mediaType.equals("tv", ignoreCase = true)) 2 else 1,
            title = titleHint,
            detailPath = detailPath,
            sourceHost = customHost
        )
        val encodedId = URLEncoder.encode(cleanId, "UTF-8")
        var lastError: Throwable? = null

        for (host in candidateHosts(customHost).take(4)) {
            val isMobile = isMobileBackendHost(host)
            val endpoints = if (isMobile) {
                listOf(
                    "$host/wefeed-mobile-bff/subject-api/get?subjectId=$encodedId",
                    "$host/wefeed-mobile-bff/subject-api/detail?subjectId=$encodedId"
                )
            } else {
                listOf(
                    "$host/wefeed-h5api-bff/subject/detail?subjectId=$encodedId",
                    "$host/wefeed-h5-api/subject/detail?subjectId=$encodedId"
                )
            }
            for (url in endpoints) {
                val parsed = runCatching {
                    val (code, body) = if (isMobile) {
                        executeMobileSigned(host = host, url = url)
                    } else {
                        executeH5WithSession(host = host, url = url, referer = "$host/")
                    }
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code from $host")
                    }
                    val meta = parseSubjectDetailMetadataJson(body, baseSubject, host)
                    val detail = meta.fullDetail
                    if (detail.subject.title.isBlank() && meta.episodesBySeason.isEmpty()) {
                        null
                    } else {
                        markHostSuccess(host)
                        subjectDetailCache[cleanId] = detail.subject
                        if (detail.dubSubjects.isNotEmpty()) {
                            subjectDubsCache[cleanId] = detail.dubSubjects
                        }
                        subjectFullDetailCache[cleanId] = detail
                        detail
                    }
                }.onFailure { lastError = it }.getOrNull()
                if (parsed != null) {
                    return@withContext Result.success(parsed)
                }
            }
        }
        Result.failure(lastError ?: IllegalStateException("Unable to load MovieBox-TUI details for $cleanId"))
    }

    suspend fun fetchSubjectRecommendations(
        subject: MovieBoxSubject,
        customHost: String = ""
    ): List<MovieBoxSubject> = withContext(Dispatchers.IO) {
        subjectFullDetailCache[subject.subjectId]?.recommendations?.takeIf { it.isNotEmpty() }?.let {
            return@withContext it
        }
        val encodedId = URLEncoder.encode(subject.subjectId, "UTF-8")
        for (host in candidateHosts(customHost).take(3)) {
            val isMobile = isMobileBackendHost(host)
            val urls = if (isMobile) {
                listOf("$host/wefeed-mobile-bff/subject-api/detail-rec?subjectId=$encodedId&page=1&perPage=18")
            } else {
                listOf("$host/wefeed-h5api-bff/subject/detail-rec?subjectId=$encodedId&page=1&perPage=18")
            }
            for (url in urls) {
                val found = runCatching {
                    val (code, body) = if (isMobile) {
                        executeMobileSigned(host = host, url = url)
                    } else {
                        executeH5WithSession(host = host, url = url, referer = "$host/")
                    }
                    if (code in 200..299) {
                        parseSearchResponseJson(body, host).filter { it.subjectId != subject.subjectId }
                    } else {
                        emptyList()
                    }
                }.getOrDefault(emptyList())
                if (found.isNotEmpty()) return@withContext found
            }
        }
        val query = subject.genres.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: subject.title.split(" ").firstOrNull { it.length > 3 }
            ?: return@withContext emptyList()
        searchSubjects(query = query, mediaType = "all", page = 1, perPage = 16, customHost = customHost)
            .getOrDefault(emptyList())
            .filter { it.subjectId != subject.subjectId }
    }

    private fun filterSubjectsByMediaType(
        subjects: List<MovieBoxSubject>,
        mediaType: String
    ): List<MovieBoxSubject> {
        return when {
            mediaType.equals("movie", ignoreCase = true) -> subjects.filter { it.subjectType == 1 }
            mediaType.equals("tv", ignoreCase = true) -> subjects.filter { it.subjectType == 2 }
            else -> subjects
        }
    }

    private fun filterSubjectsLocally(
        subjects: List<MovieBoxSubject>,
        mediaType: String,
        genre: String,
        country: String,
        year: Int?
    ): List<MovieBoxSubject> {
        return subjects.filter { s ->
            val typeOk = when {
                mediaType.equals("movie", ignoreCase = true) -> s.subjectType == 1
                mediaType.equals("tv", ignoreCase = true) -> s.subjectType == 2
                else -> true
            }
            val genreOk = genre.isBlank() || genre.equals("All", ignoreCase = true) ||
                s.genres.isEmpty() || s.genres.any { it.contains(genre, ignoreCase = true) }
            val countryOk = country.isBlank() || s.originCountry.isEmpty() ||
                s.originCountry.any { it.contains(country, ignoreCase = true) }
            val yearOk = year == null || s.releaseYear.isBlank() || s.releaseYear.toIntOrNull() == year
            typeOk && genreOk && countryOk && yearOk
        }
    }

    private fun sortSubjectsLocally(subjects: List<MovieBoxSubject>, sortBy: String): List<MovieBoxSubject> {
        return when (sortBy) {
            "rating" -> subjects.sortedByDescending { it.numericRating }
            "newest" -> subjects.sortedByDescending { it.releaseDate }
            else -> subjects
        }
    }

    private fun fetchMobileDetailPath(host: String, subject: MovieBoxSubject): String? {
        val enriched = fetchSubjectDetailFromHost(host, subject, isMobile = true)
        return enriched?.detailPath?.ifBlank { null }
    }

    private fun fetchH5DetailPath(host: String, subject: MovieBoxSubject): String? {
        val enriched = fetchSubjectDetailFromHost(host, subject, isMobile = false)
        if (!enriched?.detailPath.isNullOrBlank()) {
            return enriched?.detailPath?.ifBlank { null }
        }
        if (subject.title.isNotBlank()) {
            val payload = mapAdapter.toJson(
                mapOf("keyword" to subject.title, "page" to 1, "perPage" to 5, "subjectType" to subject.subjectType)
            )
            return runCatching {
                val (code, body) = executeH5WithSession(
                    host = host,
                    url = "$host/wefeed-h5api-bff/subject/search",
                    referer = "$host/",
                    postJson = payload
                )
                if (code !in 200..299) return@runCatching null
                val candidates = parseSearchResponseJson(body, host)
                candidates.firstOrNull { it.subjectId == subject.subjectId }?.detailPath?.ifBlank { null }
                    ?: candidates.firstOrNull()?.detailPath?.ifBlank { null }
            }.getOrNull()
        }
        return null
    }

    private fun fetchSubjectDetailMetadata(
        subject: MovieBoxSubject,
        customHost: String = ""
    ): MovieBoxSubject {
        subjectDetailCache[subject.subjectId]?.let { cached ->
            return mergeSubjectMetadata(subject, cached)
        }
        val hosts = buildList {
            if (subject.sourceHost.isNotBlank()) add(normalizeHostUrl(subject.sourceHost))
            addAll(candidateHosts(customHost))
        }.distinct()

        for (host in hosts.take(3)) {
            val detailed = fetchSubjectDetailFromHost(host, subject, isMobile = isMobileBackendHost(host))
            if (detailed != null) {
                return mergeSubjectMetadata(subject, detailed)
            }
        }
        return subject
    }

    private fun fetchSubjectDetailFromHost(
        host: String,
        subject: MovieBoxSubject,
        isMobile: Boolean
    ): MovieBoxSubject? {
        val encodedId = URLEncoder.encode(subject.subjectId, "UTF-8")
        val endpoints = if (isMobile) {
            listOf(
                "$host/wefeed-mobile-bff/subject-api/get?subjectId=$encodedId",
                "$host/wefeed-mobile-bff/subject-api/detail?subjectId=$encodedId"
            )
        } else {
            listOf(
                "$host/wefeed-h5api-bff/subject/detail?subjectId=$encodedId",
                "$host/wefeed-h5-api/subject/detail?subjectId=$encodedId"
            )
        }
        for (url in endpoints) {
            val result = runCatching {
                val (code, body) = if (isMobile) {
                    executeMobileSigned(host = host, url = url)
                } else {
                    executeH5WithSession(host = host, url = url, referer = "$host/")
                }
                if (code !in 200..299) return@runCatching null
                val parsed = parseSubjectDetailMetadataJson(body, subject, host)
                if (parsed.dubs.isNotEmpty()) {
                    subjectDubsCache[subject.subjectId] = parsed.dubs
                }
                subjectDetailCache[subject.subjectId] = parsed.subject
                subjectFullDetailCache[subject.subjectId] = parsed.fullDetail
                parsed.subject
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    private fun fetchSubjectDetailDubs(
        subject: MovieBoxSubject,
        customHost: String = ""
    ): List<MovieBoxSubject> {
        subjectDubsCache[subject.subjectId]?.let { cached ->
            if (cached.isNotEmpty()) return cached
        }
        val encodedId = URLEncoder.encode(subject.subjectId, "UTF-8")
        val hosts = buildList {
            if (subject.sourceHost.isNotBlank()) add(normalizeHostUrl(subject.sourceHost))
            addAll(candidateHosts(customHost))
        }.distinct()

        for (host in hosts.take(4)) {
            if (isMobileBackendHost(host)) {
                val endpoints = listOf(
                    "$host/wefeed-mobile-bff/subject-api/get?subjectId=$encodedId",
                    "$host/wefeed-mobile-bff/subject-api/detail?subjectId=$encodedId"
                )
                for (url in endpoints) {
                    val dubs = runCatching {
                        val (code, body) = executeMobileSigned(host = host, url = url)
                        if (code !in 200..299) return@runCatching emptyList()
                        parseSubjectDetailMetadataJson(body, subject, host).let { parsed ->
                            subjectDetailCache.putIfAbsent(subject.subjectId, parsed.subject)
                            subjectFullDetailCache.putIfAbsent(subject.subjectId, parsed.fullDetail)
                            parsed.dubs
                        }
                    }.getOrDefault(emptyList())
                    if (dubs.isNotEmpty()) {
                        subjectDubsCache[subject.subjectId] = dubs
                        return dubs
                    }
                }
            } else {
                val endpoints = listOf(
                    "$host/wefeed-h5api-bff/subject/detail?subjectId=$encodedId",
                    "$host/wefeed-h5-api/subject/detail?subjectId=$encodedId"
                )
                for (url in endpoints) {
                    val dubs = runCatching {
                        val (code, body) = executeH5WithSession(host = host, url = url, referer = "$host/")
                        if (code !in 200..299) return@runCatching emptyList()
                        parseSubjectDetailMetadataJson(body, subject, host).let { parsed ->
                            subjectDetailCache.putIfAbsent(subject.subjectId, parsed.subject)
                            subjectFullDetailCache.putIfAbsent(subject.subjectId, parsed.fullDetail)
                            parsed.dubs
                        }
                    }.getOrDefault(emptyList())
                    if (dubs.isNotEmpty()) {
                        subjectDubsCache[subject.subjectId] = dubs
                        return dubs
                    }
                }
            }
        }
        return emptyList()
    }

    data class SubjectDetailMetadataResult(
        val subject: MovieBoxSubject,
        val dubs: List<MovieBoxSubject>,
        val seasons: List<SeasonInfo> = emptyList(),
        val episodesBySeason: Map<Int, List<EpisodeInfo>> = emptyMap(),
        val recommendations: List<MovieBoxSubject> = emptyList(),
        val fullDetail: MovieBoxSubjectDetail = MovieBoxSubjectDetail(subject = subject)
    )

    fun parseSubjectDetailDubsJson(
        json: String,
        baseSubject: MovieBoxSubject,
        sourceHost: String = DEFAULT_HOST
    ): Pair<String, List<MovieBoxSubject>> {
        val parsed = parseSubjectDetailMetadataJson(json, baseSubject, sourceHost)
        return parsed.subject.detailPath to parsed.dubs
    }

    fun parseSubjectDetailMetadataJson(
        json: String,
        baseSubject: MovieBoxSubject,
        sourceHost: String = DEFAULT_HOST
    ): SubjectDetailMetadataResult {
        val trimmed = json.trim()
        if (trimmed.isBlank()) {
            val emptySubj = baseSubject.copy(detailPath = "")
            return SubjectDetailMetadataResult(emptySubj, emptyList())
        }
        val root = runCatching { mapAdapter.fromJson(trimmed) }.getOrNull() ?: run {
            val emptySubj = baseSubject.copy(detailPath = "")
            return SubjectDetailMetadataResult(emptySubj, emptyList())
        }
        val data = root["data"].asMapOrNull() ?: root
        val subj = data["subject"].asMapOrNull() ?: data
        val detailPath = subj["detailPath"].asCleanString()
            .ifBlank { data["detailPath"].asCleanString() }
            .ifBlank { baseSubject.detailPath }

        val parsedImdbId = extractImdbIdFromMap(subj).ifBlank { extractImdbIdFromMap(data) }.ifBlank { baseSubject.imdbId }
        val parsedTmdbId = extractTmdbIdFromMap(subj) ?: extractTmdbIdFromMap(data) ?: baseSubject.tmdbId
        val parsedOriginalTitle = extractOriginalTitleFromMap(subj)
            .ifBlank { extractOriginalTitleFromMap(data) }
            .ifBlank { baseSubject.originalTitle }
        val parsedReleaseDate = extractReleaseDateFromMap(subj)
            .ifBlank { extractReleaseDateFromMap(data) }
            .ifBlank { baseSubject.releaseDate }
        val parsedType = subj["subjectType"].asIntOrNull()
            ?: data["subjectType"].asIntOrNull()
            ?: baseSubject.subjectType
        val parsedTitle = subj["title"].asCleanString()
            .ifBlank { subj["name"].asCleanString() }
            .ifBlank { baseSubject.title }
        val parsedDescription = subj["description"].asCleanString()
            .ifBlank { subj["overview"].asCleanString() }
            .ifBlank { subj["synopsis"].asCleanString() }
            .ifBlank { data["description"].asCleanString() }
            .ifBlank { baseSubject.description }
        val parsedCover = extractCoverUrlFromMap(subj).ifBlank { baseSubject.coverUrl }
        val parsedBackdrop = extractBackdropUrlFromMap(subj, data).ifBlank { parsedCover }.ifBlank { baseSubject.backdropUrl }
        val parsedRating = subj["imdbRatingValue"].asCleanString()
            .ifBlank { subj["imdbRating"].asCleanString() }
            .ifBlank { subj["score"].asCleanString() }
            .ifBlank { baseSubject.imdbRating }
        val parsedGenres = extractGenresFromMap(subj).ifEmpty { extractGenresFromMap(data) }.ifEmpty { baseSubject.genres }
        val parsedCountries = extractCountriesFromMap(subj).ifEmpty { extractCountriesFromMap(data) }.ifEmpty { baseSubject.originCountry }
        val parsedCert = extractCertificationFromMap(subj).ifBlank { extractCertificationFromMap(data) }.ifBlank { baseSubject.certification }
        val parsedDuration = subj["duration"].asIntOrNull()?.takeIf { it > 0 } ?: baseSubject.durationSeconds
        val runtimeMins = parsedDuration.takeIf { it > 0 }?.let { secs ->
            if (secs > 300) (secs / 60).coerceAtLeast(1) else secs
        }
        val (parsedTrailerKey, parsedTrailerUrl) = extractTrailerFromDetail(subj, data)
        val parsedSeasonsList = extractSeasonInfoAndEpisodes(
            data = data,
            subj = subj,
            fallbackBackdrop = parsedBackdrop.ifBlank { parsedCover },
            defaultEpisodeRuntimeMinutes = runtimeMins
        )
        val seasons = parsedSeasonsList.first.ifEmpty { baseSubject.seasons }
        val episodesBySeason = parsedSeasonsList.second
        val parsedAvailableSeasonNums = extractAvailableSeasonsFromDetail(data, subj)
            .ifEmpty { seasons.map { it.seasonNumber }.filter { it > 0 } }
            .ifEmpty { baseSubject.availableSeasons }
        val seasonCount = seasons.count { it.seasonNumber > 0 }
            .coerceAtLeast(parsedAvailableSeasonNums.size)
            .coerceAtLeast(baseSubject.numberOfSeasons)
        val epPerSeason = seasons.firstOrNull { it.seasonNumber > 0 }?.episodeCount
            ?: baseSubject.episodesPerSeason
        val parsedLang = extractLanguageFromSubjectMap(subj).ifBlank { baseSubject.language }

        val enrichedSubject = baseSubject.copy(
            title = parsedTitle,
            description = parsedDescription,
            subjectType = parsedType,
            releaseDate = parsedReleaseDate,
            imdbRating = parsedRating,
            detailPath = detailPath,
            coverUrl = parsedCover,
            backdropUrl = parsedBackdrop,
            sourceHost = sourceHost.ifBlank { baseSubject.sourceHost },
            language = parsedLang,
            imdbId = parsedImdbId,
            originalTitle = parsedOriginalTitle,
            availableSeasons = parsedAvailableSeasonNums,
            genres = parsedGenres,
            originCountry = parsedCountries,
            certification = parsedCert,
            durationSeconds = parsedDuration,
            trailerYoutubeKey = parsedTrailerKey ?: baseSubject.trailerYoutubeKey,
            trailerUrl = parsedTrailerUrl.ifBlank { baseSubject.trailerUrl },
            numberOfSeasons = seasonCount,
            episodesPerSeason = epPerSeason,
            seasons = seasons,
            tmdbId = parsedTmdbId
        )

        val rawDubs = buildList {
            addAll(subj["dubs"].asMapListOrEmpty())
            addAll(data["dubs"].asMapListOrEmpty())
            addAll(data["subjectDubs"].asMapListOrEmpty())
            addAll(root["dubs"].asMapListOrEmpty())
        }
        val dubSubjects = rawDubs.mapNotNull { dub ->
            val dubId = dub["subjectId"].asCleanString()
                .ifBlank { dub["id"].asCleanString() }
            if (dubId.isBlank()) return@mapNotNull null
            val rawLang = dub["lanName"].asCleanString()
                .ifBlank { dub["language"].asCleanString() }
                .ifBlank { dub["langName"].asCleanString() }
                .ifBlank { dub["name"].asCleanString() }
                .ifBlank { dub["lan"].asCleanString() }
                .ifBlank { dub["lanCode"].asCleanString() }
            val normalizedLang = normalizeLanguageLabel(rawLang)
            val dubPath = dub["detailPath"].asCleanString().ifBlank { detailPath }
            enrichedSubject.copy(
                subjectId = dubId,
                detailPath = dubPath,
                sourceHost = sourceHost,
                language = normalizedLang
            )
        }.distinctBy { it.subjectId }

        val rawRecMaps = buildList {
            addAll(data["recommend"].asMapListOrEmpty())
            addAll(data["recommends"].asMapListOrEmpty())
            addAll(data["related"].asMapListOrEmpty())
            addAll(data["forYou"].asMapListOrEmpty())
            addAll(data["recommendList"].asMapListOrEmpty())
            addAll(data["subjectRecommend"].asMapListOrEmpty())
            addAll(subj["recommend"].asMapListOrEmpty())
            addAll(subj["recommends"].asMapListOrEmpty())
        }
        val recommendations = rawRecMaps.mapNotNull { mapToMovieBoxSubject(it, sourceHost) }
            .filter { it.subjectId != enrichedSubject.subjectId }
            .distinctBy { it.subjectId }

        val fullDetail = MovieBoxSubjectDetail(
            subject = enrichedSubject,
            seasons = seasons,
            episodesBySeason = episodesBySeason,
            recommendations = recommendations,
            certification = parsedCert,
            trailerYoutubeKey = parsedTrailerKey ?: baseSubject.trailerYoutubeKey,
            trailerUrl = parsedTrailerUrl.ifBlank { baseSubject.trailerUrl },
            imdbId = parsedImdbId,
            originalTitle = parsedOriginalTitle,
            dubSubjects = dubSubjects,
            sourceHost = sourceHost.ifBlank { baseSubject.sourceHost }
        )

        return SubjectDetailMetadataResult(
            subject = enrichedSubject,
            dubs = dubSubjects,
            seasons = seasons,
            episodesBySeason = episodesBySeason,
            recommendations = recommendations,
            fullDetail = fullDetail
        )
    }

    private fun buildH5BaseRequest(
        url: String,
        host: String = DEFAULT_HOST,
        token: String = "",
        referer: String = "$host/"
    ): Request.Builder {
        val origin = originForHost(host)
        return Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/plain, */*")
            .header("Content-Type", "application/json")
            .header("Origin", origin)
            .header("Referer", referer)
            .header("User-Agent", H5_DESKTOP_USER_AGENT)
            .header("X-Client-Info", H5_SESSION_CLIENT_INFO)
            .header("X-Request-Lang", "en")
            .header("X-No-High-Risk-Restrict", "0")
            .header("X-Vip-Restrict", "0")
            .apply {
                if (token.isNotBlank()) {
                    header("Authorization", "Bearer $token")
                }
            }
    }

    private fun collectStreamCandidateMaps(
        root: Map<String, Any?>,
        data: Map<String, Any?>
    ): List<Map<String, Any?>> {
        val resourceMap = data["resource"].asMapOrNull()
        val subjectMap = data["subject"].asMapOrNull()
        return buildList {
            addAll(data["downloads"].asMapListOrEmpty())
            addAll(data["streams"].asMapListOrEmpty())
            addAll(data["sources"].asMapListOrEmpty())
            addAll(data["list"].asMapListOrEmpty())
            addAll(data["playUrls"].asMapListOrEmpty())
            addAll(data["resourceDetectors"].asMapListOrEmpty())
            addAll(data["detector"].asMapListOrEmpty())
            resourceMap?.let { res ->
                addAll(res["downloads"].asMapListOrEmpty())
                addAll(res["streams"].asMapListOrEmpty())
                addAll(res["sources"].asMapListOrEmpty())
                addAll(res["list"].asMapListOrEmpty())
                addAll(res["playUrls"].asMapListOrEmpty())
                addAll(res["resourceDetectors"].asMapListOrEmpty())
                addAll(res["detector"].asMapListOrEmpty())
            }
            subjectMap?.let { subj ->
                addAll(subj["resourceDetectors"].asMapListOrEmpty())
                addAll(subj["detector"].asMapListOrEmpty())
                addAll(subj["downloads"].asMapListOrEmpty())
                addAll(subj["streams"].asMapListOrEmpty())
            }
            addAll(root["downloads"].asMapListOrEmpty())
            addAll(root["streams"].asMapListOrEmpty())
        }
    }

    private fun collectIdsFromJson(
        json: String,
        resourceIds: MutableSet<String>,
        streamIds: MutableSet<String>
    ) {
        val root = runCatching { mapAdapter.fromJson(json.trim()) }.getOrNull() ?: return
        val data = root["data"].asMapOrNull() ?: root
        val allEntries = collectStreamCandidateMaps(root, data)
        for (entry in allEntries) {
            val rid = entry["resourceId"].asCleanString()
            if (rid.isNotBlank()) resourceIds.add(rid)
            val sid = entry["streamId"].asCleanString().ifBlank { entry["id"].asCleanString() }
            if (sid.isNotBlank() && rid.isBlank()) streamIds.add(sid)
        }
    }

    fun extractFailedResourceHints(json: String): List<FailedResourceHint> {
        val root = runCatching { mapAdapter.fromJson(json.trim()) }.getOrNull() ?: return emptyList()
        val data = root["data"].asMapOrNull() ?: root
        val entries = collectStreamCandidateMaps(root, data)
        val hints = mutableListOf<FailedResourceHint>()
        for (entry in entries) {
            val rawUrl = entry["url"].asCleanString()
                .ifBlank { entry["downloadUrl"].asCleanString() }
                .ifBlank { entry["playUrl"].asCleanString() }
                .ifBlank { entry["resourceLink"].asCleanString() }
                .ifBlank { entry["videoUrl"].asCleanString() }
            if (rawUrl.isBlank()) continue
            if (isBaitOrBlockedUrl(rawUrl) || isUnhostedHlsUrl(rawUrl)) {
                val rid = entry["resourceId"].asCleanString()
                    .ifBlank { entry["id"].asCleanString() }
                hints.add(FailedResourceHint(resourceId = rid, failUrl = rawUrl))
            }
        }
        return hints.distinct()
    }

    private fun isSuccessfulApiPayload(json: String): Boolean {
        val root = runCatching { mapAdapter.fromJson(json) }.getOrNull() ?: return false
        val code = root["code"].asIntOrNull()
        val status = root["status"].asIntOrNull()
        return code == 0 || code == 200 || status == 200
    }

    private fun deduplicateSearchSubjects(items: List<MovieBoxSubject>): List<MovieBoxSubject> {
        if (items.size <= 1) return items
        return items.groupBy { it.subjectId }
            .values
            .map { group ->
                val preferred = group.minByOrNull { item ->
                    val title = item.title
                    when {
                        Regex("\\bS1\\b", RegexOption.IGNORE_CASE).containsMatchIn(title) -> 0
                        !Regex("\\bS\\d+\\b", RegexOption.IGNORE_CASE).containsMatchIn(title) -> 1
                        else -> 2
                    }
                } ?: group.first()
                group.fold(preferred) { acc, next -> mergeSubjectMetadata(acc, next) }
            }
    }

    fun parseSearchResponseJson(json: String, sourceHost: String = DEFAULT_HOST): List<MovieBoxSubject> {
        return parsePagedSubjectResponseJson(json, sourceHost, page = 1).subjects
    }

    fun parsePagedSubjectResponseJson(
        json: String,
        sourceHost: String = DEFAULT_HOST,
        page: Int = 1
    ): PagedSubjectResponse {
        val trimmed = json.trim()
        if (trimmed.isBlank()) return PagedSubjectResponse(emptyList(), 0, false, page)
        val root = runCatching { mapAdapter.fromJson(trimmed) }.getOrNull()
            ?: return PagedSubjectResponse(emptyList(), 0, false, page)
        val data = root["data"].asMapOrNull() ?: root

        val directLists = buildList {
            addAll(data["items"].asMapListOrEmpty())
            addAll(data["results"].asMapListOrEmpty())
            addAll(data["subjects"].asMapListOrEmpty())
            addAll(data["subjectList"].asMapListOrEmpty())
            addAll(data["list"].asMapListOrEmpty())
            addAll(data["rankingList"].asMapListOrEmpty())
            addAll(root["items"].asMapListOrEmpty())
            addAll(root["results"].asMapListOrEmpty())
        }

        val nestedOperating = buildList {
            for (section in data["operatingList"].asMapListOrEmpty() +
                data["modules"].asMapListOrEmpty() +
                data["tabList"].asMapListOrEmpty() +
                root["operatingList"].asMapListOrEmpty()
            ) {
                addAll(section["subjects"].asMapListOrEmpty())
                addAll(section["items"].asMapListOrEmpty())
                addAll(section["list"].asMapListOrEmpty())
                section["banner"].asMapOrNull()?.get("items")?.asMapListOrEmpty()?.let { addAll(it) }
                section["banner"].asMapOrNull()?.get("subjectList")?.asMapListOrEmpty()?.let { addAll(it) }
                section["subject"].asMapOrNull()?.let { add(it) }
            }
            data["banner"].asMapOrNull()?.let { banner ->
                addAll(banner["items"].asMapListOrEmpty())
                addAll(banner["subjects"].asMapListOrEmpty())
            }
        }

        val parsedSubjects = (directLists + nestedOperating)
            .mapNotNull { mapToMovieBoxSubject(it, sourceHost) }
            .distinctBy { it.subjectId }

        val pagerMap = data["pager"].asMapOrNull() ?: root["pager"].asMapOrNull()
        val totalResults = (pagerMap?.get("totalCount").asIntOrNull()
            ?: data["totalCount"].asIntOrNull()
            ?: data["total"].asIntOrNull()
            ?: root["totalCount"].asIntOrNull()
            ?: (parsedSubjects.size * 10)).coerceAtLeast(parsedSubjects.size)
        val hasMore = (pagerMap?.get("hasMore") as? Boolean)
            ?: (data["hasMore"] as? Boolean)
            ?: (parsedSubjects.size >= 10)

        return PagedSubjectResponse(
            subjects = parsedSubjects,
            totalResults = totalResults,
            hasMore = hasMore,
            page = page
        )
    }

    private fun mapToMovieBoxSubject(
        item: Map<String, Any?>,
        sourceHost: String
    ): MovieBoxSubject? {
        val unwrapped = item["subject"].asMapOrNull() ?: item
        val id = unwrapped["subjectId"].asCleanString()
            .ifBlank { unwrapped["id"].asCleanString() }
            .ifBlank { item["subjectId"].asCleanString() }
        val title = unwrapped["title"].asCleanString()
            .ifBlank { unwrapped["name"].asCleanString() }
        if (id.isBlank() || title.isBlank()) return null

        val coverUrl = extractCoverUrlFromMap(unwrapped)
        val backdropUrl = extractBackdropUrlFromMap(unwrapped, item).ifBlank { coverUrl }
        val rawSubjectType = unwrapped["subjectType"].asIntOrNull()
            ?: item["subjectType"].asIntOrNull()
            ?: if (unwrapped["mediaType"].asCleanString().equals("tv", ignoreCase = true)) 2 else 1

        val rawLang = extractLanguageFromSubjectMap(unwrapped)
            .ifBlank { extractLanguageFromTitle(title) }
        val ratingStr = unwrapped["imdbRatingValue"].asCleanString()
            .ifBlank { unwrapped["imdbRating"].asCleanString() }
            .ifBlank { unwrapped["score"].asCleanString() }
        val ratingDouble = ratingStr.toDoubleOrNull() ?: 0.0
        val popularity = unwrapped["popularity"].asCleanString().toDoubleOrNull()
            ?: unwrapped["hot"].asCleanString().toDoubleOrNull()
            ?: unwrapped["viewCount"].asCleanString().toDoubleOrNull()
            ?: (ratingDouble * 12.0 + if (coverUrl.isNotBlank()) 10.0 else 0.0)
        val durationSecs = unwrapped["duration"].asIntOrNull() ?: 0

        return MovieBoxSubject(
            subjectId = id,
            subjectType = rawSubjectType,
            title = title,
            description = unwrapped["description"].asCleanString()
                .ifBlank { unwrapped["overview"].asCleanString() }
                .ifBlank { unwrapped["synopsis"].asCleanString() },
            releaseDate = extractReleaseDateFromMap(unwrapped),
            imdbRating = ratingStr,
            detailPath = unwrapped["detailPath"].asCleanString().ifBlank { item["detailPath"].asCleanString() },
            coverUrl = coverUrl,
            backdropUrl = backdropUrl,
            hasResource = unwrapped["hasResource"] as? Boolean ?: true,
            sourceHost = sourceHost,
            language = normalizeLanguageLabel(rawLang),
            imdbId = extractImdbIdFromMap(unwrapped),
            originalTitle = extractOriginalTitleFromMap(unwrapped),
            genres = extractGenresFromMap(unwrapped),
            originCountry = extractCountriesFromMap(unwrapped),
            certification = extractCertificationFromMap(unwrapped),
            durationSeconds = durationSecs,
            popularity = popularity,
            tmdbId = extractTmdbIdFromMap(unwrapped) ?: extractTmdbIdFromMap(item)
        )
    }

    fun parseDownloadResponseJson(
        json: String,
        subject: MovieBoxSubject,
        sourceHost: String = DEFAULT_HOST,
        season: Int = 1,
        episode: Int = 1,
        refererOverride: String? = null,
        userAgentOverride: String? = null
    ): MovieBoxDownloadBundle {
        val trimmed = json.trim()
        if (trimmed.isBlank()) {
            return MovieBoxDownloadBundle(subject = subject, options = emptyList(), sourceHost = sourceHost)
        }
        val root = runCatching { mapAdapter.fromJson(trimmed) }.getOrNull()
            ?: return MovieBoxDownloadBundle(subject = subject, options = emptyList(), sourceHost = sourceHost)
        val data = root["data"].asMapOrNull() ?: root

        val rawDownloads = collectStreamCandidateMaps(root, data)

        val singleUrlFallback = data["downloadUrl"].asCleanString()
            .ifBlank { data["playUrl"].asCleanString() }
            .ifBlank { data["resourceLink"].asCleanString() }
            .ifBlank { data["url"].asCleanString() }

        val effectiveReferer = refererOverride
            ?: "${originForHost(normalizeHostUrl(sourceHost))}/"
        val effectiveUserAgent = userAgentOverride ?: H5_DESKTOP_USER_AGENT
        val fallbackSubjectLang = normalizeLanguageLabel(
            subject.language.ifBlank { extractLanguageFromTitle(subject.title) }
        )

        val embeddedCaptions = mutableListOf<Map<String, Any?>>()
        val parsedOptions = rawDownloads.mapIndexedNotNull { idx, entry ->
            embeddedCaptions.addAll(entry["extCaptions"].asMapListOrEmpty())
            embeddedCaptions.addAll(entry["captions"].asMapListOrEmpty())
            embeddedCaptions.addAll(entry["subtitles"].asMapListOrEmpty())

            // Respect explicit season/episode scoping when parsing multi-episode resource lists (e.g. /subject-api/get)
            if (subject.subjectType == 2 && season > 0 && episode > 0) {
                val entrySe = entry["se"].asIntOrNull() ?: entry["season"].asIntOrNull()
                val entryEp = entry["ep"].asIntOrNull() ?: entry["episode"].asIntOrNull()
                if (entrySe != null && entrySe > 0 && entrySe != season) return@mapIndexedNotNull null
                if (entryEp != null && entryEp > 0 && entryEp != episode) return@mapIndexedNotNull null
            }

            val signCookie = extractCookieHeaderFromEntry(entry)
            val rawDirectUrl = entry["url"].asCleanString()
                .ifBlank { entry["downloadUrl"].asCleanString() }
                .ifBlank { entry["playUrl"].asCleanString() }
                .ifBlank { entry["resourceLink"].asCleanString() }
                .ifBlank { entry["videoUrl"].asCleanString() }
            val url = rawDirectUrl.ifBlank {
                decodeEdgeCacheUrlPrefix(signCookie).orEmpty()
            }
            if (url.isBlank() || isBaitOrBlockedUrl(url) || isUnhostedHlsUrl(url)) {
                return@mapIndexedNotNull null
            }

            val resInt = parseResolutionNumber(
                entry["resolution"] ?: entry["resolutions"] ?: entry["quality"]
            )
            val resLabel = when {
                resInt >= 2160 -> "4K Ultra HD"
                resInt >= 1080 -> "1080p Full HD"
                resInt >= 720 -> "720p HD"
                resInt >= 480 -> "480p SD"
                resInt > 0 -> "${resInt}p"
                else -> entry["quality"].asCleanString().ifBlank { "Auto" }
            }
            val sizeBytes = entry["size"].asLongOrNull()
                ?: entry["fileSize"].asLongOrNull()
                ?: 0L
            val format = entry["format"].asCleanString()
                .ifBlank { inferFormatFromUrl(url) }
                .uppercase(Locale.US)
            val rawEntryLang = entry["lanName"].asCleanString()
                .ifBlank { entry["language"].asCleanString() }
                .ifBlank { entry["audioLanguage"].asCleanString() }
                .ifBlank { entry["audioLang"].asCleanString() }
                .ifBlank { entry["audio"].asCleanString() }
                .ifBlank { entry["dubName"].asCleanString() }
                .ifBlank { entry["lan"].asCleanString() }
                .ifBlank { entry["lang"].asCleanString() }
                .ifBlank { extractLanguageFromTitle(entry["name"].asCleanString()) }
                .ifBlank { extractLanguageFromTitle(entry["title"].asCleanString()) }
                .ifBlank { fallbackSubjectLang }
            val resolvedLang = normalizeLanguageLabel(rawEntryLang)

            MovieBoxDownloadOption(
                id = entry["id"].asCleanString()
                    .ifBlank { entry["resourceId"].asCleanString() }
                    .ifBlank { "opt_${idx}_$resInt" },
                resolution = resInt,
                resolutionLabel = resLabel,
                sizeBytes = sizeBytes,
                downloadUrl = url,
                format = format,
                refererHeader = effectiveReferer,
                userAgentHeader = effectiveUserAgent,
                cookieHeader = signCookie,
                language = resolvedLang
            )
        }.ifEmpty {
            if (singleUrlFallback.isNotBlank() &&
                !isBaitOrBlockedUrl(singleUrlFallback) &&
                !isUnhostedHlsUrl(singleUrlFallback)
            ) {
                listOf(
                    MovieBoxDownloadOption(
                        id = "opt_default",
                        resolution = 720,
                        resolutionLabel = "720p HD",
                        sizeBytes = data["fileSize"].asLongOrNull() ?: 0L,
                        downloadUrl = singleUrlFallback,
                        format = inferFormatFromUrl(singleUrlFallback),
                        refererHeader = effectiveReferer,
                        userAgentHeader = effectiveUserAgent,
                        language = fallbackSubjectLang
                    )
                )
            } else {
                emptyList()
            }
        }

        val finalOptions = finalizeOptions(parsedOptions)

        val rawCaptions = buildList {
            addAll(data["captions"].asMapListOrEmpty())
            addAll(data["subtitles"].asMapListOrEmpty())
            addAll(data["extCaptions"].asMapListOrEmpty())
            addAll(data["list"].asMapListOrEmpty().filter { !it["url"].asCleanString().endsWith(".mp4", ignoreCase = true) })
            addAll(root["captions"].asMapListOrEmpty())
            addAll(embeddedCaptions)
        }

        val parsedSubtitles = rawCaptions.mapIndexedNotNull { idx, entry ->
            val subUrl = entry["url"].asCleanString()
            if (subUrl.isBlank()) return@mapIndexedNotNull null
            if (!subUrl.contains(".srt", ignoreCase = true) &&
                !subUrl.contains(".vtt", ignoreCase = true) &&
                entry["lan"].asCleanString().isBlank() &&
                entry["lang"].asCleanString().isBlank() &&
                entry["lanName"].asCleanString().isBlank() &&
                entry["language"].asCleanString().isBlank()
            ) {
                return@mapIndexedNotNull null
            }
            val lanCode = entry["lan"].asCleanString()
                .ifBlank { entry["lang"].asCleanString() }
                .ifBlank { entry["languageCode"].asCleanString() }
                .ifBlank { "en" }
            val lanName = entry["lanName"].asCleanString()
                .ifBlank { entry["language"].asCleanString() }
                .ifBlank { entry["name"].asCleanString() }
                .ifBlank { lanCode.uppercase(Locale.US) }

            MovieBoxSubtitleOption(
                id = entry["id"].asCleanString().ifBlank { "sub_${idx}_$lanCode" },
                languageCode = lanCode,
                languageName = lanName,
                url = subUrl,
                sizeBytes = entry["size"].asLongOrNull() ?: 0L
            )
        }

        val finalSubtitles = finalizeSubtitles(parsedSubtitles)
        val languageGroups = buildLanguageGroupsFromOptions(
            primarySubject = subject,
            options = finalOptions,
            subtitles = finalSubtitles
        )

        return MovieBoxDownloadBundle(
            subject = subject,
            options = finalOptions,
            subtitles = finalSubtitles,
            sourceHost = sourceHost,
            season = season,
            episode = episode,
            languageGroups = languageGroups
        )
    }

    private fun finalizeOptions(options: List<MovieBoxDownloadOption>): List<MovieBoxDownloadOption> {
        if (options.isEmpty()) return emptyList()
        return options
            .filterNot { isBaitOrBlockedUrl(it.downloadUrl) || isUnhostedHlsUrl(it.downloadUrl) }
            .sortedWith(
                compareByDescending<MovieBoxDownloadOption> { it.resolution }
                    .thenBy { if (it.format.equals("MP4", ignoreCase = true)) 0 else 1 }
                    .thenByDescending { it.sizeBytes }
            )
            .distinctBy { it.downloadUrl }
            .distinctBy {
                val langKey = it.language.trim().lowercase(Locale.US)
                if (it.resolution > 0) "res_${it.resolution}_${it.format}_$langKey" else it.downloadUrl
            }
    }

    private fun extractCookieHeaderFromEntry(entry: Map<String, Any?>): String {
        val direct = entry["signCookie"].asCleanString()
            .ifBlank { entry["cookie"].asCleanString() }
            .ifBlank { entry["edgeCacheCookie"].asCleanString() }
            .ifBlank { entry["Edge-Cache-Cookie"].asCleanString() }
        if (direct.isNotBlank()) return direct

        val cookieMap = entry["cookies"].asMapOrNull() ?: entry
        val cfParts = listOf("CloudFront-Policy", "CloudFront-Signature", "CloudFront-Key-Pair-Id")
            .mapNotNull { key ->
                val v = cookieMap[key].asCleanString()
                if (v.isNotBlank()) "$key=$v" else null
            }
        if (cfParts.isNotEmpty()) return cfParts.joinToString("; ")

        val edgeCookie = cookieMap["Edge-Cache-Cookie"].asCleanString()
        if (edgeCookie.isNotBlank()) return "Edge-Cache-Cookie=$edgeCookie"
        return ""
    }

    private fun finalizeSubtitles(subtitles: List<MovieBoxSubtitleOption>): List<MovieBoxSubtitleOption> {
        if (subtitles.isEmpty()) return emptyList()
        return subtitles
            .distinctBy { "${it.languageCode}_${it.url}" }
            .sortedWith(
                compareBy<MovieBoxSubtitleOption> { !it.languageCode.equals("en", ignoreCase = true) }
                    .thenBy { it.languageName }
            )
    }

    fun collectSameTitleLanguageVariants(
        media: MediaItem,
        primarySubject: MovieBoxSubject,
        candidates: List<MovieBoxSubject>,
        targetSeason: Int = 1,
        canonical: TmdbCanonicalMetadata? = null
    ): List<MovieBoxSubject> {
        val targetTitles = buildTargetTitleSet(media, primarySubject, canonical)
        val expectedType = primarySubject.subjectType
        val targetTmdbId = canonical?.tmdbId ?: media.resolvedTmdbId() ?: primarySubject.tmdbId
        val targetImdbId = canonical?.imdbId?.takeIf { it.isNotBlank() }
            ?: media.imdbId.ifBlank { primarySubject.imdbId }
        val isTv = expectedType == 2
        val primaryExplicitSeason = if (isTv) extractSeasonNumberFromTitle(primarySubject.title) else null

        return candidates.filter { cand ->
            if (cand.subjectId == primarySubject.subjectId) return@filter false
            if (cand.subjectType != expectedType) return@filter false

            // Reject explicit TMDB ID conflicts
            if (targetTmdbId != null && cand.tmdbId != null && cand.tmdbId != targetTmdbId) {
                return@filter false
            }

            // Reject explicit IMDb ID conflicts
            if (targetImdbId.isNotBlank() && cand.imdbId.isNotBlank() &&
                !cand.imdbId.equals(targetImdbId, ignoreCase = true)
            ) {
                return@filter false
            }

            // If TV season differs explicitly, do not merge another season's dub
            if (isTv) {
                val candExplicitSeason = extractSeasonNumberFromTitle(cand.title)
                if (candExplicitSeason != null && candExplicitSeason != targetSeason &&
                    targetSeason !in cand.availableSeasons
                ) {
                    return@filter false
                }
                if (primaryExplicitSeason != null && candExplicitSeason != null &&
                    primaryExplicitSeason != candExplicitSeason
                ) {
                    return@filter false
                }
            }

            val idsExplicitlyMatch = (targetTmdbId != null && cand.tmdbId == targetTmdbId) ||
                (targetImdbId.isNotBlank() && cand.imdbId.equals(targetImdbId, ignoreCase = true))

            if (!idsExplicitlyMatch) {
                // Reject incompatible release year for homonyms/remakes
                if (!isReleaseYearCompatible(media, cand, targetSeason, isTv, canonical)) {
                    return@filter false
                }
                val candBase = normalizeTitle(stripTitleLanguageAndSeason(cand.title))
                val candOrigBase = normalizeTitle(stripTitleLanguageAndSeason(cand.originalTitle))
                val titleMatches = (candBase.isNotBlank() && candBase in targetTitles) ||
                    (candOrigBase.isNotBlank() && candOrigBase in targetTitles)
                if (!titleMatches) return@filter false
            }

            cand.language.isNotBlank() || extractLanguageFromTitle(cand.title).isNotBlank()
        }
    }

    fun mergeLanguageBundles(
        primarySubject: MovieBoxSubject,
        bundlesWithSubjects: List<Pair<MovieBoxSubject, MovieBoxDownloadBundle>>,
        season: Int = 1,
        episode: Int = 1
    ): MovieBoxDownloadBundle {
        val allOptions = mutableListOf<MovieBoxDownloadOption>()
        val allSubtitles = mutableListOf<MovieBoxSubtitleOption>()
        val groupedByLang = linkedMapOf<String, MutableList<MovieBoxDownloadOption>>()
        val subjectByLang = linkedMapOf<String, MovieBoxSubject>()
        val subtitlesByLang = linkedMapOf<String, MutableList<MovieBoxSubtitleOption>>()
        var winningHost = ""

        val hasAnyExplicitLang = bundlesWithSubjects.any { (subj, bundle) ->
            subj.language.isNotBlank() || bundle.options.any { it.language.isNotBlank() }
        }

        for ((subj, bundle) in bundlesWithSubjects) {
            if (winningHost.isBlank() && bundle.sourceHost.isNotBlank()) {
                winningHost = bundle.sourceHost
            }
            allSubtitles.addAll(bundle.subtitles)
            val subjLang = normalizeLanguageLabel(
                subj.language.ifBlank { extractLanguageFromTitle(subj.title) }
            )
            for (opt in bundle.options) {
                val optLang = opt.language.ifBlank { subjLang }.let { raw ->
                    if (raw.isBlank() && hasAnyExplicitLang && bundlesWithSubjects.size > 1) "Original" else raw
                }
                val taggedOption = if (optLang.isNotBlank() && opt.language != optLang) {
                    opt.copy(language = optLang)
                } else {
                    opt
                }
                allOptions.add(taggedOption)
                val groupKey = optLang.ifBlank { "Default" }
                groupedByLang.getOrPut(groupKey) { mutableListOf() }.add(taggedOption)
                subjectByLang.putIfAbsent(groupKey, subj.copy(language = optLang))
                subtitlesByLang.getOrPut(groupKey) { mutableListOf() }.addAll(bundle.subtitles)
            }
        }

        val groups = if (groupedByLang.size > 1) {
            groupedByLang.entries.map { (langLabel, opts) ->
                MovieBoxLanguageGroup(
                    language = langLabel,
                    subject = subjectByLang[langLabel] ?: primarySubject,
                    options = finalizeOptions(opts),
                    subtitles = finalizeSubtitles(subtitlesByLang[langLabel].orEmpty())
                )
            }.filter { it.options.isNotEmpty() }
        } else {
            emptyList()
        }

        val finalMergedOptions = finalizeOptions(allOptions)
        val finalMergedSubtitles = finalizeSubtitles(allSubtitles)

        return MovieBoxDownloadBundle(
            subject = primarySubject,
            options = finalMergedOptions,
            subtitles = finalMergedSubtitles,
            sourceHost = winningHost.ifBlank { DEFAULT_HOST },
            season = season,
            episode = episode,
            languageGroups = groups
        )
    }

    private fun buildLanguageGroupsFromOptions(
        primarySubject: MovieBoxSubject,
        options: List<MovieBoxDownloadOption>,
        subtitles: List<MovieBoxSubtitleOption>
    ): List<MovieBoxLanguageGroup> {
        val distinctLangs = options.map { it.language.trim() }.filter { it.isNotBlank() }.distinct()
        if (distinctLangs.size <= 1) return emptyList()
        val hasBlank = options.any { it.language.isBlank() }
        val grouped = linkedMapOf<String, MutableList<MovieBoxDownloadOption>>()
        for (opt in options) {
            val label = opt.language.ifBlank { if (hasBlank) "Original" else "Default" }
            grouped.getOrPut(label) { mutableListOf() }.add(
                if (opt.language.isBlank()) opt.copy(language = label) else opt
            )
        }
        if (grouped.size <= 1) return emptyList()
        return grouped.entries.map { (lang, opts) ->
            MovieBoxLanguageGroup(
                language = lang,
                subject = primarySubject.copy(language = lang),
                options = finalizeOptions(opts),
                subtitles = subtitles
            )
        }
    }

    fun pickBestSubjectCandidate(
        media: MediaItem,
        candidates: List<MovieBoxSubject>
    ): MovieBoxSubject? {
        return pickBestVerifiedSubjectCandidate(
            media = media,
            candidates = candidates,
            targetSeason = 1
        )
    }

    fun pickBestVerifiedSubjectCandidate(
        media: MediaItem,
        candidates: List<MovieBoxSubject>,
        targetSeason: Int = 1,
        canonical: TmdbCanonicalMetadata? = null
    ): MovieBoxSubject? {
        return candidates
            .asSequence()
            .map { cand -> cand to evaluateSubjectCandidate(media, cand, targetSeason, canonical) }
            .filter { (_, eval) -> eval.isVerifiedCompatible }
            .maxByOrNull { (_, eval) -> eval.score }
            ?.first
    }

    fun scoreSubjectCandidate(media: MediaItem, candidate: MovieBoxSubject): Int {
        return evaluateSubjectCandidate(
            media = media,
            candidate = candidate,
            targetSeason = 1
        ).score
    }

    fun evaluateSubjectCandidate(
        media: MediaItem,
        candidate: MovieBoxSubject,
        targetSeason: Int = 1,
        canonical: TmdbCanonicalMetadata? = null
    ): CandidateVerificationResult {
        val isTv = media.mediaType.equals("tv", ignoreCase = true)
        val expectedType = if (isTv) 2 else 1
        val targetSubjectId = media.resolvedSubjectId()
        val targetTmdbId = canonical?.tmdbId ?: media.resolvedTmdbId()
        val targetImdbId = canonical?.imdbId?.takeIf { it.isNotBlank() } ?: media.imdbId

        // 1. Media Type Gate
        if (candidate.subjectType != expectedType) {
            return CandidateVerificationResult(
                isVerifiedCompatible = false,
                isIdVerified = false,
                score = -10_000,
                rejectionReason = "Media type mismatch (expected $expectedType, got ${candidate.subjectType})"
            )
        }

        // 2. Direct MovieBox Subject ID Verification
        var score = 0
        var isIdVerified = false
        if (targetSubjectId != null && candidate.subjectId == targetSubjectId) {
            score += 10_000
            isIdVerified = true
        }

        // 2b. Canonical TMDB ID Verification
        if (targetTmdbId != null && candidate.tmdbId != null) {
            if (candidate.tmdbId != targetTmdbId) {
                return CandidateVerificationResult(
                    isVerifiedCompatible = false,
                    isIdVerified = false,
                    score = -10_000,
                    rejectionReason = "TMDB ID mismatch (expected $targetTmdbId, got ${candidate.tmdbId})"
                )
            }
            score += 12_000
            isIdVerified = true
        }

        // 3. Explicit IMDb ID Verification
        if (targetImdbId.isNotBlank() && candidate.imdbId.isNotBlank()) {
            if (!candidate.imdbId.equals(targetImdbId, ignoreCase = true)) {
                return CandidateVerificationResult(
                    isVerifiedCompatible = false,
                    isIdVerified = false,
                    score = -10_000,
                    rejectionReason = "IMDb ID mismatch (expected $targetImdbId, got ${candidate.imdbId})"
                )
            }
            score += 8_000
            isIdVerified = true
        }

        // 4. Title Verification across media title and original title
        val targetTitleVariants = buildList {
            media.title.trim().takeIf { it.isNotBlank() }?.let { add(it) }
            media.originalTitle.trim().takeIf { it.isNotBlank() }?.let { add(it) }
            canonical?.title?.trim()?.takeIf { it.isNotBlank() }?.let { add(it) }
            canonical?.originalTitle?.trim()?.takeIf { it.isNotBlank() }?.let { add(it) }
        }.distinct()

        val candTitles = listOf(candidate.title, candidate.originalTitle)
            .map { it.trim() }
            .filter { it.isNotBlank() }

        var bestTitleScore = 0
        for (rawTarget in targetTitleVariants) {
            val normTarget = normalizeTitle(rawTarget)
            val normTargetStripped = normalizeTitle(stripTitleLanguageAndSeason(rawTarget))
            if (normTarget.isBlank() && normTargetStripped.isBlank()) continue
            for (rawCand in candTitles) {
                val normCand = normalizeTitle(rawCand)
                val normCandStripped = normalizeTitle(stripTitleLanguageAndSeason(rawCand))
                val s = when {
                    normTarget == normCand -> 105
                    normTarget == normCandStripped || normTargetStripped == normCandStripped -> 95
                    normCandStripped.startsWith(normTargetStripped) || normTargetStripped.startsWith(normCandStripped) -> 65
                    normCand.startsWith(normTarget) || normTarget.startsWith(normCand) -> 65
                    normCandStripped.contains(normTargetStripped) || normTargetStripped.contains(normCandStripped) -> 40
                    else -> 0
                }
                if (s > bestTitleScore) bestTitleScore = s
            }
        }
        score += bestTitleScore

        if (!isIdVerified) {
            val combinedTargetLower = targetTitleVariants.joinToString(" ").lowercase(Locale.ROOT)
            val candLower = candidate.title.lowercase(Locale.ROOT)
            val noiseKeywords = listOf("making of", "behind the scenes", "documentary", "trailer", "recap", "explained")
            if (noiseKeywords.any { kw -> kw in candLower && kw !in combinedTargetLower }) {
                return CandidateVerificationResult(
                    isVerifiedCompatible = false,
                    isIdVerified = false,
                    score = -5_000,
                    rejectionReason = "Auxiliary video title rejected: ${candidate.title}"
                )
            }
            if (bestTitleScore < 65) {
                return CandidateVerificationResult(
                    isVerifiedCompatible = false,
                    isIdVerified = false,
                    score = score,
                    rejectionReason = "Title mismatch for \"${candidate.title}\""
                )
            }
        }

        // 5. Media Type Bonus
        score += 30

        // 6. Release Year Verification
        val yearScore = computeReleaseYearScore(media, candidate, targetSeason, isTv, canonical)
        if (!isIdVerified && yearScore < 0) {
            return CandidateVerificationResult(
                isVerifiedCompatible = false,
                isIdVerified = false,
                score = score + yearScore,
                rejectionReason = "Release year mismatch (${candidate.releaseYear})"
            )
        }
        score += yearScore.coerceAtLeast(0)

        // 7. TV Season Verification
        if (isTv) {
            val safeSeason = targetSeason.coerceAtLeast(1)
            if (candidate.availableSeasons.isNotEmpty() && safeSeason !in candidate.availableSeasons) {
                return CandidateVerificationResult(
                    isVerifiedCompatible = false,
                    isIdVerified = isIdVerified,
                    score = score - 500,
                    rejectionReason = "Season $safeSeason unavailable on subject ${candidate.subjectId}"
                )
            }
            val explicitSeason = extractSeasonNumberFromTitle(candidate.title)
            val seasonRange = extractSeasonRangeFromTitle(candidate.title)
            when {
                explicitSeason == safeSeason -> score += 160
                seasonRange != null && safeSeason in seasonRange -> score += 120
                safeSeason in candidate.availableSeasons -> score += 100
                explicitSeason != null && explicitSeason != safeSeason -> {
                    if (candidate.availableSeasons.isEmpty()) {
                        return CandidateVerificationResult(
                            isVerifiedCompatible = false,
                            isIdVerified = isIdVerified,
                            score = score - 500,
                            rejectionReason = "Candidate is Season $explicitSeason, requested Season $safeSeason"
                        )
                    } else {
                        score -= 100
                    }
                }
                seasonRange != null && safeSeason !in seasonRange -> {
                    return CandidateVerificationResult(
                        isVerifiedCompatible = false,
                        isIdVerified = isIdVerified,
                        score = score - 500,
                        rejectionReason = "Candidate covers $seasonRange, requested Season $safeSeason"
                    )
                }
            }
        }

        if (candidate.hasResource) score += 20
        if (candidate.detailPath.isNotBlank()) score += 5

        return CandidateVerificationResult(
            isVerifiedCompatible = true,
            isIdVerified = isIdVerified,
            score = score
        )
    }

    private fun computeReleaseYearScore(
        media: MediaItem,
        candidate: MovieBoxSubject,
        targetSeason: Int,
        isTv: Boolean,
        canonical: TmdbCanonicalMetadata? = null
    ): Int {
        val candYearInt = candidate.releaseYear.toIntOrNull() ?: return 0
        val targetYears = buildSet {
            media.releaseDate.take(4).toIntOrNull()?.let { add(it) }
            canonical?.releaseDate?.take(4)?.toIntOrNull()?.let { add(it) }
            if (isTv) {
                media.seasons.firstOrNull { it.seasonNumber == targetSeason }
                    ?.airDate?.take(4)?.toIntOrNull()?.let { add(it) }
                canonical?.seasonAirYear(targetSeason)?.toIntOrNull()?.let { add(it) }
            }
        }
        if (targetYears.isEmpty()) return 0

        val minDiff = targetYears.minOf { abs(it - candYearInt) }
        return when {
            minDiff == 0 -> 25
            minDiff == 1 -> 10
            isTv -> {
                val firstAirYear = (canonical?.releaseDate?.ifBlank { media.releaseDate } ?: media.releaseDate)
                    .take(4).toIntOrNull()
                val explicitSeason = extractSeasonNumberFromTitle(candidate.title)
                if (firstAirYear != null && candYearInt >= firstAirYear - 1 &&
                    (explicitSeason == null || explicitSeason == targetSeason || targetSeason > 1)
                ) {
                    5
                } else {
                    -100
                }
            }
            else -> -100
        }
    }

    private fun isReleaseYearCompatible(
        media: MediaItem,
        candidate: MovieBoxSubject,
        targetSeason: Int,
        isTv: Boolean,
        canonical: TmdbCanonicalMetadata? = null
    ): Boolean = computeReleaseYearScore(media, candidate, targetSeason, isTv, canonical) >= 0

    private fun buildTargetTitleSet(
        media: MediaItem,
        primarySubject: MovieBoxSubject? = null,
        canonical: TmdbCanonicalMetadata? = null
    ): Set<String> {
        return buildSet {
            listOfNotNull(
                media.title,
                media.originalTitle,
                primarySubject?.title,
                primarySubject?.originalTitle,
                canonical?.title,
                canonical?.originalTitle
            ).forEach { raw ->
                val norm = normalizeTitle(stripTitleLanguageAndSeason(raw))
                if (norm.isNotBlank()) add(norm)
            }
        }
    }

    private fun mergeSubjectMetadata(base: MovieBoxSubject, incoming: MovieBoxSubject): MovieBoxSubject {
        return base.copy(
            title = base.title.ifBlank { incoming.title },
            description = incoming.description.ifBlank { base.description },
            releaseDate = incoming.releaseDate.ifBlank { base.releaseDate },
            imdbRating = incoming.imdbRating.ifBlank { base.imdbRating },
            detailPath = incoming.detailPath.ifBlank { base.detailPath },
            coverUrl = base.coverUrl.ifBlank { incoming.coverUrl },
            backdropUrl = incoming.backdropUrl.ifBlank { base.backdropUrl },
            sourceHost = incoming.sourceHost.ifBlank { base.sourceHost },
            language = incoming.language.ifBlank { base.language },
            imdbId = incoming.imdbId.ifBlank { base.imdbId },
            originalTitle = incoming.originalTitle.ifBlank { base.originalTitle },
            availableSeasons = incoming.availableSeasons.ifEmpty { base.availableSeasons },
            genres = incoming.genres.ifEmpty { base.genres },
            originCountry = incoming.originCountry.ifEmpty { base.originCountry },
            certification = incoming.certification.ifBlank { base.certification },
            durationSeconds = if (incoming.durationSeconds > 0) incoming.durationSeconds else base.durationSeconds,
            popularity = maxOf(base.popularity, incoming.popularity),
            trailerYoutubeKey = incoming.trailerYoutubeKey ?: base.trailerYoutubeKey,
            trailerUrl = incoming.trailerUrl.ifBlank { base.trailerUrl },
            numberOfSeasons = maxOf(base.numberOfSeasons, incoming.numberOfSeasons),
            episodesPerSeason = if (incoming.seasons.isNotEmpty()) incoming.episodesPerSeason else base.episodesPerSeason,
            seasons = incoming.seasons.ifEmpty { base.seasons },
            tmdbId = base.tmdbId ?: incoming.tmdbId
        )
    }

    private fun extractCoverUrlFromMap(map: Map<String, Any?>): String {
        val coverMap = map["cover"].asMapOrNull()
        return coverMap?.get("url").asCleanString()
            .ifBlank { map["poster"].asCleanString() }
            .ifBlank { map["coverUrl"].asCleanString() }
            .ifBlank { map["image"].asMapOrNull()?.get("url").asCleanString() }
            .ifBlank { map["image"].asCleanString().takeIf { it.startsWith("http") }.orEmpty() }
    }

    private fun extractBackdropUrlFromMap(subj: Map<String, Any?>, container: Map<String, Any?>): String {
        val direct = subj["backdrop"].asCleanString()
            .ifBlank { subj["backdropUrl"].asCleanString() }
            .ifBlank { subj["bannerUrl"].asCleanString() }
            .ifBlank { subj["banner"].asMapOrNull()?.get("url").asCleanString() }
            .ifBlank { container["backdropUrl"].asCleanString() }
        if (direct.isNotBlank()) return direct

        val stills = subj["stills"].asMapListOrEmpty().ifEmpty { container["stills"].asMapListOrEmpty() }
        for (still in stills) {
            val u = still["url"].asCleanString().ifBlank { still["imageUrl"].asCleanString() }
            if (u.startsWith("http")) return u
        }
        val posts = subj["postList"].asMapListOrEmpty().ifEmpty { container["postList"].asMapListOrEmpty() }
        for (post in posts) {
            val u = post["image"].asMapOrNull()?.get("url").asCleanString()
                .ifBlank { post["cover"].asMapOrNull()?.get("url").asCleanString() }
            if (u.startsWith("http")) return u
        }
        return ""
    }

    private fun extractGenresFromMap(map: Map<String, Any?>): List<String> {
        val raw = map["genre"] ?: map["genres"] ?: return emptyList()
        return when (raw) {
            is String -> raw.split(",", "/", "|").map { it.trim() }.filter { it.isNotBlank() }.distinct()
            is List<*> -> raw.mapNotNull { entry ->
                when (entry) {
                    is String -> entry.trim().takeIf { it.isNotBlank() }
                    is Map<*, *> -> entry["name"].asCleanString().takeIf { it.isNotBlank() }
                    else -> null
                }
            }.distinct()
            else -> emptyList()
        }
    }

    private fun extractCountriesFromMap(map: Map<String, Any?>): List<String> {
        val raw = map["countryName"] ?: map["country"] ?: map["originCountry"] ?: return emptyList()
        return when (raw) {
            is String -> raw.split(",", "/").map { it.trim() }.filter { it.isNotBlank() }.distinct()
            is List<*> -> raw.mapNotNull { entry ->
                entry.asCleanString().takeIf { it.isNotBlank() }
            }.distinct()
            else -> emptyList()
        }
    }

    private fun extractCertificationFromMap(map: Map<String, Any?>): String {
        val explicit = listOf("restriction", "ageRating", "certification", "ratingLevel", "mpaa")
            .map { map[it].asCleanString() }
            .firstOrNull { it.isNotBlank() }
        if (!explicit.isNullOrBlank()) return explicit
        val rawRating = map["rating"].asCleanString()
        if (rawRating.isNotBlank() && rawRating.any { it.isLetter() }) return rawRating
        return ""
    }

    private fun extractLanguageFromSubjectMap(map: Map<String, Any?>): String {
        val raw = map["lanName"].asCleanString()
            .ifBlank { map["language"].asCleanString() }
            .ifBlank { map["langName"].asCleanString() }
            .ifBlank { map["audioLanguage"].asCleanString() }
            .ifBlank { map["dubLanguage"].asCleanString() }
            .ifBlank { map["lan"].asCleanString() }
        return normalizeLanguageLabel(raw)
    }

    private fun extractTrailerFromDetail(
        subj: Map<String, Any?>,
        data: Map<String, Any?>
    ): Pair<String?, String> {
        val trailerMap = subj["trailer"].asMapOrNull() ?: data["trailer"].asMapOrNull()
        val rawTrailerUrl = trailerMap?.get("videoAddress")?.asMapOrNull()?.get("url").asCleanString()
            .ifBlank { trailerMap?.get("url").asCleanString() }
            .ifBlank { trailerMap?.get("youtubeUrl").asCleanString() }
            .ifBlank { subj["trailerUrl"].asCleanString() }
            .ifBlank { data["trailerUrl"].asCleanString() }
        val ytKey = extractYoutubeKey(rawTrailerUrl)
            ?: subj["youtubeKey"].asCleanString().takeIf { it.isNotBlank() }
            ?: trailerMap?.get("youtubeKey").asCleanString().takeIf { it.isNotBlank() }
        return ytKey to rawTrailerUrl
    }

    private fun extractYoutubeKey(url: String): String? {
        if (url.isBlank()) return null
        val match = Regex("(?:youtube\\.com/watch\\?v=|youtu\\.be/|youtube\\.com/embed/)([A-Za-z0-9_-]{6,})")
            .find(url)
        return match?.groupValues?.getOrNull(1)
    }

    private fun extractImdbIdFromMap(map: Map<String, Any?>): String {
        val direct = listOf("imdbId", "imdb_id", "imdb", "externalImdbId")
            .map { map[it].asCleanString() }
            .firstOrNull { it.startsWith("tt", ignoreCase = true) }
        if (!direct.isNullOrBlank()) return direct.lowercase(Locale.ROOT)
        val nestedMaps = listOfNotNull(
            map["externalIds"].asMapOrNull(),
            map["external_ids"].asMapOrNull(),
            map["ids"].asMapOrNull()
        )
        for (nested in nestedMaps) {
            val found = listOf("imdbId", "imdb_id", "imdb")
                .map { nested[it].asCleanString() }
                .firstOrNull { it.startsWith("tt", ignoreCase = true) }
            if (!found.isNullOrBlank()) return found.lowercase(Locale.ROOT)
        }
        return ""
    }

    private fun extractTmdbIdFromMap(map: Map<String, Any?>): Long? {
        val direct = listOf("tmdbId", "tmdb_id", "tmdb", "externalTmdbId")
            .mapNotNull { map[it].asLongOrNull() }
            .firstOrNull { it > 0L }
        if (direct != null) return direct
        val nestedMaps = listOfNotNull(
            map["externalIds"].asMapOrNull(),
            map["external_ids"].asMapOrNull(),
            map["ids"].asMapOrNull()
        )
        for (nested in nestedMaps) {
            val found = listOf("tmdbId", "tmdb_id", "tmdb")
                .mapNotNull { nested[it].asLongOrNull() }
                .firstOrNull { it > 0L }
            if (found != null) return found
        }
        return null
    }

    private fun extractOriginalTitleFromMap(map: Map<String, Any?>): String {
        return listOf("originalTitle", "original_title", "oriTitle", "originTitle", "originalName", "original_name")
            .map { map[it].asCleanString() }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
    }

    private fun extractReleaseDateFromMap(map: Map<String, Any?>): String {
        return listOf("releaseDate", "release_date", "firstAirDate", "first_air_date", "year")
            .map { map[it].asCleanString() }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
    }

    private fun extractAvailableSeasonsFromDetail(
        data: Map<String, Any?>,
        subj: Map<String, Any?>
    ): List<Int> {
        val resourceMap = data["resource"].asMapOrNull()
        val rawLists = buildList {
            addAll(resourceMap?.get("seasons").asMapListOrEmpty())
            addAll(subj["seasons"].asMapListOrEmpty())
            addAll(data["seasons"].asMapListOrEmpty())
            addAll(data["seasonList"].asMapListOrEmpty())
        }
        return rawLists.mapNotNull { entry ->
            entry["se"].asIntOrNull()
                ?: entry["season"].asIntOrNull()
                ?: entry["seasonNumber"].asIntOrNull()
                ?: entry["season_number"].asIntOrNull()
        }.filter { it > 0 }.distinct().sorted()
    }

    private fun extractSeasonInfoAndEpisodes(
        data: Map<String, Any?>,
        subj: Map<String, Any?>,
        fallbackBackdrop: String,
        defaultEpisodeRuntimeMinutes: Int?
    ): Pair<List<SeasonInfo>, Map<Int, List<EpisodeInfo>>> {
        val resourceMap = data["resource"].asMapOrNull()
        val rawSeasonMaps = buildList {
            addAll(resourceMap?.get("seasons").asMapListOrEmpty())
            addAll(subj["seasons"].asMapListOrEmpty())
            addAll(data["seasons"].asMapListOrEmpty())
            addAll(data["seasonList"].asMapListOrEmpty())
        }
        if (rawSeasonMaps.isEmpty()) return emptyList<SeasonInfo>() to emptyMap()

        val seasonsList = mutableListOf<SeasonInfo>()
        val episodesBySeason = linkedMapOf<Int, List<EpisodeInfo>>()

        for (entry in rawSeasonMaps) {
            val seNum = entry["se"].asIntOrNull()
                ?: entry["season"].asIntOrNull()
                ?: entry["seasonNumber"].asIntOrNull()
                ?: entry["season_number"].asIntOrNull()
                ?: continue
            if (seNum < 0) continue

            val rawEpMaps = entry["episodes"].asMapListOrEmpty()
                .ifEmpty { entry["episodeList"].asMapListOrEmpty() }
            val epNumbers = if (rawEpMaps.isNotEmpty()) {
                rawEpMaps.mapNotNull {
                    it["ep"].asIntOrNull() ?: it["episode"].asIntOrNull() ?: it["episodeNumber"].asIntOrNull()
                }.distinct().sorted()
            } else {
                val allEpStr = entry["allEp"].asCleanString()
                val parsedAllEp = if (allEpStr.isNotBlank()) {
                    allEpStr.split(",").mapNotNull { it.trim().toIntOrNull()?.takeIf { n -> n > 0 } }.distinct().sorted()
                } else {
                    emptyList()
                }
                if (parsedAllEp.isNotEmpty()) {
                    parsedAllEp
                } else {
                    val maxEp = (entry["maxEp"].asIntOrNull()
                        ?: entry["episodeCount"].asIntOrNull()
                        ?: entry["episode_count"].asIntOrNull()
                        ?: 0).coerceAtLeast(0)
                    if (maxEp > 0) (1..maxEp).toList() else emptyList()
                }
            }
            if (epNumbers.isEmpty()) continue

            val seasonName = entry["name"].asCleanString()
                .ifBlank { entry["title"].asCleanString() }
                .ifBlank { if (seNum == 0) "Specials" else "Season $seNum" }
            seasonsList.add(
                SeasonInfo(
                    seasonNumber = seNum,
                    name = seasonName,
                    episodeCount = epNumbers.size,
                    airDate = extractReleaseDateFromMap(entry),
                    overview = entry["overview"].asCleanString().ifBlank { entry["description"].asCleanString() }
                )
            )

            val builtEpisodes = if (rawEpMaps.isNotEmpty()) {
                rawEpMaps.mapIndexed { idx, epMap ->
                    val epNum = epMap["ep"].asIntOrNull()
                        ?: epMap["episode"].asIntOrNull()
                        ?: epMap["episodeNumber"].asIntOrNull()
                        ?: (idx + 1)
                    val epStill = extractCoverUrlFromMap(epMap)
                        .ifBlank { epMap["stillUrl"].asCleanString() }
                        .ifBlank { epMap["still"].asCleanString() }
                        .ifBlank { fallbackBackdrop }
                    val epRuntime = (epMap["duration"].asIntOrNull() ?: epMap["runtime"].asIntOrNull())
                        ?.takeIf { it > 0 }
                        ?.let { secs -> if (secs > 300) (secs / 60).coerceAtLeast(1) else secs }
                        ?: defaultEpisodeRuntimeMinutes
                    EpisodeInfo(
                        episodeNumber = epNum,
                        seasonNumber = seNum,
                        name = epMap["title"].asCleanString().ifBlank { epMap["name"].asCleanString() }.ifBlank { "Episode $epNum" },
                        overview = epMap["description"].asCleanString().ifBlank { epMap["overview"].asCleanString() },
                        runtimeMinutes = epRuntime,
                        stillPath = epStill,
                        airDate = extractReleaseDateFromMap(epMap)
                    )
                }.sortedBy { it.episodeNumber }
            } else {
                epNumbers.map { epNum ->
                    EpisodeInfo(
                        episodeNumber = epNum,
                        seasonNumber = seNum,
                        name = "Episode $epNum",
                        overview = "",
                        runtimeMinutes = defaultEpisodeRuntimeMinutes,
                        stillPath = fallbackBackdrop,
                        airDate = ""
                    )
                }
            }
            episodesBySeason[seNum] = builtEpisodes
        }

        val sortedSeasons = seasonsList
            .distinctBy { it.seasonNumber }
            .sortedWith(compareBy { if (it.seasonNumber == 0) Int.MAX_VALUE else it.seasonNumber })
        return sortedSeasons to episodesBySeason
    }

    fun extractSeasonRangeFromTitle(title: String): IntRange? {
        val sRange = Regex("\\bS(\\d+)\\s*-\\s*S?(\\d+)\\b", RegexOption.IGNORE_CASE).find(title)
            ?: Regex("\\bSeason\\s*(\\d+)\\s*-\\s*(\\d+)\\b", RegexOption.IGNORE_CASE).find(title)
            ?: return null
        val start = sRange.groupValues[1].toIntOrNull() ?: return null
        val end = sRange.groupValues[2].toIntOrNull() ?: return null
        return if (start in 1..end) start..end else null
    }

    fun extractSeasonNumberFromTitle(title: String): Int? {
        if (extractSeasonRangeFromTitle(title) != null) return null
        val match = Regex("\\bS(\\d+)\\b", RegexOption.IGNORE_CASE).find(title)
            ?: Regex("\\bSeason\\s*(\\d+)\\b", RegexOption.IGNORE_CASE).find(title)
            ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
    }

    fun subjectMatchesSingleSeasonOnly(subject: MovieBoxSubject, targetSeason: Int): Boolean {
        val explicitSeason = extractSeasonNumberFromTitle(subject.title)
        return explicitSeason != null && explicitSeason == targetSeason
    }

    fun pickOptionForPreferredQuality(
        options: List<MovieBoxDownloadOption>,
        preferred: PreferredDownloadQuality
    ): MovieBoxDownloadOption? {
        if (options.isEmpty()) return null
        val sorted = options.sortedByDescending { it.resolution }
        if (preferred == PreferredDownloadQuality.AUTO) return sorted.first()
        return sorted.firstOrNull { it.resolution == preferred.targetResolution }
            ?: sorted.minByOrNull { abs(it.resolution - preferred.targetResolution) }
            ?: sorted.first()
    }

    private fun md5Hex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String {
        val md = MessageDigest.getInstance("MD5")
        md.update(bytes, offset, length)
        return md.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun parseResolutionNumber(raw: Any?): Int {
        return when (raw) {
            is Number -> raw.toInt()
            is String -> {
                val all = Regex("(\\d{3,4})").findAll(raw).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
                all.maxOrNull() ?: 0
            }
            else -> 0
        }
    }

    private fun inferFormatFromUrl(url: String): String {
        val clean = url.substringBefore('?').lowercase(Locale.US)
        return when {
            clean.endsWith(".mkv") -> "MKV"
            clean.endsWith(".webm") -> "WEBM"
            clean.endsWith(".mpd") -> "DASH"
            clean.endsWith(".m3u8") -> "HLS"
            else -> "MP4"
        }
    }

    private fun normalizeTitle(raw: String): String {
        return raw.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]"), "")
    }

    fun extractLanguageFromTitle(title: String): String {
        val bracketMatches = Regex("[\\[(]([^\\])]+)[\\])]").findAll(title)
        for (match in bracketMatches) {
            val inner = match.groupValues[1].trim()
            val detected = matchKnownLanguageKeyword(inner)
            if (detected.isNotBlank()) return detected
        }
        val dashSuffix = title.substringAfterLast(" - ", "").trim()
        if (dashSuffix.isNotBlank() && dashSuffix != title) {
            val detected = matchKnownLanguageKeyword(dashSuffix)
            if (detected.isNotBlank()) return detected
        }
        return ""
    }

    fun stripTitleLanguageAndSeason(title: String): String {
        var cleaned = title
            .replace(Regex("\\bS\\d+(?:-S\\d+)?\\b", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\bSeason\\s*\\d+\\b", RegexOption.IGNORE_CASE), "")
        cleaned = Regex("[\\[(]([^\\])]+)[\\])]").replace(cleaned) { match ->
            val inner = match.groupValues[1].trim()
            if (matchKnownLanguageKeyword(inner).isNotBlank() ||
                inner.contains("dub", ignoreCase = true) ||
                inner.contains("audio", ignoreCase = true)
            ) {
                ""
            } else {
                match.value
            }
        }
        return cleaned.replace(Regex("\\s+"), " ").trim()
    }

    fun normalizeLanguageLabel(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val cleaned = trimmed
            .replace(Regex("\\b(dubbed|dub|audio|version|sub)\\b", RegexOption.IGNORE_CASE), "")
            .trim()
        if (cleaned.isBlank()) return trimmed
        return LANGUAGE_CODE_MAP[cleaned.lowercase(Locale.ROOT)]
            ?: cleaned.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
    }

    private fun matchKnownLanguageKeyword(raw: String): String {
        val cleaned = raw
            .replace(Regex("\\b(dubbed|dub|audio|version)\\b", RegexOption.IGNORE_CASE), "")
            .trim()
        if (cleaned.isBlank()) return ""
        val lower = cleaned.lowercase(Locale.ROOT)
        LANGUAGE_CODE_MAP[lower]?.let { return it }
        KNOWN_LANGUAGE_NAMES.firstOrNull { it.equals(lower, ignoreCase = true) }?.let { known ->
            return known.replaceFirstChar { it.titlecase(Locale.US) }
        }
        if (raw.contains("dual audio", ignoreCase = true)) return "Dual Audio"
        return ""
    }

    private val LANGUAGE_CODE_MAP = mapOf(
        "en" to "English",
        "eng" to "English",
        "hi" to "Hindi",
        "hin" to "Hindi",
        "bn" to "Bengali",
        "ben" to "Bengali",
        "bangla" to "Bengali",
        "ta" to "Tamil",
        "tam" to "Tamil",
        "te" to "Telugu",
        "tel" to "Telugu",
        "ml" to "Malayalam",
        "kn" to "Kannada",
        "mr" to "Marathi",
        "pa" to "Punjabi",
        "ur" to "Urdu",
        "es" to "Spanish",
        "spa" to "Spanish",
        "fr" to "French",
        "fre" to "French",
        "ar" to "Arabic",
        "ara" to "Arabic",
        "id" to "Indonesian",
        "ind" to "Indonesian",
        "ja" to "Japanese",
        "jp" to "Japanese",
        "jpn" to "Japanese",
        "ko" to "Korean",
        "kor" to "Korean",
        "zh" to "Chinese",
        "cn" to "Chinese",
        "th" to "Thai",
        "vi" to "Vietnamese",
        "tr" to "Turkish",
        "ru" to "Russian",
        "pt" to "Portuguese",
        "de" to "German",
        "it" to "Italian",
        "tl" to "Tagalog",
        "fil" to "Filipino"
    )

    private val KNOWN_LANGUAGE_NAMES = setOf(
        "english", "hindi", "bengali", "bangla", "tamil", "telugu", "malayalam",
        "kannada", "marathi", "punjabi", "urdu", "spanish", "french", "arabic",
        "indonesian", "japanese", "korean", "chinese", "mandarin", "cantonese",
        "thai", "vietnamese", "turkish", "russian", "portuguese", "german",
        "italian", "tagalog", "filipino", "persian", "farsi", "swahili", "hausa"
    )

    private fun Any?.asMapOrNull(): Map<String, Any?>? {
        @Suppress("UNCHECKED_CAST")
        return this as? Map<String, Any?>
    }

    private fun Any?.asMapListOrEmpty(): List<Map<String, Any?>> {
        val list = this as? List<*> ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        return list.mapNotNull { it as? Map<String, Any?> }
    }

    private fun Any?.asCleanString(): String {
        return when (this) {
            null -> ""
            is String -> this.trim()
            is Number -> {
                val d = this.toDouble()
                if (d % 1.0 == 0.0) this.toLong().toString() else this.toString()
            }
            else -> this.toString().trim()
        }
    }

    private fun Any?.asIntOrNull(): Int? {
        return when (this) {
            is Number -> this.toInt()
            is String -> this.trim().toIntOrNull()
            else -> null
        }
    }

    private fun Any?.asLongOrNull(): Long? {
        return when (this) {
            is Number -> this.toLong()
            is String -> this.trim().toLongOrNull()
            else -> null
        }
    }
}
