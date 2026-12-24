package ly.anoma.hex.media

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GifCacheTest {
    @get:Rule val temp = TemporaryFolder()

    private class BinaryLoopbackServer(
        private val payload: ByteArray,
    ) : Closeable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        val baseUrl: String get() = "http://127.0.0.1:${server.localPort}"

        private val acceptThread = Thread({
            while (!closed.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                socket.use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    readHeaders(input)
                    val header = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: image/gif\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    sock.getOutputStream().apply {
                        write(header.toByteArray(Charsets.US_ASCII))
                        write(payload)
                        flush()
                    }
                }
            }
        }, "gif-cache-test-http").apply {
            isDaemon = true
            start()
        }

        private fun readHeaders(input: BufferedInputStream) {
            val out = ByteArrayOutputStream()
            var state = 0
            while (out.size() < 32 * 1024) {
                val b = input.read()
                if (b == -1) return
                out.write(b)
                state = when {
                    state == 0 && b == '\r'.code -> 1
                    state == 1 && b == '\n'.code -> 2
                    state == 2 && b == '\r'.code -> 3
                    state == 3 && b == '\n'.code -> return
                    b == '\r'.code -> 1
                    else -> 0
                }
            }
        }

        override fun close() {
            closed.set(true)
            runCatching { server.close() }
            acceptThread.interrupt()
        }
    }

    @Test
    fun allowedMediaUrlEnforcesStrictHttpsAllowlist() {
        assertTrue(GifCache.allowedMediaUrl(URL("https://klipy.com/a.gif"), allowLoopbackHttp = false))
        assertTrue(GifCache.allowedMediaUrl(URL("https://static.klipy.com/a.webp"), allowLoopbackHttp = false))
        assertTrue(GifCache.allowedMediaUrl(URL("https://giphy.com/a.gif"), allowLoopbackHttp = false))
        assertTrue(GifCache.allowedMediaUrl(URL("https://media0.giphy.com/a.webp"), allowLoopbackHttp = false))
        assertTrue(GifCache.allowedMediaUrl(URL("https://static.klipy.com:443/a.webp"), allowLoopbackHttp = false))

        assertFalse(GifCache.allowedMediaUrl(URL("http://static.klipy.com/a.webp"), allowLoopbackHttp = false))
        assertFalse(GifCache.allowedMediaUrl(URL("https://evil.com/a.gif"), allowLoopbackHttp = false))
        assertFalse(GifCache.allowedMediaUrl(URL("https://notklipy.com/a.gif"), allowLoopbackHttp = false))
        assertFalse(GifCache.allowedMediaUrl(URL("https://user@static.klipy.com/a.gif"), allowLoopbackHttp = false))
        assertFalse(GifCache.allowedMediaUrl(URL("https://static.klipy.com:8443/a.gif"), allowLoopbackHttp = false))

        assertFalse(GifCache.allowedMediaUrl(URL("http://127.0.0.1:8080/a.gif"), allowLoopbackHttp = false))
        assertTrue(GifCache.allowedMediaUrl(URL("http://127.0.0.1:8080/a.gif"), allowLoopbackHttp = true))
        assertTrue(GifCache.allowedMediaUrl(URL("http://localhost:8080/a.gif"), allowLoopbackHttp = true))
    }

    @Test
    fun thumbnailCapIs2MbAndRejectsOversizedDownloads() {
        assertEquals(2 * 1024 * 1024, GifCache.MAX_THUMBNAIL_BYTES)

        val small = ByteArray(1024) { 0x42 }
        BinaryLoopbackServer(small).use { server ->
            val downloaded = GifCache.downloadBytes(
                "${server.baseUrl}/ok.gif",
                allowLoopbackHttp = true,
                maxBytes = GifCache.MAX_THUMBNAIL_BYTES,
            )
            assertArrayEquals(small, downloaded)
        }

        val oversized = ByteArray(GifCache.MAX_THUMBNAIL_BYTES + 1) { 0x42 }
        BinaryLoopbackServer(oversized).use { server ->
            assertNull(
                GifCache.downloadBytes(
                    "${server.baseUrl}/too-big.gif",
                    allowLoopbackHttp = true,
                    maxBytes = GifCache.MAX_THUMBNAIL_BYTES,
                ),
            )
        }
    }

    @Test
    fun writeSingleShareFileUsesUniqueNamesAndPurgesOnlyExpiredFiles() {
        val cacheDir = temp.newFolder("cache")
        val now = 1_000_000L

        val first = GifCache.writeSingleShareFile(cacheDir, byteArrayOf(1, 2, 3), "webp", nowMs = now)
        val second = GifCache.writeSingleShareFile(cacheDir, byteArrayOf(4, 5, 6), "gif", nowMs = now)

        assertNotNull(first)
        assertNotNull(second)
        assertNotEquals(first!!.name, second!!.name)
        assertTrue(first.name.startsWith("share_") && first.name.endsWith(".webp"))
        assertTrue(second.name.startsWith("share_") && second.name.endsWith(".gif"))
        assertTrue(first.isFile)
        assertTrue(second.isFile)
        assertArrayEquals(byteArrayOf(1, 2, 3), first.readBytes())
        assertArrayEquals(byteArrayOf(4, 5, 6), second.readBytes())

        // Mark only the first file expired.
        assertTrue(first.setLastModified(now - GifCache.SHARE_TTL_MS - 1L))
        assertTrue(second.setLastModified(now - 1_000L))

        GifCache.purgeExpiredShareFiles(cacheDir, GifCache.SHARE_TTL_MS, nowMs = now)
        assertFalse(first.exists())
        assertTrue(second.exists())

        GifCache.purgeShareFiles(cacheDir)
        assertFalse(second.exists())
        assertEquals(0, File(cacheDir, "gifs/share").listFiles()?.size ?: 0)
    }

    @Test
    fun writeSingleShareFileAutomaticallyPurgesExpiredFilesWithoutTouchingFreshOnes() {
        val cacheDir = temp.newFolder("cache-auto")
        val shareDir = File(cacheDir, "gifs/share")
        assertTrue(shareDir.mkdirs())
        val now = 2_000_000L

        val stale = File(shareDir, "share_old.gif").apply {
            writeBytes(byteArrayOf(9))
            assertTrue(setLastModified(now - GifCache.SHARE_TTL_MS))
        }
        val fresh = File(shareDir, "share_fresh.gif").apply {
            writeBytes(byteArrayOf(8))
            assertTrue(setLastModified(now - 5_000L))
        }

        val added = GifCache.writeSingleShareFile(cacheDir, byteArrayOf(7), "png", nowMs = now)
        assertNotNull(added)
        assertFalse(stale.exists())
        assertTrue(fresh.exists())
        assertTrue(added!!.exists())
    }
}
