package com.example.data.model

import java.io.File
import java.util.Locale

sealed interface PlaybackSource {
    data class LocalFile(
        val download: DownloadEntity,
        val filePath: String
    ) : PlaybackSource

    data class DirectStream(
        val url: String,
        val subtitleUrl: String = "",
        val subtitleLabel: String = ""
    ) : PlaybackSource

    data class WebTorrentStream(
        val uri: String
    ) : PlaybackSource

    data object WebEmbed : PlaybackSource
}

typealias MovieBoxStream = PlaybackSource.WebEmbed

data class EpisodeSeasonEligibility(
    val eligibleEpisodes: List<Int>,
    val downloadedEpisodes: List<Int>,
    val noLinkEpisodes: List<Int>
) {
    fun isAllEligibleSelected(selected: Set<Int>): Boolean {
        return eligibleEpisodes.isNotEmpty() && eligibleEpisodes.all { it in selected }
    }
}

data class DownloadSeasonGroup(
    val seriesKey: String,
    val seriesTitle: String,
    val posterUrl: String,
    val seasonNumber: Int,
    val episodes: List<DownloadEntity>,
    val completedCount: Int,
    val overallProgressPercent: Int,
    val totalDownloadedBytes: Long,
    val totalExpectedBytes: Long
)

data class DownloadSeriesGroup(
    val mediaId: String,
    val seriesTitle: String,
    val posterUrl: String,
    val seasons: List<DownloadSeasonGroup>
)

data class DownloadGroupingResult(
    val seriesGroups: List<DownloadSeriesGroup>,
    val movieDownloads: List<DownloadEntity>
)

object PlaybackSourcePolicy {

    fun isHlsStreamUrl(url: String): Boolean {
        val clean = url.trim().lowercase(Locale.US)
        if (clean.isBlank()) return false
        val pathPart = clean.substringBefore('?').substringBefore('#')
        return pathPart.endsWith(".m3u8") || clean.contains("format=m3u8") || clean.contains(".m3u8?")
    }

    fun isDashStreamUrl(url: String): Boolean {
        val clean = url.trim().lowercase(Locale.US)
        if (clean.isBlank()) return false
        val pathPart = clean.substringBefore('?').substringBefore('#')
        return pathPart.endsWith(".mpd") || clean.contains("format=mpd") || clean.contains(".mpd?")
    }

    fun resolvePlaybackSource(
        media: MediaItem,
        season: Int = 1,
        episode: Int = 1,
        episodesInSeason: List<EpisodeInfo> = emptyList(),
        downloads: List<DownloadEntity> = emptyList(),
        fileExistsChecker: (String) -> Boolean = { path ->
            path.isNotBlank() && File(path).let { it.exists() && it.length() > 0L }
        }
    ): PlaybackSource {
        val isTv = media.mediaType.equals("tv", ignoreCase = true)

        // (a) Completed local download exists -> play local file offline
        val completedDownload = downloads
            .asSequence()
            .filter { dl ->
                dl.matchesMedia(media) &&
                    dl.parsedStatus == DownloadStatus.COMPLETED &&
                    fileExistsChecker(dl.localFilePath) &&
                    (!isTv || (dl.season == season && dl.episode == episode))
            }
            .sortedByDescending { it.completedAt.coerceAtLeast(it.updatedAt) }
            .firstOrNull()

        if (completedDownload != null) {
            return PlaybackSource.LocalFile(
                download = completedDownload,
                filePath = completedDownload.localFilePath
            )
        }

        // (b) Explicit WebTorrent magnet / .torrent / infohash stream
        if (media.isWebTorrentStream()) {
            val normalized = com.example.ui.components.WebTorrentPolicy.normalizeTorrentId(
                input = media.streamId,
                displayName = media.title
            )
            return PlaybackSource.WebTorrentStream(normalized)
        }

        // (c) Explicit catalog or episode direct stream URL (.mp4 / .m3u8 / .mpd / custom HTTP)
        val resolvedEpisodeLink = if (isTv) {
            media.resolveDirectLinkForEpisode(season, episode, episodesInSeason)
        } else {
            EpisodeDirectLink(
                directVideoUrl = media.directVideoUrl.trim(),
                downloadUrl = media.downloadUrl.trim(),
                subtitleUrl = media.subtitleUrl.trim(),
                subtitleLabel = media.subtitleLabel.trim()
            )
        }
        val resolvedDirect = resolvedEpisodeLink.effectiveStreamUrl()
            .ifBlank { if (!isTv) media.effectiveStreamUrl() else "" }

        if (resolvedDirect.startsWith("http://", ignoreCase = true) ||
            resolvedDirect.startsWith("https://", ignoreCase = true)
        ) {
            return PlaybackSource.DirectStream(
                url = resolvedDirect,
                subtitleUrl = resolvedEpisodeLink.subtitleUrl.trim().ifBlank { media.subtitleUrl.trim() },
                subtitleLabel = resolvedEpisodeLink.subtitleLabel.trim().ifBlank { media.subtitleLabel.trim() }
            )
        }

        // Fallback if vidlyId itself points directly to a direct media file URL
        val customStreamUrl = media.vidlyId.trim()
        if ((customStreamUrl.startsWith("http://", ignoreCase = true) ||
                customStreamUrl.startsWith("https://", ignoreCase = true)) &&
            (isHlsStreamUrl(customStreamUrl) ||
                isDashStreamUrl(customStreamUrl) ||
                customStreamUrl.substringBefore('?').endsWith(".mp4", ignoreCase = true) ||
                customStreamUrl.substringBefore('?').endsWith(".mkv", ignoreCase = true))
        ) {
            return PlaybackSource.DirectStream(
                url = customStreamUrl,
                subtitleUrl = resolvedEpisodeLink.subtitleUrl.trim().ifBlank { media.subtitleUrl.trim() },
                subtitleLabel = resolvedEpisodeLink.subtitleLabel.trim().ifBlank { media.subtitleLabel.trim() }
            )
        }

        // (d) Else -> fall back to VidRift WebEmbed player
        return PlaybackSource.WebEmbed
    }

    fun computeSeasonEligibility(
        media: MediaItem,
        seasonNumber: Int,
        episodeNumbers: List<Int>,
        episodesInSeason: List<EpisodeInfo> = emptyList(),
        downloads: List<DownloadEntity> = emptyList(),
        fileExistsChecker: (String) -> Boolean = { path ->
            path.isNotBlank() && File(path).let { it.exists() && it.length() > 0L }
        },
        allowStreamRipFallback: Boolean = false
    ): EpisodeSeasonEligibility {
        val eligible = mutableListOf<Int>()
        val downloaded = mutableListOf<Int>()
        val noLink = mutableListOf<Int>()

        episodeNumbers.distinct().sorted().forEach { epNum ->
            val existing = downloads
                .filter { it.matchesMedia(media) && it.season == seasonNumber && it.episode == epNum }
                .maxByOrNull { it.updatedAt }

            val isCompleted = existing?.parsedStatus == DownloadStatus.COMPLETED &&
                fileExistsChecker(existing.localFilePath)

            if (isCompleted) {
                downloaded += epNum
                return@forEach
            }

            val isAlreadyQueuedOrRunning = existing?.parsedStatus?.isActive == true
            val link = media.resolveDirectLinkForEpisode(seasonNumber, epNum, episodesInSeason)
            if (!link.hasAnyLink() && !allowStreamRipFallback) {
                noLink += epNum
            } else if (!isAlreadyQueuedOrRunning) {
                eligible += epNum
            }
        }

        return EpisodeSeasonEligibility(
            eligibleEpisodes = eligible,
            downloadedEpisodes = downloaded,
            noLinkEpisodes = noLink
        )
    }

    fun groupDownloadsForDisplay(downloads: List<DownloadEntity>): DownloadGroupingResult {
        val tvDownloads = downloads.filter { it.mediaType.equals("tv", ignoreCase = true) }
        val movieDownloads = downloads
            .filterNot { it.mediaType.equals("tv", ignoreCase = true) }
            .sortedByDescending { it.createdAt }

        val seriesGroups = tvDownloads
            .groupBy { dl ->
                dl.title.trim().lowercase(Locale.US).replace(Regex("\\s+"), " ").ifBlank { dl.mediaId }
            }
            .map { (_, seriesItems) ->
                val sortedItems = seriesItems.sortedByDescending { it.createdAt }
                val sample = sortedItems.first()
                val mediaId = sample.mediaId
                val seasons = seriesItems
                    .groupBy { it.season }
                    .toSortedMap()
                    .map { (seasonNum, eps) ->
                        val sortedEps = eps.sortedWith(compareBy<DownloadEntity> { it.episode }.thenByDescending { it.createdAt })
                        val completedCount = sortedEps.count { it.parsedStatus == DownloadStatus.COMPLETED }
                        val downloadedBytes = sortedEps.sumOf { dl ->
                            if (dl.parsedStatus == DownloadStatus.COMPLETED) {
                                maxOf(dl.bytesDownloaded, dl.totalBytes)
                            } else {
                                dl.bytesDownloaded.coerceAtLeast(0L)
                            }
                        }
                        val expectedBytes = sortedEps.sumOf { dl ->
                            maxOf(dl.totalBytes, if (dl.parsedStatus == DownloadStatus.COMPLETED) dl.bytesDownloaded else 0L)
                        }
                        val overallPercent = when {
                            sortedEps.isEmpty() -> 0
                            expectedBytes > 0L -> ((downloadedBytes * 100L) / expectedBytes).toInt().coerceIn(0, 100)
                            else -> sortedEps.sumOf { dl ->
                                if (dl.parsedStatus == DownloadStatus.COMPLETED) 100 else dl.progressPercent.coerceIn(0, 100)
                            } / sortedEps.size
                        }
                        DownloadSeasonGroup(
                            seriesKey = "${mediaId}_s$seasonNum",
                            seriesTitle = sample.title,
                            posterUrl = sample.fullPosterUrl,
                            seasonNumber = seasonNum,
                            episodes = sortedEps,
                            completedCount = completedCount,
                            overallProgressPercent = overallPercent,
                            totalDownloadedBytes = downloadedBytes,
                            totalExpectedBytes = expectedBytes
                        )
                    }

                DownloadSeriesGroup(
                    mediaId = mediaId,
                    seriesTitle = sample.title,
                    posterUrl = sample.fullPosterUrl,
                    seasons = seasons
                )
            }
            .sortedByDescending { grp -> grp.seasons.flatMap { it.episodes }.maxOfOrNull { it.createdAt } ?: 0L }

        return DownloadGroupingResult(
            seriesGroups = seriesGroups,
            movieDownloads = movieDownloads
        )
    }
}

fun DownloadEntity.matchesMedia(media: MediaItem): Boolean {
    if (mediaId == media.id) return true
    val mediaTmdb = media.resolvedTmdbId()
    if (mediaTmdb != null && tmdbId != null && tmdbId == mediaTmdb &&
        mediaType.equals(media.mediaType, ignoreCase = true)
    ) {
        return true
    }
    val targetSubjectId = media.resolvedSubjectId() ?: return false
    return mediaId == targetSubjectId && mediaType.equals(media.mediaType, ignoreCase = true)
}
