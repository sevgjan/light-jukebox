package io.github.sevgjan.jukebox

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import io.github.sevgjan.jukebox.musickit.AppleMusicPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Search, with LightsApp's keyboard right under the results: they come as you type (a moment after
 * the last key), the magnifier (Return) puts the keyboard away to see them all, and so does scrolling.
 * Empty, it lists your last searches. Songs play where they are and swipe right for NEXT / LAST (left for RADIO), like
 * everywhere else; artists, albums and playlists open, and back comes here with the search as it was.
 */
class SearchScreen(sealedActivity: SealedLightActivity) : MusicScreen<Unit>(sealedActivity) {
    // On the screen itself, not in the composition: they're still here coming back from an album.
    private val query = TextFieldState()
    private val keyboardOpen = MutableStateFlow(true)
    private val results = MutableStateFlow<Load<SearchResults>?>(null)
    private val searched = MutableStateFlow("")
    private val busy = MutableStateFlow(false)
    private var job: Job? = null

    @Composable
    override fun Content() {
        val open by keyboardOpen.collectAsState()
        val shown by results.collectAsState()
        val working by busy.collectAsState()
        val recent by Searches.list.collectAsState()
        val scope = rememberCoroutineScope()
        val keyboard = rememberTypingKeyboard(query) { submit(scope) }
        val list = rememberLazyListState()

        // As you type, a moment after the last key.
        LaunchedEffect(Unit) {
            snapshotFlow { query.text.toString().trim() }.collect { q -> search(scope, q, wait = 450) }
        }
        // Scrolling the results: you're reading, not typing.
        LaunchedEffect(list) {
            snapshotFlow { list.isScrollInProgress }.collect { if (it) keyboardOpen.value = false }
        }

        Page {
            BackBar("Search", { goBack() })
            Field(
                query, open,
                Modifier.fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp()).padding(bottom = 0.4f.gridUnitsAsDp()),
                hint = "Artists, songs, albums",
                onOpen = { keyboardOpen.value = true },
            )
            val q = query.text.toString().trim()
            LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp())) {
                val r = shown
                when {
                    q.isEmpty() -> {
                        if (recent.isEmpty()) {
                            item { Note("Type an artist, a song, an album or a playlist.") }
                        } else {
                            item { SectionLabel("Recent searches") }
                            items(recent, key = { "q:$it" }) { past -> ListRow(past) { searchFor(scope, past) } }
                            item {
                                LightText(
                                    "CLEAR", LightTextVariant.Fine, lighten = true,
                                    modifier = Modifier.lightClickable { Searches.clear() }.padding(vertical = 0.6f.gridUnitsAsDp()),
                                )
                            }
                        }
                    }
                    q.length < 2 -> Unit
                    r == null || r is Load.Loading -> item { Note("Searching…") }
                    r is Load.Failed -> item { Note(r.message) }
                    r is Load.Done -> {
                        // New letters typed: the last results stay until the new ones come.
                        if (working) item { Note("Searching…") }
                        results(r.value, scope)
                    }
                }
            }
            if (open) Column(modifier = Modifier.background(LightThemeTokens.colors.background)) {
                KeyboardPanel(keyboard) { keyboardOpen.value = false }
            }
        }
    }

    private fun androidx.compose.foundation.lazy.LazyListScope.results(r: SearchResults, scope: CoroutineScope) {
        if (r.isEmpty) {
            val term = searched.value
            item { Note("Nothing found for \"$term\".") }
            return
        }
        if (r.songs.isNotEmpty()) item { SectionLabel("Songs") }
        items(r.songs, key = { "s:" + (it.catalogId ?: it.name) }) { t ->
            val nowPlaying by AppleMusicPlayer.nowPlaying.collectAsState()
            val loading by AppleMusicPlayer.loading.collectAsState()
            val current = loading == null && nowPlaying?.isTrack(t) == true
            val detail = when {
                loading != null && loading == t.catalogId -> "Loading… · ${t.artist}"
                current -> "Playing · ${t.artist}"
                else -> t.artist
            }
            SongRow(t, detail) {
                keyboardOpen.value = false
                Searches.add(searched.value)
                if (current) AppleMusicPlayer.togglePlayPause() else AppleMusicPlayer.playSongs(listOfNotNull(t.catalogId))
            }
        }
        if (r.artists.isNotEmpty()) item { SectionLabel("Artists") }
        items(r.artists, key = { "a:${it.library}:${it.id}" }) { a ->
            ArtistRow(a, if (a.library) "In your library" else null) {
                opened()
                navigateTo(screenFactory = { ArtistScreen(it, a) })
            }
        }
        if (r.albums.isNotEmpty()) item { SectionLabel("Albums") }
        items(r.albums, key = { "c:${it.kind}:${it.id}" }) { c -> CollectionRow(c, label(c)) { open(c) } }
        if (r.playlists.isNotEmpty()) item { SectionLabel("Playlists") }
        items(r.playlists, key = { "c:${it.kind}:${it.id}" }) { c -> CollectionRow(c, label(c)) { open(c) } }
    }

    private fun label(c: Collection) = if (c.library) "${c.subtitle} · in your library".trimStart(' ', '·') else c.subtitle

    private fun open(c: Collection) {
        opened()
        navigateTo(screenFactory = { TracksScreen(it, c) })
    }

    /** Something from the results was picked: the search was worth keeping, and the keyboard can go. */
    private fun opened() {
        keyboardOpen.value = false
        Searches.add(searched.value)
    }

    /** The magnifier: search now (no waiting), and put the keyboard away to see the results. */
    private fun submit(scope: CoroutineScope) {
        val q = query.text.toString().trim()
        keyboardOpen.value = false
        if (q.isEmpty()) return
        Searches.add(q)
        search(scope, q, wait = 0, again = results.value is Load.Failed)
    }

    /** A past search: into the field and searched straight away. */
    private fun searchFor(scope: CoroutineScope, q: String) {
        query.edit {
            replace(0, length, q)
            selection = TextRange(q.length)
        }
        keyboardOpen.value = false
        Searches.add(q)
        search(scope, q, wait = 0)
    }

    private fun search(scope: CoroutineScope, q: String, wait: Long, again: Boolean = false) {
        if (q.length < 2) {
            job?.cancel()
            busy.value = false
            if (q.isEmpty()) { results.value = null; searched.value = "" }
            return
        }
        // Already showing (or fetching) this one.
        if (!again && q == searched.value && results.value !is Load.Failed) return
        if (!again && q == pending && job?.isActive == true) return
        job?.cancel()
        pending = q
        job = scope.launch {
            delay(wait)
            val credentials = AppleMusicPlayer.credentials.value ?: run { results.value = Load.Failed("Not signed in."); return@launch }
            // The last results stay up while the new ones come.
            if (results.value !is Load.Done) results.value = Load.Loading
            busy.value = true
            val r: Load<SearchResults> = try {
                Load.Done(AppleMusicApi(credentials).search(q))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                Load.Failed(e.message ?: "Something went wrong.")
            } catch (e: Exception) {
                Load.Failed("No connection. Check Wi-Fi or data.")
            } finally {
                busy.value = false
            }
            searched.value = q
            results.value = r
        }
    }

    private var pending = ""
}
