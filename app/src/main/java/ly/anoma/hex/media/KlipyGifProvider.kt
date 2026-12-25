package ly.anoma.hex.media

import java.net.URL
import java.util.UUID
import ly.anoma.hex.speech.JsonLite

internal class KlipyGifProvider(
    private val apiKeyProvider: () -> String?,
    private val baseUrl: String = "https://api.klipy.com",
    private val allowLoopbackHttp: Boolean = false,
    private val customerId: String = processCustomerId,
) : GifProvider {
    override val name = "klipy"
    override val attributionText = "GIFs by KLIPY"

    override fun trending(page: String?, limit: Int, locale: String): GifSearchResult? =
        request("trending", null, page, limit, locale)

    override fun search(query: String, page: String?, limit: Int, locale: String): GifSearchResult? =
        request("search", query, page, limit, locale)

    private fun request(endpoint: String, query: String?, page: String?, limit: Int, locale: String): GifSearchResult? {
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val pageNumber = page?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val params = mutableListOf(
            "page" to pageNumber.toString(),
            "per_page" to limit.coerceIn(1, 50).toString(),
            "customer_id" to customerId,
            "locale" to locale,
            "format_filter" to "gif,webp",
            "content_filter" to "medium",
        )
        if (query != null) params += "q" to query
        val encodedKey = GifHttp.encode(key)
        val url = runCatching {
            URL("${baseUrl.trimEnd('/')}/api/v1/$encodedKey/gifs/$endpoint?${GifHttp.query(params)}")
        }.getOrNull() ?: return null
        val response = GifHttp.getJson(url, "api.klipy.com", allowLoopbackHttp) ?: return null
        if (response.status != 200) return null
        return parseResult(response.body, pageNumber)
    }

    private fun parseResult(body: String, requestedPage: Int): GifSearchResult? {
        val root = runCatching { JsonLite.parse(body) as? Map<*, *> }.getOrNull() ?: return null
        if (root["result"] == false) return null
        val payload = root["data"]
        val rows: List<*>
        val pagination: Map<*, *>?
        when (payload) {
            is Map<*, *> -> {
                rows = payload["data"] as? List<*> ?: emptyList<Any?>()
                pagination = payload
            }
            is List<*> -> {
                rows = payload
                pagination = null
            }
            else -> return null
        }
        val currentPage = intValue(pagination?.get("current_page")) ?: requestedPage
        val nextPage = if (pagination?.get("has_next") == true) (currentPage + 1).toString() else null
        return GifSearchResult(
            items = rows.mapNotNull { parseItem(it as? Map<*, *>) },
            providerName = name,
            attributionText = attributionText,
            nextPage = nextPage,
        )
    }

    private fun parseItem(row: Map<*, *>?): GifItem? {
        row ?: return null
        val file = row["file"] as? Map<*, *> ?: return null
        val previewWebp = firstVariant(file, listOf("sm", "md", "hd", "xs"), "webp", "image/webp")
        val previewGif = firstVariant(file, listOf("sm", "md", "hd", "xs"), "gif", "image/gif")
        val shareWebp = firstVariant(file, listOf("hd", "md", "sm", "xs"), "webp", "image/webp")
        val shareGif = firstVariant(file, listOf("hd", "md", "sm", "xs"), "gif", "image/gif")
        val id = stringValue(row["id"]) ?: stringValue(row["slug"]) ?: return null
        val slug = (row["slug"] as? String)?.takeIf { it.isNotBlank() }
        val title = (row["title"] as? String)?.takeIf { it.isNotBlank() }
            ?: slug
            ?: id
        val mediaUrl = shareGif?.url ?: shareWebp?.url ?: previewGif?.url ?: previewWebp?.url ?: return null
        val rawShareUrl = stringValue(row["itemurl"])
            ?: stringValue(row["item_url"])
            ?: slug?.let { "https://klipy.com/gifs/" + GifHttp.encode(it).replace("+", "%20") }
            ?: stringValue(row["url"])
        val shareUrl = GifUrlValidator.validatedShareUrl(rawShareUrl, mediaUrl, ALLOWED_SHARE_HOSTS)
        return GifItem(id, title, previewWebp, previewGif, shareWebp, shareGif, shareUrl)
    }

    private fun firstVariant(file: Map<*, *>, sizes: List<String>, format: String, mimeType: String): GifVariant? {
        for (size in sizes) {
            val variant = ((file[size] as? Map<*, *>)?.get(format) as? Map<*, *>).let { variantMap(it, mimeType) }
            if (variant != null) return variant
        }
        return null
    }

    private fun variantMap(map: Map<*, *>?, mimeType: String): GifVariant? {
        map ?: return null
        val url = (map["url"] as? String)?.takeIf { it.startsWith("https://") || it.startsWith("http://127.0.0.1") || it.startsWith("http://localhost") }
            ?: return null
        return GifVariant(
            url = url,
            mimeType = mimeType,
            width = intValue(map["width"]) ?: 0,
            height = intValue(map["height"]) ?: 0,
            sizeBytes = longValue(map["size"]) ?: longValue(map["size_bytes"]) ?: 0L,
        )
    }

    companion object {
        private val ALLOWED_SHARE_HOSTS = setOf("klipy.com")
        private val processCustomerId: String = UUID.randomUUID().toString()
    }
}

private fun stringValue(value: Any?): String? = when (value) {
    is String -> value.takeIf { it.isNotBlank() }
    is Number -> {
        val asDouble = value.toDouble()
        if (asDouble % 1.0 == 0.0) value.toLong().toString() else asDouble.toString()
    }
    else -> null
}

private fun intValue(value: Any?): Int? = when (value) {
    is Number -> value.toInt()
    is String -> value.toIntOrNull()
    else -> null
}

private fun longValue(value: Any?): Long? = when (value) {
    is Number -> value.toLong()
    is String -> value.toLongOrNull()
    else -> null
}
