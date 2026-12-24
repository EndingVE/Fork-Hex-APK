package ly.anoma.hex.sensory

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeySoundSynthTest {
    @Test
    fun offAndSystemProfilesProduceEmptyArray() {
        for (role in KeyRole.entries) {
            assertEquals(0, KeySoundSynth.generateWav(SoundProfile.Off, role).size)
            assertEquals(0, KeySoundSynth.generateWav(SoundProfile.System, role).size)
        }
    }

    @Test
    fun activeProfilesEmitValidRiffWaveHeadersAndBoundedDuration() {
        val activeProfiles = SoundProfile.entries.filter { it != SoundProfile.Off && it != SoundProfile.System }
        for (profile in activeProfiles) {
            for (role in KeyRole.entries) {
                val wav = KeySoundSynth.generateWav(profile, role)
                assertTrue("WAV too short for $profile/$role", wav.size > KeySoundSynth.HEADER_BYTES)

                val header = ByteBuffer.wrap(wav, 0, KeySoundSynth.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
                assertEquals(wav.size - 8, header.getInt(4))
                assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
                assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
                assertEquals(16, header.getInt(16))
                assertEquals(1.toShort(), header.getShort(20)) // PCM
                assertEquals(1.toShort(), header.getShort(22)) // Mono
                assertEquals(44_100, header.getInt(24))
                assertEquals(88_200, header.getInt(28))
                assertEquals(2.toShort(), header.getShort(32))
                assertEquals(16.toShort(), header.getShort(34))
                assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

                val dataSize = header.getInt(40)
                assertEquals(wav.size - KeySoundSynth.HEADER_BYTES, dataSize)
                assertEquals(0, dataSize % 2)

                val sampleCount = dataSize / 2
                val durationMs = sampleCount * 1000.0 / KeySoundSynth.SAMPLE_RATE
                assertTrue(
                    "Duration out of 22..38 ms bounds ($durationMs ms) for $profile/$role",
                    durationMs in 22.0..38.5,
                )
            }
        }
    }

    @Test
    fun pcmSamplesAreNonSilentAndNonClippingForEveryProfile() {
        val activeProfiles = SoundProfile.entries.filter { it != SoundProfile.Off && it != SoundProfile.System }
        for (profile in activeProfiles) {
            for (role in KeyRole.entries) {
                val wav = KeySoundSynth.generateWav(profile, role)
                val samples = ByteBuffer.wrap(wav, KeySoundSynth.HEADER_BYTES, wav.size - KeySoundSynth.HEADER_BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN)
                var maxAbs = 0
                while (samples.hasRemaining()) {
                    val sample = samples.short.toInt()
                    val magnitude = abs(sample)
                    if (magnitude > maxAbs) maxAbs = magnitude
                    assertTrue(
                        "Clipping detected ($sample) for $profile/$role",
                        sample in -32766..32766,
                    )
                }
                assertTrue(
                    "PCM waveform appears silent (peak=$maxAbs) for $profile/$role",
                    maxAbs > 5_000,
                )
            }
        }
    }

    @Test
    fun synthesisIsDeterministicAndDistinguishesProfilesAndDeepRoles() {
        val thockLetterA = KeySoundSynth.generateWav(SoundProfile.Thock, KeyRole.Letter)
        val thockLetterB = KeySoundSynth.generateWav(SoundProfile.Thock, KeyRole.Letter)
        assertArrayEquals(thockLetterA, thockLetterB)

        val softClickLetter = KeySoundSynth.generateWav(SoundProfile.SoftClick, KeyRole.Letter)
        val typewriterLetter = KeySoundSynth.generateWav(SoundProfile.Typewriter, KeyRole.Letter)
        assertFalse(thockLetterA.contentEquals(softClickLetter))
        assertFalse(thockLetterA.contentEquals(typewriterLetter))
        assertFalse(softClickLetter.contentEquals(typewriterLetter))

        val thockSpace = KeySoundSynth.generateWav(SoundProfile.Thock, KeyRole.Space)
        assertFalse(thockLetterA.contentEquals(thockSpace))
    }
}
