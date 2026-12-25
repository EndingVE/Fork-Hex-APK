package ly.anoma.hex.sensory

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeySoundEngineTest {
    @Test fun clampVolumeHandlesNanAndOutOfBoundsValues() {
        assertEquals(KeySoundPolicy.DEFAULT_VOLUME, KeySoundPolicy.clampVolume(Float.NaN), 0f)
        assertEquals(0f, KeySoundPolicy.clampVolume(-0.25f), 0f)
        assertEquals(0f, KeySoundPolicy.clampVolume(0f), 0f)
        assertEquals(0.42f, KeySoundPolicy.clampVolume(0.42f), 0.0001f)
        assertEquals(1f, KeySoundPolicy.clampVolume(1.5f), 0f)
    }

    @Test fun shouldPlayEnforcesProfileModeReleasedAndVolumeGuards() {
        assertTrue(
            KeySoundPolicy.shouldPlay(
                released = false,
                profile = SoundProfile.Thock,
                hasAudioManager = true,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                volume = 0.5f,
            ),
        )
        assertFalse(
            KeySoundPolicy.shouldPlay(
                released = true,
                profile = SoundProfile.Thock,
                hasAudioManager = true,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                volume = 0.5f,
            ),
        )
        assertFalse(
            KeySoundPolicy.shouldPlay(
                released = false,
                profile = SoundProfile.Off,
                hasAudioManager = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                volume = 0.5f,
            ),
        )
        assertFalse(
            KeySoundPolicy.shouldPlay(
                released = false,
                profile = SoundProfile.System,
                hasAudioManager = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                volume = 0.5f,
            ),
        )
        assertFalse(
            KeySoundPolicy.shouldPlay(
                released = false,
                profile = SoundProfile.SoftClick,
                hasAudioManager = true,
                ringerMode = AudioManager.RINGER_MODE_VIBRATE,
                volume = 0.5f,
            ),
        )
        assertFalse(
            KeySoundPolicy.shouldPlay(
                released = false,
                profile = SoundProfile.SoftClick,
                hasAudioManager = true,
                ringerMode = AudioManager.RINGER_MODE_SILENT,
                volume = 0.5f,
            ),
        )
        assertFalse(
            KeySoundPolicy.shouldPlay(
                released = false,
                profile = SoundProfile.Typewriter,
                hasAudioManager = true,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                volume = 0f,
            ),
        )
        assertTrue(
            KeySoundPolicy.shouldPlay(
                released = false,
                profile = SoundProfile.Typewriter,
                hasAudioManager = false,
                ringerMode = AudioManager.RINGER_MODE_SILENT,
                volume = Float.NaN,
            ),
        )
    }

    @Test fun synthGeneratesValidDeterministicRiffWaveForActiveProfiles() {
        assertEquals(0, KeySoundSynth.generateWav(SoundProfile.Off, KeyRole.Letter).size)
        assertEquals(0, KeySoundSynth.generateWav(SoundProfile.System, KeyRole.Letter).size)

        val wav = KeySoundSynth.generateWav(SoundProfile.Thock, KeyRole.Letter)
        assertTrue(wav.size > KeySoundSynth.HEADER_BYTES)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
    }
}
