package com.jev.probe.capture

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.content.res.Configuration
import com.jev.probe.CapturePermissionActivity
import com.jev.probe.CoachActivity
import com.jev.probe.capture.ocr.CaptureHandoff
import com.jev.probe.capture.ocr.ProjectionCaptureService
import com.jev.probe.capture.ocr.ProjectionFrameBus
import com.jev.probe.capture.ocr.ProjectionSessionHandoff
import com.jev.probe.core.kb.Contact
import com.jev.probe.core.kb.ConversationBinding
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jev.probe.CrashLogger
import com.jev.probe.capture.ocr.MlKitOcr
import com.jev.probe.capture.ocr.OcrLine
import com.jev.probe.capture.ocr.ScreenCapture
import com.jev.probe.core.BubbleRect
import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.Msg
import com.jev.probe.core.Prefs
import com.jev.probe.core.GoutouGuidance
import com.jev.probe.core.WorkScope
import com.jev.probe.core.WorkToken
import com.jev.probe.coach.CoachOrchestrator
import com.jev.probe.coach.CoachRequest
import com.jev.probe.coach.CoachResponse
import com.jev.probe.coach.CoachTask
import com.jev.probe.coach.EndChatMode
import com.jev.probe.core.kb.ChatContext
import com.jev.probe.core.kb.ContextBuilder
import com.jev.probe.core.kb.ConversationFingerprints
import com.jev.probe.core.kb.KbStore
import com.jev.probe.jev.JevClient
import com.jev.probe.jev.VisionClient
import com.jev.probe.overlay.OverlayController
import com.jev.probe.overlay.OverlayCoachRunState
import com.jev.probe.overlay.OverlayCoachTurn
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.CancellationException
import java.util.concurrent.FutureTask

internal fun shouldIgnoreAccessibilityEvents(reviewPending: Boolean): Boolean = reviewPending

internal fun shouldReviewOcr(manual: Boolean, autoAnalyze: Boolean, latestFrom: String?): Boolean =
    manual || (autoAnalyze && latestFrom == "other")

internal enum class ReviewConfirmationState {
    WAIT_FOR_CHAT_WINDOW,
    CHAT_CURRENT,
    CHAT_CHANGED
}

internal fun reviewConfirmationState(
    livePackage: String?,
    ownPackage: String,
    expectedChatPackage: String
): ReviewConfirmationState = when (livePackage) {
    null, ownPackage -> ReviewConfirmationState.WAIT_FOR_CHAT_WINDOW
    expectedChatPackage -> ReviewConfirmationState.CHAT_CURRENT
    else -> ReviewConfirmationState.CHAT_CHANGED
}

/**
 * Floating OPEN/END quick actions. REPLY bypasses this builder so it always
 * passes through the existing capture and manual-transcript review first.
 */
internal fun buildOverlayCoachRequest(
    task: CoachTask,
    turn: OverlayCoachTurn,
    reviewedSnapshot: ChatSnapshot?,
    contactId: String?,
    relationship: String
): CoachRequest? {
    if (task != CoachTask.OPEN && task != CoachTask.END) return null
    return CoachRequest(
        task = task,
        contactId = contactId.takeIf { turn.includeStoredContext },
        relationship = relationship.takeIf { turn.includeStoredContext }.orEmpty(),
        snapshot = reviewedSnapshot.takeIf { turn.includeReviewedChat },
        userGoal = turn.goal.trim(),
        endMode = EndChatMode.TEMPORARY_LEAVE
    )
}

/** A reviewed transcript is reusable only while the captured conversation is unchanged. */
internal fun reviewedOverlayCoachSnapshot(
    current: ChatSnapshot?,
    reviewed: ChatSnapshot?,
    pkg: String
): ChatSnapshot? {
    if (pkg.isBlank() || current == null || reviewed == null) return null
    if (current.title != reviewed.title) return null
    if (current.signature() != reviewed.signature()) return null
    return reviewed
}

/** Pure ordering for the chat window to use when the overlay itself owns focus. */
internal data class ChatWindowCandidate(
    val index: Int,
    val packageName: String,
    val isApplicationWindow: Boolean,
    val isActive: Boolean,
    val area: Long
)

internal enum class BindingChatFrame {
    READY,
    WAIT_FOR_CHAT,
    CHAT_CHANGED,
    GROUP_CHAT
}

/**
 * Validate the chat window behind (or beside) the focusable binding panel.
 * `rootInActiveWindow` may be our own overlay, so callers must pass the root
 * selected from AccessibilityService.windows() as [livePackage].
 */
internal fun classifyBindingChatFrame(
    expectedPackage: String,
    expectedTitle: String?,
    livePackage: String?,
    liveSnapshot: ChatSnapshot?,
    liveRootFound: Boolean,
    expectedSnapshot: ChatSnapshot? = null
): BindingChatFrame {
    if (expectedPackage.isBlank() || !liveRootFound || livePackage.isNullOrBlank()) {
        return BindingChatFrame.WAIT_FOR_CHAT
    }
    if (livePackage != expectedPackage) return BindingChatFrame.CHAT_CHANGED
    if (liveSnapshot?.isGroup == true) return BindingChatFrame.GROUP_CHAT
    val expected = expectedTitle?.trim().orEmpty()
    val live = liveSnapshot?.title?.trim().orEmpty()
    if (expected.isNotEmpty() && live.isNotEmpty() && !expected.equals(live, ignoreCase = true)) {
        return BindingChatFrame.CHAT_CHANGED
    }
    if (live.isEmpty() && expectedSnapshot != null && liveSnapshot != null &&
        ConversationSwitch.isDifferentByMessages(
            expectedSnapshot.messages.map { it.text },
            liveSnapshot.messages.map { it.text }
        )) {
        return BindingChatFrame.CHAT_CHANGED
    }
    return BindingChatFrame.READY
}

/** An opaque window must be chosen by the user, never pre-selected by a single app binding. */
internal fun bindingSelectedContactId(title: String?, inferredContactId: String?): String? =
    inferredContactId?.takeIf { !title.isNullOrBlank() }

/** The Android window type, reduced to what the foreground decision needs. */
internal enum class ForegroundLayerType {
    APPLICATION,
    INPUT_METHOD,
    SYSTEM_OVERLAY,
    ACCESSIBILITY_OVERLAY
}

internal data class ForegroundWindowLayer(
    val id: Int,
    val packageName: String?,
    val type: ForegroundLayerType,
    val active: Boolean
)

/**
 * A WINDOW_STATE_CHANGED can be emitted by an IME or a system popup while the
 * chat stays underneath. Never replace the stable application with that layer.
 */
internal fun accessibleForegroundLayer(
    eventPackage: String?,
    eventWindowId: Int?,
    windows: List<ForegroundWindowLayer>
): ForegroundWindowLayer? {
    val event = windows.firstOrNull { it.id == eventWindowId }
    val application = windows.filter { it.type == ForegroundLayerType.APPLICATION }
    return event?.takeIf { it.type != ForegroundLayerType.APPLICATION }
        ?: application.firstOrNull { it.packageName == eventPackage }
        ?: application.firstOrNull { it.active }
        ?: application.firstOrNull()
        ?: windows.firstOrNull { it.active }
}

/**
 * An application layer already in the window list is not enough to prove the
 * event is a navigation. Content/caret bursts must not bring a hidden bubble
 * back; only a fresh WINDOW_STATE_CHANGED may do that.
 */
internal fun requiresFreshChatWindowEvent(
    layer: ForegroundWindowLayer?,
    stableMatches: Boolean
): Boolean =
    layer?.type == ForegroundLayerType.APPLICATION && !stableMatches

internal enum class OverlaySurface { SHOW, HIDE, NONE }

/**
 * Single service decision for every real event: hide our Activity immediately,
 * otherwise combine the Tracker with the root's actual package. A content event
 * can never display a bubble when the app layer or visible chat no longer match.
 */
internal fun serviceOverlaySurface(
    stableMatches: Boolean,
    appLayerMatches: Boolean,
    visibleChatMatches: Boolean,
    ownActivity: Boolean,
    stableOverlayAllowed: Boolean
): OverlaySurface = when {
    ownActivity -> OverlaySurface.HIDE
    stableMatches && !stableOverlayAllowed -> OverlaySurface.NONE
    stableMatches && appLayerMatches && visibleChatMatches && stableOverlayAllowed ->
        OverlaySurface.SHOW
    stableMatches -> OverlaySurface.HIDE
    stableOverlayAllowed && appLayerMatches && visibleChatMatches -> OverlaySurface.HIDE
    else -> OverlaySurface.NONE
}

/**
 * Decide whether this event may reveal the overlay. A first enable accepts a
 * content event only with true application-layer evidence for the target; an
 * unrelated/foreign event package is never optimistic. Later reveals need a
 * fresh WINDOW_STATE_CHANGED, never old content.
 */
internal fun serviceMayShowFirstFrame(
    firstEnable: Boolean,
    freshWindowEvent: Boolean,
    appLayerMatches: Boolean,
    eventLayerIsApplication: Boolean
): Boolean = (firstEnable && appLayerMatches && eventLayerIsApplication) ||
    (!firstEnable && freshWindowEvent)

/**
 * A fresh foreign WINDOW_STATE_CHANGED must win over any root pre-fetch. A root
 * may still name WeChat while its window is already behind a newly launched app.
 */
internal fun isForeignWindowStateEvent(
    eventType: Int,
    eventPackage: String?,
    ownPackage: String
): Boolean = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
    eventPackage != null && eventPackage != ownPackage &&
    eventPackage !in ForegroundApp.overlayPackages

/**
 * Whether a foreign-app hold blocks this event. A target chat's fresh
 * WINDOW_STATE_CHANGED is current navigation and always clears it; only stale
 * chat content/caret/scroll events remain suppressed for the short hold.
 */
internal fun foreignHoldClearsFor(
    eventType: Int,
    eventPackage: String?,
    targetPackage: String
): Boolean = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
    eventPackage == targetPackage

/** Maps a real accessibility event through Tracker before the service acts on it. */
internal fun trackForegroundEvent(
    tracker: ForegroundApp.Tracker,
    ownPackage: String,
    eventPackage: String?,
    eventWindowId: Int?,
    windows: List<ForegroundWindowLayer>,
    previousOverlayAllowed: Boolean
): ForegroundDecision {
    val layer = accessibleForegroundLayer(eventPackage, eventWindowId, windows)
    val role = when (layer?.type) {
        ForegroundLayerType.INPUT_METHOD -> ForegroundApp.WindowRole.InputMethod
        ForegroundLayerType.SYSTEM_OVERLAY -> ForegroundApp.WindowRole.SystemOverlay
        ForegroundLayerType.ACCESSIBILITY_OVERLAY ->
            if (layer.packageName == ownPackage) ForegroundApp.WindowRole.OwnOverlay
            else ForegroundApp.WindowRole.SystemOverlay
        ForegroundLayerType.APPLICATION -> ForegroundApp.WindowRole.Application
        null -> ForegroundApp.WindowRole.Application
    }
    val decision = tracker.observe(ForegroundApp.Observation(
        packageName = layer?.packageName ?: eventPackage,
        role = role
    ))
    val allowed = if (decision.overlayEffect == ForegroundApp.OverlayEffect.PRESERVE) {
        previousOverlayAllowed
    } else {
        decision.overlayAllowed
    }
    return ForegroundDecision(
        decision = decision,
        overlayAllowed = allowed,
        packageName = layer?.packageName ?: eventPackage
    )
}

internal data class ForegroundDecision(
    val decision: ForegroundApp.Decision,
    val overlayAllowed: Boolean,
    val packageName: String?
)

/**
 * Build the tracker only from an attached service package. AccessibilityService
 * property initialization happens before Android attaches its Context, where
 * packageName is null; constructing a Tracker there crashes process startup.
 */
internal fun createForegroundTracker(
    ownPackage: String?,
    adapterPackages: Set<String>
): ForegroundApp.Tracker? = ownPackage
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.let { ForegroundApp.Tracker(it, adapterPackages) }

/** The tracker result plus whether a real own Activity (not our overlay) caused it. */
internal data class ForegroundObservation(
    val decision: ForegroundDecision,
    val ownActivity: Boolean
)

/**
 * A title-picker start is finished either by a verified chat or by the retry
 * budget. There is no third "silent return" state: the caller must report it.
 */
internal fun titleCalibrationWaitDone(
    attempt: Int,
    maxAttempts: Int,
    chatReady: Boolean
): Boolean = chatReady || attempt >= maxAttempts

internal fun titleCalibrationBlocker(
    serviceActive: Boolean,
    reviewPending: Boolean,
    analyzing: Boolean,
    chatPackage: String?
): String? = when {
    !serviceActive -> "服务尚未就绪或已暂停。请确认悬浮助手已启用，再重试。"
    reviewPending -> "请先完成或取消当前核对，再设置标题识别区域。"
    analyzing -> "当前会话正在分析，请稍后或取消本轮后再设置标题区域。"
    chatPackage.isNullOrBlank() -> "无法读取当前聊天窗口。请回到微信或 QQ 的一对一聊天后重试。"
    chatPackage != "com.tencent.mm" && chatPackage != "com.tencent.mobileqq" ->
        "标题区域仅支持微信和 QQ。请回到对应的一对一聊天后重试。"
    else -> null
}

/** The conversation that existed just before a title-region screenshot. */
internal data class TitleCalibrationAnchor(
    val packageName: String,
    val title: String?,
    val messages: List<Msg>
) {
    /**
     * A changed title is a different person. An opaque WeChat/QQ window may have
     * new messages since the click, but at least one previously visible line must
     * still be present. A missing window or empty shared text is never accepted.
     */
    fun stillDescribes(live: ChatSnapshot, expectedPackage: String?): Boolean {
        if (packageName != expectedPackage || live.isGroup) return false
        val expected = title?.trim().orEmpty()
        val actual = live.title?.trim().orEmpty()
        if (expected.isNotEmpty()) {
            return actual.isEmpty() || expected.equals(actual, ignoreCase = true)
        }
        if (actual.isNotEmpty()) return false
        val earlier = messages.mapNotNull { it.text.trim().lowercase().takeIf(String::isNotEmpty) }.toSet()
        val now = live.messages.mapNotNull { it.text.trim().lowercase().takeIf(String::isNotEmpty) }
        return earlier.isNotEmpty() && now.any { it in earlier }
    }
}

internal fun selectChatWindowCandidate(
    candidates: List<ChatWindowCandidate>,
    preferredPackage: String?,
    ownPackage: String,
    supportedPackages: Set<String>
): ChatWindowCandidate? {
    val preferred = preferredPackage?.takeIf { it.isNotBlank() && it != ownPackage }
    return candidates.asSequence()
        .filter { it.packageName != ownPackage }
        .filter { it.packageName == preferred || it.packageName in supportedPackages }
        .sortedWith(
            compareByDescending<ChatWindowCandidate> { it.packageName == preferred }
                .thenByDescending { it.packageName in supportedPackages }
                .thenByDescending { it.isApplicationWindow }
                .thenByDescending { it.isActive }
                .thenByDescending { it.area }
                .thenBy { it.index }
        )
        .firstOrNull()
}

/**
 * The identity snapshot may come from the current, not-yet-reviewed capture.
 * It is never sent to the model as transcript context. It is used only to bind
 * a later fill click to the chat that was current when the user made the request.
 */
internal fun overlayCoachFillTarget(
    current: ChatSnapshot?,
    manualTitle: String?,
    pkg: String
): ChatSnapshot? {
    if (pkg.isBlank()) return null
    val title = current?.title?.takeIf { it.isNotBlank() }
        ?: manualTitle?.takeIf { it.isNotBlank() }
    return current?.copy(title = title ?: current.title)
        ?: ChatSnapshot(title, emptyList())
}

/**
 * Freeze the original conversation identity when a reply result is produced.
 * The generation-time current snapshot is used only after it is proven to be
 * the same conversation as the user-reviewed snapshot.
 */
internal fun replyFillTarget(
    generationCurrent: ChatSnapshot?,
    reviewed: ChatSnapshot?,
    manualTitle: String?,
    pkg: String
): ChatSnapshot? {
    val validatedCurrent = generationCurrent?.takeIf {
        reviewed != null && chatIdentityMatchesForWrite(reviewed, it)
    }
    return overlayCoachFillTarget(validatedCurrent ?: reviewed, manualTitle, pkg)
}

/**
 * Fail closed before writing a draft or accepting a reviewed transcript. A
 * readable title is sufficient. For opaque windows, require at least two shared
 * substantive messages so a stale confirmed name cannot authorize the wrong chat.
 */
internal fun chatIdentityMatchesForWrite(
    expected: ChatSnapshot,
    live: ChatSnapshot
): Boolean {
    if (expected.isGroup || live.isGroup) return false
    val expectedTitle = expected.title?.trim().orEmpty()
    val liveTitle = live.title?.trim().orEmpty()
    if (expectedTitle.isNotEmpty() && liveTitle.isNotEmpty()) {
        return expectedTitle.equals(liveTitle, ignoreCase = true)
    }
    if (expectedTitle.isNotEmpty() || liveTitle.isNotEmpty()) return false
    fun substantive(messages: List<Msg>): Set<String> = messages.mapNotNull {
        it.text.trim().lowercase().takeIf { text -> text.length >= 2 }
    }.toSet()
    val expectedMessages = substantive(expected.messages)
    val liveMessages = substantive(live.messages)
    if (expectedMessages.isEmpty() || liveMessages.isEmpty()) return false
    return expectedMessages.count { it in liveMessages } >= 2
}

/**
 * Only an exact whole-composer replacement is a successful fill. Prefix/suffix
 * concatenation with a user draft is a hard failure and must never be reported
 * as success or trigger another write.
 */
internal fun readbackIsExactCandidate(actual: String?, expected: String): Boolean =
    !expected.isBlank() && actual == expected

/** EditText exposes its hint as text on some Android/OEM accessibility trees. */
internal fun composerDraftText(nodeText: String?, showingHint: Boolean): String =
    if (showingHint) "" else nodeText.orEmpty()

/** No message text, title or draft is included in fill diagnostics. */
internal enum class FillVerifyStep { ROOT, EXTRACT, IDENTITY, EDITOR, DRAFT }

internal data class FillVerifyResult(val step: FillVerifyStep?, val found: Boolean)

/**
 * Classifies why a composer recheck did not yield a writable editor. The
 * original cause is preserved so retries can distinguish a transient missing
 * node from a nonempty draft or a different conversation.
 */
internal fun classifyFillVerification(
    hasRoot: Boolean,
    hasExtractedSnapshot: Boolean,
    identityMatches: Boolean,
    hasEditor: Boolean,
    draftIsEmpty: Boolean
): FillVerifyResult = when {
    !hasRoot -> FillVerifyResult(FillVerifyStep.ROOT, false)
    !hasExtractedSnapshot -> FillVerifyResult(FillVerifyStep.EXTRACT, false)
    !identityMatches -> FillVerifyResult(FillVerifyStep.IDENTITY, false)
    !hasEditor -> FillVerifyResult(FillVerifyStep.EDITOR, false)
    !draftIsEmpty -> FillVerifyResult(FillVerifyStep.DRAFT, false)
    else -> FillVerifyResult(null, true)
}

/** A transiently unreadable title must not authorise a write. */
internal fun fillRetryAllowed(result: FillVerifyResult, attempt: Int, maxAttempts: Int): Boolean =
    !result.found && attempt < maxAttempts &&
        result.step != null && result.step != FillVerifyStep.DRAFT

/**
 * Readback accepts exactly the candidate the fill just wrote. Any other draft
 * stays a failure; it never authorises another write or a send.
 */
internal fun composeDraftReadback(nodeText: String?, showingHint: Boolean): String? =
    if (showingHint) null else nodeText

/** Readback must prove the original conversation and composer are still current. */
internal fun readbackMatchesTarget(
    expected: String,
    actualDraft: String?,
    identityMatches: Boolean,
    hasEditor: Boolean
): Boolean = hasEditor && identityMatches && actualDraft == expected

/**
 * The live capture service (registered under a disguised class name so WeChat
 * exposes its node tree — see the disguised subclass). It reads whichever
 * adapted chat app is in the foreground, detects a new incoming message from the
 * other person, runs Jev analysis off the main thread, and drives the floating
 * overlay.
 *
 * Per-app node rules live in [ChatAppAdapter] implementations; everything here
 * is app-agnostic.
 *
 * It never sends a message. The only write action is ACTION_SET_TEXT (or a
 * clipboard PASTE fallback) to fill the chat input box when the user taps
 * "填入"; the user still presses send.
 */
open class ChatCaptureService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(2)

    /** Adapted chat apps, keyed by package name. */
    private val adapters = listOf(WeChatAdapter(), QQAdapter(), XAdapter(), FeishuAdapter()).associateBy { it.pkg }

    /**
     * Submit work under its own token. [token] gates the queued task, and the
     * caller may supply a separate [scope] whose cancellation also stops the
     * running task. Fill uses this so a result page closing cannot cancel the
     * write the user just started.
     */
    private fun submit(
        token: WorkToken = session.current,
        scope: WorkToken = token,
        task: () -> Unit
    ) {
        if (!token.isActive() || !scope.isActive()) return
        val future = FutureTask<Unit> {
            try { WorkScope.run(scope, task) }
            catch (_: CancellationException) { }
        }
        val detachToken = token.onCancel { future.cancel(true) }
        val detachScope = if (scope === token) null else scope.onCancel { future.cancel(true) }
        try {
            worker.execute {
                try { future.run() }
                finally { detachToken(); detachScope?.invoke() }
            }
        } catch (_: RejectedExecutionException) {
            detachToken(); detachScope?.invoke(); future.cancel(true)
        }
    }
    private lateinit var prefs: Prefs
    private var overlay: OverlayController? = null
    private val session = CaptureSession { ::prefs.isInitialized && prefs.enabled }
    private var detachPrefs: (() -> Unit)? = null
    private val coachOrchestrator by lazy { CoachOrchestrator(this) }
    private var overlayCoachToken: com.jev.probe.core.WorkToken? = null
    private var overlayCoachRunId: Any? = null
    /** Sticky cancellation gate shared by the UI and worker delivery. */
    private var coachRunGate = OverlayCoachRunState()
    private var overlayCoachAction: CoachTask? = null
    private var overlayCoachGoal: String = ""
    private var overlayCoachSnapshot: ChatSnapshot? = null
    private var overlayCoachPkg: String = ""

    private var lastSignature: String = ""
    private var activePkg: String? = null
    /**
     * UI visibility must never reveal an overlay from an optimistic window read.
     * It follows only a definitive Tracker SHOW decision; a visible chat window
     * alone is not proof that the chat app is the foreground application.
     */
    @Volatile private var stableChatAllowed: Boolean = false
    @Volatile private var foregroundAllowed = false
    /** True until the first definitive chat application is shown in this process. */
    @Volatile private var firstForegroundEnablePending = false
    /** A stale chat event may not re-show the bubble shortly after an app switch. */
    @Volatile private var foreignForegroundHoldUntil = 0L
    private var allowedPackage: String = ""
    /** Built only after the service is attached; packageName is null before that. */
    private var foregroundTracker: ForegroundApp.Tracker? = null

    /** Manual identity only survives the current capture round, never an app switch. */
    private var externalCapturePending = false
    @Volatile private var reviewCommitPending = false
    @Volatile private var serviceDestroyed = false
    private val fillLifecycle = WorkToken { ::prefs.isInitialized && prefs.enabled && !serviceDestroyed }
    private val fillTokenLock = Any()
    @Volatile private var fillToken: WorkToken? = null
    private var projectionStartPending = false
    private var backfillTitle: String? = null
    /** Package whose chat window the running backfill may read and scroll. */
    private var backfillPkg: String? = null
    /** (pkg|bindingTitle|alias) already requested, so we write once. */
    private val aliasWrites = HashSet<String>()
    /** bindings whose fingerprint has already been grown this session. */
    private val fingerprintWrites = HashSet<String>()
    @Volatile private var backfillActive = false
    private var backfillToken: WorkToken? = null
    private var waitingExternalBitmap: Bitmap? = null
    private var manualWindowTitle: String? = null
    private val debounce = Runnable {
        val snapshot = pendingSnapshot
        if (snapshot != null) reviewSnapshot(snapshot, activePkg ?: foregroundPkg ?: "")
    }
    /** Coalesces typeAllMask content/scroll bursts before any node-tree walk. */
    private var accessibilityScanScheduled = false
    private val captureAfterAccessibilityBurst = Runnable {
        accessibilityScanScheduled = false
        if (prefs.enabled && foregroundAllowed && session.current.isActive() && !session.reviewPending) {
            maybeCapture()
        }
    }
    private var pendingSnapshot: ChatSnapshot? = null
    @Volatile private var currentSnapshot: ChatSnapshot? = null
    /** Only a snapshot the user explicitly confirmed may enter an overlay coach turn. */
    @Volatile private var lastReviewedSnapshot: ChatSnapshot? = null
    private var foregroundPkg: String? = null

    // ---- OCR path (B stage). Everything here runs on the main thread: the
    // screenshot callback and the ML Kit callback are both posted back to it.
    private val screenCapture by lazy {
        ScreenCapture(this,
            hideOverlay = { overlay?.setHiddenForShot(true) },
            restoreOverlay = { overlay?.setHiddenForShot(false) },
            windowForShot = { titleShotWindow })
    }
    /** The actual app window to photograph; never a focusable overlay or IME. */
    private var titleShotWindow: AccessibilityNodeInfo? = null
    private val ocr = MlKitOcr()
    private var ocrBusy = false
    private var lastAnalysis: com.jev.probe.core.Analysis? = null
    private var lastAnalyzedSnapshot: ChatSnapshot? = null
    private var lastContext: ChatContext? = null

    /** What the screen looked like the last time we fired an automatic shot.
     *  See [ocrSignature]: this is the brake on the OCR path. */
    private var lastOcrSignature: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        // packageName and Context are valid only after Android attaches the service.
        foregroundTracker = createForegroundTracker(packageName, adapters.keys)
        prefs = Prefs(this)
        // No overlay has ever been shown by this process yet. The first visible
        // chat application is therefore the proof that the bubble may appear;
        // otherwise the "needs a fresh window event" guard waits forever.
        firstForegroundEnablePending = true
        session.setEnabled(prefs.enabled)
        overlay = OverlayController(this)
        // Dismissing the bubble hides only that overlay. It must not clear the
        // captured conversation or the stable WeChat/QQ foreground state.
        overlay?.onHidden = { cancelOverlayCoach() }
        overlay?.onPanelClosed = { cancelOverlayCoach(refreshMenu = true) }
        detachPrefs = prefs.observeEnabled { enabled ->
            session.setEnabled(enabled)
            if (!enabled) cancelFill()
            cancelWork()
            if (!enabled) overlay?.hide() else maybeCapture()
        }
        overlay?.onManualAnalyze = {
          guarded("analyze") {
            if (!foregroundAllowed || !session.current.isActive() ||
                (allowedPackage.isNotEmpty() && allowedPackage !in ForegroundApp.overlayPackages)) {
                overlay?.showError("当前不在微信或 QQ。请回到一对一聊天后再点「分析当前对话」。")
                return@guarded
            }
            if (session.analyzing) {
                overlay?.toast("正在分析当前会话，请稍候")
                return@guarded
            }
            if (session.reviewPending) {
                overlay?.toast("请先在核对页点「确认原文并分析」，或放弃本轮后重试。")
                return@guarded
            }
            // Re-read exactly once. The old path walked the tree here and then
            // walked it again inside maybeCapture(), doubling the main-thread
            // cost precisely when the user was waiting for a tap to respond.
            val liveChat = currentChatRoot()
            val root = liveChat?.root
            val pkg = liveChat?.pkg.orEmpty()
            if (root == null || pkg.isBlank() || pkg == packageName) {
                overlay?.showError("当前没有可读取的聊天窗口。请先打开一对一聊天，或导入聊天截图。")
                return@guarded
            }
            if (pkg !in adapters || pkg !in ForegroundApp.overlayPackages) {
                overlay?.showError("当前只支持微信或 QQ 的一对一聊天。请回到聊天后重试。")
                return@guarded
            }
            main.removeCallbacks(captureAfterAccessibilityBurst)
            accessibilityScanScheduled = false
            maybeCapture(root)
            val fresh = currentSnapshot
            if (fresh != null && fresh.messages.isNotEmpty() &&
                boundContact(fresh.title, pkg) != null) {
                reviewSnapshot(fresh, pkg)
            } else {
                overlay?.showError("当前没有读到可核对的聊天文字。请点“重新识别”，或导入聊天截图。")
            }
          }
        }
        overlay?.onDetails = {
            val snapshot = lastAnalyzedSnapshot
            val analysis = lastAnalysis
            val ctx = lastContext
            val token = session.current
            val pkg = activePkg ?: foregroundPkg ?: ""
            if (snapshot == null || analysis == null || !snapshotIsCurrent(snapshot, pkg)) {
                overlay?.toast("请先核对并分析当前会话")
            } else submit(token) {
                val result = try { JevClient(prefs, applicationContext).details(snapshot, prefs.relationship, analysis, ctx) }
                             catch (_: Exception) { "详细分析暂不可用，请检查回复模型后重试。" }
                main.post { if (session.isCurrent(token) && snapshotIsCurrent(snapshot, pkg)) overlay?.showDetails(result) }
            }
        }
        overlay?.onExplain = { candidate ->
            val snapshot = lastAnalyzedSnapshot
            val analysis = lastAnalysis
            val ctx = lastContext
            val token = session.current
            val pkg = activePkg ?: foregroundPkg ?: ""
            if (snapshot == null || analysis == null ||
                analysis.rankedReplies.none { it.text == candidate } || !snapshotIsCurrent(snapshot, pkg)) {
                overlay?.toast("请先分析当前会话")
            } else submit(token) {
                val result = try { JevClient(prefs, applicationContext).explain(snapshot, prefs.relationship, analysis, candidate, ctx) }
                             catch (_: Exception) { "理由与代价暂不可用，请检查回复模型后重试。" }
                main.post { if (session.isCurrent(token) && snapshotIsCurrent(snapshot, pkg)) overlay?.showDetails(result, "回复理由与代价") }
            }
        }
        overlay?.onRewrite = {
            val snapshot = lastAnalyzedSnapshot
            val analysis = lastAnalysis
            val ctx = lastContext
            val token = session.current
            val pkg = activePkg ?: foregroundPkg ?: ""
            if (snapshot == null || analysis == null || analysis.rankedReplies.isEmpty() ||
                !snapshotIsCurrent(snapshot, pkg)) {
                overlay?.toast("请先生成当前会话的候选")
            } else {
                overlay?.toast("正在按你的原话调整口吻…")
                submit(token) {
                    val client = JevClient(prefs, applicationContext)
                    try {
                        val candidates = client.rewrite(snapshot, analysis,
                            analysis.rankedReplies.map { it.text })
                        val ranked = client.rerank(snapshot, prefs.relationship, analysis, candidates, ctx)
                        main.post {
                            if (session.isCurrent(token) && snapshotIsCurrent(snapshot, pkg)) {
                                lastAnalysis = analysis.copy(rankedReplies = ranked)
                                // This callback already revalidated the original round.
                                // Freeze its current identity before the result can be clicked.
                                val fillTarget = replyFillTarget(
                                    currentSnapshot, snapshot, manualWindowTitle, pkg)
                                overlay?.showReplies(ranked) { text ->
                                    fillReplyCandidate(text, fillTarget, pkg)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        main.post { if (session.isCurrent(token)) overlay?.toast(e.message ?: "口吻调整失败；原候选已保留") }
                    }
                }
            }
        }
        overlay?.onOverlayCoach = { task, turn ->
            guarded("overlay-coach") { startOverlayCoach(task, turn) }
        }
        overlay?.onOverlayCoachCancel = { cancelOverlayCoach() }
        overlay?.onConsult = { openCoach("consult", null, autoStart = false) }
        overlay?.onSaveContact = { guarded("bind") { showBinding() } }
        overlay?.onProjectionCapture = { guarded("projection") { startExternalCapture(false) } }
        overlay?.onBackfill = { guarded("backfill") { startBackfillPrompt() } }
        overlay?.onBackfillStop = { guarded("backfill") { stopBackfill(notify = true) } }
        overlay?.onBubbleTap = {
            if (backfillActive) { guarded("backfill") { stopBackfill(notify = true) }; true } else false
        }
        overlay?.onImportScreenshot = { guarded("import") { startExternalCapture(true) } }
        overlay?.onShowHistory = onShowHistory@{
            val snapshot = currentSnapshot
            if (snapshot == null || !snapshotIsCurrent(snapshot, activePkg.orEmpty())) {
                overlay?.showError("请先确认当前会话身份，再查看历史")
                return@onShowHistory
            }
            val store = KbStore.get(this)
            val binding = boundContact(snapshot.title, activePkg.orEmpty())
            val lines = binding?.let { store.recentLog(it.contactId, 100) }.orEmpty()
            overlay?.showDetails(
                text = if (binding == null) "请先绑定当前会话" else lines.joinToString("\n") {
                    (if (it.side == "me") "我：" else "对方：") + it.text
                }.ifBlank { "没有保存过核对后的消息" },
                heading = "本机对象历史",
                subtitle = "本机保存的已核对消息，按时间从旧到新；只在此设备上，不上传。",
                // No analysis required to read history, so always offer a way back.
                onBack = { overlay?.showIdle(snapshot.title ?: manualWindowTitle) })
        }
        overlay?.onCalibrateTitleRegion = { guarded("calibrate") { startTitleCalibration() } }
        overlay?.onOcrCapture = { guarded("ocr") { ocrCaptureManual() } }
        // Keep the process at foreground importance so MIUI does not freeze us.
        runCatching { KeepAliveService.start(this) }
        // Load the bundled OCR model now, off the main thread: the first
        // recognize() otherwise pays for it inside the screenshot callback.
        submit { MlKitOcr.warmUp() }
        // HyperOS may kill and restart us. On (re)connect, proactively re-show the
        // bubble for whatever chat is already open, so it comes back on its own
        // instead of waiting for the user to scroll.
        main.postDelayed({
            if (prefs.enabled) runCatching { refreshForegroundFromWindows() }
        }, 900)
        // If no chat window event reaches the service, keep the failure visible
        // in diagnostics instead of an intermittently empty screen. This does
        // not create or reveal any overlay by itself.
        main.postDelayed({
            if (prefs.enabled && !foregroundAllowed) {
                android.util.Log.w(TAG, "overlay not visible after attach; waiting for chat window event")
            }
        }, FIRST_VISIBILITY_WARN_MS)
        Log.i(TAG, "capture service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!prefs.enabled) {
            session.setEnabled(false)
            stableChatAllowed = false
            foregroundAllowed = false
            overlay?.setForegroundAllowed(false)
            overlay?.hide()
            return
        }
        session.setEnabled(true)

        val type = event.eventType
        val scanAction = AccessibilityEventPolicy.scanAction(type)
        if (scanAction == AccessibilityScanAction.IGNORE) return

        val observation = observeForegroundEvent(event) ?: return
        val effect = observation.decision.decision.overlayEffect
        val reviewOwnsPanel = externalCapturePending || reviewCommitPending ||
            shouldIgnoreAccessibilityEvents(session.reviewPending)
        val rootHit = currentChatRoot()
        val visibleChatPackage = rootHit?.pkg
        val eventPackage = event.packageName?.toString()

        if (effect == ForegroundApp.OverlayEffect.HIDE) {
            stableChatAllowed = false
            applyForeignForeground(observation, cancelWork = true)
            // A SPI/priority change can hide the foreign application window
            // itself (the current QA harness is one such surface). The Tracker
            // then names the old chat from the stale window list. Hide is safe
            // to keep; re-enable only on a fresh WINDOW_STATE_CHANGED with a
            // visible chat root, handled by the normal event path below.
            main.postDelayed({ if (prefs.enabled) runCatching { confirmAfterForeignHide() } }, FOREIGN_FOCUS_RECHECK_MS)
            return
        }

        if (effect == ForegroundApp.OverlayEffect.PRESERVE) {
            // Our own overlay, IME or system popup is not navigation. A real own
            // Activity event, however, has no chat beneath it and must hide.
            if (observation.ownActivity) {
                applyForeignForeground(observation, cancelWork = true)
                return
            }
            if (reviewOwnsPanel && visibleChatPackage != null) {
                activePkg = visibleChatPackage
            }
            if (foregroundAllowed) overlay?.setForegroundAllowed(true)
            return
        }

        // A definitive Tracker SHOW can create the bubble even while the
        // synthetic/OEM accessibility tree has no root. Root availability is
        // required for transcript extraction, not for placing the overlay.
        val pkg = observation.decision.packageName ?: return
        // A real WINDOW_STATE_CHANGED from the target chat is current evidence.
        // Clear the short foreign hold before any hold-based early return; that
        // hold exists only to suppress stale content from the previous chat.
        val freshTargetChatWindow = foreignHoldClearsFor(type, eventPackage, pkg)
        if (freshTargetChatWindow) foreignForegroundHoldUntil = 0L
        val blockedByForeignHold = SystemClock.uptimeMillis() < foreignForegroundHoldUntil &&
            !freshTargetChatWindow
        if (blockedByForeignHold) return
        if (pkg !in adapters || pkg !in ForegroundApp.overlayPackages) return
        val foregroundLayers = accessibilityWindowLayers()
        val appLayer = accessibleForegroundLayer(null, null, foregroundLayers)
        val eventIsChatWindow = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventPackage == pkg
        // A content/caret event is trustworthy only when an application-layer
        // window is actually on top for the target. A WINDOW_STATE_CHANGED for
        // the target is its own current evidence. Foreign events never enter.
        val appLayerMatches = (appLayer?.type == ForegroundLayerType.APPLICATION &&
            appLayer.packageName == pkg) || visibleChatPackage == pkg || eventIsChatWindow
        val eventLayerIsApplication = eventIsChatWindow ||
            (appLayer?.type == ForegroundLayerType.APPLICATION &&
                appLayer.packageName == pkg && eventPackage == pkg)
        val firstEnable = firstForegroundEnablePending && !stableChatAllowed && !foregroundAllowed
        if (!serviceMayShowFirstFrame(
                firstEnable = firstEnable,
                freshWindowEvent = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                appLayerMatches = appLayerMatches,
                eventLayerIsApplication = eventLayerIsApplication
            )) return
        // A fresh unrelated application event must never reveal the bubble even
        // if the layered window fallback still names the old chat.
        if (isForeignWindowStateEvent(type, eventPackage, packageName) &&
            eventPackage != pkg) return
        if (reviewOwnsPanel) {
            // The menu/review owns the panel, but the real chat package is still
            // needed after it releases focus.
            activePkg = pkg
            allowedPackage = pkg
            return
        }

        val wasAllowed = foregroundAllowed
        allowedPackage = pkg
        activePkg = pkg
        // Showing the bubble is not proof that the chat is stable. Only a real
        // window/root match may release the fresh-event gate for later content.
        if (!wasAllowed) {
            foregroundAllowed = true
            overlay?.setForegroundAllowed(true)
            overlay?.showBubbleOnly()
        }
        if (rootHit == null) return
        if (!stableChatAllowed || firstEnable || !wasAllowed) {
            stableChatAllowed = true
            firstForegroundEnablePending = false
            overlay?.showBubbleOnly()
        }

        val hit = rootHit ?: return
        if (scanAction == AccessibilityScanAction.DEFER) {
            // A full adapter extract loads every text node and can touch the
            // binding store. Coalesce caret/timestamp animations into one scan.
            if (!accessibilityScanScheduled) {
                accessibilityScanScheduled = true
                main.postDelayed(captureAfterAccessibilityBurst, ACCESSIBILITY_SCAN_DEBOUNCE_MS)
            }
            return
        }

        if (manualWindowTitle != null) {
            val stillInChat = adapters[pkg]?.extract(hit.root, resources) != null
            if (ConversationSwitch.invalidatesOpaqueBinding(
                    eventPackage, pkg, packageName, visibleChatPackage, stillInChat)) {
                cancelWork("opaque-binding-invalidated")
            }
        }
        maybeCapture(hit.root)
    }

    /**
     * A window-list fallback can name the old chat once a foreign SPI window
     * disappears. Re-evaluate only after a safe delay, and never restore from a
     * stale content event: a fresh visible chat application is required.
     */
    private fun confirmAfterForeignHide() {
        if (foregroundAllowed) return
        val now = SystemClock.uptimeMillis()
        if (now < foreignForegroundHoldUntil) {
            main.postDelayed({ if (prefs.enabled) confirmAfterForeignHide() },
                (foreignForegroundHoldUntil - now + 50L).coerceAtMost(500L))
            return
        }
        val observation = observeForegroundEvent(null) ?: return
        val decision = observation.decision.decision
        val pkg = observation.decision.packageName ?: return
        if (decision.overlayEffect != ForegroundApp.OverlayEffect.SHOW ||
            pkg !in ForegroundApp.overlayPackages) return
        val appLayer = accessibleForegroundLayer(null, null, accessibilityWindowLayers())
        if (appLayer?.type != ForegroundLayerType.APPLICATION || appLayer.packageName != pkg) return
        val hit = currentChatRoot(pkg)
        allowedPackage = pkg
        activePkg = pkg
        stableChatAllowed = true
        firstForegroundEnablePending = false
        foregroundAllowed = true
        overlay?.setForegroundAllowed(true)
        overlay?.showBubbleOnly()
        hit?.let { maybeCapture(it.root) }
    }

    /** Recovery after service reconnect: show only from a definitive window list. */
    private fun refreshForegroundFromWindows() {
        val observation = observeForegroundEvent(null) ?: return
        if (observation.decision.decision.overlayEffect == ForegroundApp.OverlayEffect.HIDE) {
            stableChatAllowed = false
            applyForeignForeground(observation, cancelWork = true)
            return
        }
        if (observation.decision.decision.overlayEffect != ForegroundApp.OverlayEffect.SHOW) return
        val pkg = observation.decision.packageName ?: return
        if (pkg !in adapters || pkg !in ForegroundApp.overlayPackages) return
        stableChatAllowed = true
        foregroundAllowed = false
        val hit = currentChatRoot(pkg)
        allowedPackage = pkg
        foregroundAllowed = true
        firstForegroundEnablePending = false
        overlay?.setForegroundAllowed(true)
        activePkg = pkg
        // Reconnect restores only the bubble; opening the panel is a user action.
        overlay?.showBubbleOnly()
        hit?.let { maybeCapture(it.root) }
    }

    /** Resolve a real event or reconnect snapshot through the shared tracker. */
    private fun observeForegroundEvent(event: AccessibilityEvent?): ForegroundObservation? {
        val tracker = foregroundTracker ?: return null
        val layers = accessibilityWindowLayers()
        val eventPkg = event?.packageName?.toString()?.trim()?.ifEmpty { null }
        val eventWindowId = event?.let { runCatching { it.windowId }.getOrNull() }
        val decision = trackForegroundEvent(
            tracker = tracker,
            ownPackage = packageName,
            eventPackage = eventPkg,
            eventWindowId = eventWindowId,
            windows = layers,
            previousOverlayAllowed = foregroundAllowed
        )
        val ownActivity = ownActivityEvent(event, layers)
        val eventIsUnrelatedApplication = isForeignWindowStateEvent(
            event?.eventType ?: -1, eventPkg, packageName)
        if (eventIsUnrelatedApplication) {
            android.util.Log.i(TAG, "foreground foreign window-event pkg=$eventPkg")
        }
        // The layered activity tree may not expose any root, in which case the
        // fallback picks the previously stable chat. A WINDOW_STATE_CHANGED from
        // a different application package is definitive navigation and must win.
        val corrected = if (!ownActivity && eventIsUnrelatedApplication &&
            decision.decision.overlayEffect != ForegroundApp.OverlayEffect.HIDE) {
            tracker.observe(ForegroundApp.Observation(eventPkg, ForegroundApp.WindowRole.Application))
        } else {
            decision.decision
        }
        val allowed = if (corrected.overlayEffect == ForegroundApp.OverlayEffect.PRESERVE) {
            foregroundAllowed
        } else {
            corrected.overlayAllowed
        }
        return ForegroundObservation(
            ForegroundDecision(corrected, allowed, eventPkg ?: decision.packageName),
            ownActivity
        )
    }

    /** A real own Activity (settings/permission/capture) must hide, unlike our overlay. */
    private fun ownActivityEvent(
        event: AccessibilityEvent?,
        layers: List<ForegroundWindowLayer>
    ): Boolean {
        if (event == null || event.packageName?.toString() != packageName) return false
        val eventWindowId = runCatching { event.windowId }.getOrNull() ?: return true
        return layers.firstOrNull { it.id == eventWindowId }
            ?.type == ForegroundLayerType.APPLICATION
    }

    /** Translate actual window types; only our own accessibility window preserves. */
    private fun accessibilityWindowLayers(): List<ForegroundWindowLayer> =
        runCatching { windows }.getOrNull().orEmpty().mapNotNull { window ->
            val root = runCatching { window.root }.getOrNull() ?: return@mapNotNull null
            val pkg = root.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val type = when (runCatching { window.type }.getOrDefault(-1)) {
                AccessibilityWindowInfo.TYPE_APPLICATION -> ForegroundLayerType.APPLICATION
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> ForegroundLayerType.INPUT_METHOD
                AccessibilityWindowInfo.TYPE_SYSTEM -> ForegroundLayerType.SYSTEM_OVERLAY
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> ForegroundLayerType.ACCESSIBILITY_OVERLAY
                else -> ForegroundLayerType.SYSTEM_OVERLAY
            }
            ForegroundWindowLayer(
                id = runCatching { window.id }.getOrDefault(-1),
                packageName = pkg,
                type = type,
                active = runCatching { window.isActive }.getOrDefault(false)
            )
        }

    /**
     * Tracker preserves a chat under the keyboard or a notification. If the
     * same event belongs to a real own Activity, however, the user navigated
     * out of the chat and both surfaces must hide.
     */
    private fun applyForeignForeground(
        observation: ForegroundObservation,
        cancelWork: Boolean
    ) {
        val pkg = observation.decision.packageName.orEmpty()
        foregroundPkg = pkg
        // A different application package is a definitive navigation away from
        // WeChat/QQ. Record a short hold so a late, queued WeChat content event
        // cannot re-show the bubble over the newly launched foreign app.
        if (pkg.isNotBlank() && pkg !in ForegroundApp.overlayPackages &&
            pkg != packageName) {
            foreignForegroundHoldUntil = SystemClock.uptimeMillis() + FOREIGN_HOLD_MS
        }
        if (cancelWork || observation.decision.decision.cancelWork || observation.ownActivity) {
            this.cancelWork("foreign-app:$pkg")
        }
        if (pkg.isNotBlank()) android.util.Log.i(TAG, "foreign-visible pkg=$pkg")
        allowedPackage = ""
        foregroundAllowed = false
        stableChatAllowed = false
        overlay?.setForegroundAllowed(false)
    }

    private fun applyForeground(allowed: Boolean) {
        foregroundAllowed = allowed && prefs.enabled &&
            allowedPackage in adapters && allowedPackage in ForegroundApp.overlayPackages
        overlay?.setForegroundAllowed(foregroundAllowed)
    }

    private fun maybeCapture() {
        maybeCapture(null)
    }

    private fun maybeCapture(rootOverride: AccessibilityNodeInfo?) {
        if (!foregroundAllowed || !session.current.isActive() || session.reviewPending) return
        val root = rootOverride ?: currentChatRoot()?.root ?: return
        val pkg = root.packageName?.toString()
        // NOTE: there used to be an early return here whenever the live title was
        // unreadable (always true for WeChat) and a confirmed name existed. It was
        // meant to keep our own overlay from looking like a chat switch, but it
        // also skipped the switch detection entirely: opening a different chat
        // kept the previous conversation's snapshot, so the assistant analysed the
        // wrong person. Focus changes are already handled in onAccessibilityEvent,
        // so the check is not needed here.
        // Apps with no adapter are never handled automatically (v1.3 revision):
        // the only way in for them is the bubble menu's "截屏识别一次".
        val adapter = adapters[pkg] ?: return
        // Only act inside a chat window (the adapter returns null elsewhere).
        val rawSnapshot = adapter.extract(root, resources)
        if (rawSnapshot == null) {
            if (activePkg != null) cancelWork("not-in-chat-window")
            if (pkg == WECHAT_PACKAGE) {
                foregroundPkg = pkg
                overlay?.setBindingSummary("窗口未识别 · 请进入一对一聊天后截屏或导入")
                overlay?.showIdle(null)
            }
            return
        }
        if (rawSnapshot.isGroup) { cancelWork(); overlay?.showError("当前版本只支持一对一聊天，不分析群聊"); return }
        // Stabilize the title BEFORE anything below reads it: some apps (X) show
        // a transient "连接中…" title for a moment right after opening a thread.
        val snapshot = stabilizeTitle(rawSnapshot)
        if (!prefs.isAllowed(snapshot.title)) { overlay?.hide(); return }
        val trackedKey = currentSnapshot?.let { conversationKey(it.title) }
        val incomingKey = conversationKey(snapshot.title)
        // Title-only comparison is blind on WeChat, where the title is never
        // exposed: switching chats then kept the previous conversation. Fall back
        // to the messages themselves when the keys cannot tell them apart.
        val sameKeyOrUnknown = !ConversationSwitch.isNewConversation(
            pkg != activePkg, trackedKey, incomingKey)
        val switchedByMessages = sameKeyOrUnknown && currentSnapshot != null &&
            ConversationSwitch.isDifferentByMessages(
                currentSnapshot!!.messages.map { it.text }, snapshot.messages.map { it.text })
        val switchedByKey = ConversationSwitch.isNewConversation(pkg != activePkg, trackedKey, incomingKey)
        if (switchedByMessages || switchedByKey) {
            CrashLogger.diag(this, "switch pkg=$pkg active=${activePkg ?: "-"} changed=${pkg != activePkg} " +
                "trackedKeyLen=${trackedKey?.length ?: -1} incomingKeyLen=${incomingKey?.length ?: -1} " +
                "byMessages=$switchedByMessages byKey=$switchedByKey")
            cancelWork("conversation-switch")
            activePkg = pkg
            currentSnapshot = snapshot
            // Moved to a different conversation: put the panel away. It comes
            // back only when the user taps the bubble.
            overlay?.collapse()
            overlay?.resetForNewConversation()
        } else {
            // A first snapshot or new content in the same conversation still
            // identifies the package that may own the floating surfaces.
            activePkg = pkg
            if (currentSnapshot == null) currentSnapshot = snapshot
        }
        val showing = overlay?.isShowing() == true
        if (snapshot.messages.isEmpty()) {
            // Gate BEFORE the screenshot and before binding/storage lookups. Feishu's
            // tree is empty on every content-changed event, so repeated chrome updates
            // must not become repeated disk reads or screenshots.
            val sig = ocrSignature(pkg.orEmpty(), snapshot.title, snapshot.bubbleRects)
            if (sig == lastOcrSignature && showing) return
            lastOcrSignature = sig
            updateBindingSummary(snapshot, pkg.orEmpty())
            if (pkg == WECHAT_PACKAGE) {
                overlay?.showIdle(snapshot.title ?: manualWindowTitle)
                return // Screenshot permission is user initiated, never prompted by background events.
            }
            if (prefs.ocrFallback) {
                ocrCapture(snapshot, snapshot.bubbleRects, pkg.orEmpty(), manual = false)
            }
            return
        }

        // Switching to another adapted app resets the dedupe signature, so two apps
        // whose last few messages happen to match cannot swallow each other.
        if (pkg != activePkg) { activePkg = pkg; lastSignature = "" }

        val sig = snapshot.signature()
        // Same content and the bubble is already up → nothing to do. This check is
        // deliberately before binding / history lookups: those hit JSON storage and
        // used to run on every caret blink even when the snapshot had not changed.
        if (sig == lastSignature && showing) return
        // Same content but the bubble is gone (killed by MIUI, or we left and came
        // back) → just put the bubble back, do NOT re-analyze (saves tokens/time).
        if (sig == lastSignature && !showing) { overlay?.showIdle(snapshot.title ?: manualWindowTitle); return }
        // New visible content in the SAME window is not a conversation switch, so
        // the name the user confirmed for it must survive the reset below.
        // cancelWork() clears it, and for a window whose own title is unreadable
        // (WeChat) that name is the only thing resolving the binding — dropping it
        // on every new message or scroll is what made the panel report "未绑定对象".
        val rememberedTitle = ConversationBindingKey.resolve(snapshot.title, manualWindowTitle)
        cancelWork()
        activePkg = pkg
        manualWindowTitle = rememberedTitle
        currentSnapshot = snapshot
        // A leftover judgment/candidates from whatever was shown before must not
        // leak into the new content.
        overlay?.resetForNewConversation()
        lastSignature = sig
        updateBindingSummary(snapshot, pkg.orEmpty())
        Log.d(TAG, "snapshot[$pkg] title=${snapshot.title} n=${snapshot.messages.size} " +
            snapshot.messages.takeLast(6).joinToString(" | ") { "${it.side}:${it.text.length}" }) // sides + lengths only, never content

        // Trigger only when the newest message is from the other person, and only
        // if auto-analyze is on. Otherwise show the idle bubble (tap to analyze).
        if (snapshot.latestFrom != "other" || !prefs.autoAnalyze) {
            overlay?.showIdle(snapshot.title ?: manualWindowTitle); return
        }

        pendingSnapshot = snapshot
        main.removeCallbacks(debounce)
        main.postDelayed(debounce, 800) // debounce bursts of content-changed events
    }

    private data class ChatRootHit(
        val pkg: String,
        val root: AccessibilityNodeInfo
    )


    /**
     * rootInActiveWindow points at our TYPE_APPLICATION_OVERLAY window while the
     * panel owns focus. The underlying chat remains an interactive application
     * window, so prefer a non-own, supported application root from windows().
     */
    private fun currentChatRoot(expectedPackage: String? = null): ChatRootHit? {
        val preferred = expectedPackage?.takeUnless { it.isBlank() || it == packageName }
            ?: foregroundPkg?.takeUnless { it.isBlank() || it == packageName }
            ?: activePkg?.takeUnless { it.isBlank() || it == packageName }

        val direct = rootInActiveWindow
        val directPkg = direct?.packageName?.toString()
        if (direct != null && !directPkg.isNullOrBlank() && directPkg != packageName &&
            (expectedPackage.isNullOrBlank() || directPkg == expectedPackage) &&
            (!expectedPackage.isNullOrBlank() || directPkg in adapters || directPkg == preferred)) {
            return ChatRootHit(directPkg, direct)
        }

        data class WindowRoot(
            val candidate: ChatWindowCandidate,
            val root: AccessibilityNodeInfo
        )

        val windowRoots = ArrayList<WindowRoot>()
        val allWindows = runCatching { windows }.getOrNull().orEmpty()
        allWindows.forEachIndexed { index, window ->
            val type = runCatching { window.type }.getOrDefault(-1)
            val windowPkg = runCatching { window.root?.packageName?.toString() }.getOrNull()
            val bounds = Rect().also { runCatching { window.getBoundsInScreen(it) } }
            val candidate = ChatWindowCandidate(
                index = index,
                packageName = windowPkg.orEmpty(),
                isApplicationWindow = type == AccessibilityWindowInfo.TYPE_APPLICATION,
                isActive = runCatching { window.isActive }.getOrDefault(false),
                area = bounds.width().toLong().coerceAtLeast(0) *
                    bounds.height().toLong().coerceAtLeast(0)
            )
            val root = runCatching { window.root }.getOrNull()
            if (root == null || candidate.packageName.isBlank() || candidate.packageName == packageName) {
                runCatching { root?.recycle() }
            } else {
                windowRoots += WindowRoot(candidate, root)
            }
        }

        val selectable = if (expectedPackage.isNullOrBlank()) windowRoots else {
            val exact = windowRoots.filter { it.candidate.packageName == expectedPackage }
            // Some synthetic/test accessibility trees expose the application
            // window while rootInActiveWindow temporarily has no root. The
            // window list is still authoritative for the package; retain it as
            // a package hit so the caller can retry extraction without waiting
            // for an unrelated WINDOW_STATE_CHANGED.
            if (exact.isEmpty()) {
                windowRoots.clear()
                emptyList()
            } else {
                exact
            }
        }
        val selected = selectChatWindowCandidate(
            selectable.map { it.candidate },
            preferred,
            packageName,
            adapters.keys
        )
        windowRoots.forEach { source ->
            if (source.candidate.index != selected?.index) runCatching { source.root.recycle() }
        }
        val hit = windowRoots.firstOrNull { it.candidate.index == selected?.index }
            ?: run {
                Log.i(TAG, "chat-root unavailable expected=${expectedPackage.orEmpty()} " +
                    "preferred=${preferred.orEmpty()} candidates=${windowRoots.size}")
                return null
            }
        return ChatRootHit(hit.candidate.packageName, hit.root)
    }

    /** A placeholder title an app shows only for a moment (e.g. X's "连接中…"
     *  right after opening a DM thread) — never a real conversation title.
     *  Blank/null counts too, so a caller can always fall back the same way. */
    private fun isTransientTitle(t: String?): Boolean {
        val trimmed = t?.trim()?.removeSuffix("…")?.removeSuffix("...")?.trim()
        if (trimmed.isNullOrEmpty()) return true
        val lower = trimmed.lowercase()
        return TRANSIENT_TITLE_WORDS.any { lower.contains(it.lowercase()) }
    }

    /** Missing identity must not inherit another person's title. */
    private fun stabilizeTitle(snapshot: ChatSnapshot): ChatSnapshot =
        if (isTransientTitle(snapshot.title)) snapshot.copy(title = null) else snapshot

    /** Invalidate every callback before clearing UI state or starting another round. */
    private fun cancelWork(reason: String = "unspecified") {
        CrashLogger.diag(this, "service cancelWork reason=$reason")
        cancelOverlayCoach()
        backfillActive = false
        backfillToken = null
        backfillPkg = null
        stopProjectionSession()
        overlay?.setPanelTouchPassthrough(false)
        session.reset()
        externalCapturePending = false
        reviewCommitPending = false
        waitingExternalBitmap?.recycle(); waitingExternalBitmap = null
        manualWindowTitle = null
        CaptureHandoff.cancel()
        overlay?.setHiddenForShot(false)
        stopService(Intent(this, com.jev.probe.capture.ocr.ProjectionCaptureService::class.java))
        main.removeCallbacksAndMessages(null)
        accessibilityScanScheduled = false
        pendingSnapshot = null
        currentSnapshot = null
        lastReviewedSnapshot = null
        activePkg = null
        lastSignature = ""
        lastOcrSignature = ""
        ocrBusy = false
        lastAnalysis = null
        lastAnalyzedSnapshot = null
        lastContext = null
        overlay?.resetForNewConversation()
    }

    /** Stop a fill started before a conversation or capture round was replaced. */
    private fun cancelFill() {
        val token = synchronized(fillTokenLock) {
            val current = fillToken
            fillToken = null
            current
        }
        token?.cancel()
    }

    /** Cancel this analysis while keeping the reviewed conversation available. */
    private fun cancelReplyAnalysis() {
        session.reset()
        reviewCommitPending = false
        main.removeCallbacks(debounce)
        main.removeCallbacks(captureAfterAccessibilityBurst)
        pendingSnapshot = null
        overlay?.finishReview()
        overlay?.showIdle(currentSnapshot?.title ?: manualWindowTitle)
        overlay?.toast("已取消本轮分析")
    }

    /**
     * The key that identifies the on-screen conversation. A readable title wins;
     * an unreadable one (WeChat and other self-drawn windows) falls back to the
     * name the user confirmed, so a bound window stays bound instead of asking
     * the user to bind again on every capture.
     */
    private fun conversationKey(title: String?): String? =
        ConversationBindingKey.resolve(title, manualWindowTitle)

    /**
     * Record that this window is ALSO known by [liveTitle].
     *
     * Chat apps let the user rename a contact or edit a remark, so the title a
     * conversation was bound under stops matching it. Once the window has been
     * re-identified (by its messages, or by the name already confirmed this
     * session), the new title is stored as an alias of the same binding, so
     * later visits resolve by exact title instead of depending on the message
     * fingerprint — which only covers the few lines seen at bind time.
     *
     * Written off the main thread, at most once per (binding, title) per session.
     */
    private fun rememberTitleAlias(pkg: String, binding: ConversationBinding, liveTitle: String?) {
        val alias = liveTitle?.trim().orEmpty()
        if (alias.isEmpty() || isTransientTitle(alias) || binding.matchesTitle(alias)) return
        val key = "$pkg|${binding.title}|$alias"
        synchronized(aliasWrites) { if (!aliasWrites.add(key)) return }
        submit {
            val ok = KbStore.get(this).addBindingTitleAlias(pkg, binding.title, alias)
            if (ok) {
                CrashLogger.diag(this, "binding alias recorded")
            } else {
                synchronized(aliasWrites) { aliasWrites.remove(key) }
            }
        }
    }

    /**
     * The contact bound to this conversation, or null when it is not bound yet.
     *
     * A readable title identifies the conversation by itself. When the title is
     * unreadable (WeChat and other self-drawn windows) only a name the user has
     * confirmed for this capture round may stand in for it. A restart or a new
     * opaque window has no such proof and must ask the user to select an object.
     */
    private fun boundContact(title: String?, pkg: String): ConversationBinding? {
        val resolved = resolveBoundContact(title, pkg)
        if (resolved != null) learnFromResolvedBinding(pkg, resolved, title)
        return resolved
    }

    /** OPEN/END prompt, load and render entirely in the non-modal overlay. */
    private fun startOverlayCoach(task: CoachTask, turn: OverlayCoachTurn) {
        cancelOverlayCoach()
        val readinessError = overlayCoachReadinessError(task)
        if (readinessError != null) {
            overlay?.showCoachFailure(task, turn.goal, readinessError)
            return
        }
        if (session.reviewPending || session.analyzing) {
            overlay?.showCoachFailure(task, turn.goal,
                "请先完成当前原文核对或分析，再开始这一轮。")
            return
        }
        val pkg = activePkg ?: foregroundPkg ?: rootInActiveWindow?.packageName?.toString().orEmpty()
        val currentAtStart = currentSnapshot
        val reviewed = reviewedOverlayCoachSnapshot(currentAtStart, lastReviewedSnapshot, pkg)
        val selectedSnapshot = reviewed.takeIf { turn.includeReviewedChat }
        val fillTarget = overlayCoachFillTarget(currentAtStart, manualWindowTitle, pkg)
        main.removeCallbacks(debounce)
        main.removeCallbacks(captureAfterAccessibilityBurst)
        pendingSnapshot = null

        val sessionToken = session.current
        val runId = Any()
        val token = WorkToken { session.isCurrent(sessionToken) && overlayCoachRunId === runId }
        overlayCoachRunId = runId
        overlayCoachToken = token
        overlayCoachAction = task
        overlayCoachGoal = turn.goal
        overlayCoachSnapshot = selectedSnapshot
        overlayCoachPkg = pkg
        coachRunGate = coachRunGate.begin(runId)

        val future = FutureTask<Unit> {
            try {
                val binding = currentAtStart?.let { boundContact(it.title, pkg) }
                    ?: reviewed?.let { boundContact(it.title, pkg) }
                val request = buildOverlayCoachRequest(
                    task = task,
                    turn = turn,
                    reviewedSnapshot = selectedSnapshot,
                    contactId = binding?.contactId,
                    relationship = prefs.relationship
                )
                if (request == null) {
                    postOverlayCoachFailure(task, turn.goal, "这个动作不属于悬浮窗快捷流程。", runId, token)
                    return@FutureTask
                }
                token.checkActive()
                val response = try {
                    WorkScope.run(token) { coachOrchestrator.submit(request, token) }
                } catch (_: CancellationException) {
                    null
                } catch (e: Exception) {
                    CoachResponse("军师任务暂不可用。你的输入已保留，可以重试。",
                        error = e.message ?: e.javaClass.simpleName)
                }
                if (response != null) main.post {
                    if (!coachRunGate.accepts(runId, token.isActive()) ||
                        overlayCoachRunId !== runId || overlayCoachToken !== token) return@post
                    overlayCoachToken = null
                    overlayCoachRunId = null
                    val fill = fillTarget?.let { snap ->
                        { text: String -> fillOverlayCoachCandidate(text, snap, pkg) }
                    }
                    overlay?.showCoachResponse(task, turn.goal, response, fill)
                }
            } catch (_: CancellationException) {
                // A close, cancel or conversation switch invalidated this run.
            } catch (e: Exception) {
                postOverlayCoachFailure(task, turn.goal,
                    e.message ?: "军师任务暂不可用，请重试。", runId, token)
            }
        }
        val detach = token.onCancel { future.cancel(true) }
        try {
            worker.execute { try { future.run() } finally { detach() } }
        } catch (_: RejectedExecutionException) {
            detach()
            future.cancel(true)
            postOverlayCoachFailure(task, turn.goal, "军师任务没有启动，请重试。", runId, token)
        }
    }

    private fun postOverlayCoachFailure(
        task: CoachTask,
        goal: String,
        message: String,
        runId: Any,
        token: WorkToken
    ) {
        main.post {
            if (!coachRunGate.accepts(runId, token.isActive()) ||
                overlayCoachRunId !== runId || overlayCoachToken !== token) return@post
            overlayCoachToken = null
            overlayCoachRunId = null
            overlay?.showCoachFailure(task, goal, message)
        }
    }

    private fun overlayCoachReadinessError(task: CoachTask): String? {
        val judge = prefs.judgeRoute()
        if (judge == null || !judge.ready) {
            return "请先在设置中配置判断模型和所属服务密钥。"
        }
        val route = prefs.featureRoute(task)
        if (route == null || !route.ready) {
            val label = when (task) {
                CoachTask.REPLY -> "帮我回复"
                CoachTask.OPEN -> "发起聊天"
                CoachTask.END -> "暂时离开会话"
                CoachTask.CONSULT -> "问军师"
            }
            return "请先在设置中配置“$label”使用的聊天模型和密钥。"
        }
        return null
    }

    private fun cancelOverlayCoach(refreshMenu: Boolean = false) {
        val token = overlayCoachToken
        coachRunGate = coachRunGate.cancel()
        overlayCoachToken = null
        overlayCoachRunId = null
        overlayCoachAction = null
        overlayCoachGoal = ""
        overlayCoachSnapshot = null
        overlayCoachPkg = ""
        token?.cancel()
        if (refreshMenu && token != null) {
            overlay?.showCoachMenu(currentSnapshot?.title ?: manualWindowTitle, resetContext = false)
        }
    }

    private fun fillOverlayCoachCandidate(text: String, snapshot: ChatSnapshot?, pkg: String) {
        Log.i(TAG, "fill target available=${snapshot != null} pkg=$pkg " +
            "titleLen=${snapshot?.title?.length ?: -1}")
        if (snapshot == null || pkg.isBlank() || !fillLifecycle.isActive()) {
            copyToClipboard(text)
            overlay?.toast("当前会话或输入框未确认；已复制，请手动粘贴")
            return
        }
        fillInput(text, snapshot, pkg)
    }

    private fun fillReplyCandidate(text: String, frozenTarget: ChatSnapshot?, pkg: String) {
        Log.i(TAG, "reply fill frozen=${frozenTarget != null} pkg=$pkg " +
            "titleLen=${frozenTarget?.title?.length ?: -1}")
        fillOverlayCoachCandidate(text, frozenTarget, pkg)
    }

    /**
     * Carry only the currently reviewed snapshot into the standalone coach.
     * The coach never receives an accessibility node and can therefore never
     * fill or send into the foreground chat app.
     */
    private fun openCoach(task: String, endMode: String?, autoStart: Boolean) {
        val snap = currentSnapshot
        val pkg = activePkg ?: foregroundPkg.orEmpty()
        val binding = snap?.let { boundContact(it.title, pkg) }
        val intent = Intent(this, CoachActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(CoachActivity.EXTRA_TASK, task)
            .putExtra(CoachActivity.EXTRA_AUTO_START, autoStart)
            .putExtra(CoachActivity.EXTRA_FROM_OVERLAY, true)
            .putExtra(CoachActivity.EXTRA_CONTACT_ID, binding?.contactId)
            .putExtra(CoachActivity.EXTRA_TITLE, snap?.title ?: manualWindowTitle)
            .putExtra(CoachActivity.EXTRA_RELATIONSHIP, prefs.relationship)
        snap?.messages?.let { rows ->
            intent.putStringArrayListExtra(CoachActivity.EXTRA_MESSAGES,
                ArrayList(rows.map { it.side + "\u0001" + it.text }))
        }
        endMode?.let { intent.putExtra(CoachActivity.EXTRA_END_MODE, it) }
        runCatching { startActivity(intent) }.onFailure { overlay?.toast("无法打开军师咨询") }
        if (overlay?.isShowing() == true) overlay?.hide()
    }

    /**
     * Feed what we just learned back into the binding so identification gets
     * easier over time: the title this window is currently showing, and the
     * messages on screen (the only signal available when the title is hidden).
     */
    private fun learnFromResolvedBinding(pkg: String, binding: ConversationBinding, liveTitle: String?) {
        rememberTitleAlias(pkg, binding, liveTitle)
        val onScreen = currentSnapshot?.messages?.map { it.text }.orEmpty()
        if (onScreen.isEmpty()) return
        val key = "${binding.app}|${binding.title}"
        synchronized(fingerprintWrites) { if (!fingerprintWrites.add(key)) return }
        submit {
            val ok = KbStore.get(this).expandBindingFingerprint(binding.app, binding.title, onScreen)
            if (ok) CrashLogger.diag(this, "binding fingerprint grown")
            else synchronized(fingerprintWrites) { fingerprintWrites.remove(key) }
        }
    }

    private fun resolveBoundContact(title: String?, pkg: String): ConversationBinding? {
        val store = KbStore.get(this)
        val key = conversationKey(title)
        if (key != null) {
            store.binding(key, pkg)?.let {
                if (manualWindowTitle.isNullOrBlank()) manualWindowTitle = it.title
                Log.i(TAG, "bind lookup pkg=$pkg keyLen=${key.length} hit=byKey")
                CrashLogger.diag(this, "bindLookup hit=byKey")
                return it
            }
        }
        // The user can maintain alternate names for a contact (知识库与联系人 →
        // 别名). A window whose title matches one of them belongs to that
        // contact's conversation even when the binding was stored under a
        // different title — which is exactly what a renamed remark produces.
        if (!title.isNullOrBlank()) {
            val wanted = KbStore.normalizeName(title)
            val viaContactAlias = store.bindingsForApp(pkg).filter { candidate ->
                store.contact(candidate.contactId)?.aliases
                    ?.any { KbStore.normalizeName(it) == wanted } == true
            }.singleOrNull()
            if (viaContactAlias != null) {
                manualWindowTitle = viaContactAlias.title
                Log.i(TAG, "bind lookup pkg=$pkg hit=byContactAlias")
                CrashLogger.diag(this, "bindLookup hit=byContactAlias")
                return viaContactAlias
            }
        }

        // A missing title may reuse the name the user explicitly confirmed for
        // this capture round. A readable title that differs must never fall back
        // to that older name: doing so would carry the previous object into a
        // renamed or newly opened conversation.
        val remembered = manualWindowTitle?.trim()
        if (ConversationBindingKey.mayUseConfirmedFallback(title, remembered) && remembered != key) {
            store.binding(remembered, pkg)?.let {
                Log.i(TAG, "bind lookup pkg=$pkg hit=byRememberedTitle")
                CrashLogger.diag(this, "bindLookup hit=byRememberedTitle")
                rememberTitleAlias(pkg, it, title)
                return it
            }
        }

        // A hidden or conflicting title is not proof of a person. Message overlap
        // may help a later UI suggest candidates, but it must never silently bind
        // history here: generic lines and shared history are not unique ownership.
        val onScreen = currentSnapshot?.messages?.map { it.text }.orEmpty()
        val rows = store.bindings().filter { it.app == pkg }
        Log.i(TAG, "bind lookup pkg=$pkg titleLen=${title?.length ?: -1} " +
            "keyLen=${key?.length ?: -1} appRows=${rows.size}")
        // Structure only: lengths and counts, never the title or message text.
        CrashLogger.diag(this, "bindLookup MISS pkg=$pkg titleLen=${title?.length ?: -1} " +
            "keyLen=${key?.length ?: -1} manualTitle=${!manualWindowTitle.isNullOrBlank()} " +
            "onScreen=${onScreen.size} appRows=${rows.size} totalBindings=${store.bindings().size}")
        // A package with one saved binding is not proof that this opaque window
        // is that conversation. The user must select or confirm the object when
        // WeChat/QQ hides the title.
        return null
    }

    /**
     * Runs an overlay callback defensively.
     *
     * The overlay lives in this same process, so an exception raised while
     * handling a tap would otherwise crash the app and silently drop the
     * accessibility service. Anything unexpected is recorded and shown, so the
     * UI stays alive and the failure is diagnosable.
     */
    private fun guarded(where: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.e(TAG, "overlay callback failed: $where", t)
            CrashLogger.recordCaught(this, "overlay:$where", t)
            runCatching { overlay?.showError("操作失败：${t.javaClass.simpleName}（已记录，可重试）") }
        }
    }

    private fun updateBindingSummary(snapshot: ChatSnapshot, pkg: String) {
        val store = KbStore.get(this)
        val binding = boundContact(snapshot.title, pkg)
        val contact = binding?.let { store.contact(it.contactId) }
        CrashLogger.diag(this, "bindingSummary bound=${contact != null}")
        val summary = when {
            contact != null -> "对象：${contact.name} · 已存 ${store.logSize(contact.id)} 条 · " +
                if (binding!!.remember && prefs.contextEnabled) "记忆已启用" else "记忆暂停"
            // The app HAS bindings, we just could not prove which one this window
            // is. Saying "未绑定" here is wrong and sent the user looking for a
            // problem that does not exist; name the real situation instead.
            pkg.isNotBlank() && store.bindingsForApp(pkg).isNotEmpty() ->
                "未识别到已绑定对象（本应用有 ${store.bindingsForApp(pkg).size} 个绑定）" +
                    " · 点「绑定对象 / 记忆设置」确认"
            else -> "未绑定对象 · 不加载历史"
        }
        overlay?.setBindingSummary(summary)
    }

    private fun showBinding(afterSave: (() -> Unit)? = null, attempt: Int = 0) {
        val seededSnapshot = currentSnapshot ?: ChatSnapshot(null, emptyList())
        val expectedPkg = activePkg?.takeIf {
            it in adapters && it in ForegroundApp.overlayPackages && it == allowedPackage
        }
            ?: foregroundPkg?.takeUnless { it.isBlank() || it == packageName }
            ?: ""
        // Our focusable overlay is often rootInActiveWindow here. Select the
        // underlying application window from windows() instead; if it is not
        // available yet, wait briefly rather than destroying the capture round.
        val expectedHit = expectedPkg.takeIf { it.isNotBlank() }?.let { currentChatRoot(it) }
        val liveHit = expectedHit ?: currentChatRoot()
        val pkg = expectedPkg.ifBlank { liveHit?.pkg.orEmpty() }
        if (pkg.isBlank() || pkg == packageName) {
            overlay?.showError("请先打开微信或 QQ 的一对一聊天，再点「绑定对象」重试。")
            return
        }
        val liveSnapshot = liveHit?.takeIf { it.pkg == pkg }?.let {
            adapters[pkg]?.extract(it.root, resources)
        }
        when (classifyBindingChatFrame(
            expectedPackage = pkg,
            expectedTitle = seededSnapshot.title,
            livePackage = liveHit?.pkg,
            liveSnapshot = liveSnapshot,
            liveRootFound = liveHit != null,
            expectedSnapshot = seededSnapshot
        )) {
            BindingChatFrame.WAIT_FOR_CHAT -> {
                if (attempt < BINDING_FOCUS_RETRIES) {
                    main.postDelayed({ showBinding(afterSave, attempt + 1) }, BINDING_FOCUS_RETRY_MS)
                } else {
                    overlay?.showError("暂时找不到聊天窗口，未保存绑定。请回到目标一对一聊天后再点「绑定对象」重试。")
                }
                return
            }
            BindingChatFrame.CHAT_CHANGED -> {
                overlay?.showError("聊天窗口已切换，绑定未保存。请回到目标一对一聊天后重新绑定。")
                return
            }
            BindingChatFrame.GROUP_CHAT -> {
                overlay?.showError("暂不支持群聊绑定；请打开一对一聊天后重试。")
                return
            }
            BindingChatFrame.READY -> Unit
        }
        // If the adapter briefly returned no text, the classified snapshot is a
        // fallback. It must never make a one-time read look like a vanished chat.
        val conversation = liveSnapshot ?: seededSnapshot

        // For a readable app, only the freshly extracted title may prefill the
        // binding form. A title hidden by WeChat/QQ deliberately leaves it blank:
        // the user must choose an existing object or enter the confirmed name.
        val title = conversation.title?.takeUnless { isTransientTitle(it) }.orEmpty()
        if (!prefs.isAllowed(title)) { overlay?.showError("此会话不在白名单内"); return }
        val snapshot = conversation.copy(title = title.ifBlank { conversation.title })
        val store = KbStore.get(this)
        val bound = title.takeIf { it.isNotBlank() }?.let { boundContact(it, pkg) }
        val selectedContactId = bindingSelectedContactId(title, bound?.contactId)
        val token = session.beginReview() ?: run {
            overlay?.showError("当前正在分析或核对，请先完成或取消当前操作，再绑定对象。")
            return
        }
        /**
         * Run [action] after the editor has released focus.
         *
         * The chat app does not need to become rootInActiveWindow again because
         * our focusable panel and the IME can own focus. It must, however, still
         * exist as a non-own application window and match the conversation that
         * opened this binding round.
         */
        fun done(action: () -> Unit) {
            fun waitForChat(attempt: Int) {
                if (!session.isCurrent(token)) return
                val hit = currentChatRoot(pkg)
                val current = currentSnapshot ?: snapshot
                val live = hit?.takeIf { it.pkg == pkg }?.let {
                    adapters[pkg]?.extract(it.root, resources) ?: current
                } ?: current
                val state = classifyBindingChatFrame(
                    expectedPackage = pkg,
                    expectedTitle = title,
                    livePackage = hit?.pkg,
                    liveSnapshot = live,
                    liveRootFound = hit != null,
                    expectedSnapshot = snapshot
                )
                when (state) {
                    BindingChatFrame.WAIT_FOR_CHAT -> {
                        if (attempt < BINDING_FOCUS_RETRIES) {
                            main.postDelayed({ waitForChat(attempt + 1) }, BINDING_FOCUS_RETRY_MS)
                        } else if (session.isCurrent(token)) {
                            session.confirmReview(token)
                            overlay?.showError("暂时找不到聊天窗口，绑定未保存。请回到目标一对一聊天后重试。")
                        }
                        return
                    }
                    BindingChatFrame.CHAT_CHANGED -> {
                        if (session.isCurrent(token)) session.confirmReview(token)
                        overlay?.showError("聊天窗口已切换，绑定未保存。请回到原一对一聊天后重试。")
                        return
                    }
                    BindingChatFrame.GROUP_CHAT -> {
                        if (session.isCurrent(token)) session.confirmReview(token)
                        overlay?.showError("暂不支持群聊绑定；绑定未保存。")
                        return
                    }
                    BindingChatFrame.READY -> Unit
                }
                if (session.confirmReview(token)) action()
            }
            waitForChat(0)
        }
        fun idle() { updateBindingSummary(currentSnapshot ?: snapshot, pkg); overlay?.showIdle(currentSnapshot?.title) }
        overlay?.showBinding(title, store.contacts(), selectedContactId, bound?.remember == true && prefs.contextEnabled,
            onSave = { id, name, remember -> done {
                val identityTitle = title.ifBlank { name }
                if (identityTitle.isBlank()) { overlay?.showError("请填写当前会话称呼"); return@done }
                val contactId = id ?: KbStore.newId()
                if (id == null && !store.saveContact(Contact(contactId, name, apps = listOf(pkg)))) {
                    overlay?.showError("对象档案保存失败"); return@done
                }
                val fingerprint = ConversationFingerprints.of(snapshot.messages.map { it.text })
                if (!store.bind(ConversationBinding(pkg, identityTitle, contactId, remember, fingerprint))) {
                    overlay?.showError("绑定保存失败，未启用记忆"); return@done
                }
                if (remember) prefs.contextEnabled = true
                if (title.isBlank()) manualWindowTitle = identityTitle
                // The tracked snapshot carries the confirmed name; for an opaque
                // window that name also becomes the stable lookup key, so the next
                // capture matches instead of looking like a new conversation.
                currentSnapshot = snapshot.copy(title = identityTitle)
                activePkg = pkg
                lastAnalysis = null; lastContext = null; lastAnalyzedSnapshot = null
                overlay?.resetForNewConversation()
                idle()
                afterSave?.invoke()
            } },
            onUnbind = { done {
                if (!store.unbind(title, pkg)) overlay?.toast("解除绑定失败")
                lastAnalysis = null; lastContext = null; lastAnalyzedSnapshot = null
                overlay?.resetForNewConversation(); idle()
            } },
            onClear = { done {
                if (bound == null) overlay?.toast("当前没有已绑定对象")
                else overlay?.toast(if (store.clearHistory(bound.contactId)) "历史已清空" else "清空失败")
                lastContext = null; lastAnalysis = null; lastAnalyzedSnapshot = null
                overlay?.resetForNewConversation(); idle()
            } },
            onCancel = {
                if (session.confirmReview(token)) {
                    overlay?.resetForNewConversation()
                    idle()
                }
            })
    }

    /**
     * Captures the current chat window and opens the title-region picker.
     *
     * The region is per chat app, so the screenshot is tagged with the package it
     * came from; the picker stores it only for that package.
     */
    private fun startTitleCalibration() {
        val hit = currentChatRoot()
        val blocker = titleCalibrationBlocker(
            serviceActive = session.current.isActive(),
            reviewPending = session.reviewPending,
            analyzing = session.analyzing,
            chatPackage = hit?.pkg
        )
        if (blocker != null) { overlay?.showError(blocker); return }
        val pkg = hit?.pkg ?: return
        val live = hit?.let { adapters[pkg]?.extract(it.root, resources) }
            ?: run { overlay?.showError("当前不在可识别的一对一聊天窗口，请回到原会话后重试。"); return }
        if (live.isGroup) { overlay?.showError("暂不支持群聊标题设置，请进入一对一聊天后重试。"); return }
        val anchor = TitleCalibrationAnchor(pkg, live.title?.takeUnless { isTransientTitle(it) }, live.messages)
        // Hiding the panel changes window focus. Calibration owns its own
        // cancellable lifecycle bound to service enablement, not capture session.
        val token = WorkToken(enabled = { !serviceDestroyed })
        overlay?.setHiddenForShot(true)
        awaitTitleCalibrationChat(token, pkg, anchor, attempt = 0, then = { captureTitleCalibration(token, pkg, anchor) },
            onGiveUp = { overlay?.showError("截图前暂时找不到原微信或 QQ 聊天窗口，标题区域未修改。请回到一对一会话后重试。") })
    }

    /** Screenshot targets must be a real WeChat/QQ application window, not our overlay. */
    private fun awaitTitleCalibrationChat(
        token: WorkToken,
        pkg: String,
        anchor: TitleCalibrationAnchor,
        attempt: Int,
        then: () -> Unit,
        onGiveUp: () -> Unit
    ) {
        if (!token.isActive()) {
            overlay?.setHiddenForShot(false)
            overlay?.showError("标题区域设置已取消，请重新点击「设置标题识别区域」重试。")
            return
        }
        val hit = currentChatRoot(pkg)
        val live = hit?.takeIf { it.pkg == pkg }?.let { adapters[pkg]?.extract(it.root, resources) }
        val chatReady = live != null && anchor.stillDescribes(live, hit?.pkg)
        if (!titleCalibrationWaitDone(attempt, TITLE_CAPTURE_RETRIES, chatReady)) {
            main.postDelayed({
                awaitTitleCalibrationChat(token, pkg, anchor, attempt + 1, then, onGiveUp)
            }, TITLE_CAPTURE_RETRY_MS)
            return
        }
        if (chatReady) {
            then()
        } else {
            overlay?.setHiddenForShot(false)
            onGiveUp()
        }
    }

    /**
     * Capture and verify one title-calibration screenshot. The overlay remains
     * INVISIBLE for the capture; any failure restores it and keeps its content.
     */
    private fun captureTitleCalibration(
        token: WorkToken,
        pkg: String,
        anchor: TitleCalibrationAnchor
    ) {
        captureChatScreenshot(pkg) { res ->
            overlay?.setHiddenForShot(false)
            val current = if (res is ScreenCapture.Result.Ok) currentChatRoot(pkg) else null
            val currentSnap = current?.takeIf { it.pkg == pkg }?.let {
                adapters[pkg]?.extract(it.root, resources)
            }
            val unchanged = current != null && currentSnap != null &&
                anchor.stillDescribes(currentSnap, pkg)
            when (res) {
                is ScreenCapture.Result.Failed -> overlay?.showError(
                    "${res.humanMessage} 标题区域未修改，可回到微信或 QQ 后重试。")
                is ScreenCapture.Result.Ok -> {
                    if (!token.isActive()) {
                        runCatching { res.bitmap.recycle() }
                        overlay?.showError("标题区域截图已取消，请重新点击「设置标题识别区域」重试。")
                    } else if (!unchanged) {
                        runCatching { res.bitmap.recycle() }
                        overlay?.showError("截图时聊天应用或会话已变化，标题区域未修改。请回到原一对一聊天后重试。")
                    } else {
                        launchTitleCalibrationActivity(token, anchor, res.bitmap, attempt = 0)
                    }
                }
            }
        }
    }

    /**
     * Hand one already validated screenshot to the picker. Starting an Activity
     * can transiently fail during a focus transition, but retries must NOT take
     * another screenshot: the same bitmap is still owned by the one-shot slot.
     */
    private fun launchTitleCalibrationActivity(
        token: WorkToken,
        anchor: TitleCalibrationAnchor,
        bitmap: Bitmap,
        attempt: Int
    ) {
        if (!token.isActive()) {
            if (!bitmap.isRecycled) bitmap.recycle()
            overlay?.setHiddenForShot(false)
            overlay?.showError("标题区域截图已取消，请重新点击「设置标题识别区域」重试。")
            return
        }
        com.jev.probe.calibrate.TitleCalibrationHandoff.put(bitmap, anchor.packageName)
        overlay?.setHiddenForShot(true)
        val intent = Intent(this, com.jev.probe.calibrate.TitleCalibrationActivity::class.java)
            .putExtra(com.jev.probe.calibrate.TitleCalibrationActivity.EXTRA_TARGET_PACKAGE,
                anchor.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
            CrashLogger.diag(this, "title-calibration activity started pkg=${anchor.packageName}")
        } catch (error: Exception) {
            CrashLogger.recordCaught(this, "title-calibration-launch", error)
            if (attempt < TITLE_ACTIVITY_LAUNCH_RETRIES && token.isActive()) {
                main.postDelayed({
                    launchTitleCalibrationActivity(token, anchor, bitmap, attempt + 1)
                }, TITLE_ACTIVITY_LAUNCH_RETRY_MS)
            } else {
                com.jev.probe.calibrate.TitleCalibrationHandoff.clear()
                overlay?.setHiddenForShot(false)
                overlay?.showError("无法打开标题区域设置，已重试。请回到微信或 QQ 后再次点击设置。")
            }
        }
    }

    /**
     * Capture one screenshot, preferring the chat application window. A
     * focusable overlay or IME is deliberately not the screenshot target.
     */
    private fun captureScreenshot(
        pkg: String?,
        onResult: (com.jev.probe.capture.ocr.ScreenCapture.Result) -> Unit
    ) {
        // Resolve the target exactly once. Calling the same overload here was
        // an infinite recursion on the accessibility main thread and caused an
        // Input dispatching ANR before ScreenCapture.capture was ever reached.
        titleShotWindow = pkg?.let { currentChatRoot(it)?.root }
        screenCapture.capture { result ->
            titleShotWindow = null
            onResult(result)
        }
    }

    private fun captureChatScreenshot(
        pkg: String,
        onResult: (com.jev.probe.capture.ocr.ScreenCapture.Result) -> Unit
    ) = captureScreenshot(pkg, onResult)

    private fun startExternalCapture(import: Boolean) {
        if (!session.current.isActive() || session.reviewPending || externalCapturePending) return
        // The menu tap focuses our own overlay. Resolve the chat window beneath it
        // and keep only WeChat/QQ, exactly like binding and title calibration.
        val hit = currentChatRoot()
        val pkg = hit?.pkg.orEmpty()
        if (pkg != WECHAT_PACKAGE && pkg != "com.tencent.mobileqq") {
            overlay?.toast("请先进入微信或 QQ 的一对一聊天"); return
        }
        val live = hit?.let { adapters[pkg]?.extract(it.root, resources) }
        if (live?.isGroup == true) { overlay?.showError("暂不支持群聊"); return }
        val title = live?.title?.takeUnless { isTransientTitle(it) }
        if (!prefs.isAllowed(title)) { overlay?.showError("此会话不在白名单内"); return }
        cancelWork()
        activePkg = pkg
        currentSnapshot = ChatSnapshot(title, emptyList())
        val token = session.current
        externalCapturePending = true
        overlay?.setHiddenForShot(true)
        val requestId = CaptureHandoff.begin(allowFrame = {
            val current = currentChatRoot(pkg)
            val visible = current?.takeIf { it.pkg == pkg }
                ?.let { adapters[pkg]?.extract(it.root, resources) }
            session.isCurrent(token) && current?.pkg == pkg &&
                visible?.isGroup != true && (title == null || visible?.title == title)
        }) { bitmap, error ->
            waitingExternalBitmap = bitmap
            fun resume(attempt: Int) {
                if (!session.isCurrent(token)) { bitmap?.recycle(); return }
                if (bitmap == null) {
                    externalCapturePending = false
                    overlay?.setHiddenForShot(false)
                    overlay?.showError(error ?: "没有获得截图"); return
                }
                val current = currentChatRoot(pkg)
                val actual = current?.pkg
                if (actual != pkg && attempt < 40) {
                    main.postDelayed({ resume(attempt + 1) }, 100); return
                }
                val fresh = current?.takeIf { it.pkg == pkg }
                    ?.let { adapters[pkg]?.extract(it.root, resources) }
                if (actual != pkg || fresh?.isGroup == true ||
                    (title != null && fresh?.title != title)) {
                    bitmap.recycle(); cancelWork(); overlay?.setHiddenForShot(false)
                    overlay?.showError("截屏前后会话无法确认，请回到原聊天窗口重试"); return
                }
                // Keep the external-flow guard until OCR has finished. Always confirm the
                // target for imported images (which may depict a different conversation).
                waitingExternalBitmap = null // OCR callback now owns this bitmap.
                ocr.scaleX = 1f; ocr.scaleY = 1f; ocr.originX = 0; ocr.originY = 0
                val region = screenToBitmapRegion(fresh, bitmap)
                ocr.recognize(bitmap, region) { lines ->
                    bitmap.recycle()
                    if (!session.isCurrent(token)) return@recognize
                    externalCapturePending = false
                    overlay?.setHiddenForShot(false)
                    val now = currentChatRoot(pkg)
                    val nowSnapshot = now?.takeIf { it.pkg == pkg }
                        ?.let { adapters[pkg]?.extract(it.root, resources) }
                    if (now?.pkg != pkg || nowSnapshot?.isGroup == true ||
                        (title != null && nowSnapshot?.title != title)) {
                        cancelWork(); overlay?.showError("识别时会话发生变化，请重试"); return@recognize
                    }
                    val snapshot = ChatSnapshot(title, groupOcrLines(lines), note =
                        "${if (import) "导入截图" else "系统授权截屏"} · 只支持一对一，请核对截图对象、原文和双方身份")
                    currentSnapshot = snapshot
                    activePkg = pkg
                    if (snapshot.messages.isEmpty()) { overlay?.showError("没有识别到文字；受保护画面无法读取"); return@recognize }
                    updateBindingSummary(snapshot, pkg)
                    showBinding(afterSave = { reviewSnapshot(currentSnapshot ?: snapshot, pkg) })
                }
            }
            resume(0)
        }
        try {
            startActivity(Intent(this, CapturePermissionActivity::class.java)
                .putExtra("requestId", requestId).putExtra("import", import).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            CaptureHandoff.finish(requestId, null, "无法打开系统截屏或导入入口")
        }
    }

    // -------------------------------------------------------------- backfill

    /** Validate the window, then confirm the run before touching the chat. */
    private fun startBackfillPrompt() {
        if (backfillActive) { overlay?.toast("补录正在进行"); return }
        if (session.reviewPending || session.analyzing) { overlay?.toast("请先完成当前操作"); return }
        // The bubble menu owns focus while this runs; never classify our panel.
        val hit = currentChatRoot()
        val pkg = hit?.pkg.orEmpty()
        if (pkg != WECHAT_PACKAGE && pkg != QQ_PACKAGE) {
            overlay?.showError("请先进入微信或 QQ 的一对一聊天"); return
        }
        val live = hit?.takeIf { it.pkg == pkg }
            ?.let { adapters[pkg]?.extract(it.root, resources) }
            ?: run { overlay?.showError("当前不在可识别的聊天窗口"); return }
        if (live.isGroup) { overlay?.showError("暂不支持群聊"); return }
        if (!prefs.isAllowed(live.title)) { overlay?.showError("此会话不在白名单内"); return }
        val title = live.title?.takeUnless { isTransientTitle(it) } ?: manualWindowTitle
        // Node text is the primary source; when the tree carries none we fall back
        // to local OCR. That fallback cannot attribute speakers, so we still refuse
        // to start unless the conversation identity itself is confirmed.
        if (live.messages.none { it.text.isNotBlank() } && title.isNullOrBlank()) {
            overlay?.showError("无法确认当前会话身份，不能自动补录；请先绑定对象，或改用「截屏识别一次」")
            return
        }
        activePkg = pkg
        overlay?.showBackfillPrompt(title, BackfillPlan.TARGET_MESSAGES,
            onStart = { n -> startBackfill(n, pkg, title) },
            onCancel = { overlay?.showCoachMenu(title) })
    }

    private fun startBackfill(target: Int, pkg: String, title: String?) {
        if (backfillActive) return
        val token = session.beginReview() ?: return
        backfillActive = true
        backfillToken = token
        backfillTitle = title
        backfillPkg = pkg
        CrashLogger.diag(this, "backfill start target=$target")
        overlay?.showBackfillProgress()
        overlay?.setPanelTouchPassthrough(true)
        // The prompt panel was focusable a moment ago. Poll until the chat window
        // is the active window again instead of guessing a fixed delay — reading
        // while our own overlay owns focus would look like a conversation switch.
        awaitChatWindowForBackfill(pkg, title, target, token, 0)
    }

    private fun awaitChatWindowForBackfill(pkg: String, title: String?, target: Int,
                                           token: WorkToken, attempt: Int) {
        if (!backfillActive || !session.isCurrent(token)) return
        // The progress panel may still own focus in this app; inspect the
        // underlying application window instead of rootInActiveWindow.
        val live = currentChatRoot(pkg)?.pkg
        if (live == pkg) return startBackfillLoop(pkg, title, target, token)
        if (attempt >= BACKFILL_FOCUS_RETRIES) {
            stopBackfill(notify = false)
            overlay?.showError("补录前无法回到聊天窗口，请保持微信/QQ 前台后重试")
            return
        }
        main.postDelayed({ awaitChatWindowForBackfill(pkg, title, target, token, attempt + 1) }, 100L)
    }

    private fun startBackfillLoop(pkg: String, title: String?, target: Int, token: WorkToken) {
        if (!backfillActive || !session.isCurrent(token)) return
        val controller = BackfillController(
            options = BackfillOptions(target),
            postDelayed = { delay, block -> main.postDelayed(block, delay) },
            requestScreen = { cb -> requestBackfillScreen(pkg, cb) },
            scroll = { step, done -> scrollBackfill(step, done) },
            widthPx = { resources.displayMetrics.widthPixels },
            running = { backfillActive && session.isCurrent(token) },
            progress = { state -> overlay?.updateBackfillProgress(state) },
            onFinish = { result -> main.post { finishBackfill(token, pkg, title, result) } })
        controller.start()
    }

    /** Read the visible screen as messages plus the message-area bounds. */
    private fun readBackfillScreen(pkg: String): BackfillScreen? {
        val hit = currentChatRoot(pkg) ?: return null
        if (hit.pkg != pkg) return null
        val snap = adapters[pkg]?.extract(hit.root, resources) ?: return null
        if (snap.isGroup) return null
        val messages = snap.messages.filter { it.text.isNotBlank() }
        if (messages.isEmpty()) return null
        val h = resources.displayMetrics.heightPixels
        val top = snap.viewportTop ?: (h * 0.14f).toInt()
        val bottom = snap.viewportBottom ?: (h * 0.84f).toInt()
        if (bottom - top < 80) return null
        return BackfillScreen(messages, top, bottom, snap.listAtEnd)
    }

    /**
     * Async read for the backfill loop.
     *
     * Priority: readable node tree → accessibility screenshot + local OCR →
     * one live system-capture session (started with explicit consent the first
     * time it is needed). Exactly one callback per call.
     */
    private fun requestBackfillScreen(pkg: String, cb: (BackfillRead) -> Unit) {
        // Identity and occlusion are checked before every read, so a switch that
        // happens mid-run can never fold another conversation's messages in.
        when (val check = verifyBackfillFrame(pkg)) {
            null -> Unit
            else -> { cb(check); return }
        }
        readBackfillScreen(pkg)?.let { cb(BackfillRead.Screen(it)); return }
        ocrBackfillScreen(pkg, cb)
    }

    /**
     * Confirm the frame still belongs to the conversation the run started on.
     *
     * Returns [BackfillRead.IdentityChanged] or [BackfillRead.Occluded] to stop or
     * skip the frame, or [BackfillRead.Unreadable] to let the normal retry path
     * handle a momentarily missing window.
     */
    private fun verifyBackfillFrame(pkg: String): BackfillRead? {
        // While our own focusable overlay (or the IME) owns rootInActiveWindow,
        // the chat application window is still present beneath it. Treat a
        // missing underlying root as transient and only call it a switch when a
        // different supported chat application is genuinely visible.
        val hit = currentChatRoot(pkg) ?: return BackfillRead.Unreadable
        val livePkg = hit.pkg
        if (livePkg != pkg) {
            Log.i(TAG, "backfill identity changed: live=$livePkg expected=$pkg")
            CrashLogger.diag(this, "identityChanged live=$livePkg expected=$pkg")
            return BackfillRead.IdentityChanged
        }
        val live = adapters[pkg]?.extract(hit.root, resources) ?: return BackfillRead.Unreadable
        if (live.isGroup) return BackfillRead.IdentityChanged
        val liveTitle = live.title?.takeUnless { isTransientTitle(it) }
        val expected = backfillTitle ?: manualWindowTitle
        if (!expected.isNullOrBlank() && !liveTitle.isNullOrBlank() && liveTitle != expected) {
            Log.i(TAG, "backfill title changed: liveLen=${liveTitle.length} expectedLen=${expected.length}")
            CrashLogger.diag(this, "titleChanged liveLen=${liveTitle.length}")
            return BackfillRead.IdentityChanged
        }
        val band = backfillBand(live)
        if (FrameOcclusion.isOccluded(VSpan(band.first, band.second), occludingWindows(pkg))) {
            return BackfillRead.Occluded
        }
        return null
    }

    /** Vertical spans of every foreign window that could sit over the messages. */
    private fun occludingWindows(chatPkg: String): List<VSpan> {
        val out = ArrayList<VSpan>()
        val list = runCatching { windows }.getOrNull() ?: return out
        for (w in list) {
            val r = Rect()
            runCatching { w.getBoundsInScreen(r) }
            if (r.height() <= 0) continue
            val type = w.type
            // Our own floating bubble / panel is not an obstruction.
            val rootPkg = runCatching { w.root?.packageName?.toString() }.getOrNull()
            if (rootPkg == packageName) continue
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION && rootPkg == chatPkg) continue
            out.add(VSpan(r.top, r.bottom))
        }
        return out
    }

    private fun ocrBackfillScreen(pkg: String, cb: (BackfillRead) -> Unit) {
        if (currentChatRoot(pkg)?.pkg != pkg) { cb(BackfillRead.Unreadable); return }
        screenCapture.capture { result ->
            when (result) {
                is ScreenCapture.Result.Ok -> {
                    val bmp = result.bitmap
                    recognizeBackfillFrame(bmp, result.scaleX, result.scaleY,
                        result.originX, result.originY, pkg, cb)
                }
                is ScreenCapture.Result.Failed -> when (result.code) {
                    // Our own >=1s throttle, not a real failure: let the
                    // controller retry after the window passes instead of
                    // escalating to a system-consent dialog.
                    ScreenCapture.CODE_THROTTLED ->
                        main.postDelayed({ cb(BackfillRead.Unreadable) }, THROTTLE_WAIT_MS)
                    else -> requestProjectionBackfillScreen(pkg, cb)
                }
            }
        }
    }

    /** OCR one frame and turn it into a screen. Sides are unknown by construction. */
    private fun recognizeBackfillFrame(bmp: Bitmap, scaleX: Float, scaleY: Float,
                                       originX: Int, originY: Int, pkg: String,
                                       cb: (BackfillRead) -> Unit) {
        ocr.scaleX = scaleX; ocr.scaleY = scaleY; ocr.originX = originX; ocr.originY = originY
        val live = currentChatRoot(pkg)?.takeIf { it.pkg == pkg }
            ?.let { adapters[pkg]?.extract(it.root, resources) }
        val region = screenToBitmapRegion(live, bmp)
        val band = backfillBand(live)
        ocr.recognize(bmp, region) { lines ->
            bmp.recycle()
            if (!backfillActive) { cb(BackfillRead.Unreadable); return@recognize }
            // Give OCR text a speaker from where it sits, so a hidden node tree
            // no longer forces the user to label every row by hand:
            //  1. match the text to the bubble rectangles the tree did expose;
            //  2. otherwise decide each bubble's side from its left/right edge,
            //     which is the same rule the node path uses;
            //  3. only if neither works, fall back to "待确认" for everything.
            val rects = live?.bubbleRects.orEmpty()
            val byRect = OcrAttribution.assign(lines, rects)
            val byPosition = byRect ?: OcrAttribution.groupByPosition(lines, resources.displayMetrics.widthPixels)
                .takeIf { it.isNotEmpty() }
            val msgs = (byPosition ?: groupOcrLines(lines)).map { m ->
                NonTextBubble.placeholderFor(m.text)?.let { Msg(m.side, it) } ?: m
            }
            CrashLogger.diag(this, "ocr frame lines=${lines.size} rects=${rects.size} " +
                "path=" + when {
                    byRect != null -> "rects"
                    byPosition != null -> "position"
                    else -> "unknown"
                } + " msgs=${msgs.size} unknown=${msgs.count { it.side == "unknown" }}")
            if (msgs.isEmpty()) cb(BackfillRead.Unreadable)
            else cb(BackfillRead.Screen(BackfillScreen(msgs, band.first, band.second)))
        }
    }

    /** Message-area band in screen coordinates for a frame with no node viewport. */
    private fun backfillBand(snapshot: ChatSnapshot?): Pair<Int, Int> {
        val top = snapshot?.viewportTop
        val bottom = snapshot?.viewportBottom
        if (top != null && bottom != null && bottom - top >= 80) return top to bottom
        val h = resources.displayMetrics.heightPixels
        return (h * 0.14f).toInt() to (h * 0.84f).toInt()
    }

    private fun requestProjectionBackfillScreen(pkg: String, cb: (BackfillRead) -> Unit) {
        if (!backfillActive) { cb(BackfillRead.Unreadable); return }
        if (!ProjectionFrameBus.isActive()) { startProjectionSessionThen(pkg, cb); return }
        ProjectionFrameBus.request { bitmap, error ->
            if (bitmap == null) {
                Log.w(TAG, "projection frame unavailable: ${error ?: "unknown"}")
                cb(BackfillRead.Unreadable); return@request
            }
            // A projection frame is a full-display bitmap.
            recognizeBackfillFrame(bitmap, 1f, 1f, 0, 0, pkg, cb)
        }
    }

    private fun startProjectionSessionThen(pkg: String, cb: (BackfillRead) -> Unit) {
        if (projectionStartPending) { cb(BackfillRead.Unreadable); return }
        projectionStartPending = true
        val sessionId = ProjectionSessionHandoff.begin { ok, error ->
            projectionStartPending = false
            if (!ok || !backfillActive) {
                if (!ok) Log.w(TAG, "projection session not started: ${error ?: "declined"}")
                cb(BackfillRead.Unreadable); return@begin
            }
            requestProjectionBackfillScreen(pkg, cb)
        }
        try {
            startActivity(Intent(this, CapturePermissionActivity::class.java)
                .putExtra("requestId", sessionId)
                .putExtra("session", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            ProjectionSessionHandoff.fail(sessionId, "无法打开系统授权")
        }
    }

    /** Tear down any live system-capture session started for a backfill. */
    private fun stopProjectionSession() {
        projectionStartPending = false
        ProjectionSessionHandoff.cancel()
        if (ProjectionFrameBus.isActive()) {
            ProjectionFrameBus.clear()
            runCatching { ProjectionCaptureService.stop(this) }
        }
    }

    /**
     * Perform one scroll step toward older messages.
     *
     * The node-level accessibility scroll is tried first: it does not inject
     * touch events, so it is unaffected by our own floating windows and does not
     * depend on the app honouring a synthesized drag. The coordinate gesture is
     * kept as a fallback for lists that expose no scrollable node.
     */
    private fun scrollBackfill(step: ScrollStep, done: () -> Unit) {
        val towardOlder = step.endY > step.startY
        val pkg = backfillPkg
        val node = findScrollableMessageList(pkg)
        if (node != null) {
            val action = if (towardOlder)
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            val ok = runCatching { node.performAction(action) }.getOrDefault(false)
            Log.i(TAG, "backfill scroll nodeAction=$ok older=$towardOlder")
            CrashLogger.diag(this, "scroll node=$ok older=$towardOlder")
            if (ok) { main.postDelayed(done, NODE_SCROLL_SETTLE_MS); return }
        } else {
            Log.i(TAG, "backfill scroll no scrollable node; falling back to gesture")
            CrashLogger.diag(this, "scroll noNode -> gesture")
        }
        dispatchScroll(step, done)
    }

    /**
     * The deepest scrollable node that overlaps the message band the most.
     *
     * Preferring the largest overlap keeps us off nested horizontal scrollers and
     * off a scrollable input area.
     */
    private fun findScrollableMessageList(pkg: String? = null): AccessibilityNodeInfo? {
        val root = if (pkg.isNullOrBlank()) rootInActiveWindow else currentChatRoot(pkg)?.root
            ?: return null
        val h = resources.displayMetrics.heightPixels
        val bandTop = (h * 0.10f).toInt()
        val bandBottom = (h * 0.90f).toInt()
        var best: AccessibilityNodeInfo? = null
        var bestOverlap = 0
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var guard = 0
        while (stack.isNotEmpty() && guard < 4000) {
            guard++
            val node = stack.removeLast()
            if (node.isScrollable) {
                val b = Rect(); node.getBoundsInScreen(b)
                val overlap = minOf(b.bottom, bandBottom) - maxOf(b.top, bandTop)
                // Ignore full-screen roots and tiny scrollers: both are usually
                // the window itself or an unrelated horizontal strip.
                if (overlap > bestOverlap && b.height() > h / 4) {
                    bestOverlap = overlap
                    best = node
                }
            }
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        }
        return best
    }

    /** Dispatch one synthesized drag inside the message area. */
    private fun dispatchScroll(step: ScrollStep, done: () -> Unit) {
        val path = Path().apply {
            moveTo(step.startX.toFloat(), step.startY.toFloat())
            lineTo(step.startX.toFloat(), step.endY.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, step.durationMs))
            .build()
        val accepted = runCatching {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { done() }
                override fun onCancelled(g: GestureDescription?) { done() }
            }, null)
        }.getOrDefault(false)
        Log.i(TAG, "backfill gesture accepted=$accepted y=${step.startY}->${step.endY} x=${step.startX}")
        CrashLogger.diag(this, "gesture accepted=$accepted y=${step.startY}->${step.endY} x=${step.startX}")
        if (!accepted) main.postDelayed(done, 60L)
    }

    private fun stopBackfill(notify: Boolean) {
        if (!backfillActive) return
        backfillActive = false
        backfillToken = null
        stopProjectionSession()
        overlay?.setPanelTouchPassthrough(false)
        overlay?.setHiddenForShot(false)
        if (notify) {
            val title = currentSnapshot?.title
            session.reset()
            overlay?.showCoachMenu(title)
            overlay?.toast("已停止补录")
        }
    }

    private fun finishBackfill(token: WorkToken, pkg: String, title: String?, result: BackfillResult) {
        if (!session.isCurrent(token) || !session.reviewPending) return
        CrashLogger.diag(this, "backfill done reason=${result.stopReason} msgs=${result.messages.size}")
        backfillActive = false
        backfillToken = null
        stopProjectionSession()
        overlay?.setPanelTouchPassthrough(false)
        if (result.messages.isEmpty()) {
            session.confirmReview(token)
            overlay?.showError("没有补录到消息：${result.summary()}")
            return
        }
        overlay?.showMessageReview(title, result,
            onConfirm = { messages -> confirmBackfill(token, pkg, title, messages) },
            onCancel = {
                if (session.isCurrent(token)) {
                    session.confirmReview(token)
                    backfillActive = false
                    backfillToken = null
                    stopProjectionSession()
                    overlay?.setPanelTouchPassthrough(false)
                    overlay?.finishReview()
                    // Dropping a pending transcript must not wipe the tracked
                    // conversation: re-read the live window so the panel keeps
                    // showing the correct binding instead of "未绑定对象".
                    val liveSnap = currentChatRoot(pkg)?.takeIf { it.pkg == pkg }
                        ?.let { adapters[pkg]?.extract(it.root, resources) }
                    if (liveSnap != null && !liveSnap.isGroup) {
                        activePkg = pkg
                        currentSnapshot = liveSnap
                        updateBindingSummary(liveSnap, pkg)
                        overlay?.showIdle(liveSnap.title ?: title)
                    } else {
                        overlay?.showCoachMenu(title)
                    }
                }
            })
    }

    /** Persist (when memory is on) and then analyse the reviewed backfill. */
    private fun confirmBackfill(token: WorkToken, pkg: String, title: String?, messages: List<Msg>) {
        // Every early return here is otherwise silent, which made a mis-click and
        // a swallowed click look identical to the user.
        CrashLogger.diag(this, "confirmBackfill enter msgs=${messages.size} " +
            "current=${session.isCurrent(token)} reviewPending=${session.reviewPending}")
        if (!session.isCurrent(token) || !session.reviewPending) {
            CrashLogger.diag(this, "confirmBackfill aborted: session gone")
            return
        }
        val identityTitle = title ?: manualWindowTitle
        if (identityTitle.isNullOrBlank()) {
            CrashLogger.diag(this, "confirmBackfill aborted: no identity title")
            overlay?.showError("无法确认当前会话身份，请重新绑定"); return
        }
        val binding = boundContact(identityTitle, pkg)
        if (binding == null) {
            CrashLogger.diag(this, "confirmBackfill aborted: unbound (pkg=$pkg appRows=" +
                "${KbStore.get(this).bindingsForApp(pkg).size})")
            overlay?.showError("请先绑定当前会话对象"); return
        }
        if (!session.confirmReview(token)) {
            CrashLogger.diag(this, "confirmBackfill aborted: confirmReview refused")
            return
        }
        val snapshot = ChatSnapshot(identityTitle, messages,
            note = "自动补录 · 原文与说话人已人工核对")
        currentSnapshot = snapshot
        lastReviewedSnapshot = snapshot
        overlay?.setSnapshot(snapshot)
        activePkg = pkg
        lastAnalysis = null; lastAnalyzedSnapshot = null; lastContext = null
        pendingSnapshot = snapshot
        if (!prefs.contextEnabled) {
            updateBindingSummary(snapshot, pkg)
            overlay?.showLoading { cancelReplyAnalysis() }
            runAnalysis(token, requireForeground = true)
            return
        }
        // JSON history I/O belongs on the capture worker. Keeping it here blocked
        // the main thread exactly after the user tapped "confirm" in a long review.
        if (!session.beginAnalysis(token)) return
        reviewCommitPending = true
        val store = KbStore.get(this)
        submit(token) {
            val saved = try {
                val before = store.logSize(binding.contactId)
                val ok = store.rememberBackfill(binding.contactId, pkg, messages)
                if (ok) {
                    CrashLogger.diag(this, "confirmBackfill saved entries=$before->" +
                        store.logSize(binding.contactId))
                }
                ok
            } catch (_: CancellationException) {
                return@submit
            } catch (_: Exception) {
                false
            }
            main.post {
                reviewCommitPending = false
                if (!session.finishAnalysis(token)) return@post
                if (!saved) {
                    CrashLogger.diag(this, "confirmBackfill aborted: save failed")
                    overlay?.showError("历史保存失败，本轮未调用模型，请重试"); return@post
                }
                updateBindingSummary(snapshot, pkg)
                overlay?.showLoading { cancelReplyAnalysis() }
                runAnalysis(token, requireForeground = true)
            }
        }
    }

    private fun runAnalysis(token: WorkToken = session.current, requireForeground: Boolean = false) {
        if (!session.isCurrent(token) || session.analyzing) return
        val snapshot = pendingSnapshot ?: return
        pendingSnapshot = null
        val pkg = activePkg ?: foregroundPkg ?: ""
        if (!snapshotIsCurrent(snapshot, pkg)) return
        if (!prefs.hasKey() && !GoutouGuidance.explicitBoundary(snapshot)) {
            overlay?.showError("请先在设置里配置策略接口地址、模型 ID 和密钥"); return
        }
        if (!session.beginAnalysis(token)) return
        lastReviewedSnapshot = snapshot
        overlay?.showLoading { cancelReplyAnalysis() }
        overlay?.setNote(snapshot.note); overlay?.setSnapshot(snapshot)
        val client = JevClient(prefs, applicationContext)
        val rel = prefs.relationship
        submit(token) {
            val ctx = try {
                ContextBuilder.build(this, snapshot, pkg, prefs)
            } catch (e: Exception) {
                Log.w(TAG, "context build failed: ${e.javaClass.simpleName}"); null
            }
            main.post {
                if (session.isCurrent(token) && snapshotIsCurrent(snapshot, pkg) &&
                    (!requireForeground || analysisDeliveryMayShow))
                    overlay?.setContextInfo(ctx?.notes?.size ?: 0, ctx?.history?.size ?: 0)
            }

            // Judgment, draft and rank share one cancellation scope.
            token.checkActive()
            val judgment = client.judge(snapshot, rel, ctx)
            if (judgment.error != null) {
                finishAnalysis(token, snapshot, pkg, requireForeground) { overlay?.showError(judgment.error) }
            } else {
                main.post {
                    if (session.isCurrent(token) && snapshotIsCurrent(snapshot, pkg) &&
                        (!requireForeground || analysisDeliveryMayShow)) overlay?.showJudgment(judgment)
                }
                token.checkActive()
                var replyError: String? = null
                val ranked = try { client.draftAndRank(snapshot, rel, ctx, judgment) } catch (e: Exception) {
                    replyError = e.message ?: e.javaClass.simpleName
                    emptyList()
                }
                finishAnalysis(token, snapshot, pkg, requireForeground) {
                    lastAnalysis = judgment.copy(rankedReplies = ranked)
                    lastAnalyzedSnapshot = snapshot
                    lastContext = ctx
                    // finishAnalysis revalidated this original snapshot above.
                    // Capture the fill identity now, not when a later button is tapped.
                    val fillTarget = replyFillTarget(
                        currentSnapshot, snapshot, manualWindowTitle, pkg)
                    overlay?.showReplies(ranked, replyError) { text ->
                        fillReplyCandidate(text, fillTarget, pkg)
                    }
                }
            }
        }
    }

    private fun snapshotIsCurrent(snapshot: ChatSnapshot, pkg: String): Boolean {
        if (!session.current.isActive()) return false
        val current = currentSnapshot ?: return false
        if (pkg.isBlank() || current.title != snapshot.title ||
            current.signature() != snapshot.signature()) return false
        val hit = currentChatRoot(pkg) ?: return false
        val root = hit.root
        // A new chat can be visible before OCR finishes and updates currentSnapshot.
        // Check the live title too, so the previous chat's result cannot flash over it.
        val adapter = adapters[hit.pkg] ?: return hit.pkg == pkg
        val live = adapter.extract(root, resources) ?: return false
        return chatIdentityMatchesForWrite(snapshot, live)
    }

    /** A user-initiated result may be shown; a background one must still be in the chat app. */
    private val analysisDeliveryMayShow: Boolean
        get() = foregroundAllowed && overlay?.isShowing() == true

    private fun finishAnalysis(
        token: WorkToken,
        snapshot: ChatSnapshot,
        pkg: String,
        requireForeground: Boolean = false,
        display: () -> Unit
    ) {
        main.post {
            if (!session.finishAnalysis(token)) return@post
            if (requireForeground && !analysisDeliveryMayShow) return@post
            if (snapshotIsCurrent(snapshot, pkg)) display()
        }
    }

    // ------------------------------------------------------------------ OCR

    /**
     * Bubble menu → "截屏识别一次". Works on ANY app, adapted or not: one whole
     * screen shot, every line OCR'd, lines grouped into pseudo-bubbles by line
     * spacing. Nobody can tell who said what this way, so everything is filed as
     * the other person and the panel says so.
     */
    private fun ocrCaptureManual(
        rootOverride: AccessibilityNodeInfo? = null,
        pkgOverride: String? = null
    ) {
        if (!session.current.isActive()) return
        val liveChat = if (rootOverride == null) currentChatRoot() else null
        val root = rootOverride ?: liveChat?.root
        val pkg = pkgOverride?.takeIf { it.isNotBlank() }
            ?: liveChat?.pkg
            ?: foregroundPkg?.takeUnless { it == packageName }
            ?: activePkg.orEmpty()
        if (root == null || pkg.isBlank() || pkg == packageName) {
            overlay?.showError("当前没有可读取的聊天窗口。请先打开聊天页面，或导入聊天截图。")
            return
        }
        // Top bar text, if this app has one we can read; else the first OCR line.
        val extracted = adapters[pkg]?.extract(root, resources)
        if (extracted?.isGroup == true) { overlay?.showError("暂不支持群聊"); return }
        val title = extracted?.title ?: findTitleInActionBar(
            root, resources.displayMetrics.widthPixels, resources, 0.15, 0.85)
        // Remember a usable name BEFORE cancelWork(), which clears session state
        // (including the confirmed name) and would otherwise make the identity
        // check fail for a window whose own title is unreadable.
        val remembered = ConversationBindingKey.resolve(title, manualWindowTitle)
        cancelWork()
        activePkg = pkg
        manualWindowTitle = remembered
        runCatching { root.recycle() }
        ocrCapture(currentSnapshot ?: extracted, emptyList(), pkg, manual = true)
    }

    /**
     * What the screen would look like to a camera, as far as the tree can tell.
     *
     * Feishu: the conversation title plus every bubble rectangle and its side —
     * the bubbles move whenever the list scrolls or a message arrives, and stay
     * put when only chrome (caret, presence dot, timestamp) redraws. Apps that
     * give us no rectangles fall back to package + title, which at least stops a
     * burst of events on one screen from becoming a burst of screenshots.
     */
    private fun ocrSignature(pkg: String, title: String?, rects: List<BubbleRect>): String {
        if (rects.isEmpty()) return pkg + "|" + (title ?: "")
        return (title ?: "") + "|" + rects.joinToString(";") { br ->
            val r = br.rect
            "${r.left},${r.top},${r.right},${r.bottom},${br.side}"
        }
    }

    /**
     * Screenshot, then either OCR each known bubble rect (Feishu: the tree knows
     * where the bubbles are and who sent them, just not what they say) or OCR
     * the whole screen (everything else).
     */
    private fun ocrCapture(snapshot: ChatSnapshot?, rects: List<BubbleRect>, pkg: String, manual: Boolean) {
        val treeTitle = snapshot?.title
        val token = session.current
        if (ocrBusy || !token.isActive()) return
        ocrBusy = true
        captureScreenshot(pkg) { res ->
            if (!session.isCurrent(token)) {
                if (res is ScreenCapture.Result.Ok) runCatching { res.bitmap.recycle() }
                return@captureScreenshot
            }
            when (res) {
                is ScreenCapture.Result.Failed -> {
                    ocrBusy = false
                    Log.i(TAG, "ocr: screenshot failed code=${res.code}")
                    // Nothing was read, so the signature must not claim this screen
                    // is done — the next event may retry, still held back by
                    // ScreenCapture's own throttle and failure backoff.
                    if (!manual) lastOcrSignature = ""
                    // Throttle/interval codes are transient timing, not something
                    // the user can act on — nagging about them would be constant.
                    val transient = res.code == ScreenCapture.CODE_THROTTLED || res.code == 3
                    if (manual || !transient) overlay?.showError(res.humanMessage)
                }
                is ScreenCapture.Result.Ok -> {
                    if (prefs.ocrEngine == Prefs.OCR_VISION) {
                        ocrCloud(res.bitmap, snapshot, pkg, manual, token)
                        return@captureScreenshot
                    }
                    ocr.scaleX = res.scaleX; ocr.scaleY = res.scaleY
                    ocr.originX = res.originX; ocr.originY = res.originY
                    if (rects.isNotEmpty() && !manual) {
                        // Re-measure inside the callback. The rects handed in were
                        // read before the 120ms overlay-hide wait and the shot
                        // itself; one scroll tick in between and we would crop the
                        // rows next to the ones in the picture. Fall back to the
                        // old rects only if the tree gives us nothing now.
                        val fresh = rootInActiveWindow?.let { collectFeishuBubbleRects(it, resources) }
                        ocrByRects(res.bitmap, if (fresh.isNullOrEmpty()) rects else fresh, treeTitle, pkg, token)
                    } else ocrWholeScreen(res.bitmap, snapshot, pkg, manual, token)
                }
            }
        }
    }

    /** One cropped image per round, rather than a paid request for every bubble. */
    private fun ocrCloud(bmp: Bitmap, snapshot: ChatSnapshot?, pkg: String, manual: Boolean, token: WorkToken) {
        val title = snapshot?.title
        val bounds = screenToBitmapRegion(snapshot, bmp)
        val top = bounds.top
        val bottom = bounds.bottom
        val crop = Bitmap.createBitmap(bmp, 0, top, bmp.width, bottom - top)
        runCatching { bmp.recycle() }
        val detachCrop = token.onCancel { runCatching { crop.recycle() } }
        if (!prefs.hasVision()) {
            runCatching { crop.recycle() }
            detachCrop()
            ocrBusy = false
            overlay?.showError("请配置支持图片输入的视觉接口与密钥")
            return
        }
        submit(token) {
            val result = try {
                val encoded = VisionClient.encodeJpeg(crop)
                VisionClient(prefs).extractDialog(encoded)
            } catch (_: Exception) { "" }
            finally { detachCrop(); runCatching { crop.recycle() } }
            main.post {
                if (!session.isCurrent(token)) return@post
                if (result.isBlank()) {
                    ocrBusy = false
                    overlay?.showError("视觉模型未识别出聊天文字，请检查模型或改用本地 OCR")
                    return@post
                }
                val messages = result.lineSequence().mapNotNull { line ->
                    val clean = line.trim().trimStart('-', '•', ' ')
                    when {
                        clean.startsWith("我：") -> Msg("me", clean.removePrefix("我：").trim())
                        clean.startsWith("对方：") -> Msg("other", clean.removePrefix("对方：").trim())
                        else -> null
                    }
                }.filter { it.text.isNotBlank() }.take(60).toList()
                finishOcrSnapshot(ChatSnapshot(title, messages,
                    note = "视觉模型识图；原文和双方身份必须核对，截图已发送至所选服务"), pkg, manual, token)
            }
        }
    }

    /** One OCR pass per bubble rectangle; each rect becomes exactly one message. */
    private fun ocrByRects(bmp: Bitmap, rects: List<BubbleRect>, title: String?, pkg: String, token: WorkToken) {
        val sx = ocr.scaleX; val sy = ocr.scaleY
        // Screen -> bitmap: drop the window origin first. A window shot does not
        // start at (0,0) in split screen or when it excludes the status bar.
        val ox = ocr.originX; val oy = ocr.originY
        val out = arrayOfNulls<Msg>(rects.size)
        var remaining = rects.size
        rects.forEachIndexed { i, br ->
            val region = Rect(
                ((br.rect.left - ox) * sx).toInt(), ((br.rect.top - oy) * sy).toInt(),
                ((br.rect.right - ox) * sx).toInt(), ((br.rect.bottom - oy) * sy).toInt())
            ocr.recognize(bmp, region) { lines ->
                val text = cleanBubbleText(lines.joinToString(" ") { it.text })
                if (text.isNotEmpty()) out[i] = Msg(br.side, text)
                remaining--
                if (remaining == 0) {
                    runCatching { bmp.recycle() }
                    finishOcrSnapshot(ChatSnapshot(title, out.filterNotNull()), pkg, manual = false, token = token)
                }
            }
        }
    }

    /**
     * The message area, grouped into pseudo-bubbles by line spacing.
     *
     * The crop comes from the adapter's reported viewport (first message to the
     * input box) via [screenToBitmapRegion]; an unreadable edge stays uncropped.
     * The conversation title is not in that region, so it is read separately from
     * the title strip, which WeChat draws itself and never exposes to the tree.
     */
    private fun ocrWholeScreen(bmp: Bitmap, snapshot: ChatSnapshot?, pkg: String, manual: Boolean, token: WorkToken) {
        ocrTitle(bmp, snapshot?.title, pkg) { title ->
            val region = screenToBitmapRegion(snapshot, bmp)
            ocr.recognize(bmp, region) { lines ->
                runCatching { bmp.recycle() }
                val msgs = groupOcrLines(lines)
                finishOcrSnapshot(ChatSnapshot(title, msgs, note = OCR_NOTE), pkg, manual, token)
            }
        }
    }

    /**
     * Reads the conversation name from the title strip.
     *
     * The node-tree title and the calibrated OCR strip are compared. One source
     * may fill a missing side, but conflicting names resolve to null so the user
     * confirms instead of silently carrying either source into a binding.
     */
    private fun ocrTitle(bmp: Bitmap, treeTitle: String?, pkg: String, done: (String?) -> Unit) {
        val tree = treeTitle?.takeIf { it.isNotBlank() }
        // The title area is whatever the user selected for THIS app during
        // calibration (WeChat and QQ differ). With no saved region we do not
        // guess at a band: an invented crop could clip the name or read a message
        // instead, which is exactly what went wrong before. Reading nothing is
        // the honest outcome.
        val region = TitleRegions.decode(prefs.titleRegions)[pkg]
        val px = region?.pixelsFor(bmp.width, bmp.height)
        if (px == null) { done(tree); return }
        val band = Rect(px[0], px[1], px[2], px[3])
        ocr.recognize(bmp, band) { lines ->
            val picked = ChatTitle.pick(lines.map { it.text to it.bounds.top })
            val resolved = ConversationTitleSources.resolve(tree, picked)
            Log.i(TAG, "ocr title region lines=${lines.size} tree=${tree != null} " +
                "ocr=${picked != null} resolved=${resolved != null} conflict=${tree != null && picked != null && resolved == null}")
            done(resolved)
        }
    }

    /**
     * OCR lines → "bubbles": a gap larger than 1.2x the previous line's height
     * starts a new one. Side is unknowable from a flat screen read, so every
     * group is filed as the other person (and [OCR_NOTE] says so on the panel).
     */
    private fun groupOcrLines(lines: List<OcrLine>): List<Msg> {
        val usable = lines
            .filter { it.text.isNotBlank() && !PURE_TIME.matches(it.text.trim()) }
            .sortedBy { it.bounds.top }
        val out = ArrayList<Msg>()
        val buf = StringBuilder()
        var prev: OcrLine? = null
        for (l in usable) {
            val p = prev
            if (p != null) {
                val gap = l.bounds.top - p.bounds.bottom
                val lineHeight = maxOf(p.bounds.bottom - p.bounds.top, 1)
                if (gap > lineHeight * 1.2f) {
                    if (buf.isNotEmpty()) { out.add(Msg("unknown", placeholder(buf.toString()))); buf.setLength(0) }
                }
            }
            if (buf.isNotEmpty()) buf.append(' ')
            buf.append(l.text.trim())
            prev = l
        }
        if (buf.isNotEmpty()) out.add(Msg("unknown", placeholder(buf.toString())))
        return out
    }

    /**
     * A red packet or transfer card is not dialogue, so it is kept as a named
     * placeholder rather than as the card's own wording — the model is told
     * something happened without reading it as something the person typed.
     */
    private fun placeholder(text: String): String = NonTextBubble.placeholderFor(text) ?: text

    /** Strip the read receipt and the timestamp Feishu glues onto a bubble. */
    private fun cleanBubbleText(raw: String): String {
        var t = raw.trim()
        var changed = true
        while (changed && t.isNotEmpty()) {
            changed = false
            for (tail in arrayOf("已读", "未读")) {
                if (t.endsWith(tail)) { t = t.removeSuffix(tail).trim(); changed = true }
            }
            TAIL_TIME.find(t)?.let { t = t.substring(0, it.range.first).trim(); changed = true }
        }
        return t
    }

    /** Shared tail of both OCR paths: dedupe, then analyze or park the bubble. */
    private fun finishOcrSnapshot(snapshot: ChatSnapshot, pkg: String, manual: Boolean, token: WorkToken) {
        if (!session.isCurrent(token) || currentChatRoot(pkg)?.pkg != pkg) return
        ocrBusy = false
        // Counts only — OCR'd chat text never goes to logcat.
        Log.i(TAG, "ocr[$pkg] msgs=${snapshot.messages.size} manual=$manual")
        if (snapshot.messages.isEmpty()) {
            if (manual) overlay?.showError("这一屏没认出文字")
            return
        }
        if (!prefs.isAllowed(snapshot.title)) { overlay?.hide(); return }

        if (pkg.isNotEmpty() && pkg != activePkg) { activePkg = pkg; lastSignature = "" }
        currentSnapshot = snapshot
        val sig = snapshot.signature()
        // Manual taps always re-run; the automatic path dedupes like the tree path.
        if (!manual && sig == lastSignature) {
            if (overlay?.isShowing() != true) overlay?.showIdle(snapshot.title ?: manualWindowTitle)
            return
        }
        // Same rule as the tree path: past this point the conversation is either
        // new or being force-refreshed, so drop whatever was shown before.
        overlay?.resetForNewConversation()
        updateBindingSummary(snapshot, pkg)
        lastSignature = sig

        if (shouldReviewOcr(manual, prefs.ocrAutoAnalyze, snapshot.latestFrom)) reviewSnapshot(snapshot, pkg)
        else overlay?.showIdle(snapshot.title ?: manualWindowTitle)
    }

    /** Both tree extraction and OCR require a reviewed transcript before model calls. */
    private fun reviewSnapshot(snapshot: ChatSnapshot, pkg: String) {
        if (snapshot.isGroup) { overlay?.showError("暂不支持群聊"); return }
        if (boundContact(snapshot.title, pkg) == null) {
            // Bind once; the retry re-reads the live snapshot so it can never
            // re-enter with a stale, already-cleared conversation.
            showBinding(afterSave = {
                currentSnapshot?.let { if (session.current.isActive()) reviewSnapshot(it, pkg) }
            })
            return
        }
        if (!snapshotIsCurrent(snapshot, pkg)) {
            val liveTitle = currentChatRoot(pkg)?.pkg
            Log.w(TAG, "identity check failed pkg=$pkg livePkg=$liveTitle " +
                "snapTitleLen=${snapshot.title?.length ?: -1} " +
                "manualLen=${manualWindowTitle?.length ?: -1} " +
                "bound=${boundContact(snapshot.title, pkg) != null}")
            overlay?.showError("无法确认当前聊天身份，请重新截屏并绑定对象"); return
        }
        updateBindingSummary(snapshot, pkg)
        val token = session.beginReview() ?: return
        overlay?.showReview(snapshot, onConfirm = { confirmed ->
            if (!session.isCurrent(token) || !session.reviewPending) return@showReview
            overlay?.showLoading { cancelReplyAnalysis() }
            completeReviewConfirmation(confirmed, pkg, token)
        }, onCancel = {
            if (session.isCurrent(token)) {
                cancelWork()
                currentSnapshot = snapshot
                activePkg = pkg
                overlay?.showIdle(snapshot.title ?: manualWindowTitle)
            }
        })
        if (overlay?.isShowing() != true) cancelWork()
    }

    /**
     * Dropping focus from the editable review overlay updates
     * rootInActiveWindow asynchronously. Wait for the original chat window
     * before validating it and starting analysis.
     */
    private fun completeReviewConfirmation(
        confirmed: ChatSnapshot,
        pkg: String,
        token: WorkToken,
        attempt: Int = 0
    ) {
        if (!session.isCurrent(token) || !session.reviewPending) return
        val livePkg = currentChatRoot(pkg)?.pkg
        when (reviewConfirmationState(livePkg, packageName, pkg)) {
            ReviewConfirmationState.WAIT_FOR_CHAT_WINDOW -> {
                if (attempt < REVIEW_FOCUS_RETRIES) {
                    main.postDelayed({
                        completeReviewConfirmation(confirmed, pkg, token, attempt + 1)
                    }, REVIEW_FOCUS_RETRY_MS)
                } else {
                    cancelWork()
                    overlay?.showError("无法重新确认聊天窗口，请关闭核对页后重试")
                }
            }
            ReviewConfirmationState.CHAT_CHANGED -> {
                cancelWork()
                overlay?.showError("聊天应用已切换，请重新识别后再分析")
            }
            ReviewConfirmationState.CHAT_CURRENT -> {
                if (!snapshotIsCurrent(currentSnapshot ?: confirmed, pkg)) {
                    cancelWork(); overlay?.showError("会话身份已变化，请重新绑定或识别"); return
                }
                if (!session.confirmReview(token)) return
                overlay?.finishReview()
                currentSnapshot = confirmed
                lastReviewedSnapshot = confirmed
                overlay?.setSnapshot(confirmed)
                pendingSnapshot = confirmed
                main.removeCallbacks(debounce)
                if (!prefs.contextEnabled) {
                    updateBindingSummary(confirmed, pkg)
                    runAnalysis(token, requireForeground = true)
                    return
                }
                // Persist before checking model credentials or starting any paid
                // request, but do not hold the main thread while JSON history loads.
                if (!session.beginAnalysis(token)) return
                reviewCommitPending = true
                submit(token) {
                    val saved = try {
                        KbStore.get(this).rememberReviewed(confirmed.title, pkg, confirmed.messages)
                    } catch (_: CancellationException) {
                        return@submit
                    } catch (_: Exception) {
                        false
                    }
                    main.post {
                        reviewCommitPending = false
                        if (!session.finishAnalysis(token)) return@post
                        if (!saved) {
                            overlay?.showError("历史保存失败，本轮未调用模型，请重试"); return@post
                        }
                        updateBindingSummary(confirmed, pkg)
                        runAnalysis(token, requireForeground = true)
                    }
                }
            }
        }
    }

    /** Fill only a verified, still-current chat input box (never sends). */
    private fun fillInput(text: String, snapshot: ChatSnapshot, pkg: String) {
        Log.i(TAG, "fill start pkg=$pkg titleLen=${snapshot.title?.length ?: -1} " +
            "messages=${snapshot.messages.size}")
        // The fill is owned by the result card the user just tapped, not by the
        // capture round that produced the result. A focus change or an automatic
        // re-capture must not interrupt the write; the identity and draft checks
        // below still refuse to write into a changed or already-used composer.
        val token = WorkToken { fillLifecycle.isActive() }
        synchronized(fillTokenLock) { fillToken = token }
        submit(fillLifecycle, token) {
            waitForChatWindow(pkg, token)

            fun readEmptyEditor(): VerifiedComposer? {
                val verified = verifiedInput(snapshot, pkg) ?: return null
                val editor = verified.editor
                Log.i(TAG, "fill composer id=${editor.viewIdResourceName.orEmpty()} " +
                    "class=${editor.className?.toString().orEmpty()} draftLen=${verified.draft.length} " +
                    "showingHint=${runCatching { editor.isShowingHintText }.getOrDefault(false)}")
                return verified
            }

            // The fill button collapses the panel and releases window focus.
            // The chat tree can briefly lose its title or composer during that
            // transition; settle before the first strict verification.
            var initial: VerifiedComposer? = null
            repeat(FILL_INITIAL_RETRIES) { attempt ->
                token.checkActive()
                initial = readEmptyEditor()
                if (initial != null || attempt == FILL_INITIAL_RETRIES - 1) return@repeat
                Thread.sleep(FILL_INITIAL_RETRY_MS)
            }
            // Existing drafts belong to the user. A hint exposed as text by
            // accessibility is not a draft and is handled by composerDraftText().
            val lastVerified: VerifiedComposer = initial ?: run {
                copyToClipboard(text)
                main.post { if (token.isActive()) overlay?.toast("会话或输入框未确认，或已有草稿；已复制，请手动粘贴") }
                return@submit
            }
            var freshAfterFocus = focusAndRecheck(lastVerified, snapshot, pkg, ::readEmptyEditor)
            // A focus transition can invalidate the freshly read node before the
            // tree rebuilds. Retry with the same strict identity/empty check rather
            // than writing to a stale node or copying the candidate to a draft.
            repeat(FILL_FOCUS_RETRIES - 1) {
                if (freshAfterFocus != null || !token.isActive()) return@repeat
                // Focus/IME transition transiently hides the editor in some
                // accessibility trees. Give the chat window a short settle
                // window on every retry, and ask the app to return focus only
                // after the tree exposes the chat again.
                Thread.sleep(FILL_FOCUS_RETRY_MS)
                token.checkActive()
                repeat(FILL_VERIFY_RETRIES) inner@ { verifyAttempt ->
                    if (freshAfterFocus != null || !token.isActive()) return@inner
                    freshAfterFocus = focusAndRecheck(lastVerified, snapshot, pkg, ::readEmptyEditor)
                    if (freshAfterFocus == null && verifyAttempt < FILL_VERIFY_RETRIES - 1) {
                        Thread.sleep(FILL_VERIFY_RETRY_MS)
                    }
                }
            }
            if (!token.isActive()) return@submit
            val verifiedAfterFocus: VerifiedComposer = freshAfterFocus ?: run {
                copyToClipboard(text)
                main.post { if (token.isActive()) overlay?.toast("会话或输入框未确认，或已有草稿；已复制，请手动粘贴") }
                return@submit
            }

            token.checkActive()
            val firstSet = setTextRaw(verifiedAfterFocus.editor, text)
            Log.i(TAG, "fill setText first=$firstSet")
            var after = waitForComposerText(text, snapshot, pkg, token)

            // Some editors require focus before receiving ACTION_SET_TEXT. Retry
            // once, but only while a fresh read still proves the composer empty.
            if (after != text && after.isNullOrEmpty()) {
                val retryBase = readEmptyEditor()
                if (retryBase != null) {
                    val retryEditor = focusAndRecheck(
                        retryBase, snapshot, pkg, ::readEmptyEditor)
                    if (retryEditor != null) {
                        val retried = setTextRaw(retryEditor.editor, text)
                        Log.i(TAG, "fill setText retry=$retried")
                        after = waitForComposerText(text, snapshot, pkg, token)
                    }
                }
            }

            // Do not use ACTION_PASTE as a fallback. It depends on the IME/editor's
            // current selection and action mode; on WeChat/OEM trees that turned a
            // protected draft or a whole-composer selection into mixed text, and
            // the system overlay toolbar then intercepted BACK. If SET_TEXT did
            // not produce exactly the candidate, copy for the user and stop.
            if (after != text) {
                Log.i(TAG, "fill paste fallback skipped: exact set-text readback required")
            }

            val ok = readbackIsExactCandidate(after, text)
            Log.i(TAG, "fill: verified=$ok readback=${after?.length ?: -1}")
            main.post {
                if (!token.isActive()) return@post
                if (ok) overlay?.toast("已填入，确认后自己发送")
                else {
                    copyToClipboard(text)
                    overlay?.toast("无法确认是否填入；请检查输入框，勿重复粘贴")
                }
            }
        }
    }

    /**
     * Focus the verified composer, then accept only a fresh empty read as proof
     * that the draft can be written. The input node is intentionally re-read:
     * focus can detach the previous node from the accessibility tree.
     */
    private fun focusAndRecheck(
        editor: VerifiedComposer,
        snapshot: ChatSnapshot,
        pkg: String,
        readEmptyEditor: () -> VerifiedComposer?
    ): VerifiedComposer? {
        // ACTION_CLICK on this composer can select its entire existing content
        // into an action mode. The next paste/selection replacement can then
        // append the candidate to the user draft, and the overlay host's system
        // share/split action mode explains a BACK returning to the launcher.
        // Focus is enough to request the IME; only an explicit text action writes.
        editor.editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        Thread.sleep(120)
        val fresh = readEmptyEditor()
        if (fresh == null) {
            Log.i(TAG, "fill focus recheck failed pkg=$pkg titleLen=${snapshot.title?.length ?: -1} " +
                "attemptWindow=${FILL_FOCUS_RETRY_MS * FILL_FOCUS_RETRIES}ms")
        }
        return fresh
    }

    private fun waitForComposerText(
        expected: String,
        snapshot: ChatSnapshot,
        pkg: String,
        token: WorkToken
    ): String? {
        var last: String? = null
        repeat(8) { attempt ->
            token.checkActive()
            val draft = readComposerDraft(snapshot, pkg)
            if (draft == expected) return draft
            last = draft
            if (attempt < 7) Thread.sleep(80)
        }
        return last
    }

    /** Blocks (on the worker) until the chat app is the active window, or times out. */
    private fun waitForChatWindow(pkg: String, token: WorkToken) {
        repeat(30) { attempt ->
            token.checkActive()
            if (currentChatRoot(pkg)?.pkg == pkg) {
                // Let the window settle so the input box is attached.
                Thread.sleep(80)
                return
            }
            if (attempt < 29) Thread.sleep(50)
        }
    }

    /**
     * The screenshot region holding the messages, in bitmap coordinates.
     *
     * The adapter reports screen-space edges (first bubble, input box). A window
     * screenshot is scaled and offset from the screen, so both are converted with
     * the same scale/origin used when mapping OCR boxes back. Unknown edges stay
     * uncropped: guessing with a percentage of the image is what previously cut
     * real messages off on tall screens.
     */
    private fun screenToBitmapRegion(snapshot: ChatSnapshot?, bmp: Bitmap): Rect {
        val sx = if (ocr.scaleX > 0f) ocr.scaleX else 1f
        val sy = if (ocr.scaleY > 0f) ocr.scaleY else 1f
        val topScreen = snapshot?.viewportTop
        val bottomScreen = snapshot?.viewportBottom
        val region = CaptureRegionCalculator.compute(
            imageHeight = bmp.height,
            firstBubbleTop = topScreen?.let { ((it - ocr.originY) * sy).toInt() },
            composerTop = bottomScreen?.let { ((it - ocr.originY) * sy).toInt() })
        return Rect(0, region.top.coerceIn(0, bmp.height - 1),
            bmp.width, region.bottom.coerceIn(region.top + 1, bmp.height))
    }

    private fun setTextRaw(edit: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Never choose a search box or an editable field in another app. */
    /**
     * The chat input box, but only when the SAME conversation is still on screen.
     *
     * Identity is decided by the conversation key, not by an exact message
     * signature: tapping 填入 collapses the panel and may coincide with a new
     * message or a scroll, which legitimately changes the visible messages. An
     * exact signature match therefore failed constantly and the draft was never
     * written. The key (app + readable title, or the confirmed name for an
     * unreadable window) is what actually proves we are in the right chat.
     */
    private data class VerifiedComposer(
        val editor: AccessibilityNodeInfo,
        val draft: String
    )

    private fun verifiedChatRoot(snapshot: ChatSnapshot, pkg: String): AccessibilityNodeInfo? {
        val root = currentChatRoot(pkg)?.root
        if (root == null) {
            Log.i(TAG, "fill verify step=ROOT pkg=$pkg")
            return null
        }
        val fresh = adapters[pkg]?.extract(root, resources)
        if (fresh == null) {
            Log.i(TAG, "fill verify step=EXTRACT pkg=$pkg")
            return null
        }
        if (!chatIdentityMatchesForWrite(snapshot, fresh)) {
            Log.i(TAG, "fill verify step=IDENTITY pkg=$pkg expectedTitleLen=${
                snapshot.title?.length ?: -1} liveTitleLen=${fresh.title?.length ?: -1} " +
                "expectedMsgs=${snapshot.messages.size} liveMsgs=${fresh.messages.size}")
            return null
        }
        return root
    }

    /** Only an empty composer may be written. A user draft is never overwritten. */
    private fun verifiedInput(snapshot: ChatSnapshot, pkg: String): VerifiedComposer? {
        val root = verifiedChatRoot(snapshot, pkg) ?: return null
        val editor = findEditable(root)
        if (editor == null) {
            Log.i(TAG, "fill verify step=EDITOR pkg=$pkg")
            return null
        }
        val draft = composerDraftText(
            editor.text?.toString(),
            runCatching { editor.isShowingHintText }.getOrDefault(false))
        if (draft.isNotEmpty()) {
            Log.i(TAG, "fill verify step=DRAFT pkg=$pkg draftLen=${draft.length}")
            return null
        }
        return VerifiedComposer(editor, draft)
    }

    /**
     * Backread uses the same conversation/editor checks, but intentionally does
     * not require an empty draft: after ACTION_SET_TEXT the expected text must
     * be present. Any different draft is reported as a failure and is never
     * treated as permission to write again.
     */
    private fun readComposerDraft(snapshot: ChatSnapshot, pkg: String): String? {
        val root = verifiedChatRoot(snapshot, pkg) ?: return null
        val editor = findEditable(root) ?: run {
            Log.i(TAG, "fill readback step=EDITOR pkg=$pkg")
            return null
        }
        return composeDraftReadback(
            editor.text?.toString(),
            runCatching { editor.isShowingHintText }.getOrDefault(false))
    }

    /**
     * The message input box, chosen as the lowest plausible editor on screen.
     *
     * A node counts when the platform marks it editable, or when it looks like a
     * chat composer: an EditText / known WeChat input id that is visible,
     * clickable or focusable, and sits in the lower part of the screen. The
     * structural fallback matters because WeChat's composer is a self-drawn
     * EditText whose `isEditable` is not always reported truthfully.
     */
    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var guard = 0
        var best: AccessibilityNodeInfo? = null
        var bestBottom = -1
        val bounds = Rect()
        val minY = resources.displayMetrics.heightPixels * 0.35f
        while (stack.isNotEmpty() && guard < 5000) {
            guard++
            val node = stack.removeLast()
            node.getBoundsInScreen(bounds)
            val isComposer = ComposerShape.isComposer(
                className = node.className?.toString(),
                viewId = node.viewIdResourceName,
                enabled = node.isEnabled,
                visible = node.isVisibleToUser,
                clickable = node.isClickable,
                focusable = node.isFocusable,
                editable = node.isEditable,
                screenHeight = resources.displayMetrics.heightPixels,
                centerY = bounds.centerY())
            if (isComposer) {
                if (bounds.width() >= 80 && bounds.height() >= 24 &&
                    bounds.centerY() >= minY && bounds.bottom > bestBottom) {
                    best = node
                    bestBottom = bounds.bottom
                }
            }
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        }
        return best
    }


    private fun copyToClipboard(text: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("jev_reply", text))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        cancelWork()
        overlay?.reposition()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        serviceDestroyed = true
        cancelFill()
        detachPrefs?.invoke()
        detachPrefs = null
        session.destroy()
        cancelWork()
        // Tear the overlay down and cut its callback so a stale button tap can
        // never call back into this dead instance.
        overlay?.onManualAnalyze = null
        overlay?.onSaveContact = null
        overlay?.onOcrCapture = null
        overlay?.onProjectionCapture = null
        overlay?.onImportScreenshot = null
        overlay?.onShowHistory = null
        overlay?.onOverlayCoach = null
        overlay?.onOverlayCoachCancel = null
        overlay?.onConsult = null
        overlay?.onPanelClosed = null
        cancelOverlayCoach()
        overlay?.onCalibrateTitleRegion = null
        overlay?.onHidden = null
        overlay?.hide()
        overlay = null
        worker.shutdownNow()
    }

    companion object {
        private const val TAG = "JEVASSIST"
        private const val WECHAT_PACKAGE = "com.tencent.mm"
        private const val QQ_PACKAGE = "com.tencent.mobileqq"
        private const val THROTTLE_WAIT_MS = 1100L
        private const val ACCESSIBILITY_SCAN_DEBOUNCE_MS = 160L
        private const val FOREIGN_HOLD_MS = 1_500L
        private const val FOREIGN_FOCUS_RECHECK_MS = 650L
        private const val FIRST_VISIBILITY_WARN_MS = 2_500L
        private const val BACKFILL_FOCUS_RETRIES = 30
        private const val NODE_SCROLL_SETTLE_MS = 60L
        private const val BINDING_FOCUS_RETRIES = 20
        private const val BINDING_FOCUS_RETRY_MS = 50L
        private const val TITLE_CAPTURE_RETRIES = 15
        private const val TITLE_CAPTURE_RETRY_MS = 60L
        private const val TITLE_ACTIVITY_LAUNCH_RETRIES = 8
        private const val TITLE_ACTIVITY_LAUNCH_RETRY_MS = 80L
        private const val REVIEW_FOCUS_RETRIES = 20
        private const val REVIEW_FOCUS_RETRY_MS = 50L
        private const val FILL_INITIAL_RETRIES = 4
        private const val FILL_INITIAL_RETRY_MS = 120L
        private const val FILL_FOCUS_RETRIES = 6
        private const val FILL_FOCUS_RETRY_MS = 120L
        private const val FILL_VERIFY_RETRIES = 3
        private const val FILL_VERIFY_RETRY_MS = 60L

        /** Said on the panel whenever a snapshot came from flat-screen OCR. */
        private const val OCR_NOTE = "OCR 未分边，把全部消息当作对方所说"

        private val PURE_TIME = Regex("""\d{1,2}[:：]\d{2}""")
        private val TAIL_TIME = Regex("""\d{1,2}[:：]\d{2}$""")

        /** Transient placeholder titles apps show while a chat page is still
         *  connecting/loading — see [isTransientTitle]. Matched as a substring,
         *  case-insensitive, after trimming a trailing ellipsis. */
        private val TRANSIENT_TITLE_WORDS = listOf(
            "连接中", "正在连接", "未连接", "Connecting",
            "加载中", "Loading", "同步中", "Syncing"
        )
    }
}
