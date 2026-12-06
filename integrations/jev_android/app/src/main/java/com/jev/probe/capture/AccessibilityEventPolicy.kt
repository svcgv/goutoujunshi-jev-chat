package com.jev.probe.capture

import android.view.accessibility.AccessibilityEvent

/** What the service must do before touching the active window tree. */
internal enum class AccessibilityScanAction {
    IMMEDIATE,
    DEFER,
    IGNORE
}

internal object AccessibilityEventPolicy {
    /**
     * The service is registered for typeAllMask because adapters need events from
     * several Android versions. Only window identity changes justify an immediate
     * full tree read. Content and scroll bursts are coalesced by the service before
     * [android.accessibilityservice.AccessibilityService.rootInActiveWindow] is read.
     */
    fun scanAction(eventType: Int): AccessibilityScanAction = when (eventType) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> AccessibilityScanAction.IMMEDIATE
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        AccessibilityEvent.TYPE_VIEW_SCROLLED -> AccessibilityScanAction.DEFER
        else -> AccessibilityScanAction.IGNORE
    }
}
