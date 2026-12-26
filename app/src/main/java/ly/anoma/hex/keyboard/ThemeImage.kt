package ly.anoma.hex.keyboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.graphics.scale
import java.io.File
import java.io.IOException
import kotlin.math.max

/** The Transparent theme's picture: the one the user picked, copied into the app's private storage so the
 * keyboard never needs the gallery's permission, a link to it or the original to stay where it was. */
internal object ThemeImage {
    /** The copy's longest side: a keyboard is a strip of the screen, and a bigger bitmap only costs memory. */
    internal const val LONGEST = 1600
    private const val SAMPLE = 24

    /** Computes scaled dimensions capped at [longestLimit] keeping aspect ratio, or null if no resize is needed. */
    internal fun computeTargetSize(width: Int, height: Int, longestLimit: Int = LONGEST): Pair<Int, Int>? {
        if (width <= 0 || height <= 0 || longestLimit <= 0) return null
        val longest = max(width, height)
        if (longest <= longestLimit) return null
        val targetW = ((width.toLong() * longestLimit) / longest).toInt().coerceAtLeast(1)
        val targetH = ((height.toLong() * longestLimit) / longest).toInt().coerceAtLeast(1)
        return targetW to targetH
    }

    /** Copies the picture at [uri] into private storage, smaller, and records it in [settings]. Does disk and
     * decoding work: call it off the main thread. Returns false, changing nothing, when it cannot be read. */
    fun import(context: Context, uri: Uri, settings: ThemeSettings): Boolean {
        val bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                computeTargetSize(info.size.width, info.size.height)?.let { (targetW, targetH) ->
                    decoder.setTargetSize(targetW, targetH)
                }
            }
        } catch (_: IOException) { return false } catch (_: SecurityException) { return false } catch (_: RuntimeException) { return false } catch (_: OutOfMemoryError) { return false }
        val dir = File(context.filesDir, "theme").apply { mkdirs() }
        // A new name each time, so the keyboard sees a different picture even when its path would match.
        val file = File(dir, "background-${System.currentTimeMillis()}.jpg")
        val luma = try {
            try {
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            } catch (_: IOException) {
                file.delete()
                return false
            }
            luminanceOf(bitmap)
        } finally {
            bitmap.recycle()
        }
        settings.setImage(file.absolutePath, luma)
        dir.listFiles()?.forEach { if (it != file) it.delete() }
        return true
    }

    /** Forgets the picture and deletes its copy. */
    fun remove(context: Context, settings: ThemeSettings) {
        settings.clearImage()
        KeyboardLook.clearBitmapCache()
        File(context.filesDir, "theme").listFiles()?.forEach { it.delete() }
    }

    private fun luminanceOf(bitmap: Bitmap): Float {
        val small = bitmap.scale(SAMPLE, SAMPLE)
        try {
            val pixels = IntArray(SAMPLE * SAMPLE)
            small.getPixels(pixels, 0, SAMPLE, 0, 0, SAMPLE, SAMPLE)
            return meanLuminance(pixels).toFloat()
        } finally {
            if (small !== bitmap) small.recycle()
        }
    }
}
