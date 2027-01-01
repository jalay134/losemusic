package com.music.laya.data.spotify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class SpotifyRecommendationsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parseRecommendationsResponse_readsTracksAndLargestImage() {
        val raw = """
            {
              "tracks": [
                {
                  "id": "track123",
                  "name": "Blinding Lights",
                  "duration_ms": 200040,
                  "artists": [{"name": "The Weeknd"}],
                  "album": {
                    "name": "After Hours",
                    "images": [
                      {"url": "https://img/64.jpg", "width": 64},
                      {"url": "https://img/640.jpg", "width": 640}
                    ]
                  }
                },
                {
                  "id": "",
                  "name": "Ignored"
                }
              ]
            }
        """.trimIndent()
        val parsed = parseRecommendationsResponse(json.parseToJsonElement(raw).jsonObject)
        assertEquals(1, parsed.size)
        assertEquals("track123", parsed[0].id)
        assertEquals("Blinding Lights", parsed[0].title)
        assertEquals("The Weeknd", parsed[0].artist)
        assertEquals("After Hours", parsed[0].album)
        assertEquals(200040, parsed[0].durationMs)
        assertEquals("https://img/640.jpg", parsed[0].imageUrl)
    }

    @Test
    fun parseRecentlyPlayedAndTopArtists() {
        val recent = """
            {
              "items": [
                {
                  "track": {
                    "id": "r1",
                    "name": "Starboy",
                    "duration_ms": 230000,
                    "artists": [{"name": "The Weeknd"}, {"name": "Daft Punk"}],
                    "album": {"name": "Starboy", "images": []}
                  }
                }
              ]
            }
        """.trimIndent()
        val tracks = parseRecentlyPlayedTracks(json.parseToJsonElement(recent).jsonObject)
        assertEquals(1, tracks.size)
        assertEquals("The Weeknd, Daft Punk", tracks[0].artist)

        val artists = """{"items": [{"id": "a1"}, {"id": "a2"}]}"""
        assertEquals(listOf("a1", "a2"), parseTopArtistIds(json.parseToJsonElement(artists).jsonObject))
    }
}
