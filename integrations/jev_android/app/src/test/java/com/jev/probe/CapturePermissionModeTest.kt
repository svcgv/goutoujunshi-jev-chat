package com.jev.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CapturePermissionModeTest {

    @Test fun oneShotScreenshotIsTheDefaultMode() {
        assertEquals(
            CapturePermissionMode.SCREENSHOT,
            capturePermissionMode(session = false, importImage = false)
        )
    }

    @Test fun importAndSessionRemainDistinct() {
        assertEquals(
            CapturePermissionMode.IMPORT,
            capturePermissionMode(session = false, importImage = true)
        )
        assertEquals(
            CapturePermissionMode.SESSION,
            capturePermissionMode(session = true, importImage = false)
        )
    }

    @Test fun contradictoryImportAndSessionRequestIsRejected() {
        assertNull(capturePermissionMode(session = true, importImage = true))
    }
}
