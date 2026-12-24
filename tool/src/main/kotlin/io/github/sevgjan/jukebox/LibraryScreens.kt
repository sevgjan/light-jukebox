package io.github.sevgjan.jukebox

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import io.github.sevgjan.jukebox.musickit.AppleMusicPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun BackBar(title: String, onBack: () -> Unit, right: LightBarButton? = null) {
    LightTopBar(
        leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = onBack),
        center = LightTopBarCenter.Text(title),
        rightButton = right,
        modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
    )
}

/** An artist: their top songs (catalog artists) and albums. Tapping an album opens its songs. */
class ArtistScreen(sealedActivity: SealedLightActivity, private val artist: Artist) : MusicScreen<Unit>(sealedActivity) {
    @Composable
    override fun Content() {
        val albums = rememberLoad("albums:${artist.library}:${artist.id}") { it.artistAlbums(artist) }
        // Only catalog artist pages on Apple Music have a top songs chart.
        val top = if (artist.library) null else rememberLoad("top:${artist.id}") { it.topSongs(artist) }
        val nowPlaying by AppleMusicPlayer.nowPlaying.collectAsState()
        val loading by AppleMusicPlayer.loading.collectAsState()
        Page {
            BackBar(artist.name, { goBack() })
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp())) {
                val songs = (top as? Load.Done)?.value.orEmpty().filter { it.catalogId != null }
                if (songs.isNotEmpty()) {
                    item { SectionLabel("Top songs") }
                    items(songs, key = { "s:" + it.catalogId }) { t ->
                        val current = loading == null && nowPlaying?.isTrack(t) == true
                        val detail = when {
                            loading != null && loading == t.catalogId -> "Loading…"
                            current -> "Playing · ${t.album}"
                            else -> t.album
                        }
                        SongRow(t, detail) {
                            if (current) AppleMusicPlayer.togglePlayPause()
                            else AppleMusicPlayer.playSongs(songs.mapNotNull { it.catalogId }, songs.indexOf(t))
                        }
                    }
                }
                item { SectionLabel("Albums") }
                collections(albums, empty = "No albums.") { c -> CollectionRow(c, c.subtitle.takeIf { it != artist.name }.orEmpty()) {
                    navigateTo(screenFactory = { TracksScreen(it, c) })
                } }
            }
            MiniPlayer { navigateTo(screenFactory = ::NowPlayingScreen) }
        }
    }
}

/** An album's or playlist's songs. Tapping one plays from there; the bar controls playback. */
class TracksScreen(sealedActivity: SealedLightActivity, private val collection: Collection) :
    MusicScreen<Unit>(sealedActivity) {
    @Composable
    override fun Content() {
        val load = rememberLoad(collection) { it.tracks(collection) }
        val nowPlaying by AppleMusicPlayer.nowPlaying.collectAsState()
        val playing by AppleMusicPlayer.isPlaying.collectAsState()
        val loading by AppleMusicPlayer.loading.collectAsState()
        Page {
            BackBar(collection.name, { goBack() })
            when (load) {
                Load.Loading -> Message("Loading…")
                is Load.Failed -> Message(load.message)
                is Load.Done -> {
                    val tracks = load.value
                    val playable = tracks.filter { it.catalogId != null }
                    if (playable.isEmpty()) {
                        Message("Nothing here can be streamed.")
                    } else {
                        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp())) {
                            itemsIndexed(tracks) { _, t ->
                                val current = loading == null && nowPlaying?.isTrack(t) == true
                                val detail = when {
                                    loading != null && loading == t.catalogId -> "Loading…"
                                    current -> if (playing) "Playing" else "Paused"
                                    collection.kind == Kind.ALBUM -> formatTime(t.durationMs)
                                    else -> t.artist
                                }
                                SongRow(t, detail, art = collection.kind == Kind.PLAYLIST) {
                                    if (current) AppleMusicPlayer.togglePlayPause() else play(playable, playable.indexOf(t))
                                }
                            }
                        }
                        LightBottomBar(
                            listOf(
                                LightBarButton.LightIcon(icon = LightIcons.SHUFFLE, onClick = { play(playable, 0, shuffle = true) }),
                                LightBarButton.LightIcon(
                                    icon = if (playing) LightIcons.PAUSE else LightIcons.PLAY,
                                    onClick = { if (nowPlaying != null) AppleMusicPlayer.togglePlayPause() else play(playable, 0) },
                                ),
                                LightBarButton.LightIcon(icon = LightIcons.FAST_FORWARD, onClick = { AppleMusicPlayer.next() }),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun play(tracks: List<Track>, start: Int, shuffle: Boolean = false) {
        AppleMusicPlayer.playSongs(tracks.mapNotNull { it.catalogId }, start, shuffle)
    }
}

/** Whether the player is on this song: same catalog ID, or (library copies can differ) same name and artist. */
fun io.github.sevgjan.jukebox.musickit.NowPlaying.isTrack(t: Track): Boolean =
    (catalogId != null && catalogId == t.catalogId) || (title == t.name && artist == t.artist)

/** PLAYLIST: the user's own playlists; tapping one adds the songs to its end and goes back. */
class PlaylistPickerScreen(sealedActivity: SealedLightActivity, private val catalogIds: List<String>) : MusicScreen<Unit>(sealedActivity) {
    @Composable
    override fun Content() {
        val load = rememberLoad("playlists-editable") { api -> api.libraryPlaylists().filter { it.editable } }
        var status by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        Page {
            BackBar("Add to playlist", { goBack() })
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp())) {
                status?.let { item { Note(it) } }
                collections(load, empty = "None of your playlists can take songs. Make one in Apple Music first.") { p ->
                    ListRow(p.name, leading = rowArt(p.artwork, p.name)) {
                        if (status == "Adding…") return@ListRow
                        status = "Adding…"
                        scope.launch {
                            val result = Library.addToPlaylist(p, catalogIds)
                            status = result
                            if (result.startsWith("Added")) { delay(900); goBack() }
                        }
                    }
                }
            }
        }
    }
}
