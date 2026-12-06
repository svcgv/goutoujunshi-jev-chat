package com.jev.probe.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlaySessionVisibilityTest {
    @Test
    fun aUserHideBlocksBackgroundRepaintsInTheSameChat() {
        val hidden = OverlaySessionVisibility().hideForSession()
        val repeatedAllow = hidden.foregroundAllowedChanged(
            wasAllowed = true,
            allowed = true
        )

        assertFalse(hidden.allowsNewWindows)
        assertFalse(repeatedAllow.allowsNewWindows)
    }

    @Test
    fun leavingTheAllowedChatClearsTheUserHideLatch() {
        val hidden = OverlaySessionVisibility().hideForSession()
        val afterLeaving = hidden.foregroundAllowedChanged(
            wasAllowed = true,
            allowed = false
        )

        assertTrue(afterLeaving.allowsNewWindows)
    }
}
