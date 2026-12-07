package com.example.data.model

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class TmdbPageResponse(
    val page: Int = 1,
    val results: List<TmdbItemDto> = emptyList(),
    @param:Json(name = "total_pages") val totalPages: Int = 1,
    @param:Json(name = "total_results") val totalResults: Int = 0
)

@JsonClass(generateAdapter = true)
data class TmdbItemDto(
    val id: Long = 0L,
    val title: String? = null,
    val name: String? = null,
    val overview: String? = null,
    @param:Json(name = "poster_path") val posterPath: String? = null,
    @param:Json(name = "backdrop_path") val backdropPath: String? = null,
    @param:Json(name = "media_type") val mediaType: String? = null,
    @param:Json(name = "release_date") val releaseDate: String? = null,
    @param:Json(name = "first_air_date") val firstAirDate: String? = null,
    @param:Json(name = "vote_average") val voteAverage: Double? = null,
    @param:Json(name = "genre_ids") val genreIds: List<Int>? = null,
    @param:Json(name = "number_of_seasons") val numberOfSeasons: Int? = null,
    @param:Json(name = "number_of_episodes") val numberOfEpisodes: Int? = null,
    @param:Json(name = "original_language") val originalLanguage: String? = null,
    @param:Json(name = "origin_country") val originCountry: List<String>? = null,
    val popularity: Double? = null,
    @param:Json(name = "original_title") val originalTitle: String? = null,
    @param:Json(name = "original_name") val originalName: String? = null
)

@JsonClass(generateAdapter = true)
data class TmdbGenreDto(
    val id: Int = 0,
    val name: String = ""
)

@JsonClass(generateAdapter = true)
data class TmdbSeasonSummaryDto(
    @param:Json(name = "season_number") val seasonNumber: Int? = null,
    val name: String? = null,
    @param:Json(name = "episode_count") val episodeCount: Int? = null,
    @param:Json(name = "air_date") val airDate: String? = null,
    val overview: String? = null
)

@JsonClass(generateAdapter = true)
data class TmdbEpisodeDto(
    @param:Json(name = "episode_number") val episodeNumber: Int? = null,
    @param:Json(name = "season_number") val seasonNumber: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    val runtime: Int? = null,
    @param:Json(name = "still_path") val stillPath: String? = null,
    @param:Json(name = "air_date") val airDate: String? = null
)

@JsonClass(generateAdapter = true)
data class TmdbExternalIdsDto(
    @param:Json(name = "imdb_id") val imdbId: String? = null
)

@JsonClass(generateAdapter = true)
data class TmdbMovieDetailsDto(
    val id: Long = 0L,
    val title: String? = null,
    @param:Json(name = "original_title") val originalTitle: String? = null,
    val overview: String? = null,
    @param:Json(name = "release_date") val releaseDate: String? = null,
    @param:Json(name = "poster_path") val posterPath: String? = null,
    @param:Json(name = "backdrop_path") val backdropPath: String? = null,
    @param:Json(name = "vote_average") val voteAverage: Double? = null,
    val genres: List<TmdbGenreDto>? = null,
    val runtime: Int? = null,
    @param:Json(name = "imdb_id") val imdbId: String? = null,
    @param:Json(name = "external_ids") val externalIds: TmdbExternalIdsDto? = null,
    @param:Json(name = "original_language") val originalLanguage: String? = null
)

@JsonClass(generateAdapter = true)
data class TmdbTvDetailsDto(
    val id: Long = 0L,
    val name: String? = null,
    @param:Json(name = "original_name") val originalName: String? = null,
    val overview: String? = null,
    @param:Json(name = "poster_path") val posterPath: String? = null,
    @param:Json(name = "backdrop_path") val backdropPath: String? = null,
    @param:Json(name = "first_air_date") val firstAirDate: String? = null,
    @param:Json(name = "vote_average") val voteAverage: Double? = null,
    @param:Json(name = "number_of_seasons") val numberOfSeasons: Int? = null,
    @param:Json(name = "number_of_episodes") val numberOfEpisodes: Int? = null,
    val genres: List<TmdbGenreDto>? = null,
    val seasons: List<TmdbSeasonSummaryDto>? = null,
    @param:Json(name = "original_language") val originalLanguage: String? = null,
    @param:Json(name = "origin_country") val originCountry: List<String>? = null,
    @param:Json(name = "last_episode_to_air") val lastEpisodeToAir: TmdbEpisodeDto? = null,
    @param:Json(name = "next_episode_to_air") val nextEpisodeToAir: TmdbEpisodeDto? = null,
    @param:Json(name = "external_ids") val externalIds: TmdbExternalIdsDto? = null
)

@JsonClass(generateAdapter = true)
data class TmdbSeasonDetailsDto(
    val id: Long? = null,
    @param:Json(name = "season_number") val seasonNumber: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    val episodes: List<TmdbEpisodeDto>? = null
)

@JsonClass(generateAdapter = true)
data class TmdbVideoDto(
    val id: String = "",
    val key: String = "",
    val name: String = "",
    val site: String = "",
    val size: Int = 0,
    val type: String = ""
)

@JsonClass(generateAdapter = true)
data class TmdbVideosResponse(
    val id: Long = 0L,
    val results: List<TmdbVideoDto> = emptyList()
)

@JsonClass(generateAdapter = true)
data class TmdbReleaseDateEntryDto(
    val certification: String = ""
)

@JsonClass(generateAdapter = true)
data class TmdbCountryReleaseDatesDto(
    @param:Json(name = "iso_3166_1") val iso31661: String = "",
    @param:Json(name = "release_dates") val releaseDates: List<TmdbReleaseDateEntryDto> = emptyList()
)

@JsonClass(generateAdapter = true)
data class TmdbMovieReleaseDatesResponse(
    val id: Long = 0L,
    val results: List<TmdbCountryReleaseDatesDto> = emptyList()
)

@JsonClass(generateAdapter = true)
data class TmdbTvRatingEntryDto(
    @param:Json(name = "iso_3166_1") val iso31661: String = "",
    val rating: String = ""
)

@JsonClass(generateAdapter = true)
data class TmdbTvContentRatingsResponse(
    val id: Long = 0L,
    val results: List<TmdbTvRatingEntryDto> = emptyList()
)

fun TmdbMovieReleaseDatesResponse.extractBestCertification(): String {
    val usCert = results
        .firstOrNull { it.iso31661.equals("US", ignoreCase = true) }
        ?.releaseDates
        ?.firstOrNull { it.certification.isNotBlank() }
        ?.certification
        ?.trim()
    if (!usCert.isNullOrBlank()) return usCert

    return results
        .asSequence()
        .flatMap { it.releaseDates.asSequence() }
        .firstOrNull { it.certification.isNotBlank() }
        ?.certification
        ?.trim()
        .orEmpty()
}

fun TmdbTvContentRatingsResponse.extractBestCertification(): String {
    val usRating = results
        .firstOrNull { it.iso31661.equals("US", ignoreCase = true) && it.rating.isNotBlank() }
        ?.rating
        ?.trim()
    if (!usRating.isNullOrBlank()) return usRating

    return results
        .firstOrNull { it.rating.isNotBlank() }
        ?.rating
        ?.trim()
        .orEmpty()
}

data class TmdbCanonicalMetadata(
    val tmdbId: Long,
    val mediaType: String = "movie",
    val title: String = "",
    val originalTitle: String = "",
    val releaseDate: String = "",
    val imdbId: String = "",
    val seasonAirDates: Map<Int, String> = emptyMap()
) {
    fun seasonAirYear(season: Int): String? {
        return seasonAirDates[season]
            ?.trim()
            ?.take(4)
            ?.takeIf { it.length == 4 && it.all(Char::isDigit) }
    }
}
