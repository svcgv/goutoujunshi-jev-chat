package com.jev.probe.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundAppTest {

    private val own = "com.goutoujunshi.chat"
    private val adapters = setOf("com.tencent.mm", "com.tencent.mobileqq")

    private fun tracker() = ForegroundApp.Tracker(own, adapters)

    private fun observe(
        tracker: ForegroundApp.Tracker,
        pkg: String?,
        role: ForegroundApp.WindowRole = ForegroundApp.WindowRole.Application
    ) = tracker.observe(ForegroundApp.Observation(pkg, role))

    @Test fun ourOwnOverlayIsNotAForeignApp() {
        val kind = ForegroundApp.classify(own, own, adapters)
        assertEquals(ForegroundApp.Kind.OwnApp, kind)
        // Regression: tapping 填入 collapsed the panel, our own package was seen
        // as foreground, and the run was cancelled so nothing was ever filled.
        assertFalse(ForegroundApp.shouldCancelWork(kind))
        assertFalse(ForegroundApp.shouldHideOverlay(kind))
    }

    @Test fun theChatAppKeepsTheRoundAlive() {
        val kind = ForegroundApp.classify("com.tencent.mm", own, adapters)
        assertEquals(ForegroundApp.Kind.ChatApp, kind)
        assertFalse(ForegroundApp.shouldCancelWork(kind))
        assertFalse(ForegroundApp.shouldHideOverlay(kind))
    }

    @Test fun anAppOutsideTheOverlayAllowlistIsForeign() {
        val kind = ForegroundApp.classify("com.other.chat", own, adapters)
        assertEquals(ForegroundApp.Kind.Foreign, kind)
    }

    @Test fun aRealForeignAppStillCancels() {
        val kind = ForegroundApp.classify("com.android.settings", own, adapters)
        assertTrue(ForegroundApp.shouldCancelWork(kind))
        assertTrue(ForegroundApp.shouldHideOverlay(kind))
    }

    @Test fun unknownForegroundDoesNotCancel() {
        val kind = ForegroundApp.classify(null, own, adapters)
        assertFalse(ForegroundApp.shouldCancelWork(kind))
    }

    @Test fun onlyWeChatAndQqAllowTheFloatingOverlay() {
        val allowed = tracker()
        for (pkg in listOf("com.tencent.mm", "com.tencent.mobileqq")) {
            val decision = observe(allowed, pkg)
            assertTrue(decision.overlayAllowed)
            assertEquals(ForegroundApp.OverlayEffect.SHOW, decision.overlayEffect)
            assertFalse(decision.cancelWork)
        }

        val hidden = tracker()
        for (pkg in listOf(
            "com.taobao.taobao",
            "com.ss.android.ugc.aweme",
            "com.ss.android.lark",
            "com.twitter.android"
        )) {
            val decision = observe(hidden, pkg)
            assertFalse(pkg, decision.overlayAllowed)
            assertEquals(pkg, ForegroundApp.OverlayEffect.HIDE, decision.overlayEffect)
            assertTrue(pkg, decision.cancelWork)
        }
    }

    @Test fun switchingFromChatToAnotherAppHidesAndQqBringsItBack() {
        val tracker = tracker()
        assertTrue(observe(tracker, "com.tencent.mm").overlayAllowed)
        assertFalse(observe(tracker, "com.taobao.taobao").overlayAllowed)
        assertTrue(observe(tracker, "com.tencent.mobileqq").overlayAllowed)
    }

    @Test fun keyboardSystemOverlayAndEmptyPackagePreserveTheStableChatChoice() {
        val tracker = tracker()
        observe(tracker, "com.tencent.mm")

        val observations = listOf(
            "com.google.android.inputmethod.latin" to ForegroundApp.WindowRole.InputMethod,
            "com.android.systemui" to ForegroundApp.WindowRole.SystemOverlay,
            null to ForegroundApp.WindowRole.Application
        )
        for ((pkg, role) in observations) {
            val decision = observe(tracker, pkg, role)
            assertTrue("$pkg should preserve the active chat", decision.overlayAllowed)
            assertEquals(ForegroundApp.OverlayEffect.PRESERVE, decision.overlayEffect)
            assertFalse(decision.cancelWork)
        }
    }

    @Test fun anUnstableEventCannotRevealTheOverlayWithoutAStableChat() {
        val tracker = tracker()
        observe(tracker, "com.taobao.taobao")

        for (role in listOf(
            ForegroundApp.WindowRole.InputMethod,
            ForegroundApp.WindowRole.SystemOverlay,
            ForegroundApp.WindowRole.OwnOverlay
        )) {
            val decision = observe(tracker, null, role)
            assertFalse(decision.overlayAllowed)
            assertEquals(ForegroundApp.OverlayEffect.PRESERVE, decision.overlayEffect)
            assertFalse(decision.cancelWork)
        }
    }

    @Test fun ownOverlayKeepsTheRoundButSettingsAndAuthorizationScreensHideIt() {
        val tracker = tracker()
        assertTrue(observe(tracker, "com.tencent.mm").overlayAllowed)

        val ownOverlay = observe(tracker, own, ForegroundApp.WindowRole.OwnOverlay)
        assertEquals(ForegroundApp.OverlayEffect.PRESERVE, ownOverlay.overlayEffect)
        assertTrue(ownOverlay.overlayAllowed)
        assertFalse(ownOverlay.cancelWork)

        val settings = observe(tracker, own)
        assertFalse(settings.overlayAllowed)
        assertEquals(ForegroundApp.OverlayEffect.HIDE, settings.overlayEffect)
        assertTrue(settings.cancelWork)

        assertTrue(observe(tracker, "com.tencent.mm").overlayAllowed)
        val permission = observe(tracker, "com.android.permissioncontroller")
        assertFalse(permission.overlayAllowed)
        assertEquals(ForegroundApp.OverlayEffect.HIDE, permission.overlayEffect)
    }
}
