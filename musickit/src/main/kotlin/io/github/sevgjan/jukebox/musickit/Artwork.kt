package io.github.sevgjan.jukebox.musickit

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Cover pictures from Apple's image servers, small: kept in memory while the tool runs and on disk
 * (in the cache, which Android may clear, and which expires after a month) so lists show them at once
 * the next time.
 */
object Artwork {
    private val memory = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    /** At most a few downloads at a time, so a fast scroll doesn't open dozens of connections. */
    private val slots = Semaphore(4)
    private val locks = HashMap<String, Mutex>()

    /** Forgets every picture in memory (on sign-out). */
    fun clear() = memory.evictAll()

    /** Already in memory: for drawing on the first frame without a flash of the fallback. */
    fun cached(template: String, px: Int): Bitmap? = memory.get(url(template, px))

    /** The picture for an Apple artwork URL template ({w}x{h} in it) at [px] pixels square, or null. */
    suspend fun load(template: String, px: Int): Bitmap? {
        val url = url(template, px)
        memory.get(url)?.let { return it }
        val lock = synchronized(locks) { locks.getOrPut(url) { Mutex() } }
        return lock.withLock {
            memory.get(url) ?: withContext(Dispatchers.IO) { fromDisk(url) ?: download(url) }?.also { memory.put(url, it) }
        }
    }

    private fun url(template: String, px: Int) = template.replace("{w}", "$px").replace("{h}", "$px").replace("{f}", "jpg")

    private fun file(url: String): File {
        val name = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
        return File(AppleMusicPlayer.artDir, "$name.jpg")
    }

    private fun fromDisk(url: String): Bitmap? = file(url).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }

    private suspend fun download(url: String): Bitmap? = slots.withPermit {
        runCatching {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 10_000
                c.readTimeout = 15_000
                if (c.responseCode !in 200..299) return@runCatching null
                val bytes = c.inputStream.use { it.readBytes() }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching null
                runCatching { file(url).apply { parentFile?.mkdirs() }.writeBytes(bytes) }
                bitmap
            } finally {
                c.disconnect()
            }
        }.getOrNull()
    }
}
