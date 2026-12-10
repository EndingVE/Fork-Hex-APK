package ly.anoma.hex.emoji

import java.nio.charset.StandardCharsets

internal enum class EmojiPack(
    val id: String,
    val label: String,
    val subtitle: String,
    val url: String?,
    val approxSizeBytes: Long,
    val extension: String,
    val licenseNote: String,
) {
    System("system", "Sistema", "Fuente de Android", null, 0L, "", "Sistema"),
    Tossface(
        "tossface",
        "Tossface",
        "Estilo limpio tipo iOS · 6 MB",
        "https://github.com/toss/tossface/releases/download/v1.6.1/TossFaceFontWeb.otf",
        6_042_748L,
        "otf",
        "Tossface Free License",
    ),
    FluentColor(
        "fluent_color",
        "Fluent 3D/Color",
        "Microsoft Fluent · 88 MB",
        "https://raw.githubusercontent.com/tetunori/fluent-emoji-webfont/b7fc5ad4ceb3c7d665087040073d4b64490af96f/dist/FluentEmojiColor.ttf",
        87_758_820L,
        "ttf",
        "MIT (Microsoft Fluent Emoji)",
    ),
    NotoColor(
        "noto_color",
        "Noto Color Vector",
        "Google COLRv1 · 25 MB",
        "https://raw.githubusercontent.com/google/fonts/main/ofl/notocoloremoji/NotoColorEmoji-Regular.ttf",
        25_332_736L,
        "ttf",
        "SIL OFL 1.1",
    ),
    Twemoji(
        "twemoji",
        "Twemoji",
        "Ligero y nítido · 1.5 MB",
        "https://github.com/mozilla/twemoji-colr/releases/download/v0.7.0/Twemoji.Mozilla.ttf",
        1_474_284L,
        "ttf",
        "CC-BY 4.0",
    ),
    Custom(
        "custom",
        "Fuente .ttf propia",
        "Importa AppleColorEmoji u otro .ttf",
        null,
        0L,
        "ttf",
        "Archivo del usuario",
    );

    val downloadable: Boolean get() = url != null

    val fileName: String get() = "$id.$extension"

    companion object {
        fun fromId(id: String?): EmojiPack? = entries.firstOrNull { it.id == id }
    }
}

internal object OpenTypeColorInspector {
    private val COLOR_TABLE_TAGS = setOf("CBDT", "CBLC", "COLR", "CPAL", "sbix", "SVG ")

    private const val SFNT_TRUETYPE = 0x00010000
    private const val SFNT_OTTO = 0x4F54544F
    private const val SFNT_TRUE = 0x74727565
    private const val HEADER_SIZE = 12
    private const val TABLE_RECORD_SIZE = 16

    fun detectColorTables(bytes: ByteArray): Set<String> {
        if (bytes.size < HEADER_SIZE) return emptySet()
        val version = readIntBE(bytes, 0)
        if (version != SFNT_TRUETYPE && version != SFNT_OTTO && version != SFNT_TRUE) {
            return emptySet()
        }
        val numTables = readUShortBE(bytes, 4)
        if (numTables <= 0) return emptySet()
        val maxReadable = (bytes.size - HEADER_SIZE) / TABLE_RECORD_SIZE
        val count = minOf(numTables, maxReadable)
        if (count <= 0) return emptySet()

        val found = LinkedHashSet<String>()
        for (i in 0 until count) {
            val offset = HEADER_SIZE + i * TABLE_RECORD_SIZE
            val tag = String(bytes, offset, 4, StandardCharsets.US_ASCII)
            if (tag in COLOR_TABLE_TAGS) {
                found.add(tag)
            }
        }
        return found
    }

    fun isAndroidColorFont(tables: Set<String>): Boolean =
        ("CBDT" in tables && "CBLC" in tables) ||
            ("COLR" in tables && "CPAL" in tables) ||
            "sbix" in tables

    fun isAndroidColorFont(bytes: ByteArray): Boolean =
        isAndroidColorFont(detectColorTables(bytes))

    private fun readIntBE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readUShortBE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or
            (bytes[offset + 1].toInt() and 0xFF)
}
