package io.github.sevgjan.jukebox

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import io.github.sevgjan.jukebox.musickit.AppleMusicPlayer
import kotlinx.coroutines.launch

/** The home screen's lists, picked with the words under the title. */
enum class Tab(val label: String) {
    FOR_YOU("FOR YOU"),
    PLAYLISTS("PLAYLISTS"),
    ALBUMS("ALBUMS"),
    ARTISTS("ARTISTS"),
}

/**
 * Home: FOR YOU, PLAYLISTS, ALBUMS and ARTISTS under the title switch the list in place (the last one
 * picked comes back next time), and while something is loaded the song and its controls stay at the
 * bottom. Search is top right, settings top left.
 */
@InitialScreen
class HomeScreen(sealedActivity: SealedLightActivity) : MusicScreen<Unit>(sealedActivity) {

    @Composable
    override fun Content() {
        val credentials by AppleMusicPlayer.credentials.collectAsState()
        // Gets Apple's player ready while you pick a song, and brings back a session cut short.
        LaunchedEffect(credentials) {
            AppleMusicPlayer.warmUp()
            // The developer token comes from the sign-in helper; a new one before this one runs out.
            SignInService.refreshDeveloperToken()
        }
        Page {
            LightTopBar(
                leftButton = credentials?.let {
                    LightBarButton.LightIcon(icon = LightIcons.SETTINGS, onClick = { navigateTo(screenFactory = ::SettingsScreen) })
                },
                center = LightTopBarCenter.Text("Jukebox"),
                rightButton = credentials?.let {
                    LightBarButton.LightIcon(icon = LightIcons.SEARCH, onClick = { navigateTo(screenFactory = ::SearchScreen) })
                },
            )
            if (credentials == null) SignedOut() else Library()
        }
    }

    @Composable
    private fun ColumnScope.SignedOut() {
        SignInOptions(this@HomeScreen)
    }

    @Composable
    private fun ColumnScope.Library() {
        var tab by remember { mutableStateOf(savedTab()) }
        val list = rememberLazyListState()
        val scope = rememberCoroutineScope()
        Tabs(tab) { picked ->
            // The tab you're on again: back to the top of its list.
            if (picked == tab) scope.launch { list.animateScrollToItem(0) } else {
                tab = picked
                AppleMusicPlayer.setText("home_tab", picked.name)
                scope.launch { list.scrollToItem(0) }
            }
        }
        TabContent(tab, list)
        MiniPlayer { navigateTo(screenFactory = ::NowPlayingScreen) }
    }

    @Composable
    private fun ColumnScope.TabContent(tab: Tab, list: LazyListState) {
        when (tab) {
            Tab.FOR_YOU -> {
                // What you played and added lately first, then what Apple picks for you.
                val played = rememberLoad("played") { it.recentlyPlayed() }
                val station = rememberLoad("personal-station") { it.personalStation() }
                val rotation = rememberLoad("heavy-rotation") { it.heavyRotation() }
                val added = rememberLoad("added") { it.recentlyAdded() }
                val picks = rememberLoad("recommendations") { it.recommendations() }
                TabList(list) {
                    item { SectionLabel("Played") }
                    collections(played) { c -> CollectionRow(c, kindAndSubtitle(c)) { openCollection(c) } }
                    (station as? Load.Done)?.value?.let { s ->
                        item { SectionLabel("Your station") }
                        item { CollectionRow(s, "Music picked from what you play") { } }
                    }
                    (rotation as? Load.Done)?.value?.takeIf { it.isNotEmpty() }?.let { rows ->
                        item { SectionLabel("On repeat") }
                        items(rows) { c -> CollectionRow(c, kindAndSubtitle(c)) { openCollection(c) } }
                    }
                    item { SectionLabel("Added") }
                    collections(added) { c -> CollectionRow(c, kindAndSubtitle(c)) { openCollection(c) } }
                    (picks as? Load.Done)?.value?.forEach { (title, rows) ->
                        item { SectionLabel(title) }
                        items(rows) { c -> CollectionRow(c, kindAndSubtitle(c)) { openCollection(c) } }
                    }
                }
            }
            Tab.PLAYLISTS -> {
                val load = rememberLoad(Tab.PLAYLISTS) { it.libraryPlaylists() }
                TabList(list) { collections(load, empty = "No playlists in your library yet.") { c -> CollectionRow(c) { openCollection(c) } } }
            }
            Tab.ALBUMS -> {
                val load = rememberLoad(Tab.ALBUMS) { it.libraryAlbums() }
                TabList(list) { collections(load, empty = "No albums in your library yet.") { c -> CollectionRow(c) { openCollection(c) } } }
            }
            Tab.ARTISTS -> {
                val load = rememberLoad(Tab.ARTISTS) { it.libraryArtists() }
                TabList(list) {
                    collections(load, empty = "No artists in your library yet.") { a ->
                        ArtistRow(a) { navigateTo(screenFactory = { ArtistScreen(it, a) }) }
                    }
                }
            }
        }
    }

    @Composable
    private fun ColumnScope.TabList(list: LazyListState, content: LazyListScope.() -> Unit) {
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp())) {
            content()
            item { Spacer(Modifier.height(0.6f.gridUnitsAsDp())) }
        }
    }

    private fun savedTab(): Tab = runCatching { Tab.valueOf(AppleMusicPlayer.text("home_tab") ?: "") }.getOrDefault(Tab.FOR_YOU)

    private fun openCollection(collection: Collection) {
        navigateTo(screenFactory = { TracksScreen(it, collection) })
    }
}

/** A loaded list's rows, or a note while it loads, when it failed or when there's nothing. */
fun <T> LazyListScope.collections(load: Load<List<T>>, empty: String = "Nothing yet.", row: @Composable (T) -> Unit) {
    when (load) {
        Load.Loading -> item { Note("Loading…") }
        is Load.Failed -> item { Note(load.message) }
        is Load.Done -> if (load.value.isEmpty()) item { Note(empty) } else items(load.value) { row(it) }
    }
}

/** "Album · Artist" or "Playlist · Curator", for lists mixing the two. */
fun kindAndSubtitle(c: Collection): String =
    listOf(
        when (c.kind) {
            Kind.ALBUM -> "Album"
            Kind.PLAYLIST -> "Playlist"
            Kind.STATION -> "Station"
        },
        c.subtitle,
    ).filter { it.isNotBlank() }.distinct().joinToString(" · ")

/** The words under the title: the picked one bright and underlined, the others dim. */
@Composable
fun Tabs(selected: Tab, onSelect: (Tab) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp()),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        for (t in Tab.entries) {
            LightText(
                text = t.label,
                variant = LightTextVariant.Fine,
                lighten = t != selected,
                underline = t == selected,
                maxLines = 1,
                modifier = Modifier.lightClickable { onSelect(t) }.padding(vertical = 0.4f.gridUnitsAsDp()),
            )
        }
    }
}

/**
 * While something is loaded: the song and artist on one line (a tap opens now playing) over
 * previous, play/pause, next and stop. Nothing when the player is stopped.
 */
@Composable
fun MiniPlayer(onOpen: () -> Unit) {
    val np by AppleMusicPlayer.nowPlaying.collectAsState()
    val current = np ?: return
    val playing by AppleMusicPlayer.isPlaying.collectAsState()
    val loading by AppleMusicPlayer.loading.collectAsState()
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(LightThemeTokens.colors.content.copy(alpha = 0.15f)))
    LightText(
        text = if (loading != null) "Loading…" else listOf(current.title, current.artist).filter { it.isNotBlank() }.joinToString("  ·  "),
        variant = LightTextVariant.Fine,
        align = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().lightClickable(onClick = onOpen)
            .padding(horizontal = 1f.gridUnitsAsDp()).padding(top = 0.5f.gridUnitsAsDp()),
    )
    LightBottomBar(
        listOf(
            LightBarButton.LightIcon(icon = LightIcons.REWIND, onClick = { AppleMusicPlayer.previous() }),
            LightBarButton.LightIcon(icon = if (playing) LightIcons.PAUSE else LightIcons.PLAY, onClick = { AppleMusicPlayer.togglePlayPause() }),
            LightBarButton.LightIcon(icon = LightIcons.FAST_FORWARD, onClick = { AppleMusicPlayer.next() }),
            LightBarButton.LightIcon(icon = LightIcons.STOP, onClick = { AppleMusicPlayer.stop() }),
        ),
    )
}
