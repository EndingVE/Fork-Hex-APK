package ly.anoma.hex.emoji

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.storage.StorageManager
import ly.anoma.hex.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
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
    private val STRICT_ASCII_HOST_REGEX =
        Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$")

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
    private val deletingPacks = ConcurrentHashMap.newKeySet<EmojiPack>()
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

    internal fun canStartDownload(pack: EmojiPack): Boolean =
        !deletingPacks.contains(pack) && !activeJobs.containsKey(pack)

    internal fun setDeletingForTest(pack: EmojiPack, deleting: Boolean) {
        if (deleting) deletingPacks.add(pack) else deletingPacks.remove(pack)
    }

    internal fun hasActiveJobForTest(pack: EmojiPack): Boolean = activeJobs.containsKey(pack)

    fun download(context: Context, pack: EmojiPack) {
        val url = pack.url ?: return
        val app = context.applicationContext
        val job = DownloadJob()
        val worker = Thread({
            var result: State = State.Failed(app.getString(R.string.emoji_err_download_failed))
            try {
                synchronized(packLocks.getValue(pack)) {
                    result = runDownload(app, pack, url, job)
                    completeJobIfActive(pack, job, result)
                }
            } finally {
                completeJobIfActive(pack, job, result)
            }
        }, "Hex emoji download (${pack.id})")
        synchronized(stateLock) {
            if (!canStartDownload(pack)) return
            val existing = packFile(app, pack)
            if (existing != null && existing.isFile && existing.length() > 0L) {
                updateState(pack, State.Installed(existing, existing.length()))
                return
            }
            if (activeJobs.putIfAbsent(pack, job) != null) return
            job.thread = worker
            updateState(pack, State.Downloading(0f))
        }
        worker.start()
    }

    private fun completeJobIfActive(pack: EmojiPack, job: DownloadJob, result: State): Boolean =
        synchronized(stateLock) {
            if (activeJobs[pack] === job) {
                mutableStates.value = mutableStates.value.toMutableMap().apply { put(pack, result) }
                activeJobs.remove(pack, job)
                true
            } else {
                false
            }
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
        if (!deletingPacks.add(pack)) return
        try {
            val app = context.applicationContext
            val cancelledJob = synchronized(stateLock) { activeJobs[pack] }
            cancelledJob?.let { job ->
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
                    synchronized(stateLock) {
                        if (cancelledJob != null && activeJobs[pack] === cancelledJob) {
                            activeJobs.remove(pack, cancelledJob)
                        }
                        mutableStates.value = mutableStates.value.toMutableMap().apply { put(pack, State.NotInstalled) }
                    }
                }
            }
        } finally {
            deletingPacks.remove(pack)
        }
    }

    fun importCustomFont(context: Context, uri: Uri): ImportResult {
        val app = context.applicationContext
        val target = customFontFile(app)
        val dir = target.parentFile ?: return ImportResult.Error(app.getString(R.string.emoji_err_target_unavailable))
        if (!dir.exists() && !dir.mkdirs()) {
            return ImportResult.Error(app.getString(R.string.emoji_err_mkdir_fonts))
        }
        val temp = File(dir, "$CUSTOM_FONT_FILE_NAME.part")
        temp.delete()
        return try {
            val stream = app.contentResolver.openInputStream(uri)
                ?: return ImportResult.Error(app.getString(R.string.emoji_err_open_file))
            var total = 0L
            stream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > MAX_FONT_BYTES) {
                            return ImportResult.Error(app.getString(R.string.emoji_err_size_limit))
                        }
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            }
            if (total <= 0L) {
                return ImportResult.Error(app.getString(R.string.emoji_err_empty_file))
            }

            val header = readHeader(temp)
            val tables = OpenTypeColorInspector.detectColorTables(header)
            if (!OpenTypeColorInspector.isAndroidColorFont(tables)) {
                val reason = app.getString(
                    if ("SVG " in tables) R.string.emoji_err_svg_unsupported
                    else R.string.emoji_err_invalid_color_font,
                )
                return ImportResult.Error(reason)
            }

            val validFont = runCatching { Font.Builder(temp).build() }.isSuccess
            if (!validFont) {
                return ImportResult.Error(app.getString(R.string.emoji_err_corrupt_font))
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
            ImportResult.Error(e.message?.takeIf { it.isNotBlank() } ?: app.getString(R.string.emoji_err_import_failed))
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
        val customFallback = runCatching {
            val font = Font.Builder(file).build()
            val family = FontFamily.Builder(font).build()
            Typeface.CustomFallbackBuilder(family)
                .setSystemFallback("sans-serif")
                .build()
        }.getOrNull()
        if (customFallback != null) return customFallback
        return runCatching { Typeface.createFromFile(file) }.getOrNull()
    }

    @SuppressLint("UsableSpace")
    private fun availableBytes(context: Context, dir: File): Long {
        val sm = context.getSystemService(StorageManager::class.java)
        if (sm != null) {
            runCatching {
                return sm.getAllocatableBytes(sm.getUuidForPath(dir))
            }
        }
        return dir.usableSpace
    }

    private fun runDownload(
        context: Context,
        pack: EmojiPack,
        initialUrl: String,
        job: DownloadJob,
    ): State {
        val dir = downloadsDir(context)
        if (!dir.exists() && !dir.mkdirs()) {
            return State.Failed(context.getString(R.string.emoji_err_mkdir_downloads))
        }
        val dest = packFile(context, pack) ?: return State.Failed(context.getString(R.string.emoji_err_no_dest))
        if (dest.isFile && dest.length() > 0L) {
            return State.Installed(dest, dest.length())
        }

        val expectedSize = pack.exactSizeBytes
        val maxAllowedBytes = if (expectedSize > 0L) minOf(expectedSize, MAX_FONT_BYTES) else MAX_FONT_BYTES
        val expectedMin = maxOf(expectedSize, 1L)
        if (availableBytes(context, dir) <= expectedMin + FREE_SPACE_MARGIN_BYTES) {
            return State.Failed(context.getString(R.string.emoji_err_low_space))
        }

        val part = File(dir, "${dest.name}.part")
        part.delete()
        return try {
            val conn = connect(initialUrl, job)
            job.connection = conn
            try {
                val contentLength = conn.contentLengthLong
                if (contentLength > maxAllowedBytes) {
                    return State.Failed(context.getString(R.string.emoji_err_pack_too_large))
                }
                val requiredSpace = maxOf(contentLength, expectedMin)
                if (availableBytes(context, dir) <= requiredSpace + FREE_SPACE_MARGIN_BYTES) {
                    return State.Failed(context.getString(R.string.emoji_err_low_space))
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
                                return State.Failed(context.getString(R.string.emoji_err_pack_too_large))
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
                verifyDownloadedPackRes(expectedSize, pack.sha256, total, actualSha256)?.let { errorRes ->
                    return State.Failed(context.getString(errorRes))
                }

                val header = readHeader(part)
                if (!OpenTypeColorInspector.isAndroidColorFont(header)) {
                    return State.Failed(context.getString(R.string.emoji_err_incompatible_font))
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
                State.Failed(e.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.emoji_err_network))
            }
        } finally {
            part.delete()
        }
    }

    internal fun verifyDownloadedPackRes(
        expectedSizeBytes: Long,
        expectedSha256: String?,
        actualSizeBytes: Long,
        actualSha256Hex: String,
    ): Int? {
        if (actualSizeBytes <= 0L) return R.string.emoji_err_empty_download
        if (expectedSizeBytes <= 0L || actualSizeBytes != expectedSizeBytes) return R.string.emoji_err_size_mismatch
        val pinned = expectedSha256?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            ?: return R.string.emoji_err_missing_sha256
        if (actualSha256Hex != pinned) return R.string.emoji_err_sha256_mismatch
        return null
    }

    internal fun verifyDownloadedPack(
        expectedSizeBytes: Long,
        expectedSha256: String?,
        actualSizeBytes: Long,
        actualSha256Hex: String,
    ): String? = when (verifyDownloadedPackRes(expectedSizeBytes, expectedSha256, actualSizeBytes, actualSha256Hex)) {
        R.string.emoji_err_empty_download -> "Download is empty"
        R.string.emoji_err_size_mismatch -> "Pack size does not match expected value"
        R.string.emoji_err_missing_sha256 -> "Pack lacks verifiable SHA-256 signature"
        R.string.emoji_err_sha256_mismatch -> "Pack SHA-256 verification failed"
        else -> null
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

    internal fun isAllowedUrl(target: URL): Boolean {
        if (target.toExternalForm().any { it.code <= 0x1F || it.code == 0x7F }) return false
        val host = target.host.lowercase(Locale.ROOT)
        if (host.isEmpty() || host.length > 253 || !STRICT_ASCII_HOST_REGEX.matches(host)) return false
        val expectedAuthority = if (target.port == -1) host else "$host:${target.port}"
        val authorityMatches = target.authority != null && target.authority.lowercase(Locale.ROOT) == expectedAuthority
        return target.protocol == "https" &&
            target.userInfo == null &&
            target.port in listOf(-1, 443) &&
            authorityMatches &&
            host in ALLOWED_HOSTS
    }

    internal fun parseAllowedInitialUrl(initialUrl: String): URL {
        check(initialUrl.isNotBlank())
        check(initialUrl == initialUrl.trim())
        check(initialUrl.none { it.code <= 0x1F || it.code == 0x7F })
        val target = URL(initialUrl)
        check(isAllowedUrl(target)) { "Host no permitido: ${target.host.lowercase(Locale.ROOT)}" }
        return target
    }

    internal fun resolveAllowedRedirect(base: URL, location: String?): URL {
        val raw = checkNotNull(location) { "Redirección sin cabecera Location" }
        check(raw.isNotBlank())
        check(raw == raw.trim())
        check(raw.none { it.code <= 0x1F || it.code == 0x7F })
        val resolved = URL(base, raw)
        check(isAllowedUrl(resolved)) { "Host no permitido: ${resolved.host.lowercase(Locale.ROOT)}" }
        return resolved
    }

    private fun connect(initialUrl: String, job: DownloadJob): HttpsURLConnection {
        var target = parseAllowedInitialUrl(initialUrl)
        repeat(MAX_REDIRECTS) {
            if (job.cancelled.get()) throw IOException("Download cancelled")
            check(isAllowedUrl(target)) { "Host no permitido: ${target.host.lowercase(Locale.ROOT)}" }
            val http = target.openConnection() as HttpsURLConnection
            job.connection = http
            try {
                if (job.cancelled.get()) throw IOException("Download cancelled")
                http.instanceFollowRedirects = false
                http.connectTimeout = CONNECT_TIMEOUT_MS
                http.readTimeout = READ_TIMEOUT_MS
                http.setRequestProperty("User-Agent", "HexEmojiDownloader/1")
                http.setRequestProperty("Accept-Encoding", "identity")
                when (http.responseCode) {
                    200 -> {
                        if (job.cancelled.get()) throw IOException("Download cancelled")
                        return http
                    }
                    301, 302, 303, 307, 308 -> {
                        if (job.cancelled.get()) throw IOException("Download cancelled")
                        target = resolveAllowedRedirect(target, http.getHeaderField("Location"))
                    }
                    else -> error("Host de fuentes no disponible (HTTP ${http.responseCode})")
                }
            } catch (e: Exception) {
                if (job.connection === http) job.connection = null
                http.disconnect()
                throw e
            }
            if (job.connection === http) job.connection = null
            http.disconnect()
        }
        error("Demasiadas redirecciones al descargar fuente")
    }
}
