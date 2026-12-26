package ly.anoma.hex.speech

import android.content.SharedPreferences
import ly.anoma.hex.keyboard.HexKeyboard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest

class SpeechModelTest {
    @Test fun resolveForDecodeRoutesOrukeetOnlyWhenInstalledAndSupported() {
        for (lang in listOf("es", "en", "de", "fr", "it")) {
            assertEquals(
                SpeechModel.Orukeet,
                SpeechModelRouter.resolveForDecode(
                    selected = SpeechModel.Orukeet,
                    language = lang,
                    translate = false,
                    whisperSmallInstalled = true,
                    orukeetInstalled = true,
                ),
            )
        }
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.Orukeet,
                language = "no",
                translate = false,
                whisperSmallInstalled = true,
                orukeetInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperTiny,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.Orukeet,
                language = "no",
                translate = false,
                whisperSmallInstalled = false,
                orukeetInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.Orukeet,
                language = "es",
                translate = true,
                whisperSmallInstalled = true,
                orukeetInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperTiny,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.Orukeet,
                language = "es",
                translate = true,
                whisperSmallInstalled = false,
                orukeetInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.Orukeet,
                language = "es",
                translate = false,
                whisperSmallInstalled = true,
                orukeetInstalled = false,
            ),
        )
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.WhisperSmall,
                language = "es",
                translate = false,
                whisperSmallInstalled = true,
                orukeetInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperTiny,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.WhisperTiny,
                language = "es",
                translate = false,
                whisperSmallInstalled = true,
                orukeetInstalled = true,
            ),
        )
    }

    @Test fun fallbackAfterDeletePrefersRemainingInstalledModels() {
        assertEquals(
            SpeechModel.Orukeet,
            SpeechModelRouter.fallbackAfterDelete(
                deleted = SpeechModel.WhisperSmall,
                active = SpeechModel.Orukeet,
                whisperSmallInstalled = false,
                orukeetInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.fallbackAfterDelete(
                deleted = SpeechModel.Orukeet,
                active = SpeechModel.Orukeet,
                whisperSmallInstalled = true,
                orukeetInstalled = false,
            ),
        )
        assertEquals(
            SpeechModel.WhisperTiny,
            SpeechModelRouter.fallbackAfterDelete(
                deleted = SpeechModel.Orukeet,
                active = SpeechModel.Orukeet,
                whisperSmallInstalled = false,
                orukeetInstalled = false,
            ),
        )
        assertEquals(
            SpeechModel.Orukeet,
            SpeechModelRouter.fallbackAfterDelete(
                deleted = SpeechModel.WhisperSmall,
                active = SpeechModel.WhisperSmall,
                whisperSmallInstalled = false,
                orukeetInstalled = true,
            ),
        )
    }

    @Test fun defaultSelectedPreservesExistingUpgradeBehaviorAndExplicitTinyChoice() {
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.defaultSelected(
                stored = null,
                whisperSmallInstalled = true,
                orukeetInstalled = false,
            ),
        )
        assertEquals(
            SpeechModel.WhisperTiny,
            SpeechModelRouter.defaultSelected(
                stored = null,
                whisperSmallInstalled = false,
                orukeetInstalled = false,
            ),
        )
        assertEquals(
            SpeechModel.Orukeet,
            SpeechModelRouter.defaultSelected(
                stored = SpeechModel.Orukeet,
                whisperSmallInstalled = true,
                orukeetInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.defaultSelected(
                stored = SpeechModel.Orukeet,
                whisperSmallInstalled = true,
                orukeetInstalled = false,
            ),
        )
        assertEquals(
            SpeechModel.WhisperTiny,
            SpeechModelRouter.defaultSelected(
                stored = SpeechModel.WhisperTiny,
                whisperSmallInstalled = true,
                orukeetInstalled = true,
            ),
        )
    }

    @Test fun modelStoreFilesystemHelpersVerifyFilesAndCleanUpOnDelete() {
        val tempDir = Files.createTempDirectory("hex-model-store-test").toFile()
        try {
            assertTrue(ModelStore.isInstalled(tempDir, SpeechModel.WhisperTiny))
            assertFalse(ModelStore.isInstalled(tempDir, SpeechModel.WhisperSmall))
            assertFalse(ModelStore.isInstalled(tempDir, SpeechModel.Orukeet))
            assertFalse(ModelStore.isInstalled(tempDir, SpeechModel.CohereNano))

            val payloadA = "encoder-bytes".toByteArray()
            val payloadB = "tokens-bytes".toByteArray()
            val specs = listOf(
                ModelFileSpec("a.onnx", "https://huggingface.co/test/a.onnx", payloadA.size.toLong(), sha256Hex(payloadA)),
                ModelFileSpec("b.txt", "https://huggingface.co/test/b.txt", payloadB.size.toLong(), sha256Hex(payloadB)),
            )
            val customDir = File(tempDir, "custom").apply { mkdirs() }
            File(customDir, "a.onnx").writeBytes(payloadA)
            assertFalse(ModelStore.filesPresent(customDir, specs, verifyHash = true))

            File(customDir, "b.txt").writeBytes("tokens-bytez".toByteArray())
            assertTrue(ModelStore.filesPresent(customDir, specs, verifyHash = false))
            assertFalse(ModelStore.filesPresent(customDir, specs, verifyHash = true))

            File(customDir, "b.txt").writeBytes(payloadB)
            assertTrue(ModelStore.filesPresent(customDir, specs, verifyHash = true))

            val orukeetDir = ModelStore.modelDir(tempDir, SpeechModel.Orukeet).apply { mkdirs() }
            File(orukeetDir, "encoder.int8.onnx").writeBytes(ByteArray(100))
            assertFalse(ModelStore.isInstalled(tempDir, SpeechModel.Orukeet))
            ModelStore.deleteFiles(tempDir, SpeechModel.Orukeet)
            assertFalse(orukeetDir.exists())

            val cohereDir = ModelStore.modelDir(tempDir, SpeechModel.CohereNano).apply { mkdirs() }
            File(cohereDir, ModelStore.COHERE_NANO_FILES[0].name).writeBytes(ByteArray(100))
            assertFalse(ModelStore.isInstalled(tempDir, SpeechModel.CohereNano))
            ModelStore.deleteFiles(tempDir, SpeechModel.CohereNano)
            assertFalse(cohereDir.exists())

            val whisperFile = File(tempDir, ModelStore.WHISPER_SMALL_FILES[0].name).apply { writeText("partial") }
            val whisperPart = File(tempDir, "${ModelStore.WHISPER_SMALL_FILES[0].name}.part").apply { writeText("part") }
            ModelStore.deleteFiles(tempDir, SpeechModel.WhisperSmall)
            assertFalse(whisperFile.exists())
            assertFalse(whisperPart.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun pinnedModelManifestHashesAndSizesAreValid() {
        val hex64 = Regex("^[0-9a-f]{64}$")
        val allSpecs = ModelStore.WHISPER_SMALL_FILES + ModelStore.ORUKEET_FILES + ModelStore.COHERE_NANO_FILES
        for (spec in allSpecs) {
            assertTrue("Expected HTTPS URL for ${spec.name}", spec.url.startsWith("https://"))
            assertTrue("Expected positive size for ${spec.name}", spec.size > 0L)
            assertTrue("Invalid SHA-256 hex for ${spec.name}: ${spec.sha256}", hex64.matches(spec.sha256))
        }
        assertEquals(4, ModelStore.ORUKEET_FILES.size)
        assertEquals(671_476_984L, ModelStore.ORUKEET_FILES.sumOf { it.size })
        assertEquals(1, ModelStore.COHERE_NANO_FILES.size)
        assertEquals(385_788_960L, ModelStore.COHERE_NANO_FILES.sumOf { it.size })
    }

    @Test fun resolveForDecodeAndFallbackSupportCohereNano() {
        for (lang in listOf("es", "en", "de", "fr", "it")) {
            assertEquals(
                SpeechModel.CohereNano,
                SpeechModelRouter.resolveForDecode(
                    selected = SpeechModel.CohereNano,
                    language = lang,
                    translate = false,
                    whisperSmallInstalled = true,
                    orukeetInstalled = true,
                    cohereNanoInstalled = true,
                ),
            )
        }
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.CohereNano,
                language = "no",
                translate = false,
                whisperSmallInstalled = true,
                orukeetInstalled = true,
                cohereNanoInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperTiny,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.CohereNano,
                language = "es",
                translate = true,
                whisperSmallInstalled = false,
                orukeetInstalled = true,
                cohereNanoInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.CohereNano,
                language = "es",
                translate = false,
                whisperSmallInstalled = true,
                orukeetInstalled = false,
                cohereNanoInstalled = false,
            ),
        )
        assertEquals(
            SpeechModel.Orukeet,
            SpeechModelRouter.fallbackAfterDelete(
                deleted = SpeechModel.CohereNano,
                active = SpeechModel.CohereNano,
                whisperSmallInstalled = false,
                orukeetInstalled = true,
                cohereNanoInstalled = false,
            ),
        )
        assertEquals(
            SpeechModel.CohereNano,
            SpeechModelRouter.fallbackAfterDelete(
                deleted = SpeechModel.WhisperSmall,
                active = SpeechModel.WhisperSmall,
                whisperSmallInstalled = false,
                orukeetInstalled = false,
                cohereNanoInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.CohereNano,
            SpeechModelRouter.defaultSelected(
                stored = SpeechModel.CohereNano,
                whisperSmallInstalled = true,
                orukeetInstalled = false,
                cohereNanoInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.defaultSelected(
                stored = SpeechModel.CohereNano,
                whisperSmallInstalled = true,
                orukeetInstalled = false,
                cohereNanoInstalled = false,
            ),
        )
    }

    @Test fun idleUnloadIsLongOnlyWhenMemoryIsComfortable() {
        val comfortable = SpeechMemoryPolicy.COMFORTABLE_MEMORY_BYTES
        assertEquals(180_000L, SpeechMemoryPolicy.idleUnloadMs(comfortable + 1, lowMemory = false))
        assertEquals(45_000L, SpeechMemoryPolicy.idleUnloadMs(comfortable, lowMemory = false))
        assertEquals(45_000L, SpeechMemoryPolicy.idleUnloadMs(comfortable + 1, lowMemory = true))
        assertEquals(45_000L, SpeechMemoryPolicy.idleUnloadMs(comfortable - 1, lowMemory = false))
    }

    @Test fun orukeetIsRetainedForWhisperOnlyAboveTheLargerMemoryThreshold() {
        val threshold = SpeechMemoryPolicy.RETAIN_ORUKEET_MEMORY_BYTES
        assertTrue(SpeechMemoryPolicy.retainOrukeetForWhisper(threshold + 1))
        assertFalse(SpeechMemoryPolicy.retainOrukeetForWhisper(threshold))
    }

    @Test fun prewarmThresholdsAlignWithComfortableEvictionThreshold() {
        val comfortable = SpeechMemoryPolicy.COMFORTABLE_MEMORY_BYTES
        assertEquals(comfortable, SpeechMemoryPolicy.ORUKEET_PREWARM_MIN_AVAIL_BYTES)
        assertEquals(comfortable, SpeechMemoryPolicy.COHERE_NANO_PREWARM_MIN_AVAIL_BYTES)
        assertFalse(SpeechMemoryPolicy.canPrewarm(SpeechModel.Orukeet, 1_536L * 1024 * 1024, lowMemory = false))
        assertFalse(SpeechMemoryPolicy.canPrewarm(SpeechModel.CohereNano, 1_000L * 1024 * 1024, lowMemory = false))
        assertFalse(SpeechMemoryPolicy.canPrewarm(SpeechModel.Orukeet, comfortable, lowMemory = false))
        assertTrue(SpeechMemoryPolicy.canPrewarm(SpeechModel.Orukeet, comfortable + 1, lowMemory = false))
        assertFalse(SpeechMemoryPolicy.canPrewarm(SpeechModel.Orukeet, comfortable + 1, lowMemory = true))
        assertTrue(SpeechMemoryPolicy.canPrewarm(SpeechModel.CohereNano, comfortable + 1, lowMemory = false))
        assertFalse(SpeechMemoryPolicy.canPrewarm(SpeechModel.WhisperSmall, SpeechMemoryPolicy.WHISPER_PREWARM_MIN_AVAIL_BYTES, lowMemory = false))
        assertTrue(SpeechMemoryPolicy.canPrewarm(SpeechModel.WhisperSmall, SpeechMemoryPolicy.WHISPER_PREWARM_MIN_AVAIL_BYTES + 1, lowMemory = false))
        assertFalse(SpeechMemoryPolicy.canPrewarm(SpeechModel.WhisperTiny, SpeechMemoryPolicy.WHISPER_PREWARM_MIN_AVAIL_BYTES + 1, lowMemory = true))
    }

    @Test fun resolveForDecodeSupportsAutoLanguage() {
        assertEquals(
            SpeechModel.Orukeet,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.Orukeet,
                language = "auto",
                translate = false,
                whisperSmallInstalled = true,
                orukeetInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.CohereNano,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.CohereNano,
                language = "auto",
                translate = false,
                whisperSmallInstalled = true,
                orukeetInstalled = false,
                cohereNanoInstalled = true,
            ),
        )
        assertEquals(
            SpeechModel.WhisperSmall,
            SpeechModelRouter.resolveForDecode(
                selected = SpeechModel.WhisperSmall,
                language = "auto",
                translate = false,
                whisperSmallInstalled = true,
                orukeetInstalled = true,
            ),
        )
    }

    @Test fun modelStoreCompleteJobUpdatesStateOnlyForActiveJob() {
        val model = SpeechModel.Orukeet
        val staleJob = ModelStore.DownloadJob()
        val activeJob = ModelStore.DownloadJob()

        ModelStore.registerActiveJobForTest(model, activeJob)
        assertFalse(ModelStore.completeJobIfActive(model, staleJob, ModelStore.State.Retry))
        assertEquals(ModelStore.State.Loading(0), ModelStore.stateFor(model))
        assertTrue(ModelStore.isJobActiveForTest(model, activeJob))

        assertTrue(ModelStore.completeJobIfActive(model, activeJob, ModelStore.State.Available))
        assertEquals(ModelStore.State.Available, ModelStore.stateFor(model))
        assertFalse(ModelStore.isJobActiveForTest(model, activeJob))
    }

    @Test fun allowedUrlEnforcesHttpsHostsAndCaseInsensitivity() {
        assertTrue(ModelStore.isAllowedUrl(URL("https://huggingface.co/model.bin")))
        assertTrue(ModelStore.isAllowedUrl(URL("https://HuggingFace.CO/model.bin")))
        assertTrue(ModelStore.isAllowedUrl(URL("https://us.cdn.hf.co/model.bin")))
        assertTrue(ModelStore.isAllowedUrl(URL("https://cas-bridge.xethub.hf.co:443/model.bin")))

        assertFalse(ModelStore.isAllowedUrl(URL("http://huggingface.co/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://user@huggingface.co/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://huggingface.co:8443/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://evil.example/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://nothuggingface.co/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://huggingface.co%2f.evil.example/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://evil.example%40huggingface.co/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://huggingface.co;a=b/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://huggingface.co\u202e/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://.cdn.hf.co/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://foo..cdn.hf.co/model.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://huggingface.co/model.bin\r\nX-Inject: 1")))
        // java.net.URL trims trailing chars <= 0x20 before construction (raw strings are checked in connect()).
        assertFalse(ModelStore.isAllowedUrl(URL("https://huggingface.co/model\u0000.bin")))
        assertFalse(ModelStore.isAllowedUrl(URL("https://huggingface.co/model\t.bin")))
    }

    @Test fun parseInitialAndResolveRedirectValidateRawStringsAndHosts() {
        val base = ModelStore.parseAllowedInitialUrl("https://huggingface.co/repo/resolve/main/model.bin")
        assertEquals("https://huggingface.co/repo/resolve/main/model.bin", base.toExternalForm())

        assertEquals(
            "https://huggingface.co/repo/resolve/main/other.bin",
            ModelStore.resolveAllowedRedirect(base, "other.bin").toExternalForm(),
        )
        assertEquals(
            "https://us.cdn.hf.co/blob/123",
            ModelStore.resolveAllowedRedirect(base, "https://us.cdn.hf.co/blob/123").toExternalForm(),
        )
        assertEquals(
            "https://cas-bridge.xethub.hf.co/xet/456",
            ModelStore.resolveAllowedRedirect(base, "https://cas-bridge.xethub.hf.co/xet/456").toExternalForm(),
        )

        val parserDifferentialVectors = listOf(
            "https://user@huggingface.co/model.bin",
            "https://huggingface.co:8443/model.bin",
            "https://huggingface.co\r\nX: 1/model.bin",
            "https://evil.com\\.cdn.hf.co/model.bin",
            "https://evil.com\\@huggingface.co/model.bin",
            "https://evil.com\u00a0.cdn.hf.co/model.bin",
            "https://huggingface.co./model.bin",
        )
        val invalidInitial = listOf(
            "",
            "   ",
            " https://huggingface.co/model.bin",
            "https://huggingface.co/model.bin ",
            "https://huggingface.co/model.bin\r\nX-Inject: 1",
            "https://huggingface.co/model\u0000.bin",
            "https://huggingface.co/model\t.bin",
            "http://huggingface.co/model.bin",
            "https://evil.com/model.bin",
            "//evil.com/x",
        ) + parserDifferentialVectors
        for (raw in invalidInitial) {
            val err = runCatching { ModelStore.parseAllowedInitialUrl(raw) }.exceptionOrNull()
            val label = raw.replace("\r", "\\r").replace("\n", "\\n")
            assertTrue(
                "Expected IllegalStateException or MalformedURLException for $label, got $err",
                err is IllegalStateException || err is MalformedURLException,
            )
        }

        val invalidRedirects = listOf(
            null,
            "",
            "   ",
            " /next.bin",
            "/next.bin ",
            "/next.bin\r\nX-Inject: 1",
            "/next\u0000.bin",
            "/next\t.bin",
            "//evil.com/x",
            "http://huggingface.co/model.bin",
            "https://evil.com/model.bin",
        ) + parserDifferentialVectors
        for (raw in invalidRedirects) {
            val err = runCatching { ModelStore.resolveAllowedRedirect(base, raw) }.exceptionOrNull()
            val label = raw?.replace("\r", "\\r")?.replace("\n", "\\n")
            assertTrue(
                "Expected IllegalStateException or MalformedURLException for $label, got $err",
                err is IllegalStateException || err is MalformedURLException,
            )
        }
    }

    @Test fun coldStartCacheReturnsNullAndBlocksPrewarmUntilRefreshed() {
        try {
            ModelStore.resetCacheForTest(null)
            assertNull(ModelStore.isInstalledCachedOrNull(SpeechModel.Orukeet))
            assertNull(HexKeyboard.resolvePrewarmModelOrNull(SpeechModel.Orukeet, null, null, null))

            assertEquals(
                SpeechModel.Orukeet,
                HexKeyboard.resolvePrewarmModelOrNull(SpeechModel.Orukeet, false, true, false),
            )
            assertFalse(SpeechMemoryPolicy.canPrewarm(SpeechModel.Orukeet, 1_024L * 1024 * 1024, false))
        } finally {
            ModelStore.resetCacheForTest(null)
        }
    }

    @Test fun runDownloadValidatesSha256CleansOrphanPartialsAndHonorsCancellation() {
        val tempDir = Files.createTempDirectory("hex-run-download-test").toFile()
        try {
            val payload1 = "part-one-bytes".toByteArray()
            val payload2 = "part-two-bytes".toByteArray()
            val spec1 = ModelFileSpec("file1.onnx", "https://huggingface.co/test/1", payload1.size.toLong(), sha256Hex(payload1))
            val spec2 = ModelFileSpec("file2.onnx", "https://huggingface.co/test/2", payload2.size.toLong(), sha256Hex(payload2))
            val targetDir = ModelStore.modelDir(tempDir, SpeechModel.Orukeet).apply { mkdirs() }

            // 1. Success path
            val okState = ModelStore.runDownload(
                baseDir = tempDir,
                model = SpeechModel.Orukeet,
                job = ModelStore.DownloadJob(),
                specsOverride = listOf(spec1, spec2),
                connector = { url, _ ->
                    fakeConnection(url, if (url.endsWith("/1")) payload1 else payload2)
                },
            )
            assertEquals(ModelStore.State.Ready, okState)
            assertTrue(File(targetDir, spec1.name).isFile)
            assertTrue(File(targetDir, spec2.name).isFile)

            // 2. SHA-256 mismatch on second file cleans up orphan .part files and returns Retry
            File(targetDir, spec2.name).delete()
            val orphan = File(targetDir, "stale.onnx.part").apply { writeText("orphan") }
            val badHashState = ModelStore.runDownload(
                baseDir = tempDir,
                model = SpeechModel.Orukeet,
                job = ModelStore.DownloadJob(),
                specsOverride = listOf(spec1, spec2),
                connector = { url, _ ->
                    fakeConnection(url, "WRONG-TWO-DATA".toByteArray())
                },
            )
            assertEquals(ModelStore.State.Retry, badHashState)
            assertFalse(orphan.exists())
            assertFalse(File(targetDir, "${spec2.name}.part").exists())

            // 3. Cancellation mid-stream cleans up orphan .part files and returns Available
            File(targetDir, spec1.name).delete()
            val cancelOrphan = File(targetDir, "old.onnx.part").apply { writeText("orphan") }
            val job = ModelStore.DownloadJob()
            val cancelState = ModelStore.runDownload(
                baseDir = tempDir,
                model = SpeechModel.Orukeet,
                job = job,
                specsOverride = listOf(spec1, spec2),
                connector = { url, activeJob ->
                    fakeConnection(url, payload1) {
                        activeJob.cancelled.set(true)
                    }
                },
            )
            assertEquals(ModelStore.State.Available, cancelState)
            assertFalse(cancelOrphan.exists())
            assertFalse(File(targetDir, "${spec1.name}.part").exists())

            // 4. Redirect / connector failure returns Retry and cleans up partials
            val failOrphan = File(targetDir, "redirect.onnx.part").apply { writeText("orphan") }
            val redirectFailState = ModelStore.runDownload(
                baseDir = tempDir,
                model = SpeechModel.Orukeet,
                job = ModelStore.DownloadJob(),
                specsOverride = listOf(spec1),
                connector = { _, _ -> throw IOException("Blocked redirect host") },
            )
            assertEquals(ModelStore.State.Retry, redirectFailState)
            assertFalse(failOrphan.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun isInstalledCachedAndDeleteFallbackWorkWithoutRepeatedDiskChecks() {
        val tempDir = Files.createTempDirectory("hex-cache-fallback-test").toFile()
        try {
            ModelStore.resetCacheForTest(tempDir)
            assertTrue(ModelStore.isInstalledCached(SpeechModel.WhisperTiny))
            assertFalse(ModelStore.isInstalledCached(SpeechModel.Orukeet))

            val prefs = SpeechPreferences(InMemorySharedPreferences(), InMemorySharedPreferences(), NoopKeyStore())
            prefs.speechModel = SpeechModel.Orukeet
            val orukeetDir = ModelStore.modelDir(tempDir, SpeechModel.Orukeet).apply { mkdirs() }
            File(orukeetDir, "partial.bin").writeText("data")
            ModelStore.deleteFilesAndFallback(
                baseDir = tempDir,
                prefs = prefs,
                model = SpeechModel.Orukeet,
                activeBefore = SpeechModel.Orukeet,
                explicitBefore = SpeechModel.Orukeet,
            )
            assertFalse(orukeetDir.exists())
            assertEquals(SpeechModel.WhisperTiny, prefs.speechModel)
        } finally {
            ModelStore.resetCacheForTest(null)
            tempDir.deleteRecursively()
        }
    }

    private fun fakeConnection(
        url: String,
        body: ByteArray,
        onRead: (() -> Unit)? = null,
    ): HttpURLConnection = object : HttpURLConnection(URL(url)) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getInputStream(): InputStream = object : ByteArrayInputStream(body) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                onRead?.invoke()
                return super.read(b, off, len)
            }
        }
    }

    private class NoopKeyStore : ApiKeyStore {
        override fun read(): String? = null
        override fun write(key: String?) = Unit
        override fun hasKey(): Boolean = false
        override fun maskedPreview(): String? = null
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) if (v == null) data.remove(k) else data[k] = v
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
