package com.example.data.remote

import android.util.Log
import com.example.data.model.MediaItem
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Lightweight GraphQL client for https://graphql.anilist.co to resolve canonical AniList IDs
 * for anime movies and series seasons without ever substituting a TMDB ID.
 */
class AniListClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    private val cache = ConcurrentHashMap<String, Long>()

    suspend fun resolveAniListId(
        media: MediaItem,
        season: Int = 1
    ): Long? = withContext(Dispatchers.IO) {
        val isTv = media.mediaType.equals("tv", ignoreCase = true) ||
            (media.isAnimeContent() && media.numberOfSeasons > 1)
        media.anilistId?.takeIf { it > 0L }?.let { explicit ->
            if (!isTv || season <= 1) return@withContext explicit
        }

        val candidates = listOf(media.title)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        if (candidates.isEmpty()) return@withContext null

        val safeSeason = if (isTv) season.coerceAtLeast(1) else 1
        val releaseYear = media.releaseDate.take(4).toIntOrNull()
        val isMovie = !isTv
        val cacheKey = "${candidates.first().lowercase(Locale.ROOT)}|$isMovie|s$safeSeason|y${releaseYear ?: 0}"
        cache[cacheKey]?.let { cached ->
            if (cached > 0L) return@withContext cached
        }

        // First try season-specific search when season > 1 (e.g., "Demon Slayer Season 2")
        if (!isMovie && safeSeason > 1) {
            for (title in candidates) {
                val seasonalQueries = listOf(
                    "$title Season $safeSeason",
                    "$title $safeSeason"
                )
                for (seasonalQuery in seasonalQueries) {
                    val searchHits = searchMedia(search = seasonalQuery, isMovie = false)
                    val matched = pickBestMatch(
                        hits = searchHits,
                        candidateTitles = candidates,
                        targetYear = null,
                        targetSeason = safeSeason,
                        isMovie = false
                    )
                    if (matched != null) {
                        cache[cacheKey] = matched.id
                        return@withContext matched.id
                    }
                }
            }
        }

        // Resolve base Season 1 / Movie entry (or use explicit media.anilistId as Season 1 anchor)
        var baseEntry: AniListMediaHit? = media.anilistId?.takeIf { it > 0L }?.let { explicitId ->
            fetchMediaWithRelations(explicitId)
        }
        if (baseEntry == null) {
            for (title in candidates) {
                val hits = searchMedia(search = title, isMovie = isMovie)
                val matched = pickBestMatch(
                    hits = hits,
                    candidateTitles = candidates,
                    targetYear = releaseYear,
                    targetSeason = 1,
                    isMovie = isMovie
                )
                if (matched != null) {
                    baseEntry = matched
                    break
                }
            }
        }

        val resolvedBase = baseEntry ?: return@withContext null
        if (isMovie || safeSeason <= 1) {
            cache[cacheKey] = resolvedBase.id
            return@withContext resolvedBase.id
        }

        // Walk SEQUEL chain for TV seasons > 1
        var current: AniListMediaHit = resolvedBase
        for (step in 2..safeSeason) {
            val detailed = if (current.sequelTvIds.isEmpty()) {
                fetchMediaWithRelations(current.id) ?: current
            } else {
                current
            }
            val nextSequelId = detailed.sequelTvIds.firstOrNull() ?: break
            val nextEntry = fetchMediaWithRelations(nextSequelId)
                ?: AniListMediaHit(
                    id = nextSequelId,
                    romajiTitle = "",
                    englishTitle = "",
                    nativeTitle = "",
                    synonyms = emptyList(),
                    format = "TV",
                    seasonYear = null,
                    sequelTvIds = emptyList()
                )
            current = nextEntry
            if (step == safeSeason) {
                cache[cacheKey] = current.id
                return@withContext current.id
            }
        }

        // If no sequel chain exists (e.g., long-running anime like One Piece where AniList keeps 1 ID),
        // return the base AniList ID so episode numbers map directly onto the series entry.
        cache[cacheKey] = resolvedBase.id
        resolvedBase.id
    }

    private fun searchMedia(search: String, isMovie: Boolean): List<AniListMediaHit> {
        val formatFilter = if (isMovie) {
            "format_in: [MOVIE, SPECIAL, ONA, OVA]"
        } else {
            "format_in: [TV, TV_SHORT, ONA, OVA, SPECIAL]"
        }
        val query = """
            query (${'$'}search: String) {
              Page(page: 1, perPage: 10) {
                media(search: ${'$'}search, type: ANIME, $formatFilter, sort: [SEARCH_MATCH, POPULARITY_DESC]) {
                  id
                  format
                  seasonYear
                  startDate { year }
                  title { romaji english native }
                  synonyms
                  relations {
                    edges {
                      relationType
                      node {
                        id
                        type
                        format
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val variables = mapOf<String, Any?>("search" to search)
        val root = executeGraphQl(query, variables) ?: return emptyList()
        val dataMap = root["data"] as? Map<*, *> ?: return emptyList()
        val pageMap = dataMap["Page"] as? Map<*, *> ?: return emptyList()
        val mediaList = pageMap["media"] as? List<*> ?: return emptyList()

        return buildList {
            for (entry in mediaList) {
                val obj = entry as? Map<*, *> ?: continue
                add(parseMediaHit(obj))
            }
        }
    }

    private fun fetchMediaWithRelations(anilistId: Long): AniListMediaHit? {
        val query = """
            query (${'$'}id: Int) {
              Media(id: ${'$'}id, type: ANIME) {
                id
                format
                seasonYear
                startDate { year }
                title { romaji english native }
                synonyms
                relations {
                  edges {
                    relationType
                    node {
                      id
                      type
                      format
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val variables = mapOf<String, Any?>("id" to anilistId)
        val root = executeGraphQl(query, variables) ?: return null
        val dataMap = root["data"] as? Map<*, *> ?: return null
        val obj = dataMap["Media"] as? Map<*, *> ?: return null
        return parseMediaHit(obj)
    }

    private fun executeGraphQl(query: String, variables: Map<String, Any?>): Map<String, Any?>? {
        val bodyJson = mapAdapter.toJson(
            mapOf(
                "query" to query,
                "variables" to variables
            )
        )

        val request = Request.Builder()
            .url(ENDPOINT)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .build()

        return runCatching {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "AniList GraphQL HTTP ${response.code}")
                    return@use null
                }
                val raw = response.body?.string().orEmpty()
                if (raw.isBlank()) return@use null
                mapAdapter.fromJson(raw)
            }
        }.onFailure { err ->
            Log.w(TAG, "AniList lookup failed: ${err.message}")
        }.getOrNull()
    }

    companion object {
        private const val TAG = "AniListClient"
        const val ENDPOINT = "https://graphql.anilist.co"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val moshi: Moshi = Moshi.Builder().build()
        private val mapAdapter = moshi.adapter<Map<String, Any?>>(
            Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
        )

        internal fun parseMediaHitFromJson(json: String): AniListMediaHit? {
            val map = runCatching { mapAdapter.fromJson(json) }.getOrNull() ?: return null
            return parseMediaHit(map)
        }

        internal fun parseMediaHit(obj: Map<*, *>): AniListMediaHit {
            val titleMap = obj["title"] as? Map<*, *>
            val startYear = (obj["startDate"] as? Map<*, *>)?.get("year").asPositiveIntOrNull()
            val seasonYear = obj["seasonYear"].asPositiveIntOrNull() ?: startYear
            val synonyms = (obj["synonyms"] as? List<*>)
                ?.mapNotNull { (it as? String)?.takeIf(String::isNotBlank) }
                .orEmpty()
            val edges = ((obj["relations"] as? Map<*, *>)?.get("edges") as? List<*>).orEmpty()
            val sequels = mutableListOf<Long>()
            for (edgeRaw in edges) {
                val edge = edgeRaw as? Map<*, *> ?: continue
                val relationType = edge["relationType"] as? String ?: continue
                val node = edge["node"] as? Map<*, *> ?: continue
                val nodeType = node["type"] as? String ?: ""
                val nodeFormat = node["format"] as? String ?: ""
                val nodeId = node["id"].asLongOrZero()
                if (relationType == "SEQUEL" &&
                    nodeType == "ANIME" &&
                    nodeId > 0L &&
                    nodeFormat in setOf("TV", "TV_SHORT", "ONA", "OVA")
                ) {
                    sequels.add(nodeId)
                }
            }
            return AniListMediaHit(
                id = obj["id"].asLongOrZero(),
                romajiTitle = (titleMap?.get("romaji") as? String).orEmpty(),
                englishTitle = (titleMap?.get("english") as? String).orEmpty(),
                nativeTitle = (titleMap?.get("native") as? String).orEmpty(),
                synonyms = synonyms,
                format = (obj["format"] as? String).orEmpty(),
                seasonYear = seasonYear,
                sequelTvIds = sequels
            )
        }

        internal fun pickBestMatch(
            hits: List<AniListMediaHit>,
            candidateTitles: List<String>,
            targetYear: Int?,
            targetSeason: Int,
            isMovie: Boolean
        ): AniListMediaHit? {
            if (hits.isEmpty()) return null
            val normalizedCandidates = candidateTitles.map { normalizeTitle(it) }.filter { it.isNotBlank() }

            return hits.maxByOrNull { hit ->
                var score = 0
                val hitTitles = (listOf(hit.englishTitle, hit.romajiTitle, hit.nativeTitle) + hit.synonyms)
                    .map { normalizeTitle(it) }
                    .filter { it.isNotBlank() }

                val exactMatch = hitTitles.any { ht -> normalizedCandidates.any { ct -> ht == ct } }
                val prefixMatch = hitTitles.any { ht -> normalizedCandidates.any { ct -> ht.startsWith(ct) || ct.startsWith(ht) } }
                if (exactMatch) score += 100
                else if (prefixMatch) score += 45

                if (targetSeason > 1) {
                    val seasonToken = "${targetSeason}"
                    val hasSeasonCue = (listOf(hit.englishTitle, hit.romajiTitle) + hit.synonyms).any { raw ->
                        val lower = raw.lowercase(Locale.ROOT)
                        lower.contains("season $seasonToken") ||
                            lower.contains(" $seasonToken") ||
                            lower.contains("${seasonToken}nd") ||
                            lower.contains("${seasonToken}rd") ||
                            lower.contains("${seasonToken}th")
                    }
                    if (hasSeasonCue) score += 70 else score -= 30
                }

                if (targetYear != null && hit.seasonYear != null) {
                    val diff = kotlin.math.abs(hit.seasonYear - targetYear)
                    when {
                        diff == 0 -> score += 40
                        diff == 1 -> score += 20
                        else -> score -= 15
                    }
                }

                if (isMovie && hit.format == "MOVIE") score += 25
                if (!isMovie && hit.format == "TV") score += 25
                score
            }?.takeIf { it.id > 0L }
        }

        private fun normalizeTitle(raw: String): String {
            return raw.lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        private fun Any?.asLongOrZero(): Long {
            return when (this) {
                is Number -> toLong()
                is String -> toLongOrNull() ?: 0L
                else -> 0L
            }
        }

        private fun Any?.asPositiveIntOrNull(): Int? {
            val v = when (this) {
                is Number -> toInt()
                is String -> toIntOrNull() ?: 0
                else -> 0
            }
            return v.takeIf { it > 0 }
        }
    }

    data class AniListMediaHit(
        val id: Long,
        val romajiTitle: String,
        val englishTitle: String,
        val nativeTitle: String,
        val synonyms: List<String>,
        val format: String,
        val seasonYear: Int?,
        val sequelTvIds: List<Long>
    )
}
