package com.jev.probe.overlay

import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayWindowStateTest {

    @Test
    fun backFocusedPanelRemainsNonModalForTouchesOutsideIt() {
        val focused = OverlayWindowFlags.panel(
            focusable = true,
            touchPassthrough = false
        )

        assertEquals(0, focused and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        assertTrue(focused and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
    }

    @Test
    fun closingThePanelClearsStaleFocusAndTouchBlocking() {
        val review = OverlayWindowState(expanded = true, focusable = true)
            .touchPassthrough(true)
            .collapse()

        assertFalse(review.expanded)
        assertFalse(review.focusable)
        assertFalse(review.touchPassthrough)
    }

    @Test
    fun screenshotHidingWinsUntilTheCaptureHasFinished() {
        val duringCapture = OverlayWindowState(expanded = true)
            .hiddenForShot(true)

        assertFalse(duringCapture.bubbleVisible)
        assertFalse(duringCapture.panelVisible)
        assertTrue(duringCapture.hiddenForShot(false).panelVisible)
    }

    @Test
    fun restoringAScreenshotNeverReopensAPanelClosedDuringCapture() {
        val closedDuringCapture = OverlayWindowState(expanded = true)
            .hiddenForShot(true)
            .collapse()
            .hiddenForShot(false)

        assertFalse(closedDuringCapture.panelVisible)
        assertFalse(closedDuringCapture.touchPassthrough)
    }

    @Test
    fun passthroughKeepsThePanelNonModalAndNotTouchable() {
        val flags = OverlayWindowFlags.panel(
            focusable = true,
            touchPassthrough = true
        )

        assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
        assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
    }

    @Test
    fun aLaterDeliberateTapCanStillCloseThePanel() {
        val opened = OverlayWindowState(expanded = true, lastBubbleTapAt = 1_000)
        val closed = opened.acceptBubbleTap(nowMillis = 1_400, debounceMillis = 280)

        assertTrue(closed.close)
        assertFalse(closed.state.expanded)
    }

    @Test
    fun aRepeatedBubbleTapCannotImmediatelyUndoTheFirstTap() {
        val first = OverlayWindowState().acceptBubbleTap(
            nowMillis = 1_000,
            debounceMillis = 280
        )
        val repeat = first.state.acceptBubbleTap(
            nowMillis = 1_180,
            debounceMillis = 280
        )

        assertTrue(first.open)
        assertTrue(repeat.ignored)
        assertTrue(repeat.state.expanded)
    }
}
