package com.example.data.model

import java.util.Locale

data class MovieBoxSubject(
    val subjectId: String,
    val subjectType: Int = 1, // 1 = Movie, 2 = TV/Series
    val title: String,
    val description: String = "",
    val releaseDate: String = "",
    val imdbRating: String = "",
    val detailPath: String = "",
    val coverUrl: String = "",
    val backdropUrl: String = "",
    val hasResource: Boolean = true,
    val sourceHost: String = "",
    val language: String = "",
    val imdbId: String = "",
    val originalTitle: String = "",
    val availableSeasons: List<Int> = emptyList(),
    val genres: List<String> = emptyList(),
    val originCountry: List<String> = emptyList(),
    val certification: String = "",
    val durationSeconds: Int = 0,
    val popularity: Double = 0.0,
    val trailerYoutubeKey: String? = null,
    val trailerUrl: String = "",
    val numberOfSeasons: Int = 1,
    val episodesPerSeason: Int = 10,
    val seasons: List<SeasonInfo> = emptyList(),
    val tmdbId: Long? = null
) {
    val mediaTypeLabel: String
        get() = if (subjectType == 2) "TV Series" else "Movie"

    val releaseYear: String
        get() = releaseDate.take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }.orEmpty()

    val numericRating: Double
        get() = imdbRating.toDoubleOrNull()?.coerceIn(0.0, 10.0) ?: 0.0

    fun toMediaItem(hostOverride: String = sourceHost): MediaItem {
        val isTv = subjectType == 2
        val effectiveSeasons = if (seasons.isNotEmpty()) {
            seasons
        } else if (isTv && availableSeasons.isNotEmpty()) {
            availableSeasons.distinct().sorted().map { se ->
                SeasonInfo(
                    seasonNumber = se,
                    name = if (se == 0) "Specials" else "Season $se",
                    episodeCount = episodesPerSeason.coerceAtLeast(1)
                )
            }
        } else {
            emptyList()
        }
        val validSeasons = effectiveSeasons.filter { it.episodeCount > 0 }
        val sortedValidRegular = validSeasons.filter { it.seasonNumber > 0 }.sortedBy { it.seasonNumber }
        val seasonCount = when {
            sortedValidRegular.isNotEmpty() -> sortedValidRegular.size
            availableSeasons.isNotEmpty() -> availableSeasons.count { it > 0 }.coerceAtLeast(1)
            else -> numberOfSeasons.coerceAtLeast(1)
        }
        val epCount = sortedValidRegular.firstOrNull()?.episodeCount
            ?: validSeasons.firstOrNull()?.episodeCount
            ?: episodesPerSeason.coerceAtLeast(1)
        val totalEps = if (validSeasons.isNotEmpty()) {
            validSeasons.sumOf { it.episodeCount }.takeIf { it > 0 }
        } else {
            null
        }
        return MediaItem(
            id = subjectId,
            tmdbId = tmdbId,
            title = title,
            overview = description,
            posterPath = coverUrl,
            backdropPath = backdropUrl.ifBlank { coverUrl },
            mediaType = if (isTv) "tv" else "movie",
            releaseDate = releaseDate,
            voteAverage = numericRating,
            genres = genres,
            certification = certification,
            vidlyId = subjectId,
            isCustom = false,
            trailerYoutubeKey = trailerYoutubeKey,
            numberOfSeasons = seasonCount,
            episodesPerSeason = epCount,
            totalEpisodes = totalEps,
            seasons = effectiveSeasons,
            originalLanguage = language,
            originCountry = originCountry,
            popularity = if (popularity > 0.0) popularity else numericRating * 10.0,
            directVideoUrl = trailerUrl.takeIf { it.startsWith("http", ignoreCase = true) }.orEmpty(),
            detailPath = detailPath,
            sourceHost = hostOverride.ifBlank { sourceHost },
            imdbId = imdbId,
            originalTitle = originalTitle
        )
    }
}

data class MovieBoxSubjectDetail(
    val subject: MovieBoxSubject,
    val seasons: List<SeasonInfo> = emptyList(),
    val episodesBySeason: Map<Int, List<EpisodeInfo>> = emptyMap(),
    val recommendations: List<MovieBoxSubject> = emptyList(),
    val certification: String = "",
    val trailerYoutubeKey: String? = null,
    val trailerUrl: String = "",
    val imdbId: String = "",
    val originalTitle: String = "",
    val dubSubjects: List<MovieBoxSubject> = emptyList(),
    val sourceHost: String = ""
) {
    fun toEnrichedMediaItem(base: MediaItem? = null): MediaItem {
        val mapped = subject.toMediaItem(sourceHost)
        val finalSeasons = seasons.ifEmpty { mapped.seasons }.ifEmpty { base?.seasons.orEmpty() }
        val validFinalSeasons = finalSeasons.filter { it.episodeCount > 0 }
        val sortedRegularFinal = validFinalSeasons.filter { it.seasonNumber > 0 }.sortedBy { it.seasonNumber }
        val finalSeasonCount = sortedRegularFinal.size
            .takeIf { it > 0 }
            ?: mapped.numberOfSeasons.coerceAtLeast(base?.numberOfSeasons ?: 1)
        val finalEpCount = sortedRegularFinal.firstOrNull()?.episodeCount
            ?: validFinalSeasons.firstOrNull()?.episodeCount
            ?: mapped.episodesPerSeason
        val finalTotalEps = validFinalSeasons.sumOf { it.episodeCount }.takeIf { it > 0 } ?: mapped.totalEpisodes
        return mapped.copy(
            id = base?.id?.takeIf { it.isNotBlank() } ?: mapped.id,
            title = base?.title?.takeIf { it.isNotBlank() && !it.equals(mapped.title, ignoreCase = true) && base.isCustom } ?: mapped.title,
            overview = mapped.overview.ifBlank { base?.overview.orEmpty() },
            posterPath = mapped.posterPath.ifBlank { base?.posterPath.orEmpty() },
            backdropPath = mapped.backdropPath.ifBlank { base?.backdropPath.orEmpty() },
            genres = mapped.genres.ifEmpty { base?.genres.orEmpty() },
            certification = certification.ifBlank { mapped.certification }.ifBlank { base?.certification.orEmpty() },
            vidlyId = base?.vidlyId?.takeIf { it.isNotBlank() } ?: mapped.vidlyId,
            isCustom = base?.isCustom ?: false,
            trailerYoutubeKey = trailerYoutubeKey ?: mapped.trailerYoutubeKey ?: base?.trailerYoutubeKey,
            numberOfSeasons = finalSeasonCount,
            episodesPerSeason = finalEpCount,
            totalEpisodes = finalTotalEps,
            seasons = finalSeasons,
            originalLanguage = mapped.originalLanguage.ifBlank { base?.originalLanguage.orEmpty() },
            originCountry = mapped.originCountry.ifEmpty { base?.originCountry.orEmpty() },
            directVideoUrl = base?.directVideoUrl?.takeIf { it.isNotBlank() } ?: "",
            downloadUrl = base?.downloadUrl.orEmpty(),
            episodeLinksJson = base?.episodeLinksJson.orEmpty(),
            subtitleUrl = base?.subtitleUrl.orEmpty(),
            subtitleLabel = base?.subtitleLabel.orEmpty(),
            detailPath = mapped.detailPath.ifBlank { base?.detailPath.orEmpty() },
            sourceHost = sourceHost.ifBlank { mapped.sourceHost }.ifBlank { base?.sourceHost.orEmpty() },
            imdbId = imdbId.ifBlank { mapped.imdbId }.ifBlank { base?.imdbId.orEmpty() },
            originalTitle = originalTitle.ifBlank { mapped.originalTitle }.ifBlank { base?.originalTitle.orEmpty() }
        )
    }
}

data class MovieBoxDownloadOption(
    val id: String,
    val resolution: Int,
    val resolutionLabel: String,
    val sizeBytes: Long,
    val downloadUrl: String,
    val format: String = "MP4",
    val refererHeader: String = DEFAULT_REFERER,
    val userAgentHeader: String = DEFAULT_USER_AGENT,
    val cookieHeader: String = "",
    val language: String = "",
    val extraHeaders: Map<String, String> = emptyMap()
) {
    val formattedSize: String
        get() = formatDownloadBytes(sizeBytes)

    companion object {
        const val DEFAULT_REFERER = "https://videodownloader.site/"
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}

data class MovieBoxSubtitleOption(
    val id: String,
    val languageCode: String,
    val languageName: String,
    val url: String,
    val sizeBytes: Long = 0L
) {
    val formattedSize: String
        get() = formatDownloadBytes(sizeBytes)
}

data class MovieBoxLanguageGroup(
    val language: String,
    val subject: MovieBoxSubject,
    val options: List<MovieBoxDownloadOption>,
    val subtitles: List<MovieBoxSubtitleOption> = emptyList()
)

data class MovieBoxDownloadBundle(
    val subject: MovieBoxSubject,
    val options: List<MovieBoxDownloadOption>,
    val subtitles: List<MovieBoxSubtitleOption> = emptyList(),
    val sourceHost: String = "",
    val season: Int = 1,
    val episode: Int = 1,
    val languageGroups: List<MovieBoxLanguageGroup> = emptyList()
)

enum class DownloadStatus(val storageValue: String, val displayLabel: String) {
    QUEUED("QUEUED", "Queued"),
    RUNNING("RUNNING", "Downloading"),
    PAUSED("PAUSED", "Paused"),
    COMPLETED("COMPLETED", "Completed"),
    FAILED("FAILED", "Failed"),
    CANCELLED("CANCELLED", "Cancelled");

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == PAUSED

    val isRunningOrQueued: Boolean
        get() = this == QUEUED || this == RUNNING

    companion object {
        fun fromStorage(raw: String?): DownloadStatus {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.equals("DOWNLOADING", ignoreCase = true)) return RUNNING
            return entries.firstOrNull { it.storageValue.equals(trimmed, ignoreCase = true) } ?: QUEUED
        }
    }
}

enum class PreferredDownloadQuality(
    val storageKey: String,
    val displayName: String,
    val targetResolution: Int
) {
    AUTO("auto", "Auto (Best Available)", 2160),
    Q1080P("1080p", "Full HD 1080p", 1080),
    Q720P("720p", "HD 720p (Balanced)", 720),
    Q480P("480p", "SD 480p (Data Saver)", 480),
    Q360P("360p", "Low 360p (Ultra Light)", 360);

    companion object {
        fun fromKey(raw: String?): PreferredDownloadQuality {
            return entries.firstOrNull { it.storageKey.equals(raw, ignoreCase = true) } ?: Q720P
        }
    }
}

fun formatDownloadBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    if (safe <= 0L) return "Unknown size"
    return when {
        safe < 1024L -> "$safe B"
        safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
        safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
    }
}
