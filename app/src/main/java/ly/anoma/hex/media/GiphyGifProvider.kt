package ly.anoma.hex.media

import java.net.URL
import ly.anoma.hex.speech.JsonLite

internal class GiphyGifProvider(
    private val apiKeyProvider: () -> String?,
    private val baseUrl: String = "https://api.giphy.com",
    private val allowLoopbackHttp: Boolean = false,
) : GifProvider {
    override val name = "giphy"
    override val attributionText = "Powered by GIPHY"

    override fun trending(page: String?, limit: Int, locale: String): GifSearchResult? =
        request("trending", null, page, limit, locale)

    override fun search(query: String, page: String?, limit: Int, locale: String): GifSearchResult? =
        request("search", query, page, limit, locale)

    private fun request(endpoint: String, query: String?, page: String?, limit: Int, locale: String): GifSearchResult? {
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val offset = page?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val params = mutableListOf(
            "api_key" to key,
            "limit" to limit.coerceIn(1, 50).toString(),
            "offset" to offset.toString(),
            "rating" to "pg",
            "lang" to locale,
        )
        if (query != null) params += "q" to query
        val url = runCatching {
            URL("${baseUrl.trimEnd('/')}/v1/gifs/$endpoint?${GifHttp.query(params)}")
        }.getOrNull() ?: return null
        val response = GifHttp.getJson(url, "api.giphy.com", allowLoopbackHttp) ?: return null
        if (response.status != 200) return null
        return parseResult(response.body)
    }

    private fun parseResult(body: String): GifSearchResult? {
        val root = runCatching { JsonLite.parse(body) as? Map<*, *> }.getOrNull() ?: return null
        val rows = root["data"] as? List<*> ?: return null
        val pagination = root["pagination"] as? Map<*, *>
        val count = intValue(pagination?.get("count")) ?: rows.size
        val offset = intValue(pagination?.get("offset")) ?: 0
        val total = intValue(pagination?.get("total_count")) ?: (offset + count)
        val nextPage = if (count > 0 && offset + count < total) (offset + count).toString() else null
        return GifSearchResult(
            items = rows.mapNotNull { parseItem(it as? Map<*, *>) },
            providerName = name,
            attributionText = attributionText,
            nextPage = nextPage,
        )
    }

    private fun parseItem(row: Map<*, *>?): GifItem? {
        row ?: return null
        val images = row["images"] as? Map<*, *> ?: return null
        val previewWebp = imageVariant(images, listOf("fixed_width_small", "fixed_width", "downsized", "original"), webp = true)
        val previewGif = imageVariant(images, listOf("fixed_width_small", "fixed_width", "downsized", "original"), webp = false)
        val shareWebp = imageVariant(images, listOf("original", "downsized", "fixed_width", "fixed_width_small"), webp = true)
        val shareGif = imageVariant(images, listOf("original", "downsized", "fixed_width", "fixed_width_small"), webp = false)
        val id = stringValue(row["id"]) ?: return null
        val title = (row["title"] as? String)?.takeIf { it.isNotBlank() }
            ?: (row["slug"] as? String)
            ?: id
        val mediaUrl = shareGif?.url ?: shareWebp?.url ?: previewGif?.url ?: previewWebp?.url ?: return null
        val shareUrl = GifUrlValidator.validatedShareUrl(stringValue(row["url"]), mediaUrl, ALLOWED_SHARE_HOSTS)
        return GifItem(id, title, previewWebp, previewGif, shareWebp, shareGif, shareUrl)
    }

    private fun imageVariant(images: Map<*, *>, names: List<String>, webp: Boolean): GifVariant? {
        for (name in names) {
            val image = images[name] as? Map<*, *> ?: continue
            val url = (if (webp) image["webp"] else image["url"]) as? String
            if (url.isNullOrBlank()) continue
            return GifVariant(
                url = url,
                mimeType = if (webp) "image/webp" else "image/gif",
                width = intValue(image["width"]) ?: 0,
                height = intValue(image["height"]) ?: 0,
                sizeBytes = longValue(if (webp) image["webp_size"] else image["size"]) ?: 0L,
            )
        }
        return null
    }

    private companion object {
        val ALLOWED_SHARE_HOSTS = setOf("giphy.com")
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
