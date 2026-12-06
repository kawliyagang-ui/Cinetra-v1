package com.example.ui.player

import com.example.data.model.MovieBoxDownloadBundle
import com.example.data.model.MovieBoxDownloadOption
import com.example.data.model.MovieBoxLanguageGroup
import com.example.data.model.PlayerServer
import com.example.data.model.PreferredDownloadQuality
import com.example.data.remote.MovieBoxApiClient
import kotlin.math.abs

object MovieBoxStreamPolicy {

    val STREAMING_SERVERS: List<PlayerServer> = listOf(
        PlayerServer.VIDRIFT,
        PlayerServer.VIDLY,
        PlayerServer.VIDSRC,
        PlayerServer.AUTOEMBED,
        PlayerServer.MULTIEMBED
    )

    fun formatStreamOptionLabel(option: MovieBoxDownloadOption): String {
        val parts = buildList {
            if (option.resolutionLabel.isNotBlank()) add(option.resolutionLabel.trim())
            if (option.format.isNotBlank()) add(option.format.trim())
            if (option.language.isNotBlank() && !option.language.equals("Default", ignoreCase = true)) {
                add(option.language.trim())
            }
            if (option.sizeBytes > 0L) add(option.formattedSize)
        }
        return parts.joinToString(" • ").ifBlank { "Auto" }
    }

    fun resolveCustomHostForServer(
        server: PlayerServer,
        configuredHostUrl: String
    ): String {
        return MovieBoxApiClient.normalizeHostUrl(configuredHostUrl)
    }

    fun pickInitialLanguageGroup(bundle: MovieBoxDownloadBundle?): MovieBoxLanguageGroup? {
        return bundle?.languageGroups?.firstOrNull()
    }

    fun optionsForLanguageGroup(
        bundle: MovieBoxDownloadBundle?,
        group: MovieBoxLanguageGroup?
    ): List<MovieBoxDownloadOption> {
        return group?.options?.takeIf { it.isNotEmpty() }
            ?: bundle?.options.orEmpty()
    }

    fun pickPreferredOption(
        options: List<MovieBoxDownloadOption>,
        preferredQuality: PreferredDownloadQuality
    ): MovieBoxDownloadOption? {
        if (options.isEmpty()) return null
        if (preferredQuality == PreferredDownloadQuality.AUTO) {
            return options.maxByOrNull { it.resolution } ?: options.firstOrNull()
        }
        val target = preferredQuality.targetResolution
        return options.firstOrNull { it.resolution == target }
            ?: options.minByOrNull { abs(it.resolution - target) }
            ?: options.firstOrNull()
    }
}
