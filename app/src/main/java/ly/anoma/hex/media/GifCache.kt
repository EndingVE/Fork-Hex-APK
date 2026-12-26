package ly.anoma.hex.media

import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal class GifCache(maxMemoryKb: Int = 16 * 1024) {
    private val thumbnails = object : LruCache<String, ByteArray>(maxMemoryKb) {
        override fun sizeOf(key: String, value: ByteArray): Int = maxOf(1, (value.size + 1023) / 1024)
    }

    fun thumbnail(url: String): ByteArray? = thumbnails.get(url)

    fun loadThumbnail(url: String, allowLoopbackHttp: Boolean = false): ByteArray? {
        thumbnail(url)?.let { return it }
        val bytes = downloadBytes(url, allowLoopbackHttp, MAX_THUMBNAIL_BYTES) ?: return null
        putThumbnail(url, bytes)
        return bytes
    }

    fun putThumbnail(url: String, bytes: ByteArray) {
        thumbnails.put(url, bytes)
    }

    fun clearMemory() {
        thumbnails.evictAll()
    }

    fun prepareShareFile(cacheDir: File, url: String, allowLoopbackHttp: Boolean = false): File? {
        val bytes = downloadBytes(url, allowLoopbackHttp) ?: return null
        return writeSingleShareFile(cacheDir, bytes, extensionFor(url))
    }

    companion object {
        const val MAX_SHARE_BYTES = 8 * 1024 * 1024
        const val MAX_THUMBNAIL_BYTES = 2 * 1024 * 1024
        const val SHARE_TTL_MS = 60_000L
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MS = 6_000
        private val shareSeq = AtomicLong(0L)

        @Synchronized
        fun writeSingleShareFile(
            cacheDir: File,
            bytes: ByteArray,
            extension: String = "gif",
            nowMs: Long = System.currentTimeMillis(),
        ): File? {
            val dir = shareDir(cacheDir)
            purgeExpiredShareFiles(cacheDir, SHARE_TTL_MS, nowMs)
            if (!dir.isDirectory && !dir.mkdirs()) return null
            val safeExtension = extension.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }.take(5).ifEmpty { "gif" }
            val seq = shareSeq.incrementAndGet()
            val target = File(dir, "share_${seq}_$nowMs.$safeExtension")
            val temp = File(dir, ".share_${seq}_$nowMs.tmp")
            return try {
                temp.writeBytes(bytes)
                if (temp.renameTo(target)) target else null
            } catch (_: Exception) {
                null
            } finally {
                if (temp.exists()) temp.delete()
            }
        }

        @Synchronized
        fun purgeExpiredShareFiles(
            cacheDir: File,
            maxAgeMs: Long = SHARE_TTL_MS,
            nowMs: Long = System.currentTimeMillis(),
        ) {
            shareDir(cacheDir).listFiles()?.forEach { file ->
                if (nowMs - file.lastModified() >= maxAgeMs) {
                    if (file.isDirectory) file.deleteRecursively() else file.delete()
                }
            }
        }

        @Synchronized
        fun purgeShareFiles(cacheDir: File) {
            shareDir(cacheDir).listFiles()?.forEach { file ->
                if (file.isDirectory) file.deleteRecursively() else file.delete()
            }
        }

        fun downloadBytes(
            urlString: String,
            allowLoopbackHttp: Boolean = false,
            maxBytes: Int = MAX_SHARE_BYTES,
        ): ByteArray? {
            val url = runCatching { URL(urlString) }.getOrNull() ?: return null
            if (!allowedMediaUrl(url, allowLoopbackHttp, rawUrl = urlString)) return null
            val conn = runCatching { url.openConnection() as? HttpURLConnection }.getOrNull() ?: return null
            return try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "HexAndroid/1")
                if (conn.responseCode != 200) return null
                if (conn.contentLengthLong > maxBytes) return null
                conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer, 0, minOf(buffer.size, maxBytes - total + 1))
                        if (read == -1) break
                        total += read
                        if (total > maxBytes) return null
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
            } catch (_: Exception) {
                null
            } finally {
                conn.disconnect()
            }
        }

        fun allowedMediaUrl(url: URL, allowLoopbackHttp: Boolean, rawUrl: String? = null): Boolean {
            if (url.userInfo != null) return false
            val host = url.host.lowercase(Locale.ROOT)
            if (!GifUrlValidator.hasStrictAuthority(rawUrl, url, host)) return false
            val loopback = allowLoopbackHttp && url.protocol == "http" && (host == "127.0.0.1" || host == "localhost")
            val productionHost = host == "klipy.com" || host.endsWith(".klipy.com") ||
                host == "giphy.com" || host.endsWith(".giphy.com")
            val production = url.protocol == "https" && productionHost && url.port in listOf(-1, 443)
            return production || loopback
        }

        fun extensionFor(urlString: String): String {
            val path = runCatching { URL(urlString).path.orEmpty() }.getOrDefault("")
            return path.substringAfterLast('.', "gif").lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }.take(5).ifEmpty { "gif" }
        }

        private fun shareDir(cacheDir: File): File = File(cacheDir, "gifs/share")
    }
}
