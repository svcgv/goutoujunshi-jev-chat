package com.jev.probe.overlay

/**
 * Keeps automatic updates from reversing an explicit close.
 *
 * A close is durable until the next bubble tap. In-flight analysis, screenshots
 * and backfill callbacks may still refresh the hidden panel, but cannot expand it.
 */
internal class OverlayPanelPolicy {
    private var dismissedByUser = false

    fun onPanelOpened() { dismissedByUser = false }
    fun onPanelClosed() { dismissedByUser = true }

    fun backgroundMayOpen(): Boolean = !dismissedByUser
}
