package ly.anoma.hex.speech

import android.annotation.SuppressLint
import android.content.Context
import android.os.storage.StorageManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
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

internal data class ModelFileSpec(
    val name: String,
    val url: String,
    val size: Long,
    val sha256: String,
)

/** Explicit, fixed HTTPS downloads from Hugging Face for optional speech models. */
internal object ModelStore {
    private const val WHISPER_SMALL_SIZE = 190_085_487L
    private const val WHISPER_SMALL_HASH = "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb"
    private const val WHISPER_SMALL_FILE_NAME = "whisper-small-$WHISPER_SMALL_HASH.bin"
    private const val ORUKEET_REV = "1fb87865d4f49b9b8b805e8c70d38200a229a07d"
    private const val ORUKEET_BASE_URL = "https://huggingface.co/oruk/orukeet/resolve/$ORUKEET_REV/onnx/sherpa-v0.1.0-int8"
    private const val ORUKEET_DIR_NAME = "orukeet-v0.1.0-int8"
    private const val COHERE_NANO_REV = "e964315c3683c5c767418452ccce0819f455ac11"
    private const val COHERE_NANO_DIR_NAME = "cohere-transcribe-2-nano-q5km"
    private const val COHERE_NANO_FILE_NAME = "cohere-transcribe-2.0-nano-Q5_K_M.gguf"
    private const val FREE_SPACE_MARGIN_BYTES = 32_000_000L
    private val STRICT_ASCII_HOST_REGEX =
        Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$")

    internal val WHISPER_SMALL_FILES = listOf(
        ModelFileSpec(
            name = WHISPER_SMALL_FILE_NAME,
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-small-q5_1.bin",
            size = WHISPER_SMALL_SIZE,
            sha256 = WHISPER_SMALL_HASH,
        ),
    )

    internal val ORUKEET_FILES = listOf(
        ModelFileSpec(
            name = "encoder.int8.onnx",
            url = "$ORUKEET_BASE_URL/encoder.int8.onnx",
            size = 653_182_378L,
            sha256 = "7b55f2a504a20a8e462899f5befd45f4a1784948d76ed0127902d9cf39405487",
        ),
        ModelFileSpec(
            name = "decoder.int8.onnx",
            url = "$ORUKEET_BASE_URL/decoder.int8.onnx",
            size = 11_845_332L,
            sha256 = "c185c2afb4c77c94bb1314807ecb3dc1623057a3dc540b83e10301af9bf4cfca",
        ),
        ModelFileSpec(
            name = "joiner.int8.onnx",
            url = "$ORUKEET_BASE_URL/joiner.int8.onnx",
            size = 6_355_335L,
            sha256 = "1a7e90abf7172d926dd7e2edac2a5d5035c24dfb641a15e131d57b6a5f63cdd3",
        ),
        ModelFileSpec(
            name = "tokens.txt",
            url = "$ORUKEET_BASE_URL/tokens.txt",
            size = 93_939L,
            sha256 = "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d",
        ),
    )

    internal val COHERE_NANO_FILES = listOf(
        ModelFileSpec(
            name = COHERE_NANO_FILE_NAME,
            url = "https://huggingface.co/handy-computer/cohere-transcribe-2.0-nano-gguf/resolve/$COHERE_NANO_REV/$COHERE_NANO_FILE_NAME",
            size = 385_788_960L,
            sha256 = "b4777c482d026ef4f9b9df26692e41abf0a214cf4324ebbee86756e97c16286f",
        ),
    )

    sealed interface State {
        data object Available : State
        data object Ready : State
        data object Retry : State
        data class Loading(val percent: Int) : State
    }

    internal class DownloadJob(
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var connection: HttpURLConnection? = null,
        @Volatile var thread: Thread? = null,
    )

    private val stateLock = Any()
    private val modelLocks = SpeechModel.entries.associateWith { Any() }
    private val activeJobs = ConcurrentHashMap<SpeechModel, DownloadJob>()
    private val deletingModels = ConcurrentHashMap.newKeySet<SpeechModel>()
    private val installedCache = ConcurrentHashMap<SpeechModel, Boolean>()
    @Volatile
    private var cachedBaseDir: File? = null
    private val deleteExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Hex model delete").apply { isDaemon = true }
    }

    private fun initialStates(): Map<SpeechModel, State> = SpeechModel.entries.associateWith {
        if (it.downloadable) State.Available else State.Ready
    }

    private val progress = MutableStateFlow(initialStates())
    val states = progress.asStateFlow()

    fun stateFor(model: SpeechModel): State = progress.value[model] ?: State.Available

    internal fun specsFor(model: SpeechModel): List<ModelFileSpec> = when (model) {
        SpeechModel.WhisperTiny -> emptyList()
        SpeechModel.WhisperSmall -> WHISPER_SMALL_FILES
        SpeechModel.Orukeet -> ORUKEET_FILES
        SpeechModel.CohereNano -> COHERE_NANO_FILES
    }

    internal fun modelDir(baseDir: File, model: SpeechModel): File = when (model) {
        SpeechModel.WhisperTiny, SpeechModel.WhisperSmall -> baseDir
        SpeechModel.Orukeet -> File(baseDir, ORUKEET_DIR_NAME)
        SpeechModel.CohereNano -> File(baseDir, COHERE_NANO_DIR_NAME)
    }

    internal fun whisperSmallFile(baseDir: File): File? =
        File(baseDir, WHISPER_SMALL_FILE_NAME).takeIf { filesPresent(baseDir, WHISPER_SMALL_FILES) }

    internal fun orukeetDir(baseDir: File): File? =
        File(baseDir, ORUKEET_DIR_NAME).takeIf { filesPresent(it, ORUKEET_FILES) }

    internal fun cohereNanoFile(baseDir: File): File? =
        File(baseDir, COHERE_NANO_DIR_NAME).let { dir ->
            File(dir, COHERE_NANO_FILE_NAME).takeIf { filesPresent(dir, COHERE_NANO_FILES) }
        }

    internal fun filesPresent(dir: File, specs: List<ModelFileSpec>, verifyHash: Boolean = false): Boolean {
        if (!dir.isDirectory) return false
        return specs.all { spec ->
            val file = File(dir, spec.name)
            file.isFile && file.length() == spec.size && (!verifyHash || sha256File(file) == spec.sha256)
        }
    }

    internal fun isInstalled(baseDir: File, model: SpeechModel): Boolean = when (model) {
        SpeechModel.WhisperTiny -> true
        SpeechModel.WhisperSmall -> whisperSmallFile(baseDir) != null
        SpeechModel.Orukeet -> orukeetDir(baseDir) != null
        SpeechModel.CohereNano -> cohereNanoFile(baseDir) != null
    }

    internal fun deleteFiles(baseDir: File, model: SpeechModel) {
        when (model) {
            SpeechModel.WhisperTiny -> Unit
            SpeechModel.WhisperSmall -> {
                File(baseDir, WHISPER_SMALL_FILE_NAME).delete()
                File(baseDir, "$WHISPER_SMALL_FILE_NAME.part").delete()
                File(baseDir, "whisper-small.part").delete()
            }
            SpeechModel.Orukeet -> {
                File(baseDir, ORUKEET_DIR_NAME).deleteRecursively()
            }
            SpeechModel.CohereNano -> {
                File(baseDir, COHERE_NANO_DIR_NAME).deleteRecursively()
            }
        }
    }

    internal fun cleanupPartialFiles(baseDir: File, model: SpeechModel) {
        val targetDir = modelDir(baseDir, model)
        if (!targetDir.isDirectory) return
        for (spec in specsFor(model)) {
            File(targetDir, "${spec.name}.part").delete()
        }
        if (model == SpeechModel.WhisperSmall) {
            File(targetDir, "whisper-small.part").delete()
        } else if (model.downloadable) {
            targetDir.listFiles { file -> file.isFile && file.name.endsWith(".part") }
                ?.forEach { it.delete() }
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
            (host == "huggingface.co" || host.endsWith(".cdn.hf.co") || host == "cas-bridge.xethub.hf.co")
    }

    internal fun parseAllowedInitialUrl(initialUrl: String): URL {
        check(initialUrl.isNotBlank())
        check(initialUrl == initialUrl.trim())
        check(initialUrl.none { it.code <= 0x1F || it.code == 0x7F })
        val target = URL(initialUrl)
        check(isAllowedUrl(target))
        return target
    }

    internal fun resolveAllowedRedirect(base: URL, location: String?): URL {
        val raw = checkNotNull(location)
        check(raw.isNotBlank())
        check(raw == raw.trim())
        check(raw.none { it.code <= 0x1F || it.code == 0x7F })
        val resolved = URL(base, raw)
        check(isAllowedUrl(resolved))
        return resolved
    }

    fun installed(context: Context): File? = whisperSmallFile(context.noBackupFilesDir.also { cachedBaseDir = it })
    fun whisperSmallFile(context: Context): File? = whisperSmallFile(context.noBackupFilesDir.also { cachedBaseDir = it })
    fun orukeetDir(context: Context): File? = orukeetDir(context.noBackupFilesDir.also { cachedBaseDir = it })
    fun cohereNanoFile(context: Context): File? = cohereNanoFile(context.noBackupFilesDir.also { cachedBaseDir = it })
    fun isInstalled(context: Context, model: SpeechModel): Boolean {
        val baseDir = context.noBackupFilesDir
        cachedBaseDir = baseDir
        return isInstalled(baseDir, model).also { installed ->
            if (model.downloadable) installedCache[model] = installed
        }
    }

    /** In-memory installation check returning null before [refresh] has populated the cache. */
    fun isInstalledCachedOrNull(model: SpeechModel): Boolean? {
        if (!model.downloadable) return true
        val state = progress.value[model]
        if (state == State.Ready) {
            installedCache[model] = true
            return true
        }
        if (state is State.Loading || state == State.Retry) return false
        installedCache[model]?.let { return it }
        val baseDir = cachedBaseDir ?: return null
        val installed = isInstalled(baseDir, model)
        installedCache[model] = installed
        if (installed) {
            synchronized(stateLock) {
                if (progress.value[model] == State.Available) {
                    progress.value = progress.value.toMutableMap().apply { put(model, State.Ready) }
                }
            }
        }
        return installed
    }

    /** In-memory installation check backed by [states]; inspects disk at most once and caches it. */
    fun isInstalledCached(model: SpeechModel): Boolean = isInstalledCachedOrNull(model) ?: false

    internal fun resetCacheForTest(baseDir: File? = null) {
        synchronized(stateLock) {
            installedCache.clear()
            cachedBaseDir = baseDir
            progress.value = initialStates()
        }
    }

    fun refresh(context: Context) {
        val baseDir = context.noBackupFilesDir
        synchronized(stateLock) {
            val next = progress.value.toMutableMap()
            for (model in SpeechModel.entries) {
                if (!model.downloadable) {
                    next[model] = State.Ready
                } else if (!activeJobs.containsKey(model)) {
                    val installed = isInstalled(baseDir, model)
                    installedCache[model] = installed
                    next[model] = when {
                        installed -> State.Ready
                        next[model] == State.Retry -> State.Retry
                        else -> State.Available
                    }
                }
            }
            progress.value = next
            cachedBaseDir = baseDir
        }
    }

    fun download(context: Context, model: SpeechModel = SpeechModel.WhisperSmall) {
        if (!model.downloadable) return
        val app = context.applicationContext
        val job = DownloadJob()
        val worker = Thread({
            var result: State = State.Retry
            try {
                synchronized(modelLocks.getValue(model)) {
                    result = runDownload(
                        app.noBackupFilesDir,
                        model,
                        job,
                        availableSpace = { dir -> availableBytes(app, dir) },
                    )
                    completeJobIfActive(model, job, result)
                }
            } finally {
                completeJobIfActive(model, job, result)
            }
        }, "Hex model download (${model.id})")
        synchronized(stateLock) {
            if (isInstalled(app, model)) {
                progress.value = progress.value.toMutableMap().apply { put(model, State.Ready) }
                return
            }
            if (deletingModels.contains(model)) return
            if (activeJobs.putIfAbsent(model, job) != null) return
            job.thread = worker
            progress.value = progress.value.toMutableMap().apply { put(model, State.Loading(0)) }
        }
        worker.start()
    }

    internal fun registerActiveJobForTest(model: SpeechModel, job: DownloadJob) {
        synchronized(stateLock) {
            activeJobs[model] = job
            progress.value = progress.value.toMutableMap().apply { put(model, State.Loading(0)) }
        }
    }

    internal fun isJobActiveForTest(model: SpeechModel, job: DownloadJob): Boolean =
        synchronized(stateLock) { activeJobs[model] === job }

    internal fun completeJobIfActive(model: SpeechModel, job: DownloadJob, result: State): Boolean =
        synchronized(stateLock) {
            if (activeJobs[model] === job) {
                if (result == State.Ready) installedCache[model] = true
                else if (result == State.Available) installedCache[model] = false
                progress.value = progress.value.toMutableMap().apply { put(model, result) }
                activeJobs.remove(model, job)
                true
            } else {
                false
            }
        }

    fun cancelDownload(model: SpeechModel) {
        val job = activeJobs[model] ?: return
        job.cancelled.set(true)
        runCatching { job.connection?.disconnect() }
    }

    fun delete(
        context: Context,
        model: SpeechModel,
        onReleaseModel: (SpeechModel) -> Unit = ::releaseEngine,
    ) {
        if (!model.downloadable) return
        if (!deletingModels.add(model)) return
        val app = context.applicationContext
        activeJobs[model]?.let { job ->
            job.cancelled.set(true)
            runCatching { job.connection?.disconnect() }
        }
        try {
            deleteExecutor.execute {
                try {
                    deleteBlocking(app, model, onReleaseModel)
                } finally {
                    deletingModels.remove(model)
                }
            }
        } catch (t: Throwable) {
            deletingModels.remove(model)
            throw t
        }
    }

    internal fun deleteBlocking(
        app: Context,
        model: SpeechModel,
        onReleaseModel: (SpeechModel) -> Unit = ::releaseEngine,
    ) {
        if (!model.downloadable) return
        val cancelledJob = activeJobs[model]
        cancelledJob?.let { job ->
            job.cancelled.set(true)
            runCatching { job.connection?.disconnect() }
            runCatching { job.thread?.join(5_000) }
        }
        synchronized(modelLocks.getValue(model)) {
            onReleaseModel(model)
            val prefs = SpeechPreferences(app)
            val activeBefore = prefs.effectiveSpeechModel(app)
            val explicitBefore = prefs.speechModel
            deleteFilesAndFallback(app.noBackupFilesDir, prefs, model, activeBefore, explicitBefore)
            synchronized(stateLock) {
                installedCache[model] = false
                if (cancelledJob != null && activeJobs[model] === cancelledJob) {
                    activeJobs.remove(model, cancelledJob)
                }
                progress.value = progress.value.toMutableMap().apply { put(model, State.Available) }
            }
        }
    }

    internal fun deleteFilesAndFallback(
        baseDir: File,
        prefs: SpeechPreferences,
        model: SpeechModel,
        activeBefore: SpeechModel,
        explicitBefore: SpeechModel?,
    ) {
        deleteFiles(baseDir, model)
        installedCache[model] = false
        val whisperInstalled = isInstalled(baseDir, SpeechModel.WhisperSmall)
        val orukeetInstalled = isInstalled(baseDir, SpeechModel.Orukeet)
        val cohereNanoInstalled = isInstalled(baseDir, SpeechModel.CohereNano)
        if (activeBefore == model || explicitBefore == model) {
            prefs.speechModel = SpeechModelRouter.fallbackAfterDelete(
                deleted = model,
                active = model,
                whisperSmallInstalled = whisperInstalled,
                orukeetInstalled = orukeetInstalled,
                cohereNanoInstalled = cohereNanoInstalled,
            )
        }
    }

    private fun releaseEngine(model: SpeechModel) {
        when (model) {
            SpeechModel.WhisperTiny, SpeechModel.WhisperSmall -> Whisper.release()
            SpeechModel.Orukeet -> OrukeetEngine.release()
            SpeechModel.CohereNano -> CohereEngine.release()
        }
    }

    @SuppressLint("UsableSpace")
    private fun fallbackUsableSpace(dir: File): Long = dir.usableSpace

    private fun availableBytes(context: Context, dir: File): Long {
        val sm = context.getSystemService(StorageManager::class.java)
        if (sm != null) {
            runCatching {
                return sm.getAllocatableBytes(sm.getUuidForPath(dir))
            }
        }
        return fallbackUsableSpace(dir)
    }

    internal fun runDownload(
        baseDir: File,
        model: SpeechModel,
        job: DownloadJob,
        specsOverride: List<ModelFileSpec>? = null,
        connector: (String, DownloadJob) -> HttpURLConnection = ::connect,
        availableSpace: (File) -> Long = ::fallbackUsableSpace,
    ): State {
        val specs = specsOverride ?: specsFor(model)
        val installedNow = {
            if (specsOverride == null) isInstalled(baseDir, model)
            else filesPresent(modelDir(baseDir, model), specsOverride)
        }
        if (job.cancelled.get()) {
            cleanupPartialFiles(baseDir, model)
            return if (installedNow()) State.Ready else State.Available
        }
        val targetDir = modelDir(baseDir, model)
        if (!targetDir.exists() && !targetDir.mkdirs()) return State.Retry
        val totalBytes = specs.sumOf { it.size }
        var completedBytes = 0L
        val toDownload = ArrayList<ModelFileSpec>(specs.size)
        for (spec in specs) {
            if (job.cancelled.get()) {
                cleanupPartialFiles(baseDir, model)
                return if (installedNow()) State.Ready else State.Available
            }
            val file = File(targetDir, spec.name)
            if (file.isFile && file.length() == spec.size && sha256File(file) == spec.sha256) {
                completedBytes += spec.size
            } else {
                if (file.exists()) file.delete()
                toDownload += spec
            }
        }
        if (toDownload.isEmpty()) return State.Ready
        val remainingBytes = totalBytes - completedBytes
        if (availableSpace(targetDir) <= remainingBytes + FREE_SPACE_MARGIN_BYTES) return State.Retry

        var lastPercent = ((completedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
        updateState(model, State.Loading(lastPercent))

        var succeeded = false
        try {
            for (spec in toDownload) {
                if (job.cancelled.get()) {
                    return if (installedNow()) State.Ready else State.Available
                }
                val dest = File(targetDir, spec.name)
                val part = File(targetDir, "${spec.name}.part")
                part.delete()
                try {
                    val connection = connector(spec.url, job)
                    job.connection = connection
                    try {
                        val digest = MessageDigest.getInstance("SHA-256")
                        var fileTotal = 0L
                        connection.inputStream.use { input ->
                            part.outputStream().use { output ->
                                val buffer = ByteArray(128 * 1024)
                                while (true) {
                                    if (job.cancelled.get()) {
                                        return if (installedNow()) State.Ready else State.Available
                                    }
                                    val count = input.read(buffer)
                                    if (count == -1) break
                                    fileTotal += count
                                    check(fileTotal <= spec.size)
                                    digest.update(buffer, 0, count)
                                    output.write(buffer, 0, count)
                                    val pct = (((completedBytes + fileTotal) * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                    if (pct != lastPercent) {
                                        lastPercent = pct
                                        updateState(model, State.Loading(pct))
                                    }
                                }
                                output.fd.sync()
                            }
                        }
                        if (job.cancelled.get()) {
                            return if (installedNow()) State.Ready else State.Available
                        }
                        check(fileTotal == spec.size && digestHex(digest.digest()) == spec.sha256)
                        moveReplacing(part, dest)
                        completedBytes += spec.size
                    } finally {
                        job.connection = null
                        connection.disconnect()
                    }
                } catch (_: Exception) {
                    return if (job.cancelled.get()) {
                        if (installedNow()) State.Ready else State.Available
                    } else {
                        State.Retry
                    }
                } finally {
                    part.delete()
                }
            }
            succeeded = installedNow()
            return if (succeeded) State.Ready else State.Retry
        } finally {
            if (!succeeded) {
                cleanupPartialFiles(baseDir, model)
            }
        }
    }

    private fun updateState(model: SpeechModel, state: State) {
        synchronized(stateLock) {
            progress.value = progress.value.toMutableMap().apply { put(model, state) }
        }
    }

    private fun moveReplacing(part: File, dest: File) {
        try {
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digestHex(digest.digest())
    }

    private fun digestHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun connect(initialUrl: String, job: DownloadJob): HttpsURLConnection {
        var target = parseAllowedInitialUrl(initialUrl)
        repeat(6) {
            if (job.cancelled.get()) throw IOException("Download cancelled")
            check(isAllowedUrl(target))
            val http = target.openConnection() as HttpsURLConnection
            job.connection = http
            try {
                if (job.cancelled.get()) throw IOException("Download cancelled")
                http.instanceFollowRedirects = false
                http.connectTimeout = 15_000
                http.readTimeout = 45_000
                // Android's default user agent includes the phone model and OS build.
                http.setRequestProperty("User-Agent", "HexModelDownloader/1")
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
                    else -> error("Model host unavailable")
                }
            } catch (e: Exception) {
                if (job.connection === http) job.connection = null
                http.disconnect()
                throw e
            }
            if (job.connection === http) job.connection = null
            http.disconnect()
        }
        error("Unexpected model redirect")
    }
}
