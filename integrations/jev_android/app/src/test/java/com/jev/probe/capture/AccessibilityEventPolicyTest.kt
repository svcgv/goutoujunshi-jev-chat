package com.jev.probe.capture

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class AccessibilityEventPolicyTest {
    @Test fun contentChangesAreCoalescedBeforeFullTreeScan() {
        assertEquals(
            AccessibilityScanAction.DEFER,
            AccessibilityEventPolicy.scanAction(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED),
        )
    }

    @Test fun scrollBurstsAreCoalescedBeforeFullTreeScan() {
        assertEquals(
            AccessibilityScanAction.DEFER,
            AccessibilityEventPolicy.scanAction(AccessibilityEvent.TYPE_VIEW_SCROLLED),
        )
    }

    @Test fun windowChangesStayImmediateForIdentitySafety() {
        assertEquals(
            AccessibilityScanAction.IMMEDIATE,
            AccessibilityEventPolicy.scanAction(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED),
        )
    }

    @Test fun unrelatedTypeAllMaskEventsDoNotTouchTheTree() {
        assertEquals(
            AccessibilityScanAction.IGNORE,
            AccessibilityEventPolicy.scanAction(AccessibilityEvent.TYPE_VIEW_FOCUSED),
        )
    }
}
