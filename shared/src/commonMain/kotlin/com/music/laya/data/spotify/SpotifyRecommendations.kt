package com.music.laya.data.spotify

import com.music.laya.data.SPOTIFY_HOME_SECTION
import com.music.laya.data.lyrics.param
import com.music.laya.data.model.HomeShelf
import com.music.laya.data.model.ShelfItem
import com.music.laya.data.model.Song
import com.music.laya.data.sources.TrackMatcher
import com.music.laya.platform.HttpRequest
import com.music.laya.platform.NetHttp
import com.music.laya.platform.ioDispatcher
import io.ktor.http.URLBuilder
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Spotify-powered recommendation engine for LoseMusic.
 *
 * Pulls personalized recommendations from Spotify (using the signed-in account's
 * web-player session) with layered fallbacks because Spotify restricts `/v1/recommendations`
 * on some tokens:
 *   1. `/v1/recommendations` (seeded by the current track, top tracks, or top artists)
 *   2. `/v1/artists/{id}/top-tracks` (for top artists or the seed track's artist)
 *   3. `/v1/me/player/recently-played` & `/v1/me/top/tracks`
 *   4. Liked Songs / Spotify Home playlist tracks
 *
 * Recommended tracks are matched to playable [Song] entries; audio playback ALWAYS
 * routes through LoseMusic's existing `SourceResolver` pipeline (addons -> Tidal/Qobuz ->
 * JioSaavn -> YouTube Music), strictly honoring the YouTube streaming toggle in Sources.
 */
object SpotifyRecommendations {
    private const val API = "https://api.spotify.com/v1"
    private const val MATCH_CONCURRENCY = 4
    private const val DEFAULT_HOME_LIMIT = 14
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Builds a personalized "Recommended for you" [HomeShelf] from Spotify when signed in,
     * with tracks matched for instant playback through addons / JioSaavn / YouTube Music.
     * Returns null when signed out or when Spotify returns no usable recommendations.
     */
    suspend fun recommendedShelf(limit: Int = DEFAULT_HOME_LIMIT): HomeShelf? = withContext(ioDispatcher) {
        if (!SpotifyAccount.connected.value) return@withContext null
        val headers = runCatching { SpotifyLibrary.authHeaders() }.getOrNull() ?: return@withContext null

        val topTracks = fetchTopTracks(headers, limit = 10)
        val topArtistIds = fetchTopArtistIds(headers, limit = 5)
        val recentTracks = fetchRecentlyPlayed(headers, limit = 12)

        val seedTrackIds = (topTracks.map { it.id } + recentTracks.map { it.id }).distinct().take(3)
        val seedArtistIds = topArtistIds.distinct().take(2)

        val recommended = buildList {
            if (seedTrackIds.isNotEmpty() || seedArtistIds.isNotEmpty()) {
                addAll(fetchRecommendations(headers, seedTrackIds, seedArtistIds, limit = limit + 6))
            }
            if (size < limit && topArtistIds.isNotEmpty()) {
                val market = SpotifyAccount.profile.value?.country ?: "US"
                for (artistId in topArtistIds.take(3)) {
                    addAll(fetchArtistTopTracks(headers, artistId, market))
                    if (size >= limit + 6) break
                }
            }
            if (size < limit) addAll(topTracks)
            if (size < limit) addAll(recentTracks)
        }.distinctBy { it.id }.take(limit)

        if (recommended.isEmpty()) return@withContext null

        val resolved = matchAll(recommended)
        val items = resolved.map { song ->
            ShelfItem(
                title = song.title,
                subtitle = song.artist,
                thumbnailUrl = song.thumbnailUrl,
                videoId = song.videoId,
                browseId = null,
            )
        }
        if (items.isEmpty()) return@withContext null

        HomeShelf(
            title = "Recommended for you",
            subtitle = "Spotify · Plays via your active sources",
            items = items,
            sourceBadges = false,
            sectionKey = SPOTIFY_HOME_SECTION,
        )
    }

    /**
     * Returns Spotify-recommended songs related to [seedSong] for AutoPlay and Radio.
     * Each returned [Song] is resolved for playback through `SourceResolver`
     * (addons -> Tidal/Qobuz -> JioSaavn -> YouTube Music).
     * Returns an empty list if Spotify is signed out or returns nothing so callers can fall back.
     */
    suspend fun relatedSongs(seedSong: Song, limit: Int = 10): List<Song> = withContext(ioDispatcher) {
        if (!SpotifyAccount.connected.value || limit <= 0) return@withContext emptyList()
        val headers = runCatching { SpotifyLibrary.authHeaders() }.getOrNull() ?: return@withContext emptyList()

        val seedSpotifyId = seedSong.setVideoId
            ?.takeIf { it.startsWith("spotify:track:") }
            ?.substringAfterLast(':')
            ?: runCatching {
                val query = listOf(seedSong.title, seedSong.artist).filter { it.isNotBlank() }.joinToString(" ")
                val hits = SpotifyAccount.search(query)
                val target = TrackMatcher.targetOf(seedSong)
                val candidateSongs = hits.map { it.asPendingSong().copy(videoId = it.id) }
                TrackMatcher.best(candidateSongs, target)?.videoId ?: hits.firstOrNull()?.id
            }.getOrNull()

        val market = SpotifyAccount.profile.value?.country ?: "US"
        val candidates = mutableListOf<SpotifyTrack>()

        // 1. Primary: Spotify /v1/recommendations seeded by the current track.
        if (seedSpotifyId != null) {
            candidates += fetchRecommendations(headers, listOf(seedSpotifyId), emptyList(), limit = limit + 6)
        }

        // 2. Fallback: Current track's primary artist top tracks.
        if (candidates.size < limit && seedSpotifyId != null) {
            val artistId = fetchTrackPrimaryArtistId(headers, seedSpotifyId)
            if (artistId != null) {
                candidates += fetchArtistTopTracks(headers, artistId, market)
            }
        }

        // 3. Fallback: Account top tracks & recently played.
        if (candidates.size < limit) {
            candidates += fetchTopTracks(headers, limit = limit + 6)
        }
        if (candidates.size < limit) {
            candidates += fetchRecentlyPlayed(headers, limit = limit + 6)
        }

        val seedNorm = seedSong.title.trim().lowercase()
        val filtered = candidates
            .distinctBy { it.id }
            .filterNot { it.id == seedSpotifyId || it.title.trim().lowercase() == seedNorm }
            .take(limit + 4)

        if (filtered.isEmpty()) return@withContext emptyList()

        matchAll(filtered)
            .distinctBy { it.videoId }
            .take(limit)
    }

    private suspend fun matchAll(tracks: List<SpotifyTrack>): List<Song> = coroutineScope {
        val gate = Semaphore(MATCH_CONCURRENCY)
        tracks.map { track ->
            async {
                gate.withPermit {
                    runCatching {
                        SpotifyImporter.matchTrack(track)?.copy(
                            thumbnailUrl = track.imageUrl,
                            setVideoId = spotifyTrackUri(track.id),
                            playbackSource = "Spotify Recommendations",
                        )
                    }.getOrNull()
                }
            }
        }.awaitAll().filterNotNull()
    }

    private fun fetchRecommendations(
        headers: Map<String, String>,
        seedTrackIds: List<String>,
        seedArtistIds: List<String>,
        limit: Int,
    ): List<SpotifyTrack> = runCatching {
        val url = URLBuilder("$API/recommendations").apply {
            param("limit", limit.coerceIn(1, 50).toString())
            if (seedTrackIds.isNotEmpty()) param("seed_tracks", seedTrackIds.take(5).joinToString(","))
            if (seedArtistIds.isNotEmpty()) param("seed_artists", seedArtistIds.take((5 - seedTrackIds.size).coerceAtLeast(0)).joinToString(","))
        }.buildString()
        val response = NetHttp.execute(HttpRequest(url = url, headers = headers))
        if (!response.isSuccessful) return emptyList()
        parseRecommendationsResponse(json.parseToJsonElement(response.text()).jsonObject)
    }.getOrDefault(emptyList())

    private fun fetchTopTracks(headers: Map<String, String>, limit: Int): List<SpotifyTrack> = runCatching<List<SpotifyTrack>> {
        for (range in listOf("short_term", "medium_term")) {
            val url = "$API/me/top/tracks?limit=${limit.coerceIn(1, 50)}&time_range=$range"
            val response = NetHttp.execute(HttpRequest(url = url, headers = headers))
            if (response.isSuccessful) {
                val parsed = parseWebApiTrackList(json.parseToJsonElement(response.text()).jsonObject)
                if (parsed.isNotEmpty()) return@runCatching parsed
            }
        }
        emptyList()
    }.getOrDefault(emptyList())

    private fun fetchTopArtistIds(headers: Map<String, String>, limit: Int): List<String> = runCatching<List<String>> {
        for (range in listOf("short_term", "medium_term")) {
            val url = "$API/me/top/artists?limit=${limit.coerceIn(1, 20)}&time_range=$range"
            val response = NetHttp.execute(HttpRequest(url = url, headers = headers))
            if (response.isSuccessful) {
                val parsed = parseTopArtistIds(json.parseToJsonElement(response.text()).jsonObject)
                if (parsed.isNotEmpty()) return@runCatching parsed
            }
        }
        emptyList()
    }.getOrDefault(emptyList())

    private fun fetchRecentlyPlayed(headers: Map<String, String>, limit: Int): List<SpotifyTrack> = runCatching {
        val url = "$API/me/player/recently-played?limit=${limit.coerceIn(1, 50)}"
        val response = NetHttp.execute(HttpRequest(url = url, headers = headers))
        if (!response.isSuccessful) return emptyList()
        parseRecentlyPlayedTracks(json.parseToJsonElement(response.text()).jsonObject)
    }.getOrDefault(emptyList())

    private fun fetchArtistTopTracks(headers: Map<String, String>, artistId: String, market: String): List<SpotifyTrack> = runCatching {
        val url = "$API/artists/$artistId/top-tracks?market=${market.uppercase()}"
        val response = NetHttp.execute(HttpRequest(url = url, headers = headers))
        if (!response.isSuccessful) return emptyList()
        parseRecommendationsResponse(json.parseToJsonElement(response.text()).jsonObject)
    }.getOrDefault(emptyList())

    private fun fetchTrackPrimaryArtistId(headers: Map<String, String>, trackId: String): String? = runCatching {
        val response = NetHttp.execute(HttpRequest(url = "$API/tracks/$trackId", headers = headers))
        if (!response.isSuccessful) return null
        val root = json.parseToJsonElement(response.text()).jsonObject
        root.arr("artists")?.firstOrNull()?.let { (it as? JsonObject)?.str("id") }
    }.getOrNull()
}

internal fun parseRecommendationsResponse(root: JsonObject): List<SpotifyTrack> =
    root.arr("tracks").orEmpty().mapNotNull { (it as? JsonObject)?.toSpotifyTrack() }

internal fun parseWebApiTrackList(root: JsonObject): List<SpotifyTrack> =
    root.arr("items").orEmpty().mapNotNull { (it as? JsonObject)?.toSpotifyTrack() }

internal fun parseRecentlyPlayedTracks(root: JsonObject): List<SpotifyTrack> =
    root.arr("items").orEmpty().mapNotNull { item ->
        (item as? JsonObject)?.obj("track")?.toSpotifyTrack()
    }

internal fun parseTopArtistIds(root: JsonObject): List<String> =
    root.arr("items").orEmpty().mapNotNull { (it as? JsonObject)?.str("id") }

private fun JsonObject.toSpotifyTrack(): SpotifyTrack? {
    val id = str("id")?.takeIf { it.isNotBlank() } ?: return null
    val title = str("name")?.takeIf { it.isNotBlank() } ?: return null
    val artists = arr("artists").orEmpty()
        .mapNotNull { (it as? JsonObject)?.str("name")?.takeIf(String::isNotBlank) }
        .joinToString(", ")
    val album = obj("album")
    val image = album?.arr("images")
        ?.mapNotNull { it as? JsonObject }
        ?.maxByOrNull { it.int("width") ?: 0 }
        ?.str("url")
    return SpotifyTrack(
        id = id,
        title = title,
        artist = artists,
        album = album?.str("name"),
        durationMs = int("duration_ms") ?: 0,
        imageUrl = image,
    )
}

private fun JsonObject.obj(key: String): JsonObject? =
    this[key]?.takeIf { it !is JsonNull }?.let { it as? JsonObject }

private fun JsonObject.arr(key: String): JsonArray? =
    this[key]?.takeIf { it !is JsonNull }?.let { it as? JsonArray }

private fun JsonObject.str(key: String): String? =
    this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull

private fun JsonObject.int(key: String): Int? =
    this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull
