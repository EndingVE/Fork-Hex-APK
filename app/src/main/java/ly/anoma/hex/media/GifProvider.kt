package ly.anoma.hex.media

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import ly.anoma.hex.BuildConfig

internal data class GifVariant(
    val url: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
)

internal data class GifItem(
    val id: String,
    val title: String,
    val previewWebp: GifVariant?,
    val previewGif: GifVariant?,
    val shareWebp: GifVariant?,
    val shareGif: GifVariant?,
    val shareUrl: String,
)

internal data class GifSearchResult(
    val items: List<GifItem>,
    val providerName: String,
    val attributionText: String,
    val nextPage: String?,
)

internal interface GifProvider {
    val name: String
    val attributionText: String

    fun trending(page: String? = null, limit: Int = 24, locale: String = "es"): GifSearchResult?

    fun search(query: String, page: String? = null, limit: Int = 24, locale: String = "es"): GifSearchResult?
}

internal object GifHttp {
    const val MAX_RESPONSE_BYTES = 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 5_000

    data class Response(val status: Int, val body: String)

    fun query(params: List<Pair<String, String>>): String = params.joinToString("&") { (key, value) ->
        encode(key) + "=" + encode(value)
    }

    fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    fun getJson(url: URL, requiredHttpsHost: String, allowLoopbackHttp: Boolean): Response? {
        if (!allowedEndpoint(url, requiredHttpsHost, allowLoopbackHttp)) return null
        val conn = runCatching { url.openConnection() as? HttpURLConnection }.getOrNull() ?: return null
        return try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "HexAndroid/1")
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            Response(status, stream?.use { readBounded(it, MAX_RESPONSE_BYTES) } ?: "")
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun allowedEndpoint(url: URL, requiredHttpsHost: String, allowLoopbackHttp: Boolean): Boolean {
        if (url.userInfo != null) return false
        val host = url.host.lowercase(Locale.ROOT)
        val loopback = allowLoopbackHttp && url.protocol == "http" && (host == "127.0.0.1" || host == "localhost")
        val production = url.protocol == "https" && host == requiredHttpsHost && url.port in listOf(-1, 443)
        return production || loopback
    }

    fun readBounded(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = stream.read(buffer, 0, minOf(buffer.size, remaining))
            if (read == -1) break
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }
}

internal class GifPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("gif_prefs", Context.MODE_PRIVATE)

    var customKlipyKey: String?
        get() = prefs.getString(KEY_KLIPY, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) = putKey(KEY_KLIPY, value)

    var customGiphyKey: String?
        get() = prefs.getString(KEY_GIPHY, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) = putKey(KEY_GIPHY, value)

    private fun putKey(key: String, value: String?) {
        val clean = value?.trim()?.takeIf { it.isNotEmpty() }
        val editor = prefs.edit()
        if (clean == null) editor.remove(key) else editor.putString(key, clean)
        editor.apply()
    }

    val effectiveKlipyKey: String?
        get() = customKlipyKey ?: BuildConfig.KLIPY_API_KEY.trim().takeIf { it.isNotEmpty() }

    val effectiveGiphyKey: String?
        get() = customGiphyKey ?: BuildConfig.GIPHY_API_KEY.trim().takeIf { it.isNotEmpty() }

    private companion object {
        const val KEY_KLIPY = "custom_klipy_key"
        const val KEY_GIPHY = "custom_giphy_key"
    }
}

internal class GifProviderRouter(
    private val primary: GifProvider?,
    private val fallback: GifProvider?,
) : GifProvider {
    override val name = "router"
    override val attributionText = primary?.attributionText ?: fallback?.attributionText ?: ""

    override fun trending(page: String?, limit: Int, locale: String): GifSearchResult? =
        withFallback { it.trending(page, limit, locale) }

    override fun search(query: String, page: String?, limit: Int, locale: String): GifSearchResult? =
        withFallback { it.search(query, page, limit, locale) }

    private inline fun withFallback(call: (GifProvider) -> GifSearchResult?): GifSearchResult? {
        primary?.let { provider ->
            val result = runCatching { call(provider) }.getOrNull()
            if (result != null) return result
        }
        fallback?.let { provider ->
            return runCatching { call(provider) }.getOrNull()
        }
        return null
    }

    companion object {
        fun fromPreferences(preferences: GifPreferences): GifProviderRouter = GifProviderRouter(
            primary = KlipyGifProvider(apiKeyProvider = { preferences.effectiveKlipyKey }),
            fallback = GiphyGifProvider(apiKeyProvider = { preferences.effectiveGiphyKey }),
        )
    }
}
