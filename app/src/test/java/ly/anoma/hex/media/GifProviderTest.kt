package ly.anoma.hex.media

import android.content.SharedPreferences
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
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

class GifProviderTest {
    @get:Rule val temp = TemporaryFolder()

    private class LoopbackServer(
        private val responder: (path: String) -> Pair<Int, String>,
    ) : Closeable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        val requests = CopyOnWriteArrayList<String>()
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
                    val header = readHeaders(input)
                    if (header != null) {
                        val target = header.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1) ?: "/"
                        val path = target.substringBefore('?')
                        requests += target
                        val (status, body) = responder(path)
                        val payload = body.toByteArray(Charsets.UTF_8)
                        val statusText = when (status) {
                            200 -> "OK"
                            404 -> "Not Found"
                            429 -> "Too Many Requests"
                            else -> "Error"
                        }
                        val responseHeader = "HTTP/1.1 $status $statusText\r\n" +
                            "Content-Type: application/json; charset=utf-8\r\n" +
                            "Content-Length: ${payload.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(responseHeader.toByteArray(Charsets.US_ASCII))
                            write(payload)
                            flush()
                        }
                    }
                }
            }
        }, "gif-provider-test-http").apply {
            isDaemon = true
            start()
        }

        private fun readHeaders(input: BufferedInputStream): String? {
            val out = ByteArrayOutputStream()
            var state = 0
            while (out.size() < 32 * 1024) {
                val b = input.read()
                if (b == -1) return null
                out.write(b)
                state = when {
                    state == 0 && b == '\r'.code -> 1
                    state == 1 && b == '\n'.code -> 2
                    state == 2 && b == '\r'.code -> 3
                    state == 3 && b == '\n'.code -> return String(out.toByteArray(), Charsets.US_ASCII)
                    b == '\r'.code -> 1
                    else -> 0
                }
            }
            return null
        }

        override fun close() {
            closed.set(true)
            runCatching { server.close() }
            acceptThread.interrupt()
        }
    }

    private fun queryParams(target: String): Map<String, String> {
        val query = target.substringAfter('?', "")
        if (query.isBlank()) return emptyMap()
        return query.split('&').associate { part ->
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            URLDecoder.decode(key, Charsets.UTF_8.name()) to URLDecoder.decode(value, Charsets.UTF_8.name())
        }
    }

    private fun klipyItem(id: Int = 123): String = """
        {
          "id": $id,
          "slug": "hello-hi-662",
          "title": "Hello",
          "file": {
            "sm": {
              "webp": {"url": "https://static.klipy.com/sm.webp", "width": 220, "height": 180, "size": 1234},
              "gif": {"url": "https://static.klipy.com/sm.gif", "width": 220, "height": 180, "size": 2234}
            },
            "md": {
              "webp": {"url": "https://static.klipy.com/md.webp", "width": 320, "height": 260, "size": 3234},
              "gif": {"url": "https://static.klipy.com/md.gif", "width": 320, "height": 260, "size": 4234}
            },
            "hd": {
              "webp": {"url": "https://static.klipy.com/hd.webp", "width": 498, "height": 498, "size": 5234},
              "gif": {"url": "https://static.klipy.com/hd.gif", "width": 498, "height": 498, "size": 6234}
            }
          }
        }
    """.trimIndent()

    @Test fun klipyTrendingParsesV1PayloadAndSendsRequiredParameters() {
        val body = """
            {"result": true, "data": {"data": [${klipyItem()}], "current_page": 1, "per_page": 24, "has_next": true}}
        """.trimIndent()
        LoopbackServer { path ->
            if (path.startsWith("/api/v1/test-key/gifs/trending")) 200 to body else 404 to "{}"
        }.use { server ->
            val provider = KlipyGifProvider({ "test-key" }, server.baseUrl, allowLoopbackHttp = true)
            val result = provider.trending(limit = 24, locale = "es")

            assertNotNull(result)
            result!!
            assertEquals("klipy", result.providerName)
            assertEquals("GIFs by KLIPY", result.attributionText)
            assertEquals("2", result.nextPage)
            assertEquals(1, result.items.size)
            val item = result.items.single()
            assertEquals("123", item.id)
            assertEquals("Hello", item.title)
            assertEquals("image/webp", item.previewWebp?.mimeType)
            assertEquals("https://static.klipy.com/sm.webp", item.previewWebp?.url)
            assertEquals("image/gif", item.shareGif?.mimeType)
            assertEquals("https://static.klipy.com/hd.gif", item.shareGif?.url)
            assertEquals(498, item.shareGif?.width)
            assertEquals(6234L, item.shareGif?.sizeBytes)
            assertEquals("https://klipy.com/gifs/hello-hi-662", item.shareUrl)

            assertEquals(1, server.requests.size)
            val target = server.requests.single()
            assertTrue(target.startsWith("/api/v1/test-key/gifs/trending?"))
            val params = queryParams(target)
            assertEquals("1", params["page"])
            assertEquals("24", params["per_page"])
            assertEquals("es", params["locale"])
            assertEquals("gif,webp", params["format_filter"])
            assertEquals("medium", params["content_filter"])
            assertTrue("customer_id must not be empty", !params["customer_id"].isNullOrBlank())
        }
    }

    @Test fun klipySearchParsesDirectDataArrayAndCustomerIdIsStableInMemory() {
        val body = """{"result": true, "data": [${klipyItem(456)}]}"""
        LoopbackServer { path ->
            if (path.startsWith("/api/v1/test-key/gifs/")) 200 to body else 404 to "{}"
        }.use { server ->
            val first = KlipyGifProvider({ "test-key" }, server.baseUrl, allowLoopbackHttp = true)
            val second = KlipyGifProvider({ "test-key" }, server.baseUrl, allowLoopbackHttp = true)
            val result = first.search("gato loco", page = "3", limit = 12, locale = "es")
            assertNotNull(result)
            result!!
            assertNull(result.nextPage)
            assertEquals("456", result.items.single().id)

            first.trending()
            second.trending()
            assertEquals(3, server.requests.size)
            val searchParams = queryParams(server.requests[0])
            assertEquals("gato loco", searchParams["q"])
            assertEquals("3", searchParams["page"])
            assertEquals("12", searchParams["per_page"])
            val customerIds = server.requests.mapNotNull { queryParams(it)["customer_id"] }
            assertEquals(3, customerIds.size)
            assertTrue(customerIds.all { it.isNotBlank() })
            assertEquals(1, customerIds.toSet().size)
        }
    }

    @Test fun giphySearchParsesV1PayloadAndPagination() {
        val body = """
            {
              "data": [{
                "id": "abc123",
                "title": "Cat",
                "url": "https://giphy.com/gifs/abc123",
                "images": {
                  "fixed_width_small": {
                    "url": "https://media0.giphy.com/small.gif",
                    "webp": "https://media0.giphy.com/small.webp",
                    "width": "100", "height": "90", "size": "1000", "webp_size": "700"
                  },
                  "fixed_width": {
                    "url": "https://media0.giphy.com/fixed.gif",
                    "webp": "https://media0.giphy.com/fixed.webp",
                    "width": "200", "height": "180", "size": "2000", "webp_size": "1400"
                  },
                  "original": {
                    "url": "https://media0.giphy.com/original.gif",
                    "webp": "https://media0.giphy.com/original.webp",
                    "width": "480", "height": "270", "size": "9000", "webp_size": "7000"
                  }
                }
              }],
              "pagination": {"total_count": 30, "count": 10, "offset": 10}
            }
        """.trimIndent()
        LoopbackServer { path ->
            if (path == "/v1/gifs/search") 200 to body else 404 to "{}"
        }.use { server ->
            val provider = GiphyGifProvider({ "giphy-key" }, server.baseUrl, allowLoopbackHttp = true)
            val result = provider.search("cat", page = "10", limit = 10, locale = "es")

            assertNotNull(result)
            result!!
            assertEquals("giphy", result.providerName)
            assertEquals("Powered by GIPHY", result.attributionText)
            assertEquals("20", result.nextPage)
            val item = result.items.single()
            assertEquals("abc123", item.id)
            assertEquals("https://media0.giphy.com/small.webp", item.previewWebp?.url)
            assertEquals("https://media0.giphy.com/original.gif", item.shareGif?.url)
            assertEquals(480, item.shareGif?.width)
            assertEquals(9000L, item.shareGif?.sizeBytes)
            assertEquals("https://giphy.com/gifs/abc123", item.shareUrl)

            val params = queryParams(server.requests.single())
            assertEquals("giphy-key", params["api_key"])
            assertEquals("cat", params["q"])
            assertEquals("10", params["limit"])
            assertEquals("10", params["offset"])
            assertEquals("pg", params["rating"])
            assertEquals("es", params["lang"])
        }
    }

    @Test fun routerFallsBackToGiphyWhenKlipyReturnsRateLimit() {
        LoopbackServer { 429 to """{"error":"rate limited"}""" }.use { server ->
            val fallbackResult = GifSearchResult(
                items = emptyList(),
                providerName = "giphy",
                attributionText = "Powered by GIPHY",
                nextPage = null,
            )
            val fallback = object : GifProvider {
                override val name = "giphy"
                override val attributionText = "Powered by GIPHY"
                override fun trending(page: String?, limit: Int, locale: String) = fallbackResult
                override fun search(query: String, page: String?, limit: Int, locale: String) = fallbackResult
            }
            val router = GifProviderRouter(
                primary = KlipyGifProvider({ "test-key" }, server.baseUrl, allowLoopbackHttp = true),
                fallback = fallback,
            )

            val result = router.trending()
            assertEquals(fallbackResult, result)
            assertEquals(1, server.requests.size)
            assertTrue(server.requests.single().contains("/gifs/trending"))
        }
    }

    @Test fun gifCacheWritesUniqueShareFilesAndPurgesThem() {
        val cacheDir = temp.newFolder("cache")
        val shareDir = File(cacheDir, "gifs/share")
        assertTrue(shareDir.mkdirs())
        File(shareDir, "old.gif").writeBytes(byteArrayOf(9))
        File(shareDir, "old.gif").setLastModified(1_000L)
        File(shareDir, "nested").mkdirs()
        File(File(shareDir, "nested"), "leftover.bin").writeBytes(byteArrayOf(8))
        File(shareDir, "nested").setLastModified(1_000L)

        val first = GifCache.writeSingleShareFile(cacheDir, byteArrayOf(1, 2, 3), "webp", nowMs = 100_000L)
        assertNotNull(first)
        assertTrue(first!!.name.startsWith("share_") && first.name.endsWith(".webp"))
        assertArrayEquals(byteArrayOf(1, 2, 3), first.readBytes())
        assertEquals(listOf(first.name), shareDir.listFiles()!!.map { it.name })

        val second = GifCache.writeSingleShareFile(cacheDir, byteArrayOf(4, 5), "gif", nowMs = 100_000L)
        assertNotNull(second)
        assertTrue(second!!.name.startsWith("share_") && second.name.endsWith(".gif"))
        assertEquals(setOf(first.name, second.name), shareDir.listFiles()!!.map { it.name }.toSet())
        assertArrayEquals(byteArrayOf(4, 5), second.readBytes())

        GifCache.purgeShareFiles(cacheDir)
        assertEquals(0, shareDir.listFiles()?.size ?: 0)
    }

    @Test fun gifPreferencesDelegatesToSecretStoreAndTrimsValues() {
        val backing = mutableMapOf<String, String>()
        val fakeStore = object : GifSecretStore {
            override fun read(key: String): String? = backing[key]
            override fun write(key: String, value: String?) {
                if (value == null) backing.remove(key) else backing[key] = value
            }
        }
        val prefs = GifPreferences(fakeStore)
        assertNull(prefs.customKlipyKey)
        assertNull(prefs.customGiphyKey)

        prefs.customKlipyKey = "  klipy-secret  "
        prefs.customGiphyKey = "  giphy-secret  "
        assertEquals("klipy-secret", prefs.customKlipyKey)
        assertEquals("giphy-secret", prefs.customGiphyKey)
        assertEquals("klipy-secret", backing[GifPreferences.KEY_KLIPY])
        assertEquals("giphy-secret", backing[GifPreferences.KEY_GIPHY])

        prefs.customKlipyKey = "   "
        assertNull(prefs.customKlipyKey)
        assertTrue(GifPreferences.KEY_KLIPY !in backing)
    }

    @Test fun gifPreferencesSaveCustomKeysReturnsWriteCheckedOutcome() {
        val backing = mutableMapOf<String, String>()
        var shouldSucceed = false
        val fakeStore = object : GifSecretStore {
            override fun read(key: String): String? = backing[key]
            override fun write(key: String, value: String?) {
                writeChecked(key, value)
            }
            override fun writeChecked(key: String, value: String?): Boolean {
                if (!shouldSucceed) return false
                if (value == null) backing.remove(key) else backing[key] = value
                return true
            }
        }
        val prefs = GifPreferences(fakeStore)

        assertFalse(prefs.saveCustomKlipyKey("  klipy-secret  "))
        assertFalse(prefs.saveCustomGiphyKey("  giphy-secret  "))
        assertNull(backing[GifPreferences.KEY_KLIPY])
        assertNull(backing[GifPreferences.KEY_GIPHY])

        shouldSucceed = true
        assertTrue(prefs.saveCustomKlipyKey("  klipy-secret  "))
        assertTrue(prefs.saveCustomGiphyKey("  giphy-secret  "))
        assertEquals("klipy-secret", backing[GifPreferences.KEY_KLIPY])
        assertEquals("giphy-secret", backing[GifPreferences.KEY_GIPHY])

        shouldSucceed = false
        assertFalse(prefs.saveCustomKlipyKey(null))
        assertFalse(prefs.saveCustomGiphyKey("   "))
        assertEquals("klipy-secret", backing[GifPreferences.KEY_KLIPY])
        assertEquals("giphy-secret", backing[GifPreferences.KEY_GIPHY])

        shouldSucceed = true
        assertTrue(prefs.saveCustomKlipyKey(null))
        assertTrue(prefs.saveCustomGiphyKey("   "))
        assertNull(backing[GifPreferences.KEY_KLIPY])
        assertNull(backing[GifPreferences.KEY_GIPHY])
    }

    @Test fun gifDownloadAllowsLoopbackOnlyInTestsAndEnforcesSizeLimit() {
        LoopbackServer { 200 to "GIF89a" }.use { server ->
            val url = server.baseUrl + "/media.gif"
            assertNull(GifCache.downloadBytes(url, allowLoopbackHttp = false))
            assertArrayEquals("GIF89a".toByteArray(Charsets.UTF_8), GifCache.downloadBytes(url, allowLoopbackHttp = true))
            assertNull(GifCache.downloadBytes(url, allowLoopbackHttp = true, maxBytes = 3))
        }
    }

    @Test fun shareUrlValidatorAndProvidersRejectUntrustedShareUrls() {
        val giphyHosts = setOf("giphy.com")
        assertTrue(GifUrlValidator.isTrustedShareUrl("https://giphy.com/gifs/abc", giphyHosts))
        assertTrue(GifUrlValidator.isTrustedShareUrl("https://media0.giphy.com/a.gif", giphyHosts))
        assertTrue(GifUrlValidator.isTrustedShareUrl("https://giphy.com:443/gifs/abc", giphyHosts))
        assertFalse(GifUrlValidator.isTrustedShareUrl("http://giphy.com/gifs/abc", giphyHosts))
        assertFalse(GifUrlValidator.isTrustedShareUrl("https://user@giphy.com/gifs/abc", giphyHosts))
        assertFalse(GifUrlValidator.isTrustedShareUrl("https://giphy.com:8443/gifs/abc", giphyHosts))
        assertFalse(GifUrlValidator.isTrustedShareUrl("https://evilgiphy.com/gifs/abc", giphyHosts))
        assertFalse(GifUrlValidator.isTrustedShareUrl("https://evil.com/phish", giphyHosts))

        assertEquals(
            "https://media0.giphy.com/original.gif",
            GifUrlValidator.validatedShareUrl("https://evil.com/phish", "https://media0.giphy.com/original.gif", giphyHosts),
        )
        assertEquals(
            "",
            GifUrlValidator.validatedShareUrl("https://evil.com/phish", "https://evil-cdn.example/a.gif", giphyHosts),
        )

        val evilGiphyBody = """
            {
              "data": [{
                "id": "x1",
                "title": "Evil",
                "url": "https://evil.example/steal",
                "images": {
                  "original": {"url": "https://media1.giphy.com/ok.gif", "width": "10", "height": "10", "size": "100"}
                }
              }]
            }
        """.trimIndent()
        val evilKlipyBody = """
            {
              "result": true,
              "data": [{
                "id": "k1",
                "slug": "bad-link",
                "itemurl": "https://phish.example/steal",
                "file": {
                  "hd": {"gif": {"url": "https://static.klipy.com/ok.gif", "width": 10, "height": 10, "size": 100}}
                }
              }]
            }
        """.trimIndent()
        LoopbackServer { path ->
            if (path.startsWith("/v1/gifs/")) 200 to evilGiphyBody else 200 to evilKlipyBody
        }.use { server ->
            val giphy = GiphyGifProvider({ "k" }, server.baseUrl, allowLoopbackHttp = true)
            assertEquals("https://media1.giphy.com/ok.gif", giphy.trending()!!.items.single().shareUrl)
            val klipy = KlipyGifProvider({ "k" }, server.baseUrl, allowLoopbackHttp = true)
            assertEquals("https://static.klipy.com/ok.gif", klipy.trending()!!.items.single().shareUrl)
        }
    }

    @Test fun gifPreferencesPresenceAndFingerprintAvoidDecryptingKeys() {
        val raw = mutableMapOf<String, String>()
        val noDecryptStore = object : GifSecretStore {
            override fun read(key: String): String? = throw AssertionError("UI checks must not decrypt keys")
            override fun write(key: String, value: String?) {
                if (value == null) raw.remove(key) else raw[key] = value
            }
            override fun hasKey(key: String): Boolean = !raw[key].isNullOrEmpty()
            override fun rawToken(key: String): String? = raw[key]
        }
        val prefs = GifPreferences(noDecryptStore)
        assertFalse(prefs.hasCustomKlipyKey())
        assertFalse(prefs.hasCustomGiphyKey())
        val emptyFp = prefs.customKeyFingerprint()
        assertTrue(emptyFp.length == 64)

        prefs.customKlipyKey = "enc-klipy-1"
        assertTrue(prefs.hasCustomKlipyKey())
        assertFalse(prefs.hasCustomGiphyKey())
        val withKlipyFp = prefs.customKeyFingerprint()
        assertNotEquals(emptyFp, withKlipyFp)

        prefs.customGiphyKey = "enc-giphy-1"
        assertTrue(prefs.hasCustomGiphyKey())
        assertNotEquals(withKlipyFp, prefs.customKeyFingerprint())
    }

    @Test fun urlValidatorsRejectParserDifferentialHostVectorsAndAllowValidQueries() {
        val giphyHosts = setOf("giphy.com")
        val maliciousUrls = listOf(
            "https://evil.com%2f.giphy.com/gifs/a",
            "https://evil.com%5c.giphy.com/gifs/a",
            "https://evil.com%40.giphy.com/gifs/a",
            "https://evil.com%3f.giphy.com/gifs/a",
            "https://evil.com%23.giphy.com/gifs/a",
            "https://evil.com%00.giphy.com/gifs/a",
            "https://evil.com;a=.giphy.com/gifs/a",
            "https://evil.com\u202e.giphy.com/gifs/a",
            "https://evil.com\u00a0.giphy.com/gifs/a",
            "https://.giphy.com/gifs/a",
            "https://foo..giphy.com/gifs/a",
            "https://evil.com\\.giphy.com/gifs/a",
            "https://evil.com\\@giphy.com/gifs/a",
            "https://giphy.com\r\nX-Test: 1/gifs/a",
        )
        for (bad in maliciousUrls) {
            assertFalse("Expected isTrustedShareUrl to reject $bad", GifUrlValidator.isTrustedShareUrl(bad, giphyHosts))
            val parsed = runCatching { URL(bad) }.getOrNull()
            assertTrue(
                "Expected URL to be unparseable or rejected by allowedMediaUrl: $bad",
                parsed == null || !GifCache.allowedMediaUrl(parsed, allowLoopbackHttp = false, rawUrl = bad),
            )
        }

        val controlPathQueryVectors = listOf(
            "https://giphy.com/gifs/a\r\nX-Test: 1" to false,
            "https://giphy.com/gifs/\u0000a" to false,
            "https://giphy.com/gifs/\u001fa" to false,
            "https://giphy.com/gifs/\u007fa" to false,
            "https://giphy.com/?x=1\r\nInjected: yes" to false,
            "http://127.0.0.1:8080/a\r\nX:1" to true,
        )
        for ((bad, allowLoopback) in controlPathQueryVectors) {
            if (!allowLoopback) {
                assertFalse("Expected isTrustedShareUrl to reject $bad", GifUrlValidator.isTrustedShareUrl(bad, giphyHosts))
            }
            assertFalse(
                "Expected allowedMediaUrl(rawUrl) to reject $bad",
                GifCache.allowedMediaUrl(URL(bad), allowLoopbackHttp = allowLoopback, rawUrl = bad),
            )
            assertFalse(
                "Expected allowedMediaUrl(rawUrl=null) to reject $bad",
                GifCache.allowedMediaUrl(URL(bad), allowLoopbackHttp = allowLoopback),
            )
        }

        val edgeWhitespaceAndControlVectors = listOf(
            "\u0000https://giphy.com/a",
            " https://giphy.com/gifs/a",
            "https://giphy.com/gifs/a ",
        )
        for (bad in edgeWhitespaceAndControlVectors) {
            assertFalse("Expected isTrustedShareUrl to reject $bad", GifUrlValidator.isTrustedShareUrl(bad, giphyHosts))
            assertFalse(
                "Expected allowedMediaUrl(rawUrl) to reject $bad",
                GifCache.allowedMediaUrl(URL(bad), allowLoopbackHttp = false, rawUrl = bad),
            )
        }

        val validWithPort = "https://giphy.com:443/gifs/abc"
        val validWithPipeQuery = "https://media0.giphy.com/media/abc/giphy.gif?cid=1|2&rid=test"
        val validLoopback = "http://127.0.0.1:8080/a.gif"
        assertTrue(GifUrlValidator.isTrustedShareUrl(validWithPort, giphyHosts))
        assertTrue(GifUrlValidator.isTrustedShareUrl(validWithPipeQuery, giphyHosts))
        assertTrue(GifCache.allowedMediaUrl(URL(validWithPort), allowLoopbackHttp = false))
        assertTrue(GifCache.allowedMediaUrl(URL(validWithPipeQuery), allowLoopbackHttp = false))
        assertTrue(GifCache.allowedMediaUrl(URL(validLoopback), allowLoopbackHttp = true))
        assertTrue(GifCache.allowedMediaUrl(URL(validLoopback), allowLoopbackHttp = true, rawUrl = validLoopback))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        var commitSucceeds: Boolean = true

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (!commitSucceeds) return false
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) if (v == null) data.remove(k) else data[k] = v
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test fun androidGifSecretStoreWriteCheckedPersistsCachesAndReadZeroFillsBuffer() {
        val prefs = InMemorySharedPreferences()
        var lastDecryptedBuffer: ByteArray? = null
        var decryptCalls = 0
        val store = AndroidGifSecretStore(
            prefs = prefs,
            encryptCiphertext = { plain, regenerate ->
                assertFalse(regenerate)
                "enc:${plain.toString(Charsets.UTF_8)}"
            },
            decryptCiphertext = { encoded ->
                decryptCalls++
                encoded.removePrefix("enc:").toByteArray(Charsets.UTF_8).also { lastDecryptedBuffer = it }
            },
        )
        AndroidGifSecretStore.invalidateCachedPlaintext()
        try {
            assertTrue(store.writeChecked(GifPreferences.KEY_KLIPY, "  my-secret-token  "))
            assertEquals("enc:my-secret-token", prefs.getString("${GifPreferences.KEY_KLIPY}_enc", null))
            assertNull(prefs.getString(GifPreferences.KEY_KLIPY, null))

            // Cached plaintext returned without invoking decryptCiphertext
            assertEquals("my-secret-token", store.read(GifPreferences.KEY_KLIPY))
            assertEquals(0, decryptCalls)

            // After invalidating cache, read() decrypts and zero-fills the returned ByteArray
            AndroidGifSecretStore.invalidateCachedPlaintext()
            assertEquals("my-secret-token", store.read(GifPreferences.KEY_KLIPY))
            assertEquals(1, decryptCalls)
            val buf = lastDecryptedBuffer
            assertNotNull(buf)
            assertTrue("Decrypted ByteArray must be zero-filled", buf!!.all { it == 0.toByte() })
        } finally {
            AndroidGifSecretStore.invalidateCachedPlaintext()
        }
    }

    @Test fun androidGifSecretStoreWriteCheckedFailedCommitDoesNotCacheOrOverwrite() {
        val prefs = InMemorySharedPreferences()
        var decryptCalls = 0
        val store = AndroidGifSecretStore(
            prefs = prefs,
            encryptCiphertext = { plain, _ -> "enc:${plain.toString(Charsets.UTF_8)}" },
            decryptCiphertext = { encoded ->
                decryptCalls++
                encoded.removePrefix("enc:").toByteArray(Charsets.UTF_8)
            },
        )
        AndroidGifSecretStore.invalidateCachedPlaintext()
        try {
            assertTrue(store.writeChecked(GifPreferences.KEY_KLIPY, "old-secret"))
            assertEquals("enc:old-secret", prefs.getString("${GifPreferences.KEY_KLIPY}_enc", null))

            prefs.commitSucceeds = false
            assertFalse(store.writeChecked(GifPreferences.KEY_KLIPY, "new-secret"))
            assertEquals("enc:old-secret", prefs.getString("${GifPreferences.KEY_KLIPY}_enc", null))
            assertEquals("old-secret", store.read(GifPreferences.KEY_KLIPY))
            assertEquals(1, decryptCalls)
        } finally {
            AndroidGifSecretStore.invalidateCachedPlaintext()
        }
    }

    @Test fun androidGifSecretStoreInvalidatedRetriesOnceTransientPreservesCiphertext() {
        val prefs = InMemorySharedPreferences()
        val regenerateFlags = mutableListOf<Boolean>()
        var mode = "ok"
        val store = AndroidGifSecretStore(
            prefs = prefs,
            encryptCiphertext = { plain, regenerate ->
                regenerateFlags += regenerate
                when {
                    mode == "invalidated" && !regenerate -> throw IllegalStateException("key_invalidated")
                    mode == "transient" -> throw RuntimeException("keystore busy")
                    else -> "enc:${plain.toString(Charsets.UTF_8)}"
                }
            },
            decryptCiphertext = { encoded -> encoded.removePrefix("enc:").toByteArray(Charsets.UTF_8) },
            isKeyInvalidated = { it is IllegalStateException && it.message == "key_invalidated" },
        )
        AndroidGifSecretStore.invalidateCachedPlaintext()
        try {
            mode = "invalidated"
            assertTrue(store.writeChecked(GifPreferences.KEY_KLIPY, "fresh-secret"))
            assertEquals(listOf(false, true), regenerateFlags)
            assertEquals("enc:fresh-secret", prefs.getString("${GifPreferences.KEY_KLIPY}_enc", null))

            regenerateFlags.clear()
            mode = "transient"
            assertFalse(store.writeChecked(GifPreferences.KEY_KLIPY, "must-not-save"))
            assertEquals(listOf(false), regenerateFlags)
            assertEquals("enc:fresh-secret", prefs.getString("${GifPreferences.KEY_KLIPY}_enc", null))
            assertNull(prefs.getString(GifPreferences.KEY_KLIPY, null))
        } finally {
            AndroidGifSecretStore.invalidateCachedPlaintext()
        }
    }

    @Test fun androidGifSecretStoreLegacyMigrationPersistsOrPreservesOnTransientFailure() {
        val prefs = InMemorySharedPreferences()
        var failEncrypt = false
        val store = AndroidGifSecretStore(
            prefs = prefs,
            encryptCiphertext = { plain, _ ->
                if (failEncrypt) throw RuntimeException("transient keystore error")
                "enc:${plain.toString(Charsets.UTF_8)}"
            },
            decryptCiphertext = { encoded -> encoded.removePrefix("enc:").toByteArray(Charsets.UTF_8) },
        )
        AndroidGifSecretStore.invalidateCachedPlaintext()
        try {
            // Transient failure when encKey(key) already exists (F-01 regression):
            // leave legacy key intact, preserve existing ciphertext, return null.
            prefs.edit()
                .putString(GifPreferences.KEY_KLIPY, "  legacy-secret  ")
                .putString("${GifPreferences.KEY_KLIPY}_enc", "enc:existing-secret")
                .commit()
            failEncrypt = true
            assertNull(store.read(GifPreferences.KEY_KLIPY))
            assertEquals("  legacy-secret  ", prefs.getString(GifPreferences.KEY_KLIPY, null))
            assertEquals("enc:existing-secret", prefs.getString("${GifPreferences.KEY_KLIPY}_enc", null))

            // On success, removes legacy key, stores encKey(key), and returns trimmed clean value.
            failEncrypt = false
            assertEquals("legacy-secret", store.read(GifPreferences.KEY_KLIPY))
            assertNull(prefs.getString(GifPreferences.KEY_KLIPY, null))
            assertEquals("enc:legacy-secret", prefs.getString("${GifPreferences.KEY_KLIPY}_enc", null))
        } finally {
            AndroidGifSecretStore.invalidateCachedPlaintext()
        }
    }
}
