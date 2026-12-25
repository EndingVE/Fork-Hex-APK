package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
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

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
