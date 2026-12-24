package ly.anoma.hex.emoji

import android.content.Context
import androidx.annotation.StringRes
import java.nio.charset.StandardCharsets
import ly.anoma.hex.R

internal enum class EmojiPack(
    val id: String,
    val label: String,
    val subtitle: String,
    val url: String?,
    val exactSizeBytes: Long,
    val sha256: String?,
    val extension: String,
    val licenseNote: String,
) {
    System("system", "Sistema", "Fuente de Android", null, 0L, null, "", "Sistema"),
    Tossface(
        "tossface",
        "Tossface",
        "Estilo limpio tipo iOS · 6 MB",
        "https://github.com/toss/tossface/releases/download/v1.6.1/TossFaceFontWeb.otf",
        6_042_748L,
        "e99b8642c24631f550aaa90644a17dc164367a79fc7c1584b1ea254b41db770b",
        "otf",
        "Tossface Free License",
    ),
    FluentColor(
        "fluent_color",
        "Fluent 3D/Color",
        "Microsoft Fluent · 88 MB",
        "https://raw.githubusercontent.com/tetunori/fluent-emoji-webfont/b7fc5ad4ceb3c7d665087040073d4b64490af96f/dist/FluentEmojiColor.ttf",
        87_758_820L,
        "6292f3ff969d800d55486e01b293248ccd9ee71a17e4f9770b4abea13d9cad25",
        "ttf",
        "MIT (Microsoft Fluent Emoji)",
    ),
    NotoColor(
        "noto_color",
        "Noto Color Vector",
        "Google COLRv1 · 25 MB",
        "https://raw.githubusercontent.com/google/fonts/142c8963e7606b510c93a644c82a4c4cdeae6ef9/ofl/notocoloremoji/NotoColorEmoji-Regular.ttf",
        25_332_736L,
        "4d82a18d8d95f60ba883ce242bbadbf84a576e987745dd7ba38d71c67cff2d73",
        "ttf",
        "SIL OFL 1.1",
    ),
    Twemoji(
        "twemoji",
        "Twemoji",
        "Ligero y nítido · 1.5 MB",
        "https://github.com/mozilla/twemoji-colr/releases/download/v0.7.0/Twemoji.Mozilla.ttf",
        1_474_284L,
        "6d90152ee0d29e82fe2a87793af5aa4b7ad13e6538360889e141e81ed299ee8e",
        "ttf",
        "CC-BY 4.0",
    ),
    Custom(
        "custom",
        "Fuente .ttf propia",
        "Importa AppleColorEmoji u otro .ttf",
        null,
        0L,
        null,
        "ttf",
        "Archivo del usuario",
    );

    val approxSizeBytes: Long get() = exactSizeBytes

    val downloadable: Boolean get() = url != null

    val fileName: String get() = "$id.$extension"

    companion object {
        fun fromId(id: String?): EmojiPack? = entries.firstOrNull { it.id == id }
    }
}

internal fun EmojiPack.displayLabel(context: Context): String = when (this) {
    EmojiPack.System -> context.getString(R.string.emoji_pack_system_label)
    EmojiPack.Custom -> context.getString(R.string.emoji_pack_custom_label)
    else -> label
}

@StringRes
internal fun EmojiPack.subtitleRes(): Int = when (this) {
    EmojiPack.System -> R.string.emoji_pack_system_subtitle
    EmojiPack.Tossface -> R.string.emoji_pack_tossface_subtitle
    EmojiPack.FluentColor -> R.string.emoji_pack_fluent_subtitle
    EmojiPack.NotoColor -> R.string.emoji_pack_noto_subtitle
    EmojiPack.Twemoji -> R.string.emoji_pack_twemoji_subtitle
    EmojiPack.Custom -> R.string.emoji_pack_custom_subtitle
}

internal fun EmojiPack.displayLicense(context: Context): String = when (this) {
    EmojiPack.System -> context.getString(R.string.emoji_pack_system_license)
    EmojiPack.Custom -> context.getString(R.string.emoji_pack_custom_license)
    else -> licenseNote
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
