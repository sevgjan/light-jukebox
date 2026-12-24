package io.github.sevgjan.jukebox

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import io.github.sevgjan.jukebox.musickit.Artwork
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import io.github.sevgjan.jukebox.musickit.AppleMusicPlayer
import io.github.sevgjan.jukebox.musickit.Insert
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Every screen of the tool: the volume keys set the music volume (LightOS would change the ringer
 * instead), held keys repeating. They're kept from LightOS on the way up too.
 */
abstract class MusicScreen<T>(sealedActivity: com.thelightphone.sdk.SealedLightActivity) :
    com.thelightphone.sdk.SimpleLightScreen<T>(sealedActivity) {
    override fun willShow() { top = this }

    companion object {
        /** The screen on show, for list rows that open a screen of their own (PLAYLIST). */
        @Volatile var top: MusicScreen<*>? = null
            private set
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean = when (keyCode) {
        android.view.KeyEvent.KEYCODE_VOLUME_UP -> { AppleMusicPlayer.volumeKeyDown(up = true); true }
        android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> { AppleMusicPlayer.volumeKeyDown(up = false); true }
        else -> false
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        val volume = keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN
        if (volume) AppleMusicPlayer.volumeKeyUp()
        return volume
    }
}

/** Themed full-screen column used by every screen, with the volume bar over it for a moment after a volume key. */
@Composable
fun Page(content: @Composable ColumnScope.() -> Unit) {
    val themeColors by LightThemeController.colors.collectAsState()
    val volume by AppleMusicPlayer.volume.collectAsState()
    LightTheme(colors = themeColors) {
        Box(modifier = Modifier.fillMaxSize().background(LightThemeTokens.colors.background)) {
            Column(modifier = Modifier.fillMaxSize(), content = content)
            volume?.let { (level, max) -> VolumeBar(level, max, Modifier.align(Alignment.Center)) }
        }
    }
}

/** "Volume" and a bar, in a box over the middle of the screen. */
@Composable
private fun VolumeBar(level: Int, max: Int, modifier: Modifier) {
    val colors = LightThemeTokens.colors
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 3f.gridUnitsAsDp())
            .background(colors.background).border(1.dp, colors.content.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
            .padding(horizontal = 1.5f.gridUnitsAsDp(), vertical = 1f.gridUnitsAsDp()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        LightText(if (level == 0) "Muted" else "Volume $level of $max", LightTextVariant.Fine)
        Box(modifier = Modifier.padding(top = 0.6f.gridUnitsAsDp()).fillMaxWidth()) {
            com.thelightphone.sdk.ui.LightProgressBar(colors, if (max > 0) level.toFloat() / max else 0f)
        }
    }
}

/** A two-line list row: [title] above a lighter [detail], with [leading] (a cover) on the left. */
@Composable
fun ListRow(
    title: String,
    detail: String? = null,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 0.4f.gridUnitsAsDp()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        Column(modifier = Modifier.weight(1f)) {
            LightText(text = title, variant = LightTextVariant.Copy, lighten = !enabled, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrEmpty()) {
                LightText(text = detail, variant = LightTextVariant.Fine, lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A small line of dim text in a list: loading, nothing found, a hint. */
@Composable
fun Note(text: String) {
    LightText(text, LightTextVariant.Fine, lighten = true, modifier = Modifier.padding(vertical = 0.4f.gridUnitsAsDp()))
}

/** Whether lists show cover pictures (Settings › Artwork). Off by default: text only, like LightOS. */
object ArtPrefs {
    val on = MutableStateFlow(AppleMusicPlayer.flag("artwork", false))

    fun set(value: Boolean) {
        on.value = value
        AppleMusicPlayer.setFlag("artwork", value)
    }
}

/**
 * A cover as a rounded square (LightsApp's chat pictures), [size] grid units across, or the first letter
 * of [name] on grey while there's none (no artwork, still loading, offline).
 */
@Composable
fun Art(url: String?, name: String, size: Float = 2.2f, modifier: Modifier = Modifier.padding(end = 0.6f.gridUnitsAsDp())) {
    val px = if (size > 4f) 600 else 120
    var bitmap by remember(url) { mutableStateOf(url?.let { Artwork.cached(it, px) }) }
    LaunchedEffect(url) { if (url != null && bitmap == null) bitmap = Artwork.load(url, px) }
    val image = remember(bitmap) { bitmap?.asImageBitmap() }
    val box = modifier.size(size.gridUnitsAsDp()).clip(RoundedCornerShape(30))
    if (image != null) {
        Image(bitmap = image, contentDescription = null, contentScale = ContentScale.Crop, modifier = box)
    } else {
        Box(modifier = box.background(LightThemeTokens.colors.content.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
            LightText(
                text = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "",
                variant = if (size > 4f) LightTextVariant.Heading else LightTextVariant.Fine,
            )
        }
    }
}

/** [Art] for a row when the setting is on, else nothing. */
@Composable
fun rowArt(url: String?, name: String): (@Composable () -> Unit)? {
    val on by ArtPrefs.on.collectAsState()
    return if (on) ({ Art(url, name) }) else null
}

@Composable
fun SectionLabel(text: String) {
    LightText(
        text = text,
        variant = LightTextVariant.Fine,
        lighten = true,
        modifier = Modifier.padding(top = 0.8f.gridUnitsAsDp(), bottom = 0.2f.gridUnitsAsDp()),
    )
}

/** Centred message filling the rest of the screen. */
@Composable
fun ColumnScope.Message(text: String) {
    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
        LightText(
            text = text,
            variant = LightTextVariant.Copy,
            lighten = true,
            align = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 2f.gridUnitsAsDp()),
        )
    }
}

sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Done<T>(val value: T) : Load<T>
    data class Failed(val message: String) : Load<Nothing>
}

/**
 * Runs [block] with the signed-in API once per [key]; Failed if signed out or on error.
 *
 * With [cached], the last answer shows straight away (from the API cache), then the fresh one
 * replaces it; if the network fails, the cached one stays instead of an error.
 */
@Composable
fun <T> rememberLoad(key: Any?, cached: Boolean = true, block: suspend (AppleMusicApi) -> T): Load<T> {
    val credentials by AppleMusicPlayer.credentials.collectAsState()
    var state by remember(key, credentials) { mutableStateOf<Load<T>>(Load.Loading) }
    LaunchedEffect(key, credentials) {
        val signedIn = credentials ?: run { state = Load.Failed("Not signed in."); return@LaunchedEffect }
        val cache = if (cached) AppleMusicPlayer.cacheDir else null
        if (cache != null) {
            try {
                state = Load.Done(block(AppleMusicApi(signedIn, cache, cachedOnly = true)))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Nothing cached yet (or an old copy that no longer parses): wait for the network.
            }
        }
        val fresh: Load<T> = try {
            Load.Done(block(AppleMusicApi(signedIn, cache)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            Load.Failed(e.message ?: "Something went wrong.")
        } catch (e: Exception) {
            Load.Failed("No connection. Check Wi-Fi or data.")
        }
        // A failed refresh keeps what's on screen, except a sign-in problem, which needs seeing.
        if (fresh is Load.Done || state !is Load.Done || (fresh as? Load.Failed)?.message?.startsWith("Sign-in") == true) state = fresh
    }
    return state
}

/**
 * A button that swiping a row uncovers. [run] returns a few words for the row to show for a moment;
 * [busy] shows while it runs.
 */
class RowAction(val label: String, val busy: String = "Adding…", val run: suspend () -> String?)

/** The row whose buttons are showing, so opening another one closes it. */
private val openRow = kotlinx.coroutines.flow.MutableStateFlow<Any?>(null)

/**
 * A list row ([title] above [detail]) that slides right to uncover [actions] as grey buttons on its
 * left, like LightsApp's chat list, and left to uncover [endActions] on its right. Nothing happens
 * until a button is tapped; tapping the row (or opening another) slides it back. A tap on a closed
 * row is [onClick]. Vertical drags stay with the list.
 */
@Composable
fun SwipeRow(
    key: Any,
    title: String,
    detail: String?,
    actions: List<RowAction>,
    endActions: List<RowAction> = emptyList(),
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val slide = remember(key) { Animatable(0f) }
    var width by remember { mutableStateOf(0f) }
    var endWidth by remember { mutableStateOf(0f) }
    var note by remember(key) { mutableStateOf<String?>(null) }
    val open by openRow.collectAsState()
    LaunchedEffect(note) { if (note != null) { delay(NOTE_MS); note = null } }
    LaunchedEffect(open) { if (open != key && slide.value != 0f) slide.animateTo(0f) }
    fun close() {
        if (openRow.value == key) openRow.value = null
        scope.launch { slide.animateTo(0f) }
    }
    @Composable
    fun Buttons(list: List<RowAction>, measure: (Float) -> Unit) {
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.fillMaxHeight().onSizeChanged { measure(it.width.toFloat()) },
        ) {
            list.forEachIndexed { i, action ->
                Box(
                    modifier = Modifier.fillMaxHeight()
                        .background(LightThemeTokens.colors.content.copy(alpha = if (i % 2 == 0) 0.16f else 0.10f))
                        .lightClickable(onClick = {
                            close()
                            scope.launch { note = action.busy.ifEmpty { null }; note = action.run() }
                        })
                        .padding(horizontal = 0.6f.gridUnitsAsDp()),
                    contentAlignment = Alignment.Center,
                ) { LightText(text = action.label, variant = LightTextVariant.Fine) }
            }
        }
    }
    Box(modifier = Modifier.fillMaxWidth()) {
        // Behind the row, as tall as it: [actions] on the left, [endActions] on the right.
        androidx.compose.foundation.layout.Row(modifier = Modifier.matchParentSize()) {
            // Only the side being uncovered, so the other side's buttons never show through.
            if (slide.value >= 0f) Buttons(actions) { width = it }
            Spacer(Modifier.weight(1f))
            if (slide.value <= 0f) Buttons(endActions) { endWidth = it }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(slide.value.roundToInt(), 0) }
                .background(LightThemeTokens.colors.background)
                .then(if (!enabled) Modifier else Modifier.pointerInput(key) {
                    val slop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var dx = 0f
                        var dy = 0f
                        var claimed = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val delta = change.positionChange()
                            if (!claimed) {
                                if (change.isConsumed) return@awaitEachGesture // the list is scrolling
                                dx += delta.x
                                dy += delta.y
                                if (abs(dy) > slop) return@awaitEachGesture
                                // Right for [actions], left for [endActions], or either way to close an open row.
                                val useful = if (dx > 0f) actions.isNotEmpty() || slide.value < 0f
                                    else endActions.isNotEmpty() || slide.value > 0f
                                if (abs(dx) > slop && abs(dx) > 2f * abs(dy) && useful) claimed = true else continue
                            }
                            change.consume()
                            val to = (slide.value + delta.x).coerceIn(if (endActions.isEmpty()) 0f else -endWidth, if (actions.isEmpty()) 0f else width)
                            scope.launch { slide.snapTo(to) }
                        }
                        if (!claimed) return@awaitEachGesture
                        scope.launch {
                            val target = when {
                                slide.value > 0f && slide.value > width / 2 -> width
                                slide.value < 0f && -slide.value > endWidth / 2 -> -endWidth
                                else -> 0f
                            }
                            if (target != 0f) openRow.value = key else if (openRow.value == key) openRow.value = null
                            slide.animateTo(target)
                        }
                    }
                }),
        ) {
            ListRow(title, note ?: detail, enabled = enabled, leading = leading) {
                if (slide.value != 0f) close() else onClick()
            }
        }
    }
}

private const val NOTE_MS = 2_500L

/** Play next / play last from any list, for songs and for whole albums and playlists. */
object Queueing {
    // Outlives the screen: an album's songs may still be loading when you go back.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun songs(catalogIds: List<String>, where: Insert): String =
        if (AppleMusicPlayer.enqueue(catalogIds, where)) "Playing" else done(where)

    suspend fun collection(collection: Collection, where: Insert): String {
        val credentials = AppleMusicPlayer.credentials.value ?: return "Not signed in"
        return scope.async {
            try {
                val ids = AppleMusicApi(credentials, AppleMusicPlayer.cacheDir).tracks(collection).mapNotNull { it.catalogId }
                if (ids.isEmpty()) "Nothing here can be streamed" else songs(ids, where)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                (e as? ApiException)?.message ?: "Couldn't add: no connection"
            }
        }.await()
    }

    private fun done(where: Insert) = if (where == Insert.NEXT) "Playing next" else "Playing last"
}

/** RADIO: an Apple Music station from a song or an artist, songs like it without end. */
object Radio {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private suspend fun start(find: suspend (AppleMusicApi) -> String?): String {
        val credentials = AppleMusicPlayer.credentials.value ?: return "Not signed in"
        return scope.async {
            try {
                val station = find(AppleMusicApi(credentials, AppleMusicPlayer.cacheDir))
                if (station == null) "No radio for this" else { AppleMusicPlayer.playStation(station); "Playing radio" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                (e as? ApiException)?.message ?: "No connection"
            }
        }.await()
    }

    suspend fun song(catalogId: String) = start { it.station("songs", catalogId) }

    suspend fun artist(artist: Artist) = start { api ->
        val id = artist.catalogId ?: if (artist.library) api.catalogArtist(artist.id) else artist.id
        id?.let { api.station("artists", it) }
    }

    /** An album or playlist has no station of its own: its first song's. */
    suspend fun collection(collection: Collection) = start { api ->
        api.tracks(collection).firstNotNullOfOrNull { it.catalogId }?.let { api.station("songs", it) }
    }

    fun action(run: suspend () -> String) = RowAction("RADIO", busy = "Starting radio…") { run() }
}

/** ADD (to the library) and PLAYLIST (to one of the user's playlists). */
object Library {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private suspend fun call(done: String, block: suspend (AppleMusicApi) -> Unit): String {
        val credentials = AppleMusicPlayer.credentials.value ?: return "Not signed in"
        return scope.async {
            try {
                block(AppleMusicApi(credentials))
                done
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                (e as? ApiException)?.message ?: "Couldn't add: no connection"
            }
        }.await()
    }

    suspend fun addSong(catalogId: String) = call("Added to your library") { it.addToLibrary("songs", listOf(catalogId)) }

    suspend fun addCollection(c: Collection) =
        call("Added to your library") { it.addToLibrary(if (c.kind == Kind.ALBUM) "albums" else "playlists", listOf(c.id)) }

    suspend fun addToPlaylist(playlist: Collection, catalogIds: List<String>) =
        call("Added to ${playlist.name}") { it.addToPlaylist(playlist, catalogIds) }

    fun addAction(run: suspend () -> String) = RowAction("ADD") { run() }

    /** Opens the playlist picker for these songs over whatever screen is showing. */
    fun playlistAction(catalogIds: List<String>) = RowAction("PLAYLIST", busy = "") {
        MusicScreen.top?.navigateTo(screenFactory = { PlaylistPickerScreen(it, catalogIds) })
        null
    }
}

/** A song row: swipe right for NEXT and LAST, left for RADIO, ADD and PLAYLIST. [art]: its cover, when the setting is on (not in an album's own list). */
@Composable
fun SongRow(track: Track, detail: String, art: Boolean = true, onClick: () -> Unit) {
    val id = track.catalogId
    SwipeRow(
        key = "song:${id ?: track.name}",
        title = track.name,
        detail = detail,
        actions = listOf(
            RowAction("NEXT") { id?.let { Queueing.songs(listOf(it), Insert.NEXT) } },
            RowAction("LAST") { id?.let { Queueing.songs(listOf(it), Insert.LATER) } },
        ),
        endActions = if (id == null) emptyList() else listOf(
            Radio.action { Radio.song(id) },
            Library.addAction { Library.addSong(id) },
            Library.playlistAction(listOf(id)),
        ),
        enabled = id != null,
        leading = if (art) rowArt(track.artwork, track.name) else null,
        onClick = onClick,
    )
}

/**
 * An album or playlist row: tap opens it, swipe right for NEXT and LAST (all its songs), left for
 * RADIO (and ADD, from the catalog). A station row just plays the station.
 */
@Composable
fun CollectionRow(collection: Collection, detail: String = collection.subtitle, onClick: () -> Unit) {
    if (collection.kind == Kind.STATION) {
        SwipeRow(
            key = "${collection.kind}:${collection.id}",
            title = collection.name,
            detail = detail,
            actions = emptyList(),
            leading = rowArt(collection.artwork, collection.name),
            onClick = { AppleMusicPlayer.playStation(collection.id) },
        )
        return
    }
    SwipeRow(
        key = "${collection.kind}:${collection.id}",
        title = collection.name,
        detail = detail,
        actions = listOf(
            RowAction("NEXT") { Queueing.collection(collection, Insert.NEXT) },
            RowAction("LAST") { Queueing.collection(collection, Insert.LATER) },
        ),
        endActions = listOfNotNull(
            Radio.action { Radio.collection(collection) },
            if (collection.library) null else Library.addAction { Library.addCollection(collection) },
        ),
        leading = rowArt(collection.artwork, collection.name),
        onClick = onClick,
    )
}

/** An artist row: tap opens the artist, swipe left for RADIO. */
@Composable
fun ArtistRow(artist: Artist, detail: String? = null, onClick: () -> Unit) {
    SwipeRow(
        key = "artist:${artist.id}",
        title = artist.name,
        detail = detail,
        actions = emptyList(),
        endActions = listOf(Radio.action { Radio.artist(artist) }),
        leading = rowArt(artist.artwork, artist.name),
        onClick = onClick,
    )
}

fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}
