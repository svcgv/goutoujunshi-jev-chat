package com.jev.probe.overlay

import android.view.WindowManager

/**
 * The window state that decides whether an overlay surface is visible, can be
 * touched and can receive BACK. Keeping these decisions in one value prevents
 * screenshot hiding, IME focus and backfill passthrough from overwriting each
 * other in different parts of the controller.
 */
internal data class OverlayWindowState(
    val expanded: Boolean = false,
    val hiddenForShot: Boolean = false,
    val focusable: Boolean = false,
    val touchPassthrough: Boolean = false,
    val lastBubbleTapAt: Long? = null
) {
    val bubbleVisible: Boolean get() = !hiddenForShot
    val panelVisible: Boolean get() = expanded && !hiddenForShot

    fun expanded(value: Boolean): OverlayWindowState = copy(expanded = value)

    fun focusable(value: Boolean): OverlayWindowState = copy(focusable = value)

    fun touchPassthrough(value: Boolean): OverlayWindowState =
        copy(touchPassthrough = value)

    fun hiddenForShot(value: Boolean): OverlayWindowState =
        copy(hiddenForShot = value)

    /** Dismissal always clears window state that could leave the panel stuck. */
    fun collapse(): OverlayWindowState = copy(
        expanded = false,
        focusable = false,
        touchPassthrough = false
    )

    fun acceptBubbleTap(nowMillis: Long, debounceMillis: Int): BubbleTapResult {
        val previous = lastBubbleTapAt
        if (previous != null && nowMillis >= previous &&
            nowMillis - previous < debounceMillis) {
            return BubbleTapResult(
                state = this,
                open = false,
                close = false,
                ignored = true
            )
        }

        val opened = !expanded
        return BubbleTapResult(
            state = copy(expanded = opened, lastBubbleTapAt = nowMillis),
            open = opened,
            close = !opened
        )
    }
}

internal data class BubbleTapResult(
    val state: OverlayWindowState,
    val open: Boolean,
    val close: Boolean,
    val ignored: Boolean = false
)

internal object OverlayWindowFlags {
    /**
     * Keeping NOT_TOUCH_MODAL is essential: a review page needs window focus for
     * its editor, while swipes outside that page must still reach the chat app.
     */
    const val BASE_PANEL_FLAGS: Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

    fun panel(focusable: Boolean, touchPassthrough: Boolean): Int {
        var flags = BASE_PANEL_FLAGS
        if (focusable) {
            flags = flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        }
        if (touchPassthrough) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return flags
    }
}
