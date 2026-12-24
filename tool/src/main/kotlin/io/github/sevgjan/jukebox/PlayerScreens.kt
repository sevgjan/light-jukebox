package io.github.sevgjan.jukebox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextAlign
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIconConfiguration
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import io.github.sevgjan.jukebox.musickit.AppleMusicPlayer
import io.github.sevgjan.jukebox.musickit.Repeat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Base64

class NowPlayingScreen(sealedActivity: SealedLightActivity) : MusicScreen<Unit>(sealedActivity) {
    @Composable
    override fun Content() {
        val np by AppleMusicPlayer.nowPlaying.collectAsState()
        val playing by AppleMusicPlayer.isPlaying.collectAsState()
        val buffering by AppleMusicPlayer.isBuffering.collectAsState()
        val position by AppleMusicPlayer.positionMs.collectAsState()
        val (index, count) = AppleMusicPlayer.queuePosition.collectAsState().value
        val error by AppleMusicPlayer.error.collectAsState()
        Page {
            BackBar(
                if (count > 0) "$index of $count" else "Now playing",
                { goBack() },
                right = LightBarButton.LightIcon(icon = LightIcons.LIST, onClick = { navigateTo(screenFactory = ::QueueScreen) }),
            )
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 2f.gridUnitsAsDp()),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val current = np
                if (current == null) {
                    LightText(error ?: "Nothing playing.", LightTextVariant.Copy, lighten = true, align = TextAlign.Center)
                } else {
                    val art by ArtPrefs.on.collectAsState()
                    if (art && current.artworkUrl != null) {
                        Art(current.artworkUrl, current.album.ifBlank { current.title }, size = 8f, modifier = Modifier.padding(bottom = 0.8f.gridUnitsAsDp()))
                    }
                    LightText(current.title, LightTextVariant.Heading, align = TextAlign.Center, maxLines = 3)
                    LightText(current.artist, LightTextVariant.Copy, align = TextAlign.Center, maxLines = 2,
                        modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()))
                    LightText(current.album, LightTextVariant.Fine, lighten = true, align = TextAlign.Center, maxLines = 2)
                    val time = if (current.durationMs > 0) "${formatTime(position)} / ${formatTime(current.durationMs)}" else formatTime(position)
                    LightText(if (buffering && !playing) "Loading…" else time, LightTextVariant.Fine, lighten = true,
                        modifier = Modifier.padding(top = 1f.gridUnitsAsDp()))
                    error?.let { LightText(it, LightTextVariant.Fine, align = TextAlign.Center, modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp())) }
                    Toggles(current.catalogId)
                    current.catalogId?.let { Actions(it) }
                }
            }
            LightBottomBar(
                listOf(
                    LightBarButton.LightIcon(icon = LightIcons.REWIND, onClick = { AppleMusicPlayer.previous() }),
                    LightBarButton.LightIcon(icon = if (playing) LightIcons.PAUSE else LightIcons.PLAY, onClick = { AppleMusicPlayer.togglePlayPause() }),
                    LightBarButton.LightIcon(icon = LightIcons.FAST_FORWARD, onClick = { AppleMusicPlayer.next() }),
                    LightBarButton.LightIcon(icon = LightIcons.STOP, onClick = { AppleMusicPlayer.stop(); goBack() }),
                ),
            )
        }
    }

    /** Favourite, shuffle, repeat and the sleep timer, as a row of small icons that light up when on. */
    @Composable
    private fun Toggles(catalogId: String?) {
        val shuffle by AppleMusicPlayer.shuffle.collectAsState()
        val repeat by AppleMusicPlayer.repeat.collectAsState()
        val sleep by AppleMusicPlayer.sleep.collectAsState()
        val credentials by AppleMusicPlayer.credentials.collectAsState()
        val scope = rememberCoroutineScope()
        // The star: Apple's rating for this song, fetched when the song changes.
        var favorite by remember(catalogId) { mutableStateOf<Boolean?>(null) }
        var favoriteError by remember(catalogId) { mutableStateOf(false) }
        LaunchedEffect(catalogId, credentials) {
            val id = catalogId ?: return@LaunchedEffect
            val c = credentials ?: return@LaunchedEffect
            favorite = try { AppleMusicApi(c).isFavorite(id) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(sleep) {
            while (sleep != null) { now = System.currentTimeMillis(); delay(15_000) }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 1.2f.gridUnitsAsDp()),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            if (catalogId != null) {
                Toggle(
                    icon = if (favorite == true) LightIcons.STAR else LightIcons.STAR_OUTLINE,
                    on = favorite == true,
                    label = if (favoriteError) "Failed" else "Favorite",
                ) {
                    val c = credentials ?: return@Toggle
                    val want = favorite != true
                    favorite = want
                    favoriteError = false
                    scope.launch {
                        try {
                            AppleMusicApi(c).setFavorite(catalogId, want)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            favorite = !want
                            favoriteError = true
                        }
                    }
                }
            }
            Toggle(LightIcons.SHUFFLE, shuffle, if (shuffle) "Shuffle" else "In order") { AppleMusicPlayer.toggleShuffle() }
            Toggle(LightIcons.LOOP, repeat != Repeat.OFF, when (repeat) {
                Repeat.OFF -> "Repeat"
                Repeat.ALL -> "Repeat all"
                Repeat.ONE -> "Repeat one"
            }) { AppleMusicPlayer.cycleRepeat() }
            val timer = sleep
            Toggle(LightIcons.ALARM, timer != null, when {
                timer == null -> "Sleep"
                timer.minutes == 0 -> "Song end"
                else -> "${((timer.endsAt - now + 59_999) / 60_000).coerceAtLeast(1)} min"
            }) { AppleMusicPlayer.cycleSleep() }
        }
    }

    /** ADD, PLAYLIST and RADIO for the song playing, as words; what happened shows above them. */
    @Composable
    private fun Actions(catalogId: String) {
        var note by remember(catalogId) { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        LaunchedEffect(note) { if (note != null) { delay(2_500); note = null } }
        LightText(note ?: "", LightTextVariant.Fine, lighten = true, align = TextAlign.Center, maxLines = 1,
            modifier = Modifier.fillMaxWidth().padding(top = 0.8f.gridUnitsAsDp()))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            Word("ADD") { scope.launch { note = "Adding…"; note = Library.addSong(catalogId) } }
            Word("PLAYLIST") { navigateTo(screenFactory = { PlaylistPickerScreen(it, listOf(catalogId)) }) }
            Word("RADIO") { scope.launch { note = "Starting radio…"; note = Radio.song(catalogId) } }
        }
    }

    @Composable
    private fun Word(text: String, onClick: () -> Unit) {
        LightText(text, LightTextVariant.Fine, maxLines = 1,
            modifier = Modifier.lightClickable(onClick = onClick).padding(horizontal = 0.4f.gridUnitsAsDp(), vertical = 0.4f.gridUnitsAsDp()))
    }

    @Composable
    private fun Toggle(icon: LightIconConfiguration, on: Boolean, label: String, onClick: () -> Unit) {
        Column(
            modifier = Modifier.lightClickable(onClick = onClick).padding(horizontal = 0.3f.gridUnitsAsDp(), vertical = 0.3f.gridUnitsAsDp()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            LightIcon(icon = icon, size = 1.3f, modifier = Modifier.alpha(if (on) 1f else 0.4f))
            LightText(label, LightTextVariant.Fine, lighten = !on, maxLines = 1, modifier = Modifier.padding(top = 0.2f.gridUnitsAsDp()))
        }
    }
}

/** What plays next. Tap a song to jump to it; swipe right for NEXT or REMOVE. */
class QueueScreen(sealedActivity: SealedLightActivity) : MusicScreen<Unit>(sealedActivity) {
    @Composable
    override fun Content() {
        val np by AppleMusicPlayer.nowPlaying.collectAsState()
        val playing by AppleMusicPlayer.isPlaying.collectAsState()
        val upNext by AppleMusicPlayer.upNext.collectAsState()
        Page {
            BackBar("Up next", { goBack() })
            val current = np
            if (current == null) {
                Message("Nothing playing.")
            } else {
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp())) {
                    item {
                        SectionLabel(if (playing) "Playing" else "Paused")
                        ListRow(current.title, current.artist) { AppleMusicPlayer.togglePlayPause() }
                        SectionLabel(if (upNext.isEmpty()) "Nothing after this song." else "Up next")
                    }
                    items(upNext, key = { it.id }) { e ->
                        SwipeRow(
                            key = e.id,
                            title = e.title.ifBlank { "Loading…" },
                            detail = e.artist,
                            actions = listOf(
                                RowAction("NEXT") { AppleMusicPlayer.moveNext(e); "Playing next" },
                                RowAction("REMOVE") { AppleMusicPlayer.remove(e); "Removed" },
                            ),
                        ) { AppleMusicPlayer.skipTo(e) }
                    }
                    if (upNext.isNotEmpty()) item {
                        LightText(
                            "Swipe a song right to play it next or take it out.",
                            LightTextVariant.Fine, lighten = true,
                            modifier = Modifier.padding(vertical = 1f.gridUnitsAsDp()),
                        )
                    }
                }
            }
        }
    }
}

class SettingsScreen(sealedActivity: SealedLightActivity) : MusicScreen<Unit>(sealedActivity) {
    @Composable
    override fun Content() {
        val credentials by AppleMusicPlayer.credentials.collectAsState()
        val art by ArtPrefs.on.collectAsState()
        val colors by io.github.sevgjan.jukebox.musickit.ScreenColors.always.collectAsState()
        var colorsProblem by remember { mutableStateOf<String?>(null) }
        val swipe by KeyboardPrefs.swipe.collectAsState()
        val compact by KeyboardPrefs.compact.collectAsState()
        val holdToSkip by AppleMusicPlayer.holdToSkip.collectAsState()
        Page {
            BackBar("Settings", { goBack() })
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 1f.gridUnitsAsDp()),
            ) {
                SectionLabel("Look")
                ListRow("Artwork", if (art) "On: covers next to songs, albums and artists" else "Off: text only") { ArtPrefs.set(!art) }
                ListRow("Colors", if (colors) "On while Jukebox is on screen" else "Off: grayscale, like LightOS") {
                    colorsProblem = io.github.sevgjan.jukebox.musickit.ScreenColors.setAlways(!colors)
                }
                colorsProblem?.let { LightText(it, LightTextVariant.Fine, lighten = true) }
                SectionLabel("Volume keys")
                ListRow(
                    "Hold to skip",
                    if (holdToSkip) "On: hold up for the next song, down for the previous, screen on or off" else "Off: volume only",
                ) { AppleMusicPlayer.setHoldToSkip(!holdToSkip) }
                SectionLabel("Search keyboard")
                ListRow("Swipe typing", if (swipe) "On" else "Off") { KeyboardPrefs.set(KeyboardPrefs.swipe, "swipe", !swipe) }
                ListRow("Size", if (compact) "Compact" else "Normal") { KeyboardPrefs.set(KeyboardPrefs.compact, "compact", !compact) }
                credentials?.let { c ->
                    SectionLabel("Storefront")
                    LightText(c.storefront.uppercase(), LightTextVariant.Copy)
                    SectionLabel("Developer token valid until")
                    LightText(expiry(c.developerToken) ?: "Unknown", LightTextVariant.Copy)
                    LightText(
                        "The tool renews this by itself. Your own sign-in lasts about six months; then sign in again here.",
                        LightTextVariant.Fine, lighten = true, modifier = Modifier.padding(top = 0.3f.gridUnitsAsDp()),
                    )
                }
                Spacer(modifier = Modifier.height(1f.gridUnitsAsDp()))
                ListRow("Quit Jukebox", "Stop playback and close it completely") { AppleMusicPlayer.quit() }
            }
            LightBottomBar(
                listOf(
                    LightBarButton.Text(text = "SIGN IN AGAIN", onClick = { navigateTo(screenFactory = ::SignInScreen) }),
                    LightBarButton.Text(text = "SIGN OUT", onClick = { AppleMusicPlayer.signOut(); goBack() }),
                ),
            )
        }
    }

    /** The developer token's `exp`, as a date. The music user token lasts about as long. */
    private fun expiry(jwt: String): String? = runCatching {
        val payload = String(Base64.getUrlDecoder().decode(jwt.split('.')[1]))
        val exp = Regex("\"exp\":(\\d+)").find(payload)!!.groupValues[1].toLong()
        java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(exp * 1000))
    }.getOrNull()
}
