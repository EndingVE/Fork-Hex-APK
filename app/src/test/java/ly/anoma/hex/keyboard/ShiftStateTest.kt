package ly.anoma.hex.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShiftStateTest {
    @Test fun singleTapTogglesOnAndTypingTurnsOff() {
        val shift = ShiftState()
        assertFalse(shift.uppercase)
        assertFalse(shift.locked)

        shift.down(100L)
        assertTrue(shift.uppercase)
        assertFalse(shift.locked)
        shift.up()
        assertTrue(shift.uppercase)
        assertFalse(shift.locked)

        shift.typed()
        assertFalse(shift.uppercase)
        assertFalse(shift.locked)
    }

    @Test fun doubleTapWithinWindowLocksCapsAndSingleTapUnlocks() {
        val shift = ShiftState()
        shift.down(100L)
        shift.up()
        shift.down(100L + ShiftState.DOUBLE_TAP_MS - 1L)
        assertTrue(shift.uppercase)
        assertTrue(shift.locked)
        shift.up()
        assertTrue(shift.locked)

        // Typing and auto(false) must leave Caps Lock active.
        shift.typed()
        shift.auto(false)
        assertTrue(shift.uppercase)
        assertTrue(shift.locked)

        // Next tap unlocks Caps Lock (uppercase stays true while finger is held down, false on lift).
        shift.down(600L)
        assertFalse(shift.locked)
        assertTrue(shift.uppercase)
        shift.up()
        assertFalse(shift.locked)
        assertFalse(shift.uppercase)
    }

    @Test fun slowSecondTapDoesNotLockCaps() {
        val shift = ShiftState()
        shift.down(100L)
        shift.up()
        assertEquals(ShiftState.Mode.On, shift.mode)

        shift.down(100L + ShiftState.DOUBLE_TAP_MS)
        shift.up()
        assertFalse(shift.locked)
        assertFalse(shift.uppercase)
    }

    @Test fun chordTypingReleasesShiftOnLiftWithoutCountingForDoubleTap() {
        val shift = ShiftState()
        shift.down(100L)
        assertTrue(shift.uppercase)
        shift.typed()
        shift.up()
        assertFalse(shift.uppercase)
        assertFalse(shift.locked)

        // Subsequent tap quickly after a chord must only turn Shift On, not lock.
        shift.down(150L)
        shift.up()
        assertTrue(shift.uppercase)
        assertFalse(shift.locked)
    }

    @Test fun autoRespectsHeldAndLockedAndUpdatesIdleState() {
        val shift = ShiftState()
        shift.auto(true)
        assertTrue(shift.uppercase)
        assertEquals(ShiftState.Mode.On, shift.mode)

        shift.auto(false)
        assertFalse(shift.uppercase)
        assertEquals(ShiftState.Mode.Off, shift.mode)

        // Held shift is left alone by auto(false).
        shift.down(200L)
        shift.auto(false)
        assertTrue(shift.uppercase)
        shift.up()

        // forgetTap prevents stale double tap.
        shift.down(300L)
        shift.up()
        shift.forgetTap()
        shift.down(350L)
        shift.up()
        assertFalse(shift.locked)
    }
}
