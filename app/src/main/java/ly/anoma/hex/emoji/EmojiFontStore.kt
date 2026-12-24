package ly.anoma.hex.emoji

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/** On-demand downloader, custom .ttf importer, and cached Typeface loader for emoji packs. */
internal object EmojiFontStore {
    private const val PACKS_DIR_NAME = "emoji_packs"
    private const val CUSTOM_FONT_FILE_NAME = "custom_emoji.ttf"
    private const val MAX_FONT_BYTES = 120L * 1024 * 1024
    private const val FREE_SPACE_MARGIN_BYTES = 32_000_000L
    private const val HEADER_INSPECT_BYTES = 4096
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val MAX_REDIRECTS = 6

    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "raw.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    sealed interface State {
        data object NotInstalled : State
        data class Downloading(val progress: Float) : State
        data class Installed(val file: File, val sizeBytes: Long) : State
        data class Failed(val message: String) : State
    }

    sealed interface ImportResult {
        data class Ok(val file: File, val tables: Set<String>) : ImportResult
        data class Error(val reason: String) : ImportResult
    }

    private class DownloadJob(
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var connection: HttpsURLConnection? = null,
        @Volatile var thread: Thread? = null,
    )

    private data class CachedTypeface(
        val lastModified: Long,
        val sizeBytes: Long,
        val typeface: Typeface,
    )

    private val stateLock = Any()
    private val packLocks = EmojiPack.entries.associateWith { Any() }
    private val cacheLocks = EmojiPack.entries.associateWith { Any() }
    private val activeJobs = ConcurrentHashMap<EmojiPack, DownloadJob>()
    private val typefaceCache = ConcurrentHashMap<EmojiPack, CachedTypeface>()
    private val typefaceExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Hex emoji typeface").apply { isDaemon = true }
    }

    private val mutableStates = MutableStateFlow(
        EmojiPack.entries.associateWith<EmojiPack, State> { State.NotInstalled },
    )
    val states: StateFlow<Map<EmojiPack, State>> = mutableStates.asStateFlow()

    fun stateFor(pack: EmojiPack): State = mutableStates.value[pack] ?: State.NotInstalled

    internal fun downloadsDir(context: Context): File =
        File(context.applicationContext.noBackupFilesDir, PACKS_DIR_NAME)

    internal fun customFontFile(context: Context): File =
        File(File(context.applicationContext.filesDir, PACKS_DIR_NAME), CUSTOM_FONT_FILE_NAME)

    internal fun packFile(context: Context, pack: EmojiPack): File? = when {
        pack == EmojiPack.System -> null
        pack == EmojiPack.Custom -> customFontFile(context)
        else -> File(downloadsDir(context), pack.fileName)
    }

    fun isInstalled(context: Context, pack: EmojiPack): Boolean {
        if (pack == EmojiPack.System) return true
        val file = packFile(context, pack) ?: return false
        return file.isFile && file.length() > 0L
    }

    fun refreshStates(context: Context) {
        val app = context.applicationContext
        synchronized(stateLock) {
            val next = mutableStates.value.toMutableMap()
            for (pack in EmojiPack.entries) {
                if (pack == EmojiPack.System) {
                    next[pack] = State.NotInstalled
                } else if (!activeJobs.containsKey(pack)) {
                    val file = packFile(app, pack)
                    next[pack] = when {
                        file != null && file.isFile && file.length() > 0L ->
                            State.Installed(file, file.length())
                        next[pack] is State.Failed -> next[pack]!!
                        else -> State.NotInstalled
                    }
                }
            }
            mutableStates.value = next
        }
    }

    fun download(context: Context, pack: EmojiPack) {
        val url = pack.url ?: return
        val app = context.applicationContext
        val job = DownloadJob()
        synchronized(stateLock) {
            val existing = packFile(app, pack)
            if (existing != null && existing.isFile && existing.length() > 0L) {
                updateState(pack, State.Installed(existing, existing.length()))
                return
            }
            if (activeJobs.putIfAbsent(pack, job) != null) return
            updateState(pack, State.Downloading(0f))
        }
        Thread({
            job.thread = Thread.currentThread()
            var result: State = State.Failed("Error al descargar el paquete")
            try {
                synchronized(packLocks.getValue(pack)) {
                    result = runDownload(app, pack, url, job)
                }
            } finally {
                activeJobs.remove(pack, job)
                updateState(pack, result)
            }
        }, "Hex emoji download (${pack.id})").start()
    }

    fun cancelDownload(pack: EmojiPack) {
        val job = activeJobs[pack] ?: return
        job.cancelled.set(true)
        runCatching { job.connection?.disconnect() }
    }

    fun delete(context: Context, pack: EmojiPack) {
        if (pack == EmojiPack.System) return
        if (pack == EmojiPack.Custom) {
            removeCustomFont(context)
            return
        }
        val app = context.applicationContext
        activeJobs[pack]?.let { job ->
            job.cancelled.set(true)
            runCatching { job.connection?.disconnect() }
            runCatching { job.thread?.join(5_000) }
        }
        synchronized(packLocks.getValue(pack)) {
            synchronized(cacheLocks.getValue(pack)) {
                val target = packFile(app, pack)
                target?.delete()
                target?.let { File(it.parentFile, "${it.name}.part").delete() }
                typefaceCache.remove(pack)
                updateState(pack, State.NotInstalled)
            }
        }
    }

    fun importCustomFont(context: Context, uri: Uri): ImportResult {
        val app = context.applicationContext
        val target = customFontFile(app)
        val dir = target.parentFile ?: return ImportResult.Error("Directorio de destino no disponible")
        if (!dir.exists() && !dir.mkdirs()) {
            return ImportResult.Error("No se pudo preparar la carpeta de fuentes")
        }
        val temp = File(dir, "$CUSTOM_FONT_FILE_NAME.part")
        temp.delete()
        return try {
            val stream = app.contentResolver.openInputStream(uri)
                ?: return ImportResult.Error("No se pudo abrir el archivo seleccionado")
            var total = 0L
            stream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > MAX_FONT_BYTES) {
                            return ImportResult.Error("La fuente supera el límite de 120 MB")
                        }
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            }
            if (total <= 0L) {
                return ImportResult.Error("El archivo está vacío")
            }

            val header = readHeader(temp)
            val tables = OpenTypeColorInspector.detectColorTables(header)
            if (!OpenTypeColorInspector.isAndroidColorFont(tables)) {
                val reason = if ("SVG " in tables) {
                    "Fuente OpenType-SVG no compatible con Android (requiere COLR/CPAL, CBDT/CBLC o sbix)"
                } else {
                    "El archivo no es una fuente OpenType de emojis a color válida"
                }
                return ImportResult.Error(reason)
            }

            val validFont = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { Font.Builder(temp).build() }.isSuccess
            } else {
                runCatching { Typeface.createFromFile(temp) }.isSuccess
            }
            if (!validFont) {
                return ImportResult.Error("Archivo de fuente corrupto o ilegible")
            }

            synchronized(packLocks.getValue(EmojiPack.Custom)) {
                synchronized(cacheLocks.getValue(EmojiPack.Custom)) {
                    moveReplacing(temp, target)
                    typefaceCache.remove(EmojiPack.Custom)
                    updateState(EmojiPack.Custom, State.Installed(target, target.length()))
                }
            }
            ImportResult.Ok(target, tables)
        } catch (e: Exception) {
            ImportResult.Error(e.message?.takeIf { it.isNotBlank() } ?: "Error al importar la fuente")
        } finally {
            temp.delete()
        }
    }

    fun removeCustomFont(context: Context) {
        val target = customFontFile(context.applicationContext)
        synchronized(packLocks.getValue(EmojiPack.Custom)) {
            synchronized(cacheLocks.getValue(EmojiPack.Custom)) {
                target.delete()
                File(target.parentFile, "$CUSTOM_FONT_FILE_NAME.part").delete()
                typefaceCache.remove(EmojiPack.Custom)
                updateState(EmojiPack.Custom, State.NotInstalled)
            }
        }
    }

    /** Memory-cache lookup only; never touches disk or invokes Font.Builder / Typeface.createFromFile. */
    fun cachedTypefaceFor(context: Context, pack: EmojiPack): Typeface? {
        if (pack == EmojiPack.System) return null
        return typefaceCache[pack]?.typeface
    }

    /** Loads the emoji pack typeface on a background executor and invokes [onReady] on the main thread. */
    fun loadTypefaceAsync(context: Context, pack: EmojiPack, onReady: (Typeface?) -> Unit) {
        val mainHandler = Handler(Looper.getMainLooper())
        if (pack == EmojiPack.System) {
            mainHandler.post { onReady(null) }
            return
        }
        val app = context.applicationContext
        typefaceExecutor.execute {
            val loaded = typefaceFor(app, pack)
            mainHandler.post { onReady(loaded) }
        }
    }

    fun typefaceFor(context: Context, pack: EmojiPack): Typeface? {
        if (pack == EmojiPack.System) return null
        val app = context.applicationContext
        synchronized(cacheLocks.getValue(pack)) {
            val file = packFile(app, pack)
            if (file == null || !file.isFile || file.length() <= 0L) {
                typefaceCache.remove(pack)
                return null
            }
            val mtime = file.lastModified()
            val size = file.length()
            typefaceCache[pack]?.let { cached ->
                if (cached.lastModified == mtime && cached.sizeBytes == size) {
                    return cached.typeface
                }
            }
            val built = buildTypeface(file) ?: return null
            typefaceCache[pack] = CachedTypeface(mtime, size, built)
            return built
        }
    }

    private fun buildTypeface(file: File): Typeface? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val customFallback = runCatching {
                val font = Font.Builder(file).build()
                val family = FontFamily.Builder(font).build()
                Typeface.CustomFallbackBuilder(family)
                    .setSystemFallback("sans-serif")
                    .build()
            }.getOrNull()
            if (customFallback != null) return customFallback
        }
        return runCatching { Typeface.createFromFile(file) }.getOrNull()
    }

    private fun runDownload(
        context: Context,
        pack: EmojiPack,
        initialUrl: String,
        job: DownloadJob,
    ): State {
        val dir = downloadsDir(context)
        if (!dir.exists() && !dir.mkdirs()) {
            return State.Failed("No se pudo crear la carpeta de descargas")
        }
        val dest = packFile(context, pack) ?: return State.Failed("Paquete sin destino")
        if (dest.isFile && dest.length() > 0L) {
            return State.Installed(dest, dest.length())
        }

        val expectedSize = pack.exactSizeBytes
        val maxAllowedBytes = if (expectedSize > 0L) minOf(expectedSize, MAX_FONT_BYTES) else MAX_FONT_BYTES
        val expectedMin = maxOf(expectedSize, 1L)
        if (dir.usableSpace <= expectedMin + FREE_SPACE_MARGIN_BYTES) {
            return State.Failed("Espacio insuficiente en el dispositivo")
        }

        val part = File(dir, "${dest.name}.part")
        part.delete()
        return try {
            val conn = connect(initialUrl)
            job.connection = conn
            try {
                val contentLength = conn.contentLengthLong
                if (contentLength > maxAllowedBytes) {
                    return State.Failed("El paquete supera el tamaño permitido")
                }
                val requiredSpace = maxOf(contentLength, expectedMin)
                if (dir.usableSpace <= requiredSpace + FREE_SPACE_MARGIN_BYTES) {
                    return State.Failed("Espacio insuficiente en el dispositivo")
                }

                val denom = if (contentLength > 0L) contentLength else expectedMin
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                var lastStep = -1

                conn.inputStream.use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (job.cancelled.get()) {
                                return cancelledState(dest)
                            }
                            val count = input.read(buffer)
                            if (count == -1) break
                            total += count
                            if (total > maxAllowedBytes) {
                                return State.Failed("El paquete supera el tamaño permitido")
                            }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            val fraction = (total.toFloat() / denom.toFloat()).coerceIn(0f, 0.99f)
                            val step = (fraction * 100f).toInt()
                            if (step != lastStep) {
                                lastStep = step
                                updateState(pack, State.Downloading(fraction))
                            }
                        }
                        output.fd.sync()
                    }
                }

                if (job.cancelled.get()) {
                    return cancelledState(dest)
                }

                val actualSha256 = toHexLower(digest.digest())
                verifyDownloadedPack(expectedSize, pack.sha256, total, actualSha256)?.let { error ->
                    return State.Failed(error)
                }

                val header = readHeader(part)
                if (!OpenTypeColorInspector.isAndroidColorFont(header)) {
                    return State.Failed("Fuente incompatible: no contiene tablas de emoji a color")
                }

                synchronized(cacheLocks.getValue(pack)) {
                    moveReplacing(part, dest)
                    typefaceCache.remove(pack)
                }
                State.Installed(dest, dest.length())
            } finally {
                job.connection = null
                conn.disconnect()
            }
        } catch (e: Exception) {
            if (job.cancelled.get()) {
                cancelledState(dest)
            } else {
                State.Failed(e.message?.takeIf { it.isNotBlank() } ?: "Error de red al descargar")
            }
        } finally {
            part.delete()
        }
    }

    internal fun verifyDownloadedPack(
        expectedSizeBytes: Long,
        expectedSha256: String?,
        actualSizeBytes: Long,
        actualSha256Hex: String,
    ): String? {
        if (actualSizeBytes <= 0L) {
            return "Descarga vacía"
        }
        if (expectedSizeBytes <= 0L || actualSizeBytes != expectedSizeBytes) {
            return "Tamaño del paquete no coincide con el esperado"
        }
        val pinned = expectedSha256?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            ?: return "Paquete sin firma SHA-256 verificable"
        if (actualSha256Hex != pinned) {
            return "La verificación SHA-256 del paquete falló"
        }
        return null
    }

    internal fun toHexLower(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun cancelledState(dest: File): State =
        if (dest.isFile && dest.length() > 0L) State.Installed(dest, dest.length()) else State.NotInstalled

    private fun readHeader(file: File): ByteArray {
        val targetLen = minOf(HEADER_INSPECT_BYTES.toLong(), file.length()).toInt()
        if (targetLen <= 0) return ByteArray(0)
        val buffer = ByteArray(targetLen)
        var offset = 0
        file.inputStream().use { input ->
            while (offset < targetLen) {
                val read = input.read(buffer, offset, targetLen - offset)
                if (read == -1) break
                offset += read
            }
        }
        return if (offset == targetLen) buffer else buffer.copyOf(offset)
    }

    private fun updateState(pack: EmojiPack, state: State) {
        synchronized(stateLock) {
            mutableStates.value = mutableStates.value.toMutableMap().apply { put(pack, state) }
        }
    }

    private fun moveReplacing(part: File, dest: File) {
        try {
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun connect(initialUrl: String): HttpsURLConnection {
        var target = URL(initialUrl)
        repeat(MAX_REDIRECTS) {
            val host = target.host.lowercase(Locale.ROOT)
            check(
                target.protocol == "https" &&
                    target.userInfo == null &&
                    target.port in listOf(-1, 443) &&
                    host in ALLOWED_HOSTS,
            ) { "Host no permitido: $host" }
            val http = target.openConnection() as HttpsURLConnection
            try {
                http.instanceFollowRedirects = false
                http.connectTimeout = CONNECT_TIMEOUT_MS
                http.readTimeout = READ_TIMEOUT_MS
                http.setRequestProperty("User-Agent", "HexEmojiDownloader/1")
                http.setRequestProperty("Accept-Encoding", "identity")
                when (http.responseCode) {
                    200 -> return http
                    301, 302, 303, 307, 308 -> {
                        val location = checkNotNull(http.getHeaderField("Location")) {
                            "Redirección sin cabecera Location"
                        }
                        target = URL(target, location)
                    }
                    else -> error("Host de fuentes no disponible (HTTP ${http.responseCode})")
                }
            } catch (e: Exception) {
                http.disconnect()
                throw e
            }
            http.disconnect()
        }
        error("Demasiadas redirecciones al descargar fuente")
    }
}
