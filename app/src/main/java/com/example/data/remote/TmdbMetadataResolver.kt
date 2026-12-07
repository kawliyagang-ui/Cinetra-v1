package com.example.data.remote

import com.example.data.model.MediaItem
import com.example.data.model.TmdbCanonicalMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object TmdbMetadataResolver {
    private val cache = ConcurrentHashMap<String, TmdbCanonicalMetadata>()

    suspend fun resolveForMedia(media: MediaItem): TmdbCanonicalMetadata? = withContext(Dispatchers.IO) {
        val apiKey = TmdbClient.apiKey
        if (apiKey.isBlank()) return@withContext null

        val isTv = media.mediaType.equals("tv", ignoreCase = true)
        val normalizedType = if (isTv) "tv" else "movie"
        val explicitTmdbId = media.resolvedTmdbId()

        if (explicitTmdbId != null) {
            val idCacheKey = "${normalizedType}_$explicitTmdbId"
            cache[idCacheKey]?.let { return@withContext it }
        } else {
            val searchKey = buildSearchCacheKey(normalizedType, media.title, media.releaseDate)
            cache[searchKey]?.let { return@withContext it }
        }

        val resolvedId = explicitTmdbId ?: resolveTmdbIdBySearch(
            apiKey = apiKey,
            title = media.title.ifBlank { media.originalTitle },
            releaseYear = media.releaseDate.take(4),
            expectedType = normalizedType
        ) ?: return@withContext null

        val idCacheKey = "${normalizedType}_$resolvedId"
        cache[idCacheKey]?.let { return@withContext it }

        val canonical = runCatching {
            if (isTv) {
                val details = TmdbClient.apiService.getTvDetails(
                    tvId = resolvedId,
                    apiKey = apiKey
                )
                val seasonAirDates = details.seasons.orEmpty()
                    .mapNotNull { s ->
                        val num = s.seasonNumber ?: return@mapNotNull null
                        val date = s.airDate?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        num to date
                    }
                    .toMap()
                TmdbCanonicalMetadata(
                    tmdbId = details.id.takeIf { it > 0L } ?: resolvedId,
                    mediaType = "tv",
                    title = details.name?.trim().orEmpty().ifBlank { media.title },
                    originalTitle = details.originalName?.trim().orEmpty().ifBlank { media.originalTitle },
                    releaseDate = details.firstAirDate?.trim().orEmpty().ifBlank { media.releaseDate },
                    imdbId = details.externalIds?.imdbId?.trim().orEmpty().ifBlank { media.imdbId },
                    seasonAirDates = seasonAirDates
                )
            } else {
                val details = TmdbClient.apiService.getMovieDetails(
                    movieId = resolvedId,
                    apiKey = apiKey
                )
                TmdbCanonicalMetadata(
                    tmdbId = details.id.takeIf { it > 0L } ?: resolvedId,
                    mediaType = "movie",
                    title = details.title?.trim().orEmpty().ifBlank { media.title },
                    originalTitle = details.originalTitle?.trim().orEmpty().ifBlank { media.originalTitle },
                    releaseDate = details.releaseDate?.trim().orEmpty().ifBlank { media.releaseDate },
                    imdbId = details.imdbId?.trim().orEmpty()
                        .ifBlank { details.externalIds?.imdbId?.trim().orEmpty() }
                        .ifBlank { media.imdbId }
                )
            }
        }.getOrNull() ?: return@withContext null

        cache[idCacheKey] = canonical
        if (explicitTmdbId == null && media.title.isNotBlank()) {
            cache[buildSearchCacheKey(normalizedType, media.title, media.releaseDate)] = canonical
        }
        canonical
    }

    fun enrichMediaItem(base: MediaItem, canonical: TmdbCanonicalMetadata?): MediaItem {
        if (canonical == null) return base
        return base.copy(
            tmdbId = base.tmdbId ?: canonical.tmdbId,
            title = base.title.ifBlank { canonical.title },
            originalTitle = base.originalTitle.ifBlank { canonical.originalTitle },
            releaseDate = base.releaseDate.ifBlank { canonical.releaseDate },
            imdbId = base.imdbId.ifBlank { canonical.imdbId }
        )
    }

    private suspend fun resolveTmdbIdBySearch(
        apiKey: String,
        title: String,
        releaseYear: String,
        expectedType: String
    ): Long? {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return null
        val resp = runCatching {
            TmdbClient.apiService.searchMulti(apiKey = apiKey, query = cleanTitle)
        }.getOrNull() ?: return null

        val targetNorm = cleanTitle.lowercase(Locale.ROOT)
        val yearPrefix = releaseYear.take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }

        return resp.results
            .asSequence()
            .filter { dto ->
                val dtoType = dto.mediaType?.lowercase(Locale.ROOT)
                dtoType == null || dtoType == expectedType
            }
            .maxByOrNull { dto ->
                var score = 0
                val candTitle = (dto.title ?: dto.name).orEmpty().trim().lowercase(Locale.ROOT)
                val candOrig = (dto.originalTitle ?: dto.originalName).orEmpty().trim().lowercase(Locale.ROOT)
                if (candTitle == targetNorm || candOrig == targetNorm) score += 100
                else if (candTitle.contains(targetNorm) || targetNorm.contains(candTitle)) score += 40
                val candDate = (dto.releaseDate ?: dto.firstAirDate).orEmpty()
                if (yearPrefix != null && candDate.startsWith(yearPrefix)) score += 50
                score + (dto.popularity?.toInt() ?: 0).coerceAtMost(30)
            }
            ?.id
            ?.takeIf { it > 0L }
    }

    private fun buildSearchCacheKey(mediaType: String, title: String, releaseDate: String): String {
        return "search_${mediaType}_${title.trim().lowercase(Locale.ROOT)}_${releaseDate.take(4)}"
    }
}
