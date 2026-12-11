/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | see git history for contributors
 */

package com.convx.music.utils

import android.content.Context
import com.convx.music.db.MusicDatabase
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.text.Normalizer

/**
 * Finds a photo for artists that exist only as device files, so the artist list and page are not blank.
 * Uses Deezer's public search (no account or key). Artists with no match are remembered and not asked again.
 */
object ArtistPhotoFetcher {
    private const val PREFS = "artist_photo_lookup"
    private const val NO_MATCH = "no_match"
    private const val MAX_PER_RUN = 60

    private val client by lazy {
        HttpClient(OkHttp) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; isLenient = true }) }
            expectSuccess = true
        }
    }

    @Serializable
    private data class SearchResponse(val data: List<Hit> = emptyList())

    @Serializable
    private data class Hit(
        val name: String = "",
        @SerialName("picture_xl") val pictureXl: String? = null,
        @SerialName("nb_fan") val fans: Int = 0,
    )

    private fun normalize(text: String) =
        Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase().filter { it.isLetterOrDigit() }

    /** "A feat. B", "A + B", "A & B" -> "A": the lead artist is the one worth a photo. */
    private fun leadName(name: String): String =
        name.split(Regex("""\s+(?:feat\.?|ft\.?|featuring|with|x|×|\+|&)\s+|\s*[、,/]\s*""", RegexOption.IGNORE_CASE))
            .first().trim()

    private suspend fun search(query: String): List<Hit> =
        client.get("https://api.deezer.com/search/artist") {
            parameter("q", query)
            parameter("limit", 10)
        }.body<SearchResponse>().data

    private suspend fun findPhotoUrl(name: String): String? {
        for (query in listOf(name, leadName(name)).distinct()) {
            val wanted = normalize(query)
            if (wanted.isEmpty()) continue
            val hit = search(query)
                .filter { normalize(it.name) == wanted && !it.pictureXl.isNullOrBlank() && !it.pictureXl.contains("/artist//") }
                .maxByOrNull { it.fans }
            if (hit != null) return hit.pictureXl
        }
        return null
    }

    /** Fills in photos for device artists that have none. Network failures are retried on the next scan. */
    suspend fun fillMissing(context: Context, database: MusicDatabase) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val missed = prefs.getStringSet(NO_MATCH, emptySet()).orEmpty().toMutableSet()
        val pending = database.localArtistsWithoutPhoto().filter { it.id !in missed }.take(MAX_PER_RUN)
        var changed = false
        for (artist in pending) {
            try {
                val url = findPhotoUrl(artist.name)
                if (url == null) {
                    missed.add(artist.id)
                    changed = true
                } else {
                    SongBundle.applyArtistCover(context, database, artist.id, url)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("ArtistPhotoFetcher").w(e, "Lookup failed for ${artist.name}")
                break // offline or rate limited: try again next scan
            }
            delay(200)
        }
        if (changed) prefs.edit().putStringSet(NO_MATCH, missed).apply()
    }
}
