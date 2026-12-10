package ly.anoma.hex.emoji

import android.util.LruCache
import ly.anoma.hex.media.GifCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

internal data class KitchenMashup(
    val left: String,
    val right: String,
    val url: String,
    val description: String,
)

internal class EmojiKitchenCatalog(
    val entries: List<KitchenMashup>,
) {
    private val byNormalizedEmoji: Map<String, List<KitchenMashup>>
    private val byPair: Map<Pair<String, String>, KitchenMashup>

    init {
        val grouped = LinkedHashMap<String, MutableList<KitchenMashup>>()
        val pairs = LinkedHashMap<Pair<String, String>, KitchenMashup>()
        for (entry in entries) {
            val lNorm = normalizeEmoji(entry.left)
            val rNorm = normalizeEmoji(entry.right)
            if (lNorm.isEmpty() || rNorm.isEmpty()) continue
            grouped.getOrPut(lNorm) { ArrayList() }.add(entry)
            if (rNorm != lNorm) {
                grouped.getOrPut(rNorm) { ArrayList() }.add(entry)
            }
            pairs.putIfAbsent(lNorm to rNorm, entry)
        }
        byNormalizedEmoji = grouped
        byPair = pairs
    }

    fun mashupsFor(
        primary: String,
        secondary: String? = null,
        limit: Int = 12,
    ): List<KitchenMashup> {
        if (limit <= 0 || primary.isEmpty()) return emptyList()
        val pNorm = normalizeEmoji(primary)
        if (pNorm.isEmpty()) return emptyList()

        val result = ArrayList<KitchenMashup>(minOf(limit, 16))
        val seenUrls = HashSet<String>()

        val sNorm = secondary?.let(::normalizeEmoji)?.takeIf { it.isNotEmpty() }
        if (sNorm != null) {
            byPair[pNorm to sNorm]?.let { match ->
                if (seenUrls.add(match.url)) result.add(match)
            }
            if (result.size < limit && sNorm != pNorm) {
                byPair[sNorm to pNorm]?.let { reverse ->
                    if (seenUrls.add(reverse.url)) result.add(reverse)
                }
            }
        }

        if (result.size < limit) {
            val candidates = byNormalizedEmoji[pNorm].orEmpty()
            // Prioritize mashups where primary is on the left, then on the right.
            for (item in candidates) {
                if (normalizeEmoji(item.left) == pNorm && seenUrls.add(item.url)) {
                    result.add(item)
                    if (result.size >= limit) return result
                }
            }
            for (item in candidates) {
                if (seenUrls.add(item.url)) {
                    result.add(item)
                    if (result.size >= limit) return result
                }
            }
        }
        return result
    }

    fun hasMashupsFor(emoji: String): Boolean {
        val norm = normalizeEmoji(emoji)
        return norm.isNotEmpty() && byNormalizedEmoji.containsKey(norm)
    }

    companion object {
        val EMPTY = EmojiKitchenCatalog(emptyList())

        private const val GSTATIC_PREFIX = "https://www.gstatic.com/android/keyboard/emojikitchen"
        private const val VARIATION_SELECTOR_16 = 0xFE0F
        private val DATE_REGEX = Regex("^\\d{8}$")

        // Emojis whose canonical gstatic Emoji Kitchen folder retains -ufe0f.
        private val PRESERVE_FE0F_BASES = setOf(0x2764, 0x2601, 0x263A, 0x2744)

        fun normalizeEmoji(emoji: String): String {
            if (emoji.isEmpty()) return ""
            val sb = StringBuilder(emoji.length)
            var i = 0
            while (i < emoji.length) {
                val cp = emoji.codePointAt(i)
                val charCount = Character.charCount(cp)
                if (cp != VARIATION_SELECTOR_16) {
                    sb.appendCodePoint(cp)
                }
                i += charCount
            }
            return sb.toString()
        }

        fun toCodepointSlug(emoji: String, stripFe0f: Boolean = shouldStripFe0f(emoji)): String {
            if (emoji.isEmpty()) return ""
            val parts = ArrayList<String>(4)
            var i = 0
            while (i < emoji.length) {
                val cp = emoji.codePointAt(i)
                val charCount = Character.charCount(cp)
                if (!stripFe0f || cp != VARIATION_SELECTOR_16) {
                    parts.add("u" + Integer.toHexString(cp).lowercase(Locale.ROOT))
                }
                i += charCount
            }
            return parts.joinToString("-")
        }

        private fun shouldStripFe0f(emoji: String): Boolean {
            if (emoji.isEmpty()) return true
            val first = emoji.codePointAt(0)
            return first !in PRESERVE_FE0F_BASES
        }

        fun buildUrl(date: String, left: String, right: String): String? {
            if (!DATE_REGEX.matches(date)) return null
            val leftCp = toCodepointSlug(left)
            val rightCp = toCodepointSlug(right)
            if (leftCp.isEmpty() || rightCp.isEmpty()) return null
            val url = "$GSTATIC_PREFIX/$date/$leftCp/${leftCp}_$rightCp.png"
            return url.takeIf { EmojiKitchenClient.isAllowedUrl(it) }
        }

        fun load(input: InputStream): EmojiKitchenCatalog {
            val list = ArrayList<KitchenMashup>()
            input.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                reader.forEachLine { rawLine ->
                    val line = rawLine.trim()
                    if (line.isEmpty() || line.startsWith('#')) return@forEachLine
                    val cols = line.split('\t')
                    if (cols.size < 3) return@forEachLine
                    val left = cols[0].trim()
                    val right = cols[1].trim()
                    val third = cols[2].trim()
                    val description = cols.getOrNull(3)?.trim().orEmpty()
                    if (left.isEmpty() || right.isEmpty() || third.isEmpty()) return@forEachLine

                    val url = when {
                        third.startsWith("https://") -> third.takeIf { EmojiKitchenClient.isAllowedUrl(it) }
                        else -> buildUrl(third, left, right)
                    } ?: return@forEachLine

                    list.add(
                        KitchenMashup(
                            left = left,
                            right = right,
                            url = url,
                            description = description.ifEmpty { "$left + $right" },
                        ),
                    )
                }
            }
            return EmojiKitchenCatalog(list)
        }
    }
}

internal class EmojiKitchenClient(maxMemoryKb: Int = DEFAULT_MEMORY_CACHE_KB) {
    private val cache = object : LruCache<String, ByteArray>(maxMemoryKb) {
        override fun sizeOf(key: String, value: ByteArray): Int =
            maxOf(1, (value.size + 1023) / 1024)
    }

    fun getCached(url: String): ByteArray? = cache.get(url)

    fun loadPng(url: String): ByteArray? {
        if (!isAllowedUrl(url)) return null
        cache.get(url)?.let { return it }
        val bytes = downloadPng(url) ?: return null
        cache.put(url, bytes)
        return bytes
    }

    fun clearMemory() {
        cache.evictAll()
    }

    fun prepareSharePng(cacheDir: File, url: String): File? {
        val bytes = loadPng(url) ?: return null
        return GifCache.writeSingleShareFile(cacheDir, bytes, "png")
    }

    companion object {
        const val DEFAULT_MEMORY_CACHE_KB = 8 * 1024
        const val MAX_PNG_BYTES = 2 * 1024 * 1024
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MS = 5_000
        private const val ALLOWED_HOST = "www.gstatic.com"
        private const val ALLOWED_PATH_PREFIX = "/android/keyboard/emojikitchen/"

        private val PNG_MAGIC = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
        )

        fun isAllowedUrl(urlString: String): Boolean {
            val url = runCatching { URL(urlString) }.getOrNull() ?: return false
            if (url.protocol != "https") return false
            if (url.userInfo != null) return false
            if (url.host.lowercase(Locale.ROOT) != ALLOWED_HOST) return false
            if (url.port !in listOf(-1, 443)) return false
            if (url.query != null || url.ref != null) return false
            val path = url.path ?: return false
            if (!path.startsWith(ALLOWED_PATH_PREFIX)) return false
            if (!path.endsWith(".png")) return false
            if (path.contains("..")) return false
            return true
        }

        fun isPng(bytes: ByteArray): Boolean {
            if (bytes.size < PNG_MAGIC.size) return false
            for (i in PNG_MAGIC.indices) {
                if (bytes[i] != PNG_MAGIC[i]) return false
            }
            return true
        }

        fun downloadPng(urlString: String): ByteArray? {
            if (!isAllowedUrl(urlString)) return null
            val url = runCatching { URL(urlString) }.getOrNull() ?: return null
            val conn = runCatching { url.openConnection() as? HttpsURLConnection }.getOrNull() ?: return null
            return try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "HexAndroid/1")
                if (conn.responseCode != 200) return null
                if (conn.contentLengthLong > MAX_PNG_BYTES) return null
                conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer, 0, minOf(buffer.size, MAX_PNG_BYTES - total + 1))
                        if (read == -1) break
                        total += read
                        if (total > MAX_PNG_BYTES) return null
                        out.write(buffer, 0, read)
                    }
                    val bytes = out.toByteArray()
                    bytes.takeIf(::isPng)
                }
            } catch (_: Exception) {
                null
            } finally {
                conn.disconnect()
            }
        }
    }
}
