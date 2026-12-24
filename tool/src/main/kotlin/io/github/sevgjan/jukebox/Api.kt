package io.github.sevgjan.jukebox

import io.github.sevgjan.jukebox.musickit.Credentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

enum class Kind { ALBUM, PLAYLIST, STATION }

/**
 * An album, playlist or radio station, from the catalog or the user's library. [artwork] is Apple's
 * URL template ({w}x{h}). [editable]: a library playlist of the user's own, which songs can be added to.
 */
data class Collection(
    val id: String,
    val kind: Kind,
    val library: Boolean,
    val name: String,
    val subtitle: String,
    val artwork: String? = null,
    val editable: Boolean = false,
)

/** A song. [catalogId] is what MusicKit plays; songs without one (e.g. uploads) can't be streamed. */
data class Track(
    val name: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val catalogId: String?,
    val artwork: String? = null,
)

/** An artist in the user's library or in the Apple Music catalog. [catalogId]: the catalog artist, when known. */
data class Artist(val id: String, val library: Boolean, val name: String, val artwork: String? = null, val catalogId: String? = null)

data class SearchResults(
    val songs: List<Track>,
    val artists: List<Artist>,
    val albums: List<Collection>,
    val playlists: List<Collection>,
) {
    val isEmpty get() = songs.isEmpty() && artists.isEmpty() && albums.isEmpty() && playlists.isEmpty()
}

class ApiException(val status: Int, message: String) : IOException(message)

/** Asked for a cached answer ([AppleMusicApi.cachedOnly]) that isn't there. */
class NotCachedException : IOException("not cached")

/**
 * Apple Music API, called directly from the phone with the user's own tokens.
 *
 * With a [cache] directory every answer is kept there; [cachedOnly] then answers from those copies
 * without the network (lists show at once, and still show offline).
 */
class AppleMusicApi(
    private val credentials: Credentials,
    private val cache: File? = null,
    private val cachedOnly: Boolean = false,
) {
    private val storefront get() = credentials.storefront

    suspend fun recentlyPlayed(): List<Collection> = parseCollections(get("/v1/me/recent/played?limit=10"))

    suspend fun recentlyAdded(): List<Collection> = pages("/v1/me/library/recently-added?limit=10", maxPages = 3).flatMap(::parseCollections)

    /** Whether the user has favourited this catalog song (Apple's "love" rating, the star in Apple Music). */
    suspend fun isFavorite(songId: String): Boolean = try {
        val data = get("/v1/me/ratings/songs/$songId", useCache = false).array("data")
        (data.firstOrNull() as? JsonObject)?.obj("attributes")?.get("value")?.jsonPrimitive?.content == "1"
    } catch (e: ApiException) {
        if (e.status == 404) false else throw e
    }

    suspend fun setFavorite(songId: String, favorite: Boolean) {
        val path = "/v1/me/ratings/songs/$songId"
        if (favorite) send("PUT", path, """{"type":"rating","attributes":{"value":1}}""") else send("DELETE", path, null)
    }

    /** "For you": Apple's personal recommendations, as titled groups of albums, playlists and stations. */
    suspend fun recommendations(): List<Pair<String, List<Collection>>> =
        get("/v1/me/recommendations?limit=10").array("data").mapNotNull { group ->
            val o = group as? JsonObject ?: return@mapNotNull null
            val title = o.obj("attributes")?.obj("title")?.str("stringForDisplay") ?: return@mapNotNull null
            val items = o.obj("relationships")?.obj("contents")?.let(::parseCollections).orEmpty()
            if (items.isEmpty()) null else title to items
        }

    /** What the user has played most lately. */
    suspend fun heavyRotation(): List<Collection> = parseCollections(get("/v1/me/history/heavy-rotation?limit=10"))

    /** The user's own station, made from everything they play; null if Apple has none for them yet. */
    suspend fun personalStation(): Collection? =
        parseCollections(get("/v1/catalog/$storefront/stations?filter%5Bidentity%5D=personal")).firstOrNull()

    /** Adds catalog songs, albums or playlists ([type] "songs", "albums", "playlists") to the library. */
    suspend fun addToLibrary(type: String, catalogIds: List<String>) {
        send("POST", "/v1/me/library?ids%5B$type%5D=${catalogIds.joinToString(",")}", "")
    }

    /** Adds catalog songs to the end of one of the user's own library playlists. */
    suspend fun addToPlaylist(playlist: Collection, catalogIds: List<String>) {
        val data = catalogIds.joinToString(",") { """{"id":"$it","type":"songs"}""" }
        send("POST", "/v1/me/library/playlists/${playlist.id}/tracks", """{"data":[$data]}""")
    }

    suspend fun libraryPlaylists(): List<Collection> = pages("/v1/me/library/playlists?limit=100").flatMap(::parseCollections)

    suspend fun libraryAlbums(): List<Collection> = pages("/v1/me/library/albums?limit=100").flatMap(::parseCollections)

    /** The library's artists, A to Z, with the catalog artist's picture where Apple has one. */
    suspend fun libraryArtists(): List<Artist> =
        pages("/v1/me/library/artists?limit=100&include=catalog").flatMap(::parseArtists).sortedBy { it.name.lowercase() }

    /** An artist's albums: the ones in the library for a library artist, else all of them in the catalog. */
    suspend fun artistAlbums(artist: Artist): List<Collection> {
        val path = if (artist.library) {
            "/v1/me/library/artists/${artist.id}/albums?limit=100"
        } else {
            "/v1/catalog/$storefront/artists/${artist.id}/albums?limit=25"
        }
        return pages(path, maxPages = 8).flatMap(::parseCollections)
    }

    /** A catalog artist's most played songs. */
    suspend fun topSongs(artist: Artist): List<Track> =
        parseTracks(get("/v1/catalog/$storefront/artists/${artist.id}/view/top-songs?limit=10"))

    /**
     * The radio station Apple Music makes from a catalog song or artist ([type] "songs" or "artists"):
     * songs like it, without end. Null if Apple has none for it.
     */
    suspend fun station(type: String, catalogId: String): String? = try {
        (get("/v1/catalog/$storefront/$type/$catalogId/station").array("data").firstOrNull() as? JsonObject)?.str("id")
    } catch (e: ApiException) {
        if (e.status == 404) null else throw e
    }

    /** A library artist's catalog artist, for artists listed without it. */
    suspend fun catalogArtist(libraryId: String): String? = try {
        (get("/v1/me/library/artists/$libraryId/catalog").array("data").firstOrNull() as? JsonObject)?.str("id")
    } catch (e: ApiException) {
        if (e.status == 404) null else throw e
    }

    suspend fun tracks(collection: Collection): List<Track> {
        if (collection.kind == Kind.STATION) return emptyList() // a station has no fixed songs
        val type = if (collection.kind == Kind.ALBUM) "albums" else "playlists"
        val path = if (collection.library) {
            "/v1/me/library/$type/${collection.id}/tracks?limit=100"
        } else {
            "/v1/catalog/$storefront/$type/${collection.id}/tracks?limit=100"
        }
        return pages(path).flatMap(::parseTracks)
    }

    suspend fun search(term: String): SearchResults {
        val q = URLEncoder.encode(term, "UTF-8")
        // Both at once: results show as soon as the slower of the two answers.
        val (library, catalog) = kotlinx.coroutines.coroutineScope {
            val mine = async { get("/v1/me/library/search?term=$q&types=library-songs,library-albums,library-playlists,library-artists&limit=10") }
            val all = async { get("/v1/catalog/$storefront/search?term=$q&types=songs,albums,playlists,artists&limit=10") }
            mine.await() to all.await()
        }
        fun section(json: JsonObject, key: String) = (json.obj("results")?.obj(key)) ?: JsonObject(emptyMap())
        return SearchResults(
            songs = (parseTracks(section(library, "library-songs")) + parseTracks(section(catalog, "songs")))
                .distinctBy { it.catalogId ?: it.name },
            // Yours first; the catalog's same-named artist after it is the same person, so only once.
            artists = (parseArtists(section(library, "library-artists")) + parseArtists(section(catalog, "artists")))
                .distinctBy { it.name.lowercase() },
            albums = parseCollections(section(library, "library-albums")) + parseCollections(section(catalog, "albums")),
            playlists = parseCollections(section(library, "library-playlists")) + parseCollections(section(catalog, "playlists")),
        )
    }

    /** Follows Apple's `next` links, up to [maxPages] pages, asking each for the first page's limit. */
    private suspend fun pages(first: String, maxPages: Int = 20): List<JsonObject> {
        val limit = Regex("[?&]limit=(\\d+)").find(first)?.groupValues?.get(1)
        val out = mutableListOf<JsonObject>()
        var path: String? = first
        while (path != null && out.size < maxPages) {
            val page = get(path)
            out += page
            path = page.str("next")?.let { next ->
                if ("limit=" in next || limit == null) next else "$next${if ('?' in next) '&' else '?'}limit=$limit"
            }
        }
        return out
    }

    private suspend fun get(path: String, useCache: Boolean = true): JsonObject = withContext(Dispatchers.IO) {
        val file = cache?.takeIf { useCache }?.let { File(it, key(path)) }
        if (cachedOnly) {
            val copy = file?.takeIf { it.exists() } ?: throw NotCachedException()
            return@withContext Json.parseToJsonElement(copy.readText()) as JsonObject
        }
        val text = send("GET", path, null)
        file?.let { runCatching { it.parentFile?.mkdirs(); it.writeText(text) } }
        Json.parseToJsonElement(text) as JsonObject
    }

    /**
     * One request, tried up to three times when the network or Apple's servers hiccup (timeouts,
     * 429, 5xx). Errors that a retry can't fix (401, 404, …) come back at once.
     */
    private suspend fun send(method: String, path: String, body: String?): String {
        for (attempt in 0..2) {
            try {
                return withContext(Dispatchers.IO) { once(method, path, body) }
            } catch (e: ApiException) {
                if ((e.status != 429 && e.status < 500) || attempt == 2) throw e
            } catch (e: IOException) {
                if (attempt == 2) throw e
            }
            delay(if (attempt == 0) 700L else 2_000L)
        }
        error("unreachable")
    }

    private fun once(method: String, path: String, body: String?): String {
        val connection = URL("https://api.music.apple.com$path").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Authorization", "Bearer ${credentials.developerToken}")
            connection.setRequestProperty("Music-User-Token", credentials.musicUserToken)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                throw ApiException(
                    status,
                    when (status) {
                        401, 403 -> "Sign-in expired. Sign in again from Settings."
                        404 -> "Not found on Apple Music."
                        else -> "Apple Music didn't answer ($status)."
                    },
                )
            }
            return if (status == 204) "{}" else connection.inputStream.bufferedReader().use { it.readText() }.ifBlank { "{}" }
        } finally {
            connection.disconnect()
        }
    }

    /** A file name for a request: storefront and path, hashed. */
    private fun key(path: String): String =
        MessageDigest.getInstance("SHA-256").digest("$storefront $path".toByteArray()).joinToString("") { "%02x".format(it) }.take(32) + ".json"

    companion object {
        fun parseCollections(page: JsonObject): List<Collection> = page.array("data").mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val (kind, library) = when (o.str("type")) {
                "albums" -> Kind.ALBUM to false
                "library-albums" -> Kind.ALBUM to true
                "playlists" -> Kind.PLAYLIST to false
                "library-playlists" -> Kind.PLAYLIST to true
                "stations" -> Kind.STATION to false
                else -> return@mapNotNull null // music videos, …
            }
            val a = o.obj("attributes") ?: return@mapNotNull null
            Collection(
                id = o.str("id") ?: return@mapNotNull null,
                kind = kind,
                library = library,
                name = a.str("name").orEmpty(),
                subtitle = when (kind) {
                    Kind.STATION -> if (a["isLive"]?.jsonPrimitive?.content == "true") "Live radio" else "Station"
                    else -> a.str("artistName") ?: a.str("curatorName") ?: if (kind == Kind.PLAYLIST) "Playlist" else ""
                },
                artwork = artworkOf(a),
                editable = library && a["canEdit"]?.jsonPrimitive?.content == "true",
            )
        }

        fun parseTracks(page: JsonObject): List<Track> = page.array("data").mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val type = o.str("type")
            if (type != "songs" && type != "library-songs") return@mapNotNull null
            val a = o.obj("attributes") ?: return@mapNotNull null
            val play = a.obj("playParams")
            Track(
                name = a.str("name").orEmpty(),
                artist = a.str("artistName").orEmpty(),
                album = a.str("albumName").orEmpty(),
                durationMs = a["durationInMillis"]?.jsonPrimitive?.longOrNull ?: 0,
                catalogId = if (type == "songs") o.str("id") else play?.str("catalogId") ?: play?.str("reportingId"),
                artwork = artworkOf(a),
            )
        }

        fun parseArtists(page: JsonObject): List<Artist> = page.array("data").mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val library = when (o.str("type")) {
                "artists" -> false
                "library-artists" -> true
                else -> return@mapNotNull null
            }
            val a = o.obj("attributes") ?: return@mapNotNull null
            // A library artist has no picture of its own; the catalog artist it links to has.
            val linked = o.obj("relationships")?.obj("catalog")?.array("data")?.firstOrNull() as? JsonObject
            val catalog = linked?.obj("attributes")
            val id = o.str("id") ?: return@mapNotNull null
            Artist(
                id = id,
                library = library,
                name = a.str("name").orEmpty(),
                artwork = artworkOf(a) ?: catalog?.let(::artworkOf),
                catalogId = if (library) linked?.str("id") else id,
            )
        }

        private fun artworkOf(attributes: JsonObject): String? = attributes.obj("artwork")?.str("url")?.takeIf { it.startsWith("http") }

        /** The sign-in helper response: {"v":1,"dt":…,"mut":…,"sf":…}. */
        fun parseSignIn(text: String): Credentials? = runCatching {
            val o = Json.parseToJsonElement(text.trim()) as JsonObject
            Credentials(
                developerToken = o.str("dt")!!,
                musicUserToken = o.str("mut")!!,
                storefront = o.str("sf")!!,
            ).takeIf { it.developerToken.count { c -> c == '.' } == 2 && it.musicUserToken.isNotBlank() }
        }.getOrNull()
    }
}

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.array(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())
private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
