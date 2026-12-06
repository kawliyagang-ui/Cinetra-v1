package com.example.data.model

import java.net.URI
import java.util.Locale

/**
 * Policy & URL builders for VidRift online streaming embeds.
 *
 * Strictly enforces ID separation:
 * - Movies & TV Series -> TMDB ID
 * - Anime -> AniList ID (NEVER falls back to TMDB ID)
 */
object VidRiftUrlPolicy {
    const val WEBSITE_URL = "https://vidrift.net/"
    const val EMBED_BASE_URL = "https://embed.vidrift.net/"

    fun movieUrl(tmdbId: Long): String {
        if (tmdbId <= 0L) return ""
        return "https://embed.vidrift.net/embed/movie/$tmdbId"
    }

    fun tvUrl(tmdbId: Long, season: Int, episode: Int): String {
        if (tmdbId <= 0L) return ""
        val safeSeason = season.coerceAtLeast(1)
        val safeEpisode = episode.coerceAtLeast(1)
        return "https://embed.vidrift.net/embed/tv/$tmdbId/$safeSeason/$safeEpisode"
    }

    fun animeUrl(anilistId: Long?, episode: Int): String {
        val validAnilistId = anilistId?.takeIf { it > 0L } ?: return ""
        val safeEpisode = episode.coerceAtLeast(1)
        return "https://embed.vidrift.net/embed/anilist/$validAnilistId/$safeEpisode"
    }

    fun buildEmbedUrl(
        isAnime: Boolean,
        tmdbId: Long,
        anilistId: Long?,
        isTvSeries: Boolean,
        season: Int,
        episode: Int
    ): String {
        return if (isAnime) {
            animeUrl(anilistId = anilistId, episode = episode)
        } else if (isTvSeries) {
            tvUrl(tmdbId = tmdbId, season = season, episode = episode)
        } else {
            movieUrl(tmdbId = tmdbId)
        }
    }
}

/**
 * Policy, URL builders, and file validation helpers for StreamRip download pages.
 *
 * StreamRip provides download pages (HTML) in WebView — opening a page does NOT
 * create or complete a download. Only real downloadable video binaries intercepted
 * from authorized mirrors may enter [DownloadEngine].
 */
object StreamRipUrlPolicy {
    const val WEBSITE_URL = "https://streamrip.fun/"

    fun movieUrl(tmdbId: Long): String {
        if (tmdbId <= 0L) return ""
        return "https://streamrip.fun/movie/$tmdbId"
    }

    fun tvUrl(tmdbId: Long, season: Int, episode: Int): String {
        if (tmdbId <= 0L) return ""
        val safeSeason = season.coerceAtLeast(1)
        val safeEpisode = episode.coerceAtLeast(1)
        return "https://streamrip.fun/tv/$tmdbId/$safeSeason/$safeEpisode"
    }

    fun animeUrl(anilistId: Long?, episode: Int): String {
        val validAnilistId = anilistId?.takeIf { it > 0L } ?: return ""
        val safeEpisode = episode.coerceAtLeast(1)
        return "https://streamrip.fun/anime/$validAnilistId/$safeEpisode"
    }

    fun buildDownloadPageUrl(
        isAnime: Boolean,
        tmdbId: Long,
        anilistId: Long?,
        isTvSeries: Boolean,
        season: Int,
        episode: Int
    ): String {
        return if (isAnime) {
            animeUrl(anilistId = anilistId, episode = episode)
        } else if (isTvSeries) {
            tvUrl(tmdbId = tmdbId, season = season, episode = episode)
        } else {
            movieUrl(tmdbId = tmdbId)
        }
    }

    private val rejectedSchemes = setOf("blob", "data", "javascript", "about", "intent", "market")

    private val rejectedExtensions = setOf(
        "html", "htm", "xhtml", "php", "asp", "aspx", "jsp",
        "m3u8", "m3u", "mpd", "ism", "isml",
        "json", "xml", "txt", "css", "js", "svg", "png", "jpg", "jpeg", "webp", "gif",
        "apk", "exe", "msi", "bat", "sh", "dmg"
    )

    private val acceptedVideoExtensions = setOf(
        "mp4", "mkv", "webm", "mov", "m4v", "avi", "ts", "flv", "3gp", "wmv", "mpg", "mpeg"
    )

    private val rejectedMimeSubstrings = listOf(
        "text/html",
        "application/xhtml",
        "application/json",
        "text/plain",
        "text/xml",
        "application/xml",
        "text/css",
        "javascript",
        "mpegurl",
        "x-mpegurl",
        "vnd.apple.mpegurl",
        "dash+xml",
        "vnd.android.package-archive",
        "image/"
    )

    /**
     * Validates whether a download-listener URL + headers represent a real downloadable
     * video file rather than an HTML web page, streaming manifest (m3u8/mpd), or pseudo-URL.
     */
    fun isDownloadableVideoUrl(
        url: String,
        mimeType: String? = null,
        contentDisposition: String? = null
    ): Boolean {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return false

        val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme in rejectedSchemes || (scheme != "http" && scheme != "https")) {
            return false
        }

        val normalizedMime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normalizedMime.isNotBlank() && rejectedMimeSubstrings.any { normalizedMime.contains(it) }) {
            return false
        }

        val urlPath = parsed.path?.lowercase(Locale.ROOT).orEmpty()
        val urlExt = urlPath.substringAfterLast('/', "").substringAfterLast('.', "")
        if (urlExt in rejectedExtensions) {
            return false
        }

        val dispositionFileName = extractFilenameFromContentDisposition(contentDisposition)
        val dispExt = dispositionFileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        if (dispExt in rejectedExtensions) {
            return false
        }

        if (normalizedMime.startsWith("video/")) {
            return true
        }
        if (urlExt in acceptedVideoExtensions || dispExt in acceptedVideoExtensions) {
            return true
        }
        // Generic binary downloads are allowed only if explicitly flagged as attachment or video download,
        // and not carrying an HTML/manifest extension or MIME type.
        if (normalizedMime == "application/octet-stream" || normalizedMime == "binary/octet-stream") {
            return dispositionFileName != null ||
                contentDisposition?.contains("attachment", ignoreCase = true) == true ||
                urlExt.isBlank()
        }
        // Direct CDN file endpoints without extension or generic content type when disposition specifies a video/file
        if (normalizedMime.isBlank() && dispositionFileName != null) {
            return dispExt.isBlank() || dispExt in acceptedVideoExtensions
        }
        return false
    }

    fun extractFilenameFromContentDisposition(contentDisposition: String?): String? {
        if (contentDisposition.isNullOrBlank()) return null
        val utf8Match = Regex("""filename\*\s*=\s*(?:UTF-8''|utf-8'')?([^;\r\n]+)""", RegexOption.IGNORE_CASE)
            .find(contentDisposition)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?.trim('"', '\'')
        if (!utf8Match.isNullOrBlank()) {
            return runCatching { java.net.URLDecoder.decode(utf8Match, "UTF-8") }.getOrDefault(utf8Match)
        }
        val plainMatch = Regex("""filename\s*=\s*"?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE)
            .find(contentDisposition)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
        return plainMatch?.takeIf { it.isNotBlank() }
    }

    /**
     * Sniffs the opening bytes of a downloaded stream/file to ensure CDNs didn't serve an
     * HTML error page, JSON response, or HLS/DASH manifest under a misleading MIME type.
     */
    fun isInvalidPayloadBytes(prefixBytes: ByteArray): Boolean {
        if (prefixBytes.isEmpty()) return false
        val sample = prefixBytes
            .take(512)
            .toByteArray()
            .toString(Charsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            .lowercase(Locale.ROOT)
        if (sample.isEmpty()) return false
        return sample.startsWith("<!doctype") ||
            sample.startsWith("<html") ||
            sample.startsWith("<head") ||
            sample.startsWith("<body") ||
            sample.startsWith("<script") ||
            sample.startsWith("#extm3u") ||
            sample.startsWith("<mpd") ||
            sample.startsWith("<?xml") ||
            sample.startsWith("{") ||
            sample.contains("<html")
    }
}

/**
 * Classifies whether a catalog item is Anime so we route strictly to AniList IDs
 * instead of TMDB IDs.
 */
object AnimeContentPolicy {
    fun isAnimeContent(
        mediaType: String,
        originalLanguage: String?,
        originCountry: List<String>,
        genres: List<String>,
        anilistId: Long? = null
    ): Boolean {
        if (anilistId != null && anilistId > 0L) return true
        val normalizedType = mediaType.trim().lowercase(Locale.ROOT)
        if (normalizedType == "anime") return true
        val hasAnimeGenre = genres.any { it.trim().equals("anime", ignoreCase = true) }
        if (hasAnimeGenre) return true

        val hasAnimationGenre = genres.any {
            val g = it.trim().lowercase(Locale.ROOT)
            g == "animation" || g == "anime"
        }
        if (!hasAnimationGenre) return false

        val isJapaneseLang = originalLanguage?.trim()?.equals("ja", ignoreCase = true) == true
        val isJapaneseCountry = originCountry.any {
            val c = it.trim()
            c.equals("JP", ignoreCase = true) || c.equals("Japan", ignoreCase = true)
        }
        return isJapaneseLang || isJapaneseCountry
    }
}
