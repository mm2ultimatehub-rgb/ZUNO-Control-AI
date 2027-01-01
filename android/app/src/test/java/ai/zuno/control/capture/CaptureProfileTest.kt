package ai.zuno.control.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureProfileTest {
    @Test
    fun wireNamesResolveWithoutCaseSensitivity() {
        assertEquals(CaptureProfile.BALANCED, CaptureProfile.fromWireName("BALANCED"))
        assertEquals(CaptureProfile.RESPONSIVE, CaptureProfile.fromWireName("responsive"))
        assertEquals(CaptureProfile.GAME, CaptureProfile.fromWireName("Game"))
        assertNull(CaptureProfile.fromWireName("turbo"))
    }

    @Test
    fun profilesHaveIncreasingCaptureCadence() {
        assertTrue(CaptureProfile.GAME.frameIntervalMs < CaptureProfile.RESPONSIVE.frameIntervalMs)
        assertTrue(CaptureProfile.RESPONSIVE.frameIntervalMs < CaptureProfile.BALANCED.frameIntervalMs)
    }

    private fun assertTrue(value: Boolean) {
        org.junit.Assert.assertTrue(value)
    }
}
