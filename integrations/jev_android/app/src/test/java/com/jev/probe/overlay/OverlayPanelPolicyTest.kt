package com.jev.probe.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayPanelPolicyTest {
    @Test fun closingThePanelBlocksDelayedBackgroundOpen() {
        val policy = OverlayPanelPolicy()
        policy.onPanelOpened()
        policy.onPanelClosed()

        assertFalse(policy.backgroundMayOpen())
    }

    @Test fun theNextExplicitBubbleTapMayReopen() {
        val policy = OverlayPanelPolicy()
        policy.onPanelOpened()
        policy.onPanelClosed()
        policy.onPanelOpened()

        assertTrue(policy.backgroundMayOpen())
    }
}
