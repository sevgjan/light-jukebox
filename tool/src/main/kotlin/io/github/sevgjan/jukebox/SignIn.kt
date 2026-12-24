package io.github.sevgjan.jukebox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import io.github.sevgjan.jukebox.musickit.AppleMusicPlayer
import io.github.sevgjan.jukebox.musickit.Credentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.UUID

/**
 * Your sign-in helper: it signs developer tokens with the MusicKit key, which
 * never leaves it, serves the sign-in page and passes a sign-in from a browser to a waiting phone.
 */
object SignInService {
    const val BASE = "https://signin.example.invalid"

    /** Private session shared with Chromium on this phone. */
    fun newPairId(): String = UUID.randomUUID().toString().replace("-", "").uppercase()

    /** The sign-in made for [id] in a browser, once it's there; null while it isn't. */
    suspend fun collect(id: String): Credentials? = withContext(Dispatchers.IO) {
        val c = URL("$BASE/pair/$id").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            if (c.responseCode != 200) return@withContext null
            AppleMusicApi.parseSignIn(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }

    /**
     * Keeps the developer token fresh: a new one from the helper when the one in use has under 30 days
     * left. The helper only signs one for a sign-in Apple accepts, so the Music User Token goes along
     * (it's checked with Apple, not kept). The user's own sign-in is unchanged.
     */
    suspend fun refreshDeveloperToken() {
        val current = AppleMusicPlayer.credentials.value ?: return
        val left = (expiry(current.developerToken) ?: return) - System.currentTimeMillis() / 1000
        if (left > 30L * 86_400) return
        try {
            val text = withContext(Dispatchers.IO) {
                val c = URL("$BASE/token").openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = 10_000
                    c.readTimeout = 15_000
                    c.requestMethod = "POST"
                    c.setRequestProperty("Music-User-Token", current.musicUserToken)
                    c.doOutput = true
                    c.outputStream.use { }
                    if (c.responseCode != 200) null else c.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    c.disconnect()
                }
            } ?: return
            val token = (Json.parseToJsonElement(text) as JsonObject)["token"]?.jsonPrimitive?.content ?: return
            if (token.count { it == '.' } == 2 && AppleMusicPlayer.credentials.value == current) {
                AppleMusicPlayer.signIn(current.copy(developerToken = token))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Offline: try again next time.
        }
    }

    /** A JWT's `exp`, in seconds. */
    fun expiry(jwt: String): Long? = runCatching {
        val payload = Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(jwt.split('.')[1]))) as JsonObject
        payload["exp"]?.jsonPrimitive?.longOrNull
    }.getOrNull()
}

@Composable
fun ColumnScope.SignInOptions(screen: MusicScreen<*>) {
    Column(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp())) {
        LightText(
            "Sign in with your Apple Account. Apple's own sign-in opens; you need an Apple Music subscription.",
            LightTextVariant.Fine, lighten = true, modifier = Modifier.padding(vertical = 0.6f.gridUnitsAsDp()),
        )
        ListRow("Sign in", "Opens Apple's sign-in in Chromium, then comes back here") {
            screen.navigateTo(screenFactory = ::BrowserSignInScreen)
        }
    }
}

/** Return to Settings once signed in. */
class SignInScreen(sealedActivity: SealedLightActivity) : MusicScreen<Unit>(sealedActivity) {
    @Composable
    override fun Content() {
        val credentials by AppleMusicPlayer.credentials.collectAsState()
        val before = remember { credentials }
        LaunchedEffect(credentials) { if (credentials != null && credentials != before) goBack() }
        Page {
            BackBar("Sign in", { goBack() })
            SignInOptions(this@SignInScreen)
        }
    }
}

class BrowserSignInScreen(sealedActivity: SealedLightActivity) : MusicScreen<Unit>(sealedActivity) {
    private val id = SignInService.newPairId()
    private val url = "${SignInService.BASE}/signin?pair=$id"

    @Composable
    override fun Content() {
        var status by remember { mutableStateOf("Waiting for the sign-in…") }
        var done by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            AppleMusicPlayer.openBrowser(url)
            val until = System.currentTimeMillis() + 10 * 60_000
            while (System.currentTimeMillis() < until) {
                val got = try { SignInService.collect(id) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                if (got != null) {
                    status = "Signed in."
                    AppleMusicPlayer.signIn(got)
                    done = true
                    return@LaunchedEffect
                }
                delay(2_000)
            }
            status = "Sign-in timed out. Go back and start again."
        }
        LaunchedEffect(done) { if (done) { delay(600); goBack() } }
        Page {
            BackBar("In the browser", { goBack() })
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 1.5f.gridUnitsAsDp()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                LightText("Finish signing in on this phone in Chromium, then return here.", LightTextVariant.Copy, align = TextAlign.Center)
                ListRow("Open Chromium again") { AppleMusicPlayer.openBrowser(url) }
                LightText(status, LightTextVariant.Fine, lighten = true, align = TextAlign.Center,
                    modifier = Modifier.padding(top = 1f.gridUnitsAsDp()))
            }
        }
    }
}
