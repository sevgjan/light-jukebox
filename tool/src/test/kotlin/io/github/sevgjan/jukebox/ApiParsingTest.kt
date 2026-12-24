package io.github.sevgjan.jukebox

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ApiParsingTest {
    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject

    @Test
    fun `recently played keeps albums, playlists and stations and drops the rest`() {
        val page = json(
            """{"data":[
                {"id":"1","type":"albums","attributes":{"name":"Aqua","artistName":"Aqua"}},
                {"id":"p.2","type":"library-playlists","attributes":{"name":"Balkan","canEdit":true}},
                {"id":"ra.3","type":"stations","attributes":{"name":"Apple Music Club"}},
                {"id":"ra.123","type":"stations","attributes":{"name":"Sample Radio","isLive":true}},
                {"id":"mv.5","type":"music-videos","attributes":{"name":"Video"}},
                {"id":"pl.4","type":"playlists","attributes":{"name":"Essentials","curatorName":"Apple Music"}}
            ]}""",
        )
        assertEquals(
            listOf(
                Collection("1", Kind.ALBUM, library = false, name = "Aqua", subtitle = "Aqua"),
                Collection("p.2", Kind.PLAYLIST, library = true, name = "Balkan", subtitle = "Playlist", editable = true),
                Collection("ra.3", Kind.STATION, library = false, name = "Apple Music Club", subtitle = "Station"),
                Collection("ra.123", Kind.STATION, library = false, name = "Sample Radio", subtitle = "Live radio"),
                Collection("pl.4", Kind.PLAYLIST, library = false, name = "Essentials", subtitle = "Apple Music"),
            ),
            AppleMusicApi.parseCollections(page),
        )
    }

    @Test
    fun `library songs play by catalog id, uploads have none`() {
        val page = json(
            """{"data":[
                {"id":"i.A","type":"library-songs","attributes":{"name":"One","artistName":"X","albumName":"Y",
                  "durationInMillis":201000,"playParams":{"id":"i.A","kind":"song","isLibrary":true,"catalogId":"1440"}}},
                {"id":"i.B","type":"library-songs","attributes":{"name":"Upload","artistName":"Me",
                  "playParams":{"id":"i.B","kind":"song","isLibrary":true}}},
                {"id":"99","type":"songs","attributes":{"name":"Two","artistName":"Z","albumName":"W","durationInMillis":1000}},
                {"id":"v","type":"music-videos","attributes":{"name":"Video"}}
            ]}""",
        )
        val tracks = AppleMusicApi.parseTracks(page)
        assertEquals(listOf("1440", null, "99"), tracks.map { it.catalogId })
        assertEquals(201000L, tracks[0].durationMs)
    }

    @Test
    fun `sign-in code from signin html`() {
        val c = AppleMusicApi.parseSignIn("""{"v":1,"dt":"a.b.c","mut":"token","sf":"us"}""")!!
        assertEquals("a.b.c", c.developerToken)
        assertEquals("us", c.storefront)
        assertNull(AppleMusicApi.parseSignIn("https://example.com"))
        assertNull(AppleMusicApi.parseSignIn("""{"v":1,"dt":"not-a-jwt","mut":"t","sf":"us"}"""))
    }
}
