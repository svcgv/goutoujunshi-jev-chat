package com.jev.probe.capture

import android.view.accessibility.AccessibilityEvent
import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.Msg
import com.jev.probe.core.WorkScope
import com.jev.probe.core.WorkToken
import com.jev.probe.overlay.OverlayVisibility
import com.jev.probe.overlay.OverlayWindowState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ChatCaptureServiceTest {
    private val ownPackage = "com.goutoujunshi.chat"

    private fun foregroundWindow(
        id: Int,
        packageName: String,
        type: ForegroundLayerType,
        active: Boolean = false
    ) = ForegroundWindowLayer(id, packageName, type, active)

    private fun trackForeground(
        tracker: ForegroundApp.Tracker,
        previousAllowed: Boolean,
        eventPackage: String?,
        windowId: Int? = null,
        layers: List<ForegroundWindowLayer> = emptyList()
    ) = trackForegroundEvent(
        tracker = tracker,
        ownPackage = ownPackage,
        eventPackage = eventPackage,
        eventWindowId = windowId,
        windows = layers,
        previousOverlayAllowed = previousAllowed
    )

    @Test fun aUserBubbleTapIsNotSuppressedByTheForeignContentHold() {
        // Hold is consulted only while classifying an accessibility event. The
        // bubble gesture must still open the menu immediately after return.
        val tracker = ForegroundApp.Tracker(ownPackage, setOf("com.tencent.mm"))
        trackForeground(tracker, false, "com.tencent.mm")
        val foreign = trackForeground(
            tracker,
            previousAllowed = true,
            eventPackage = "com.taobao.taobao",
            windowId = 8,
            layers = listOf(foregroundWindow(8, "com.taobao.taobao", ForegroundLayerType.APPLICATION, true))
        )
        assertEquals(ForegroundApp.OverlayEffect.HIDE, foreign.decision.overlayEffect)
        // A user tap has no event type/package and cannot call the hold helper.
        val tapOpens = OverlayWindowState().acceptBubbleTap(
            nowMillis = 10_000L,
            debounceMillis = 280
        )
        assertTrue(tapOpens.open)
        assertFalse(tapOpens.close)
        // Only a target WINDOW_STATE_CHANGED clears the hold; menu opening needs
        // no such event and must not depend on toggling accessibility.
        assertFalse(foreignHoldClearsFor(
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, "com.tencent.mm", "com.tencent.mm"))
        assertTrue(foreignHoldClearsFor(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.tencent.mm", "com.tencent.mm"))
    }

    @Test fun theFirstVisibleChatMayShowTheBubbleEvenFromAContentEvent() {
        // The application layer is genuinely WeChat even though the event itself
        // is only a content refresh. First activation must not wait forever for
        // a later WINDOW_STATE_CHANGED.
        assertTrue(serviceMayShowFirstFrame(
            firstEnable = true,
            freshWindowEvent = false,
            appLayerMatches = true,
            eventLayerIsApplication = true
        ))
        // No application-layer evidence: own overlay/IME/background cannot reveal.
        assertFalse(serviceMayShowFirstFrame(
            firstEnable = true,
            freshWindowEvent = false,
            appLayerMatches = false,
            eventLayerIsApplication = true
        ))
        assertFalse(serviceMayShowFirstFrame(
            firstEnable = true,
            freshWindowEvent = false,
            appLayerMatches = true,
            eventLayerIsApplication = false
        ))
        // Later content may not resurrect a hidden bubble.
        assertFalse(serviceMayShowFirstFrame(
            firstEnable = false,
            freshWindowEvent = false,
            appLayerMatches = true,
            eventLayerIsApplication = true
        ))
        assertTrue(serviceMayShowFirstFrame(
            firstEnable = false,
            freshWindowEvent = true,
            appLayerMatches = true,
            eventLayerIsApplication = true
        ))
    }

    @Test fun aRealTargetWindowStateClearsTheLateOldChatHold() {
        val target = "com.tencent.mm"
        var holdUntil = 1000L
        fun contentMayShow(eventType: Int, eventPkg: String?, now: Long): Boolean {
            val clears = foreignHoldClearsFor(eventType, eventPkg, target)
            if (clears) holdUntil = 0L
            return now >= holdUntil || clears
        }
        assertTrue(contentMayShow(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, target, now = 300L))
        assertTrue(holdUntil == 0L)
        // A delayed old content event after leaving still must not re-show.
        holdUntil = 1000L
        assertFalse(contentMayShow(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, target, now = 300L))
        assertFalse(contentMayShow(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, target, now = 999L))
        assertTrue(contentMayShow(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, target, now = 1000L))
        // Foreign events never clear the hold.
        holdUntil = 1000L
        assertFalse(contentMayShow(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.taobao.taobao", now = 300L))
        assertFalse(contentMayShow(AccessibilityEvent.TYPE_VIEW_SCROLLED, target, now = 300L))
        assertTrue(foreignHoldClearsFor(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, target, target))
    }

    @Test fun titleCalibrationWaitsBoundedlyAndAlwaysReportsGiveUp() {
        // Opening the menu steals focus from the chat. The picker may wait for
        // the chat tree to come back, but it must never return silently.
        assertFalse(titleCalibrationWaitDone(attempt = 3, maxAttempts = 20, chatReady = false))
        assertTrue(titleCalibrationWaitDone(attempt = 20, maxAttempts = 20, chatReady = false))
        assertTrue(titleCalibrationWaitDone(attempt = 0, maxAttempts = 20, chatReady = true))
    }

    @Test fun aFreshForeignWindowStateBeatsAStaleChatRoot() {
        assertTrue(isForeignWindowStateEvent(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            "com.ss.android.ugc.aweme",
            ownPackage
        ))
        assertFalse(isForeignWindowStateEvent(
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            "com.ss.android.ugc.aweme",
            ownPackage
        ))
        assertFalse(isForeignWindowStateEvent(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            "com.tencent.mm",
            ownPackage
        ))
    }

    @Test fun trackerIsNotBuiltFromTheUnattachedServicePackage() {
        // Android constructs a Service before attaching its Context: packageName
        // is null here. Reading it during property initialization crashed the
        // process as soon as the accessibility service started.
        assertNull(createForegroundTracker(ownPackage = null, setOf("com.tencent.mm")))
        assertNull(createForegroundTracker(ownPackage = "  ", setOf("com.tencent.mm")))

        val tracker = createForegroundTracker(ownPackage, setOf("com.tencent.mm"))
        assertTrue(tracker != null)
        val decision = tracker!!.observe(ForegroundApp.Observation("com.tencent.mm"))
        assertEquals(ForegroundApp.OverlayEffect.SHOW, decision.overlayEffect)
    }

    @Test fun accessibilityEventsCannotReplacePendingReview() {
        assertTrue(shouldIgnoreAccessibilityEvents(reviewPending = true))
    }

    @Test fun accessibilityEventsResumeAfterReview() {
        assertFalse(shouldIgnoreAccessibilityEvents(reviewPending = false))
    }

    @Test fun confirmationWaitsForOverlayFocusToReturnToChat() {
        assertEquals(ReviewConfirmationState.WAIT_FOR_CHAT_WINDOW,
            reviewConfirmationState("com.goutoujunshi.chat",
                "com.goutoujunshi.chat", "cn.soulapp.android"))
        assertEquals(ReviewConfirmationState.WAIT_FOR_CHAT_WINDOW,
            reviewConfirmationState(null,
                "com.goutoujunshi.chat", "cn.soulapp.android"))
    }

    @Test fun confirmationAcceptsOnlyTheOriginalChatApp() {
        assertEquals(ReviewConfirmationState.CHAT_CURRENT,
            reviewConfirmationState("cn.soulapp.android",
                "com.goutoujunshi.chat", "cn.soulapp.android"))
        assertEquals(ReviewConfirmationState.CHAT_CHANGED,
            reviewConfirmationState("com.tencent.mobileqq",
                "com.goutoujunshi.chat", "cn.soulapp.android"))
    }

    @Test fun titleChangeRefusesWritingToTheWrongChat() {
        val expected = ChatSnapshot("小林", listOf(Msg("other", "周六看展吗")))
        val live = ChatSnapshot("小周", listOf(Msg("other", "周六看展吗")))
        assertFalse(chatIdentityMatchesForWrite(expected, live))
    }

    @Test fun opaqueChatNeedsTwoSharedMessagesBeforeAnyDraftIsWritten() {
        val expected = ChatSnapshot(null, listOf(
            Msg("other", "周六看展吗"), Msg("me", "我下午有空")))
        assertTrue(chatIdentityMatchesForWrite(expected, expected.copy()))
        assertFalse(chatIdentityMatchesForWrite(expected, ChatSnapshot(null, listOf(
            Msg("other", "周六看展吗"), Msg("me", "我周日有空")))))
        assertFalse(chatIdentityMatchesForWrite(
            ChatSnapshot(null, listOf(Msg("other", "在吗"))),
            ChatSnapshot(null, listOf(Msg("other", "在吗")))))
    }

    @Test fun bindingAcceptsTheUnderlyingChatWhileOurOverlayOwnsFocus() {
        val live = ChatSnapshot("小林", listOf(
            Msg("other", "周六看展吗"), Msg("me", "我下午有空")))
        assertEquals(
            BindingChatFrame.READY,
            classifyBindingChatFrame(
                expectedPackage = "com.tencent.mm",
                expectedTitle = "小林",
                livePackage = "com.tencent.mm",
                liveSnapshot = live,
                liveRootFound = true
            )
        )
    }

    @Test fun bindingWaitsForAnUnderlyingChatRootInsteadOfRejectingTheOverlay() {
        assertEquals(
            BindingChatFrame.WAIT_FOR_CHAT,
            classifyBindingChatFrame(
                expectedPackage = "com.tencent.mm",
                expectedTitle = "小林",
                livePackage = null,
                liveSnapshot = null,
                liveRootFound = false
            )
        )
    }

    @Test fun bindingStillRejectsAGroupOrADifferentChat() {
        assertEquals(
            BindingChatFrame.GROUP_CHAT,
            classifyBindingChatFrame(
                expectedPackage = "com.tencent.mm",
                expectedTitle = "小林",
                livePackage = "com.tencent.mm",
                liveSnapshot = ChatSnapshot("群聊", emptyList(), isGroup = true),
                liveRootFound = true
            )
        )
        assertEquals(
            BindingChatFrame.CHAT_CHANGED,
            classifyBindingChatFrame(
                expectedPackage = "com.tencent.mm",
                expectedTitle = "小林",
                livePackage = "com.tencent.mm",
                liveSnapshot = ChatSnapshot("小周", listOf(Msg("other", "在吗"))),
                liveRootFound = true
            )
        )
    }

    @Test fun opaqueWeChatBindingNeedsAnExplicitUserChoice() {
        val live = ChatSnapshot(null, listOf(
            Msg("other", "周六看展吗"), Msg("me", "我下午有空")))
        assertEquals(
            BindingChatFrame.READY,
            classifyBindingChatFrame(
                expectedPackage = "com.tencent.mm",
                expectedTitle = null,
                livePackage = "com.tencent.mm",
                liveSnapshot = live,
                liveRootFound = true
            )
        )
        assertNull(bindingSelectedContactId(title = null, inferredContactId = "only-app-binding"))
        assertEquals("selected", bindingSelectedContactId(
            title = "小林", inferredContactId = "selected"))
    }

    @Test fun opaqueBindingRefusesMessagesFromADifferentChat() {
        val expected = ChatSnapshot(null, listOf(
            Msg("other", "周六看展吗"), Msg("me", "我下午有空")))
        val live = ChatSnapshot(null, listOf(
            Msg("other", "合同明早发你"), Msg("me", "收到，谢谢")))
        assertEquals(
            BindingChatFrame.CHAT_CHANGED,
            classifyBindingChatFrame(
                expectedPackage = "com.tencent.mm",
                expectedTitle = null,
                livePackage = "com.tencent.mm",
                liveSnapshot = live,
                liveRootFound = true,
                expectedSnapshot = expected
            )
        )
    }

    @Test fun resettingTheCaptureSessionInvalidatesAPendingBinding() {
        val session = CaptureSession()
        session.setEnabled(true)
        val bindingToken = session.beginReview()
        assertTrue(bindingToken != null)
        session.reset()
        assertFalse(session.confirmReview(bindingToken!!))
    }

    @Test fun aChatClickedFromTheMenuMustStillBeFoundAfterOurOverlayTakesFocus() {
        // The overlay panel and the IME can share a package (or the IME owns focus
        // outright). Neither may stop the service from finding the chat beneath it.
        val candidates = listOf(
            ChatWindowCandidate(0, "com.goutoujunshi.chat", false, true, 200_000),
            ChatWindowCandidate(1, "com.goutoujunshi.chat", false, false, 150_000),
            ChatWindowCandidate(2, "com.google.android.inputmethod.latin", false, true, 300_000),
            ChatWindowCandidate(3, "com.tencent.mm", true, false, 2_000_000)
        )
        assertEquals(
            "the underlying chat must survive focus moving to our overlay",
            "com.tencent.mm",
            selectChatWindowCandidate(candidates, null, ownPackage,
                setOf("com.tencent.mm", "com.tencent.mobileqq"))?.packageName
        )
    }

    @Test fun titleCalibrationAnchorRejectsAnEmptyOrChangedConversation() {
        val anchor = TitleCalibrationAnchor("com.tencent.mm", null, listOf(
            Msg("other", "周六看展吗"), Msg("me", "我下午有空")))
        assertTrue(anchor.stillDescribes(
            ChatSnapshot(null, listOf(Msg("other", "周六看展吗"), Msg("me", "我周日有事"))),
            "com.tencent.mm"))
        assertFalse(anchor.stillDescribes(ChatSnapshot(null, emptyList()), "com.tencent.mm"))
        assertFalse(anchor.stillDescribes(
            ChatSnapshot(null, listOf(Msg("other", "合同明早发你"))), "com.tencent.mm"))
        val titled = TitleCalibrationAnchor("com.tencent.mobileqq", "小林", listOf(
            Msg("other", "在吗")))
        assertFalse(titled.stillDescribes(ChatSnapshot("小周", listOf(Msg("other", "在吗"))),
            "com.tencent.mobileqq"))
    }

    @Test fun aRealSwitchToTaobaoOrDouyinHidesTheBubbleInsteadOfParkingIt() {
        val tracker = ForegroundApp.Tracker(ownPackage, setOf(
            "com.tencent.mm", "com.tencent.mobileqq"))
        var allowed = trackForeground(
            tracker,
            previousAllowed = false,
            eventPackage = "com.tencent.mm",
            windowId = 1,
            layers = listOf(foregroundWindow(1, "com.tencent.mm", ForegroundLayerType.APPLICATION, true))
        ).overlayAllowed
        assertTrue(allowed)

        // A new full-screen app is pushed above the chat. The old chat window is
        // still present and may even report active=true; the top/focused
        // application window is the one the user is looking at.
        for (foreign in listOf("com.taobao.taobao", "com.ss.android.ugc.aweme")) {
            val observed = trackForeground(
                tracker,
                previousAllowed = allowed,
                eventPackage = foreign,
                windowId = 8,
                layers = listOf(
                    foregroundWindow(1, "com.tencent.mm", ForegroundLayerType.APPLICATION, true),
                    foregroundWindow(8, foreign, ForegroundLayerType.APPLICATION, false)
                )
            )
            allowed = observed.overlayAllowed
            assertFalse(foreign, allowed)
            assertEquals(foreign, ForegroundApp.OverlayEffect.HIDE, observed.decision.overlayEffect)
            assertTrue(foreign, observed.decision.cancelWork)
        }
    }

    @Test fun aForeignEventWithOnlyItsOwnLayerCannotFallBackToTheOldChat() {
        val tracker = ForegroundApp.Tracker(ownPackage, setOf("com.tencent.mm"))
        trackForeground(tracker, false, "com.tencent.mm")
        val observed = trackForeground(
            tracker,
            previousAllowed = true,
            eventPackage = "com.taobao.taobao",
            windowId = 8,
            layers = listOf(foregroundWindow(8, "com.taobao.taobao", ForegroundLayerType.APPLICATION, true))
        )
        assertFalse(observed.overlayAllowed)
        assertEquals(ForegroundApp.OverlayEffect.HIDE, observed.decision.overlayEffect)
    }

    @Test fun serviceOnlyShowsForWeChatAndQqAndRestoresAfterForeignApps() {
        val tracker = ForegroundApp.Tracker(ownPackage, setOf(
            "com.tencent.mm", "com.tencent.mobileqq"))
        var allowed = false

        val wechat = trackForeground(tracker, allowed, "com.tencent.mm")
        allowed = wechat.overlayAllowed
        assertTrue(allowed)
        assertEquals(ForegroundApp.OverlayEffect.SHOW, wechat.decision.overlayEffect)

        for (foreign in listOf("com.taobao.taobao", "com.ss.android.ugc.aweme")) {
            val hidden = trackForeground(tracker, allowed, foreign)
            allowed = hidden.overlayAllowed
            assertFalse(foreign, allowed)
            assertEquals(ForegroundApp.OverlayEffect.HIDE, hidden.decision.overlayEffect)
            assertTrue(hidden.decision.cancelWork)
        }

        val returned = trackForeground(tracker, allowed, "com.tencent.mobileqq")
        assertTrue(returned.overlayAllowed)
        assertEquals(ForegroundApp.OverlayEffect.SHOW, returned.decision.overlayEffect)
    }

    @Test fun keyboardSystemPopupAndOwnOverlayPreserveTheVisibleChatBubble() {
        val tracker = ForegroundApp.Tracker(ownPackage, setOf(
            "com.tencent.mm", "com.tencent.mobileqq"))
        var allowed = trackForeground(
            tracker,
            previousAllowed = false,
            eventPackage = "com.tencent.mm",
            windowId = 1,
            layers = listOf(foregroundWindow(1, "com.tencent.mm", ForegroundLayerType.APPLICATION, true))
        ).overlayAllowed
        assertTrue(allowed)

        val transient = listOf(
            foregroundWindow(2, "com.google.android.inputmethod.latin", ForegroundLayerType.INPUT_METHOD, true),
            foregroundWindow(3, "com.android.systemui", ForegroundLayerType.SYSTEM_OVERLAY, true),
            foregroundWindow(4, ownPackage, ForegroundLayerType.ACCESSIBILITY_OVERLAY, true)
        )
        for (layer in transient) {
            val observed = trackForeground(
                tracker,
                previousAllowed = allowed,
                eventPackage = layer.packageName,
                windowId = layer.id,
                layers = listOf(layer)
            )
            allowed = observed.overlayAllowed
            assertTrue(layer.packageName, allowed)
            assertEquals(ForegroundApp.OverlayEffect.PRESERVE, observed.decision.overlayEffect)
            assertFalse(observed.decision.cancelWork)
        }
    }

    @Test fun settingsOwnScreensAndPermissionPagesHideTheBubble() {
        val tracker = ForegroundApp.Tracker(ownPackage, setOf(
            "com.tencent.mm", "com.tencent.mobileqq"))
        var allowed = trackForeground(tracker, false, "com.tencent.mm").overlayAllowed
        assertTrue(allowed)

        for (foreign in listOf(ownPackage, "com.android.permissioncontroller")) {
            val observed = trackForeground(
                tracker,
                previousAllowed = allowed,
                eventPackage = foreign,
                windowId = 7,
                layers = listOf(foregroundWindow(7, foreign, ForegroundLayerType.APPLICATION, true))
            )
            allowed = observed.overlayAllowed
            assertFalse(foreign, allowed)
            assertEquals(ForegroundApp.OverlayEffect.HIDE, observed.decision.overlayEffect)
            assertTrue(observed.decision.cancelWork)
        }
    }

    @Test fun unstableLayerCannotRevealTheBubbleWithoutAStableChat() {
        val tracker = ForegroundApp.Tracker(ownPackage, setOf("com.tencent.mm"))
        val observed = trackForeground(
            tracker,
            previousAllowed = false,
            eventPackage = "com.android.systemui",
            windowId = 9,
            layers = listOf(foregroundWindow(9, "com.android.systemui", ForegroundLayerType.SYSTEM_OVERLAY, true))
        )
        assertFalse(observed.overlayAllowed)
        assertEquals(ForegroundApp.OverlayEffect.PRESERVE, observed.decision.overlayEffect)
    }

    @Test fun aTransientClockEventCannotRevealTheBubbleForAForegroundChat() {
        val tracker = ForegroundApp.Tracker(ownPackage, setOf("com.tencent.mm"))
        trackForeground(
            tracker,
            previousAllowed = false,
            eventPackage = "com.tencent.mm",
            windowId = 1,
            layers = listOf(foregroundWindow(1, "com.tencent.mm", ForegroundLayerType.APPLICATION, true))
        )
        val layer = foregroundWindow(
            1, "com.tencent.mm", ForegroundLayerType.APPLICATION, active = true)
        assertFalse(requiresFreshChatWindowEvent(layer, stableMatches = true))
        assertTrue(requiresFreshChatWindowEvent(layer, stableMatches = false))

        val systemPopup = foregroundWindow(
            2, "com.android.systemui", ForegroundLayerType.SYSTEM_OVERLAY, active = true)
        assertFalse(requiresFreshChatWindowEvent(systemPopup, stableMatches = true))

        val chatLayer = foregroundWindow(
            1, "com.tencent.mm", ForegroundLayerType.APPLICATION, active = true)
        assertEquals(OverlaySurface.NONE, serviceOverlaySurface(
            stableMatches = true,
            appLayerMatches = true,
            visibleChatMatches = true,
            ownActivity = false,
            stableOverlayAllowed = false))
        assertEquals(OverlaySurface.SHOW, serviceOverlaySurface(
            stableMatches = true,
            appLayerMatches = true,
            visibleChatMatches = true,
            ownActivity = false,
            stableOverlayAllowed = true))
        assertEquals(OverlaySurface.HIDE, serviceOverlaySurface(
            stableMatches = false,
            appLayerMatches = true,
            visibleChatMatches = true,
            ownActivity = false,
            stableOverlayAllowed = true))
        assertEquals(OverlaySurface.HIDE, serviceOverlaySurface(
            stableMatches = true,
            appLayerMatches = true,
            visibleChatMatches = true,
            ownActivity = true,
            stableOverlayAllowed = true))
        assertEquals(chatLayer, accessibleForegroundLayer(
            "com.tencent.mm", 1, listOf(chatLayer)))
    }

    @Test fun restoringTheBubbleDoesNotOpenOrReplayThePreviousPanel() {
        // Re-entering WeChat may restore the bubble, but it is not a new user
        // tap: no prior panel page/replies may be reopened by an accessibility
        // event. The menu must remain closed until the user taps the bubble.
        assertFalse(OverlayVisibility.panelVisible(
            expanded = false,
            hiddenForShot = false,
            foregroundAllowed = true
        ))
        assertTrue(OverlayVisibility.bubbleVisible(
            hiddenForShot = false,
            foregroundAllowed = true
        ))
    }

    @Test fun calibrationBlockersAreActionableAndOnlyAcceptWeChatOrQq() {
        assertEquals(
            "标题区域仅支持微信和 QQ。请回到对应的一对一聊天后重试。",
            titleCalibrationBlocker(
                serviceActive = true,
                reviewPending = false,
                analyzing = false,
                chatPackage = "com.taobao.taobao"
            )
        )
        assertEquals(
            "无法读取当前聊天窗口。请回到微信或 QQ 的一对一聊天后重试。",
            titleCalibrationBlocker(
                serviceActive = true,
                reviewPending = false,
                analyzing = false,
                chatPackage = null
            )
        )
        assertNull(titleCalibrationBlocker(
            serviceActive = true,
            reviewPending = false,
            analyzing = false,
            chatPackage = "com.tencent.mm"
        ))
    }

    @Test fun calibrationAnchorRejectsAppSwitchNewChatAndLostMessages() {
        val anchor = TitleCalibrationAnchor(
            packageName = "com.tencent.mm",
            title = null,
            messages = listOf(Msg("other", "周六看展吗"), Msg("me", "我下午有空"))
        )
        val sameChat = ChatSnapshot(null, listOf(
            Msg("other", "周六看展吗"), Msg("me", "我下午有空"), Msg("other", "两点见")))
        val differentChat = ChatSnapshot(null, listOf(Msg("other", "合同明早发你")))
        val sameVisibleMessages = ChatSnapshot(null, listOf(
            Msg("other", "周六看展吗"), Msg("me", "我下午有空")))

        assertTrue(anchor.stillDescribes(sameChat, "com.tencent.mm"))
        assertFalse(anchor.stillDescribes(sameChat, "com.tencent.mobileqq"))
        assertFalse(anchor.stillDescribes(differentChat, "com.tencent.mm"))
        assertTrue(anchor.stillDescribes(sameVisibleMessages, "com.tencent.mm"))
        assertFalse(anchor.stillDescribes(ChatSnapshot("小林", emptyList()), "com.tencent.mm"))
    }

    @Test fun calibrationFocusLossCannotCancelItsOwnLifecycleToken() {
        val serviceAlive = AtomicBoolean(true)
        val token = WorkToken(enabled = { serviceAlive.get() })
        val reviewClickSession = CaptureSession()
        reviewClickSession.setEnabled(true)
        val reviewToken = reviewClickSession.beginReview()
        assertTrue(reviewToken != null)

        // Hiding the bubble and handing focus to the capture Activity emits an
        // own-window event. That must not invalidate the calibration screenshot.
        reviewClickSession.reset()
        assertTrue(token.isActive())

        serviceAlive.set(false)
        assertFalse(token.isActive())
    }

    @Test fun anAccessibilityHintIsNotMistakenForAnExistingDraft() {
        assertEquals("", composerDraftText("输入消息", showingHint = true))
        assertEquals("KEEP_ME", composerDraftText("KEEP_ME", showingHint = false))
        assertEquals("", composerDraftText(null, showingHint = false))
    }
}

/**
 * Mirrors the submit/scope pair used by [ChatCaptureService.fillInput]. It
 * proves that closing a result card cannot abort a write, while a conversation
 * or capture-session reset still can.
 */
private class ScopedFill(
    private val result: WorkToken,
    private val session: WorkToken
) {
    private val attempts = AtomicInteger()
    private val writeStarted = CountDownLatch(1)

    fun run(process: () -> Unit): Boolean {
        val finished = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val future = java.util.concurrent.FutureTask<Unit> {
            try {
                WorkScope.run(session) {
                    repeat(3) { attempt ->
                        if (attempt > 0) result.checkActive()
                        Thread.sleep(20)
                    }
                    attempts.incrementAndGet()
                    writeStarted.countDown()
                    process()
                }
            } catch (_: CancellationException) { }
            finally { finished.countDown() }
        }
        result.onCancel { future.cancel(true) }
        executor.execute(future)
        finished.await(5, TimeUnit.SECONDS)
        executor.shutdownNow()
        return attempts.get() == 1
    }

    fun awaitWriteStart() = writeStarted.await(5, TimeUnit.SECONDS)
}

class ChatCaptureFillRaceTest {
    @Test fun closingTheResultCardCannotCancelAnInFlightWrite() {
        val session = WorkToken()
        val result = WorkToken()
        val fill = ScopedFill(result, session)
        val written = AtomicBoolean(false)
        val startedThread = Thread { fill.run { written.set(true) } }.apply { start() }
        assertTrue(fill.awaitWriteStart())
        result.cancel()
        startedThread.join(5_000)
        assertTrue(written.get())
    }

    @Test fun sessionResetCancelsTheWriteBeforeItStarts() {
        val session = WorkToken()
        val result = WorkToken()
        val fill = ScopedFill(result, session)
        val written = AtomicBoolean(false)
        val thread = Thread { fill.run { written.set(true) } }.apply { start() }
        session.cancel()
        thread.join(5_000)
        assertFalse(written.get())
    }

    @Test fun focusLossIsRetriedBeforeGivingUpOnAnEmptyComposer() {
        val reads = AtomicInteger()
        val unavailable = AtomicBoolean(true)
        val editor = object {
            fun read(): String? {
                reads.incrementAndGet()
                return if (unavailable.get()) {
                    unavailable.set(false)
                    null
                } else ""
            }
        }

        var focused: String? = null
        repeat(3) {
            if (focused != null) return@repeat
            editor.read()?.let { focused = it }
        }
        assertEquals("a failed re-read after focus must be retried", "", focused)
        assertEquals(2, reads.get())
    }

    @Test fun aCandidateAppendedAfterTheUserDraftIsNeverSuccess() {
        assertTrue(readbackIsExactCandidate(
            "周六下午我可以，两点见。", "周六下午我可以，两点见。"))
        assertFalse(readbackIsExactCandidate(
            "KEEPTRYKEEPXEFAINEET", "周六下午我可以，两点见。"))
        assertFalse(readbackIsExactCandidate(
            "KEEPTRY周六下午我可以，两点见。", "周六下午我可以，两点见。"))
        assertFalse(readbackIsExactCandidate("", "周六下午我可以，两点见。"))
    }

    @Test fun expectedDraftPassesReadbackInTheSameComposerAndConversation() {
        assertTrue(readbackMatchesTarget(
            expected = "先去忙一会儿",
            actualDraft = composeDraftReadback("先去忙一会儿", showingHint = false),
            identityMatches = true,
            hasEditor = true
        ))
    }

    @Test fun differentDraftNeverPassesReadbackOrAuthorisesAnotherWrite() {
        assertFalse(readbackMatchesTarget(
            expected = "先去忙一会儿",
            actualDraft = composeDraftReadback("用户自己的草稿", showingHint = false),
            identityMatches = true,
            hasEditor = true
        ))
        assertFalse(readbackMatchesTarget(
            expected = "先去忙一会儿",
            actualDraft = composeDraftReadback("先去忙一会儿", showingHint = false),
            identityMatches = false,
            hasEditor = true
        ))
        assertNull(composeDraftReadback("输入消息", showingHint = true))
    }

    @Test fun transientUnreadableTitleIsRetriedButNeverAuthorisesAWrite() {
        val observed = mutableListOf<FillVerifyResult>()
        val titleReadable = AtomicBoolean(false)
        repeat(6) { attempt ->
            val result = classifyFillVerification(
                hasRoot = true,
                hasExtractedSnapshot = true,
                identityMatches = titleReadable.get(),
                hasEditor = true,
                draftIsEmpty = true
            )
            observed += result
            if (!fillRetryAllowed(result, attempt, 6)) return@repeat
            if (attempt == 2) titleReadable.set(true)
        }
        assertEquals(FillVerifyStep.IDENTITY, observed.first().step)
        assertEquals(null, observed.last().step)
        assertTrue(observed.last().found)
        assertEquals(3, observed.count { it.step == FillVerifyStep.IDENTITY })
    }

    @Test fun transientMissingEditorIsRetriedButNeverAuthorisesAWrite() {
        val observed = mutableListOf<FillVerifyResult>()
        val editorPresent = AtomicBoolean(false)
        repeat(6) { attempt ->
            val result = classifyFillVerification(
                hasRoot = true,
                hasExtractedSnapshot = true,
                identityMatches = true,
                hasEditor = editorPresent.get(),
                draftIsEmpty = true
            )
            observed += result
            if (!fillRetryAllowed(result, attempt, 6)) return@repeat
            if (attempt == 1) editorPresent.set(true)
        }
        assertEquals(FillVerifyStep.EDITOR, observed.first().step)
        assertTrue(observed.last().found)
    }

    @Test fun nonEmptyDraftStopsRetriesImmediately() {
        val result = classifyFillVerification(
            hasRoot = true,
            hasExtractedSnapshot = true,
            identityMatches = true,
            hasEditor = true,
            draftIsEmpty = false
        )
        assertEquals(FillVerifyStep.DRAFT, result.step)
        assertFalse(fillRetryAllowed(result, 0, 6))
    }

    @Test fun focusLossNeverAuthorisesWritingToAnUnknownComposer() {
        val reads = AtomicInteger()
        fun readEditor(): String? {
            reads.incrementAndGet()
            return null
        }
        var focused: String? = null
        repeat(3) {
            if (focused != null) return@repeat
            readEditor()?.let { focused = it }
        }
        assertNull(focused)
        assertEquals(3, reads.get())
    }
}
