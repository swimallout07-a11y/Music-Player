/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | see git history for contributors
 */

package com.convx.music.utils

import android.content.Context
import com.convx.music.db.MusicDatabase
import com.convx.music.db.entities.ArtistEntity
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.text.Normalizer

/**
 * Finds a current photo for artists that exist only as device files.
 *
 * 1. Apple Music's artist page (official, kept up to date; Japanese names work). A same-named stranger is
 *    ruled out by checking the artist's albums against the albums on this device.
 * 2. Deezer's artist search as a fallback (name must match exactly; MusicBrainz supplies other spellings).
 *
 * An existing photo is replaced only when Apple has one; Deezer only fills blanks. Each artist is looked up
 * once (offline failures are retried on the next scan).
 */
object ArtistPhotoFetcher {
    private const val PREFS = "artist_photo_lookup"
    private const val DONE = "done_v3"
    private const val MAX_PER_RUN = 60
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; SM-S911B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val client by lazy {
        HttpClient(OkHttp) {
            install(ContentNegotiation) { json(json) }
            expectSuccess = true
        }
    }

    // ---------- shared helpers ----------

    private fun normalize(text: String) =
        Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase().filter { it.isLetterOrDigit() }

    /** "A feat. B", "A + B", "A & B" -> "A". */
    private fun leadName(name: String): String =
        name.split(Regex("""\s+(?:feat\.?|ft\.?|featuring|with|x|×|\+|&)\s+|\s*[、,/]\s*""", RegexOption.IGNORE_CASE))
            .first().trim()

    /** Album title without "(Deluxe)", "[Remastered]" and similar, for comparing editions of one album. */
    private fun albumKey(title: String) =
        normalize(title.replace(Regex("""[(（\[【].*?[)）\]】]"""), ""))

    private fun sameAlbum(a: String, b: String): Boolean {
        val x = albumKey(a)
        val y = albumKey(b)
        if (x.isEmpty() || y.isEmpty()) return false
        return x == y || (minOf(x.length, y.length) >= 4 && (x.contains(y) || y.contains(x)))
    }

    // ---------- Apple Music ----------

    @Serializable
    private data class ItunesResponse(val results: List<ItunesItem> = emptyList())

    @Serializable
    private data class ItunesItem(
        val wrapperType: String? = null,
        val artistId: Long = 0,
        val artistName: String = "",
        val artistLinkUrl: String? = null,
        val collectionName: String? = null,
    )

    private suspend fun itunes(path: String, vararg params: Pair<String, String>): ItunesResponse =
        json.decodeFromString(
            client.get("https://itunes.apple.com/$path") {
                params.forEach { (k, v) -> parameter(k, v) }
                parameter("country", "JP")
                parameter("lang", "ja_jp")
            }.bodyAsText(),
        )

    private suspend fun applePhoto(artist: ArtistEntity, localAlbums: List<String>): String? {
        val wanted = normalize(artist.name)
        if (wanted.isEmpty()) return null
        val candidates = itunes("search", "term" to artist.name, "entity" to "musicArtist", "limit" to "8")
            .results.filter { it.artistId != 0L && normalize(it.artistName) == wanted && it.artistLinkUrl != null }
        if (candidates.isEmpty()) return null

        val chosen = if (candidates.size == 1) {
            candidates.first()
        } else {
            // Several artists share this name: take the one whose albums are on this device.
            candidates.firstOrNull { c ->
                val theirs = itunes("lookup", "id" to c.artistId.toString(), "entity" to "album", "limit" to "200")
                    .results.mapNotNull { it.collectionName }
                localAlbums.any { mine -> theirs.any { sameAlbum(mine, it) } }
            } ?: return null
        }
        val html = client.get(chosen.artistLinkUrl!!) { header("User-Agent", BROWSER_UA) }.bodyAsText()
        val image = Regex("""<meta[^>]+property="og:image"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: return null
        if (!image.contains("mzstatic.com")) return null
        // The page's share image is a wide crop; ask the image server for a square one.
        return image.replace(Regex("""/\d+x\d+[a-z]*\.(?:png|jpg|jpeg|webp)$"""), "/1200x1200bb.jpg")
    }

    // ---------- Deezer (fallback) ----------

    @Serializable
    private data class DeezerResponse(val data: List<DeezerHit> = emptyList())

    @Serializable
    private data class DeezerHit(
        val name: String = "",
        @SerialName("picture_xl") val pictureXl: String? = null,
        @SerialName("picture_medium") val pictureMedium: String? = null,
        @SerialName("nb_fan") val fans: Int = 0,
    )

    @Serializable
    private data class MbResponse(val artists: List<MbArtist> = emptyList())

    @Serializable
    private data class MbArtist(
        val name: String = "",
        @SerialName("sort-name") val sortName: String = "",
        val score: Int = 0,
        val aliases: List<MbAlias> = emptyList(),
    )

    @Serializable
    private data class MbAlias(val name: String = "")

    private var lastMbCall = 0L

    private suspend fun alternateNames(name: String): List<String> {
        val wait = 1_100L - (System.currentTimeMillis() - lastMbCall)
        if (wait > 0) delay(wait)
        lastMbCall = System.currentTimeMillis()
        val top = client.get("https://musicbrainz.org/ws/2/artist/") {
            header("User-Agent", "ConvxMusic/1.0 (https://github.com/swimallout07-a11y/Music-Player)")
            parameter("query", "artist:\"${name.replace("\"", " ")}\"")
            parameter("fmt", "json")
            parameter("limit", 3)
        }.body<MbResponse>().artists.firstOrNull() ?: return emptyList()
        val wanted = normalize(name)
        val spellings = listOf(top.name) + top.aliases.map { it.name }
        if (top.score < 90 || spellings.none { normalize(it) == wanted }) return emptyList()
        val sort = top.sortName.takeIf { it.isNotBlank() && !it.contains(",") }
        return (spellings + listOfNotNull(sort)).filter { normalize(it) != wanted }.distinct().take(6)
    }

    private suspend fun deezerExact(query: String, minFans: Int = 0): String? {
        val wanted = normalize(query)
        if (wanted.isEmpty()) return null
        return client.get("https://api.deezer.com/search/artist") {
            parameter("q", query)
            parameter("limit", 10)
        }.body<DeezerResponse>().data
            .filter {
                normalize(it.name) == wanted && it.fans >= minFans &&
                    !it.pictureXl.isNullOrBlank() && !it.pictureXl.contains("/artist//")
            }
            .maxByOrNull { it.fans }?.pictureXl
    }

    private suspend fun deezerPhoto(name: String): String? {
        deezerExact(name)?.let { return it }
        if (name.any { it.code > 0x7F }) {
            for (alias in alternateNames(name)) deezerExact(alias)?.let { return it }
        }
        // "A feat. B": the lead's photo, but only for a well-known match, so a same-named stranger is not taken.
        val lead = leadName(name)
        if (lead != name) deezerExact(lead, minFans = 5_000)?.let { return it }
        return null
    }

    // ---------- driver ----------

    /**
     * Candidates for the "find artist photo" picker: Apple Music's artist photos for matching names first,
     * then Deezer's artists. Shown as pictures so the right person can be picked by eye.
     */
    suspend fun searchPhotos(query: String): List<SongBundle.CoverResult> {
        val text = query.trim()
        if (text.isEmpty()) return emptyList()
        val found = LinkedHashMap<String, SongBundle.CoverResult>()
        runCatching {
            val wanted = normalize(text)
            itunes("search", "term" to text, "entity" to "musicArtist", "limit" to "6").results
                .filter { it.artistLinkUrl != null && normalize(it.artistName).let { n -> n == wanted || n.contains(wanted) || wanted.contains(n) } }
                .take(4)
                .forEach { hit ->
                    val html = client.get(hit.artistLinkUrl!!) { header("User-Agent", BROWSER_UA) }.bodyAsText()
                    val image = Regex("""<meta[^>]+property="og:image"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)
                    if (image != null && image.contains("mzstatic.com")) {
                        val full = image.replace(Regex("""/\d+x\d+[a-z]*\.(?:png|jpg|jpeg|webp)$"""), "/1200x1200bb.jpg")
                        val thumb = image.replace(Regex("""/\d+x\d+[a-z]*\.(?:png|jpg|jpeg|webp)$"""), "/300x300bb.jpg")
                        found[full] = SongBundle.CoverResult(hit.artistName, "Apple Music", thumb, full)
                    }
                }
        }
        runCatching {
            client.get("https://api.deezer.com/search/artist") {
                parameter("q", text)
                parameter("limit", 12)
            }.body<DeezerResponse>().data.forEach { hit ->
                val full = hit.pictureXl
                if (!full.isNullOrBlank() && !full.contains("/artist//")) {
                    found.putIfAbsent(full, SongBundle.CoverResult(hit.name, "Deezer", hit.pictureMedium ?: full, full))
                }
            }
        }
        return found.values.toList()
    }

    /** Manual lookup from the artist menu: same sources, replaces the current photo, reports whether one was found. */
    suspend fun fetchNow(context: Context, database: MusicDatabase, artistId: String, name: String): Boolean = try {
        val artist = database.artist(artistId).firstOrNull()?.artist
        val localAlbums = database.albumNamesOfArtist(artistId)
        val url = (artist?.let { applePhoto(it, localAlbums) } ?: deezerPhoto(name))
        url != null && SongBundle.applyArtistCover(context, database, artistId, url)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.tag("ArtistPhotoFetcher").w(e, "Manual lookup failed for $name")
        false
    }

    suspend fun fillMissing(context: Context, database: MusicDatabase) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val done = prefs.getStringSet(DONE, emptySet()).orEmpty().toMutableSet()
        val pending = database.localArtists().filter { it.id !in done }.take(MAX_PER_RUN)
        for (artist in pending) {
            try {
                val hasPhoto = !artist.thumbnailUrl.isNullOrBlank()
                val localAlbums = database.albumNamesOfArtist(artist.id)
                val url = applePhoto(artist, localAlbums) ?: if (hasPhoto) null else deezerPhoto(artist.name)
                if (url != null) SongBundle.applyArtistCover(context, database, artist.id, url)
                done.add(artist.id)
                prefs.edit().putStringSet(DONE, done).apply()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("ArtistPhotoFetcher").w(e, "Lookup failed for ${artist.name}")
                break // offline or rate limited: try again next scan
            }
            delay(300)
        }
    }
}
