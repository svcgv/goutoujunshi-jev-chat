package com.jev.probe.overlay

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import com.jev.probe.core.kb.Contact
import com.jev.probe.core.Analysis
import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.ReviewedTranscript
import com.jev.probe.core.GoutouGuidance
import com.jev.probe.core.Prefs
import com.jev.probe.core.RankedReply
import com.jev.probe.core.Msg
import com.jev.probe.core.MessageEditing
import com.jev.probe.core.SpeakerReview
import com.jev.probe.capture.BackfillResult
import com.jev.probe.capture.BackfillState
import com.jev.probe.capture.MessageCompleteness
import com.jev.probe.coach.CoachResponse
import com.jev.probe.coach.CoachTask
import com.jev.probe.SettingsActivity
import com.jev.probe.KlineActivity
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * One explicit open/end turn owns its result rendering. Cancellation is sticky:
 * neither a late success nor a late failure may repaint the cancelled turn.
 */
internal data class OverlayCoachRunState(
    val runId: Any? = null,
    val cancelled: Boolean = false
) {
    fun begin(id: Any): OverlayCoachRunState =
        OverlayCoachRunState(runId = id, cancelled = false)

    fun cancel(): OverlayCoachRunState =
        OverlayCoachRunState(runId = runId, cancelled = true)

    /** A result is displayable only for this exact still-active run. */
    fun accepts(id: Any?, active: Boolean): Boolean =
        id != null && runId === id && !cancelled && active
}

data class OverlayCoachTurn(
    val goal: String,
    val includeReviewedChat: Boolean,
    val includeStoredContext: Boolean
)

internal enum class BindingSelectionKind { NEW, EXISTING }

internal data class BindingPickerOption(
    val id: String,
    val name: String
) {
    /** IDs stay visible because two contacts may deliberately share a name. */
    val label: String get() = "$name · ID $id"
}

internal data class BindingPickerState(
    val options: List<BindingPickerOption> = emptyList(),
    val selectedId: String? = null,
    val expanded: Boolean = false
) {
    val selectedOption: BindingPickerOption?
        get() = options.firstOrNull { it.id == selectedId }

    val selectionKind: BindingSelectionKind
        get() = if (selectedOption == null) BindingSelectionKind.NEW
        else BindingSelectionKind.EXISTING

    fun toggleExpanded(): BindingPickerState = copy(expanded = !expanded)

    fun select(id: String): BindingPickerState = copy(
        selectedId = options.firstOrNull { it.id == id }?.id,
        expanded = false
    )

    fun selectNew(): BindingPickerState = copy(selectedId = null, expanded = false)

    /** A configuration change may rebuild views, but it may not change identity. */
    fun afterConfigurationChange(): BindingPickerState = copy(expanded = false)

    companion object {
        fun create(contacts: List<Contact>, selectedId: String?): BindingPickerState {
            val options = contacts.map { contact ->
                BindingPickerOption(
                    id = contact.id,
                    name = contact.name.trim().ifBlank { "未命名对象" }
                )
            }
            return BindingPickerState(
                options = options,
                selectedId = options.firstOrNull { it.id == selectedId }?.id
            )
        }
    }
}

internal data class BindingDraft(
    val sessionTitle: String,
    val picker: BindingPickerState,
    val typedName: String,
    val identityConfirmed: Boolean
) {
    fun validationError(): String? = when {
        !identityConfirmed -> "请勾选确认这是同一对象的一对一会话"
        picker.selectedOption == null && typedName.isBlank() -> "请填写对象称呼"
        else -> null
    }

    fun savedContactId(): String? = picker.selectedOption?.id

    fun savedName(): String = typedName.trim().ifBlank {
        picker.selectedOption?.name.orEmpty()
    }.ifBlank { sessionTitle.trim() }
}

/**
 * A user-initiated hide lasts for the current foreground chat. Background
 * content events may not recreate the bubble, while leaving the chat clears the
 * latch so another conversation can still expose the assistant.
 */
internal data class OverlaySessionVisibility(
    val userHidden: Boolean = false
) {
    val allowsNewWindows: Boolean get() = !userHidden

    fun hideForSession(): OverlaySessionVisibility = copy(userHidden = true)

    fun foregroundAllowedChanged(
        wasAllowed: Boolean,
        allowed: Boolean
    ): OverlaySessionVisibility =
        if (wasAllowed && !allowed) OverlaySessionVisibility() else this
}

/**
 * Floating overlay: a small draggable bubble that expands into a translucent
 * panel showing Jev's read of the chat plus 3 ranked candidate replies. All
 * actions are copy / fill — never send.
 *
 * Design goals: let the chat show through (adjustable opacity), keep the signal
 * scannable (danger badge + intent headline + reply cards), and stay out of the
 * way (freely draggable bubble that stays where dropped and remembers its position).
 */
class OverlayController(private val ctx: Context) {

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = Prefs(ctx)
    /** Bubble window: a tiny 52dp view. Dragging it re-lays out nothing else. */
    private var root: FrameLayout? = null
    private var bubble: TextView? = null
    private var dangerDot: View? = null
    private var lp: WindowManager.LayoutParams? = null

    /** Panel window: separate, so the bubble drag never touches its layout. */
    private var panelRoot: FrameLayout? = null
    private var panel: LinearLayout? = null
    private var contentBox: LinearLayout? = null
    private var panelLp: WindowManager.LayoutParams? = null
    /** Header back control, shown only while a sub-page is open. */
    private var backButton: TextView? = null
    /** Title the current page belongs to, so a sub-page can return to the chat. */
    private var lastTitle: String? = null
    /** Scrolling content host, so a page can scroll to a specific row. */
    private var contentScroll: ScrollView? = null
    private var windowState = OverlayWindowState()
    private var sessionVisibility = OverlaySessionVisibility()
    private val expanded: Boolean get() = windowState.expanded
    private val panelPolicy = OverlayPanelPolicy()
    private val panelPlacement = Runnable {
        if (!expanded) return@Runnable
        val bubbleParams = lp ?: return@Runnable
        val params = panelLp ?: return@Runnable
        placePanel(bubbleParams, params)
    }
    private var foregroundAllowed = false

    var onManualAnalyze: (() -> Unit)? = null
    var onDetails: (() -> Unit)? = null
    var onExplain: ((String) -> Unit)? = null
    var onRewrite: (() -> Unit)? = null
    /** OPEN/END stay in this panel; REPLY keeps its direct reviewed-capture flow. */
    var onOverlayCoach: ((CoachTask, OverlayCoachTurn) -> Unit)? = null
    var onOverlayCoachCancel: (() -> Unit)? = null
    /** The full-screen continuous-consultation entry is intentionally separate. */
    var onConsult: (() -> Unit)? = null

    /** Bubble menu → file the open conversation as a knowledge-base contact. */
    var onSaveContact: (() -> Unit)? = null

    /** Bubble menu → one manual screenshot + OCR of whatever app is open. */
    var onProjectionCapture: (() -> Unit)? = null
    /** Bubble menu → automatic history backfill (scroll toward older messages). */
    var onBackfill: (() -> Unit)? = null
    var onBackfillStop: (() -> Unit)? = null
    /** Bubble tap; return true to consume the tap (e.g. stop a running backfill). */
    var onBubbleTap: (() -> Boolean)? = null
    var onImportScreenshot: (() -> Unit)? = null
    var onShowHistory: (() -> Unit)? = null

    /** Bubble menu → calibrate the conversation-title region for the current app. */
    var onCalibrateTitleRegion: (() -> Unit)? = null
    private var bindingSummary = "未绑定对象 · 不加载历史"

    fun setBindingSummary(value: String) { bindingSummary = value }

    var onOcrCapture: (() -> Unit)? = null

    /** How much knowledge context the last analysis actually used. */
    private var ctxNotes = 0
    private var ctxHistory = 0

    /** A caveat about how the current snapshot was captured (OCR mode). */
    private var noteText: String? = null
    private var evidenceSnapshot: ChatSnapshot? = null

    /**
     * Whether the bubble is actually on screen. root != null is not enough: the
     * window object survives a foreign app, while the user needs a visible
     * surface before the service may treat the chat as restored.
     */
    fun isShowing(): Boolean = root != null && OverlayVisibility.bubbleVisible(
        hiddenForShot = windowState.hiddenForShot,
        foregroundAllowed = foregroundAllowed
    )

    private var lastJudgment: Analysis? = null
    private var lastFill: ((String) -> Unit)? = null
    private var lastCoachReviewedChat = true
    private var lastCoachStoredContext = true

    /** Set when [showReplies] was handed a draftAndRank failure, so the panel
     *  can say so instead of silently showing "（未生成候选回复）". */
    private var replyError: String? = null
    private var reviewCancel: (() -> Unit)? = null
    var onHidden: (() -> Unit)? = null
    /** Explicit X/fold owns cancellation of any in-flight panel-owned work. */
    var onPanelClosed: (() -> Unit)? = null

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).roundToInt()

    private fun canOverlay(): Boolean = Settings.canDrawOverlays(ctx)

    private val screenW get() = ctx.resources.displayMetrics.widthPixels
    private val screenH get() = ctx.resources.displayMetrics.heightPixels

    /** Panel background: white with the user's opacity so the chat shows through. */
    private fun panelBg(): Int {
        val a = (prefs.overlayOpacity / 100f * 255).roundToInt().coerceIn(150, 255)
        return Color.argb(a, 255, 255, 255)
    }

    private fun card(radius: Int, color: Int, stroke: Boolean = false) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
        if (stroke) setStroke(dp(1), Color.parseColor("#22000000"))
    }

    // ---------------------------------------------------------------- window

    private fun ensureRoot() {
        if (!sessionVisibility.allowsNewWindows) return
        if (root != null) return
        if (!canOverlay()) { android.util.Log.w("JEVASSIST", "overlay: canDrawOverlays=false"); return }
        // Exact 52dp window: dragging it moves a view with no children to lay out.
        val size = dp(BUBBLE_DP)
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            OverlayWindowFlags.BASE_PANEL_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val position = BubblePosition.clamp(prefs.bubbleX.takeIf { it >= 0 } ?: dp(8),
                prefs.bubbleY.takeIf { it >= 0 } ?: dp(150), screenW, screenH, size, dp(8))
            x = position.first; y = position.second
        }
        lp = params

        val r = FrameLayout(ctx)
        r.addView(buildBubble(params))
        root = r
        try { wm.addView(r, params) } catch (e: Exception) {
            android.util.Log.e("JEVASSIST", "overlay addView failed: ${e.message}"); root = null
        }
    }

    /** The panel lives in its own window so expanding never resizes the bubble. */
    private fun ensurePanel() {
        if (!sessionVisibility.allowsNewWindows) return
        if (panelRoot != null) return
        if (!canOverlay()) return
        val params = WindowManager.LayoutParams(
            dp(PANEL_WIDTH_DP),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            OverlayWindowFlags.BASE_PANEL_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        panelLp = params
        val p = buildPanel()
        val r = PanelFrameLayout(ctx) { handlePanelBack() }
        r.addView(p)
        // The window is created up-front (so content can be built into it) but
        // stays invisible until the user taps the bubble. Switching chats must
        // never pop the panel open on its own.
        r.visibility = View.GONE
        panelRoot = r
        try { wm.addView(r, params) } catch (e: Exception) {
            android.util.Log.e("JEVASSIST", "panel addView failed: ${e.message}"); panelRoot = null
        }
    }

    private fun buildBubble(params: WindowManager.LayoutParams): View {
        val wrap = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(BUBBLE_DP), dp(BUBBLE_DP))
        }
        val b = TextView(ctx).apply {
            text = "军师"
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(235, 43, 82, 69))
            }
            layoutParams = FrameLayout.LayoutParams(dp(BUBBLE_DP), dp(BUBBLE_DP))
        }
        val dot = View(ctx).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT) }
            layoutParams = FrameLayout.LayoutParams(dp(12), dp(12)).apply {
                gravity = Gravity.TOP or Gravity.END
            }
        }
        wrap.addView(b)
        wrap.addView(dot)
        attachBubbleTouch(wrap, params)
        bubble = b; dangerDot = dot
        return wrap
    }

    private fun buildPanel(): LinearLayout {
        val p = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = card(18, panelBg(), stroke = true)
            elevation = dp(8).toFloat()
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = FrameLayout.LayoutParams(dp(PANEL_WIDTH_DP), FrameLayout.LayoutParams.WRAP_CONTENT)
        }
        // Header
        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        // Top-left way out of a sub-page (history / details), kept out of the way
        // the rest of the time. It sits in the header rather than at the bottom
        // of the page so it is reachable without scrolling a long history.
        header.addView(TextView(ctx).apply {
            text = "‹ 返回"
            setTextColor(Color.parseColor("#2B5245"))
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(2), dp(10), dp(2))
            visibility = View.GONE
            isClickable = true
            backButton = this
        })
        header.addView(TextView(ctx).apply {
            text = "狗头军师"; setTextColor(Color.parseColor("#24382d")); textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(iconBtn("⚙", "打开设置") { openSettings() })
        header.addView(iconBtn("✕", "关闭悬浮窗") { collapsePanel() })
        p.addView(header)

        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            // Cap the height so the panel stays in the upper area and does not
            // cover the WeChat input box / keyboard. Scroll inside if taller.
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (screenH * 0.40f).roundToInt()).apply { topMargin = dp(6) }
        }
        val content = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        p.addView(scroll)
        contentBox = content
        contentScroll = scroll
        panel = p
        return p
    }

    private fun iconBtn(glyph: String, description: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = glyph
        contentDescription = description
        setTextColor(Color.parseColor("#4B5563"))
        textSize = 18f
        gravity = Gravity.CENTER
        minWidth = dp(44)
        minHeight = dp(44)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** BACK first follows an in-panel back control, otherwise folds the panel. */
    private fun handlePanelBack() {
        val back = backButton
        if (back?.visibility == View.VISIBLE && back.performClick()) return
        collapsePanel()
    }

    // --------------------------------------------------------------- gestures

    private fun attachBubbleTouch(v: View, params: WindowManager.LayoutParams) {
        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f
        var moved = false; var longFired = false
        val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
        val longPress = Runnable {
            if (!moved) { longFired = true; showBubbleMenu() }
        }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y; touchX = e.rawX; touchY = e.rawY
                    moved = false; longFired = false
                    v.postDelayed(longPress, LONG_PRESS_MS); true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - touchX; val dy = e.rawY - touchY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                        v.removeCallbacks(longPress)
                        // The panel is a separate window; drop it while dragging.
                        if (expanded) collapsePanel()
                    }
                    if (moved) {
                        val pos = BubblePosition.clamp(
                            (startX + dx).toInt(), (startY + dy).toInt(),
                            screenW, screenH, dp(BUBBLE_DP), dp(8))
                        params.x = pos.first; params.y = pos.second
                        // One layout call per move event; the window holds a single
                        // childless-size view, so this stays cheap and follows the finger.
                        root?.let { runCatching { wm.updateViewLayout(it, params) } }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPress)
                    if (moved) saveBubblePosition(params)
                    else if (!longFired && onBubbleTap?.invoke() != true) toggleFromUser()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPress)
                    if (moved) saveBubblePosition(params)
                    true
                }
                else -> false
            }
        }
    }

    private fun saveBubblePosition(params: WindowManager.LayoutParams) {
        prefs.bubbleX = params.x; prefs.bubbleY = params.y
    }

    fun reposition() {
        val params = lp ?: return
        if (expanded) collapsePanel()
        val pos = BubblePosition.clamp(prefs.bubbleX, prefs.bubbleY, screenW, screenH, dp(BUBBLE_DP), dp(8))
        params.x = pos.first; params.y = pos.second
        saveBubblePosition(params)
        root?.let { runCatching { wm.updateViewLayout(it, params) } }
    }

    private fun showBubbleMenu() {
        ensureRoot(); ensurePanel()
        val cancel = reviewCancel
        reviewCancel = null
        cancel?.invoke()
        releaseFocus()
        setContent(listOf(hint(bindingSummary),
            actionGroup(listOf(
                "截屏识别一次" to { onOcrCapture?.invoke() },
                "绑定对象 / 记忆设置" to { onSaveContact?.invoke() },
                "自动补录会话历史" to { onBackfill?.invoke() },
                "导入聊天截图" to { onImportScreenshot?.invoke() },
                "查看对象历史" to { onShowHistory?.invoke() },
                "设置标题识别区域" to { onCalibrateTitleRegion?.invoke() },
                "打开设置" to { openSettings() },
                "隐藏助手（本次）" to { hideForSession() }))))
        if (!expanded) toggleFromUser()
    }

    private fun openSettings() {
        runCatching {
            ctx.startActivity(Intent(ctx, SettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        if (expanded) collapsePanel()
    }

    /** A tap on the bubble is the one action that may reverse a prior close. */
    private fun toggleFromUser() {
        val tap = windowState.acceptBubbleTap(
            nowMillis = SystemClock.uptimeMillis(),
            debounceMillis = BUBBLE_TAP_DEBOUNCE_MS
        )
        windowState = tap.state
        if (tap.ignored) return
        if (tap.close) {
            collapsePanel()
        } else {
            panelPolicy.onPanelOpened()
            expandPanel()
        }
    }

    /**
     * Refresh a hidden panel without reopening it after the user closed it.
     * All asynchronous analysis, OCR and backfill results come through here.
     */
    /**
     * Results started by an explicit panel action may display their own page.
     * Passive chat/content refreshes must call [revealIfOpened] instead.
     */
    private fun revealIfAllowed() {
        if (foregroundAllowed && !expanded && panelPolicy.backgroundMayOpen()) expandPanel()
    }

    /** Update an already-open panel; never turn a collapsed panel into a popup. */
    private fun revealIfOpened() {
        if (foregroundAllowed && expanded) applyOverlayVisibility()
    }

    /**
     * Show the panel window next to the bubble. The bubble keeps its position:
     * expanding must never drag the user's bubble somewhere else.
     */
    private fun expandPanel() {
        if (!foregroundAllowed) return
        val bubbleParams = lp ?: return
        ensurePanel()
        val params = panelLp ?: return
        windowState = windowState.expanded(true)
        applyPanelWindowFlags()
        applyOverlayVisibility()
        placePanel(bubbleParams, params)
        panelPolicy.onPanelOpened()
        bubble?.alpha = 1f
        panelRoot?.post { if (expanded) panelRoot?.requestFocus() }
        // The first placement uses the estimated height; once the panel has
        // measured itself, re-place it so a short panel still fits fully.
        schedulePanelPlacement()
    }

    private fun schedulePanelPlacement() {
        val root = panelRoot ?: return
        root.removeCallbacks(panelPlacement)
        root.post(panelPlacement)
    }

    private fun placePanel(bubbleParams: WindowManager.LayoutParams,
                           params: WindowManager.LayoutParams) {
        val measured = panelRoot?.height?.takeIf { it > 0 }
            ?: (screenH * 0.40f).roundToInt()
        val pos = PanelPlacement.place(bubbleParams.x, bubbleParams.y, dp(BUBBLE_DP),
            dp(PANEL_WIDTH_DP), measured, screenW, screenH, dp(8))
        params.x = pos.first; params.y = pos.second
        panelRoot?.let { runCatching { wm.updateViewLayout(it, params) } }
    }

    /**
     * The panel keeps window focus while open so BACK reaches its root. The
     * NOT_TOUCH_MODAL window flag still lets touches outside the panel reach the
     * chat. This separate flag only tracks whether an editor requested the IME.
     */
    private fun setPanelFocusable(focusable: Boolean) {
        windowState = windowState.focusable(focusable)
        applyPanelWindowFlags()
        if (focusable) {
            panelRoot?.post { if (expanded) panelRoot?.requestFocus() }
        } else {
            panelRoot?.findFocus()?.clearFocus()
            runCatching {
                (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(panelRoot?.windowToken, 0)
            }
            panelRoot?.post { if (expanded) panelRoot?.requestFocus() }
        }
    }

    private fun applyPanelWindowFlags() {
        val root = panelRoot ?: return
        val params = panelLp ?: return
        params.flags = OverlayWindowFlags.panel(
            focusable = windowState.expanded && !windowState.hiddenForShot,
            touchPassthrough = windowState.touchPassthrough
        )
        runCatching { wm.updateViewLayout(root, params) }
    }

    private fun applyOverlayVisibility() {
        val bubbleVisible = OverlayVisibility.bubbleVisible(
            hiddenForShot = windowState.hiddenForShot,
            foregroundAllowed = foregroundAllowed
        )
        val panelVisible = OverlayVisibility.panelVisible(
            expanded = windowState.expanded,
            hiddenForShot = windowState.hiddenForShot,
            foregroundAllowed = foregroundAllowed
        )
        root?.visibility = if (bubbleVisible) View.VISIBLE else View.INVISIBLE
        // The panel root only creates the window. Its child carries the measured
        // content height, so it must be shown as well or WRAP_CONTENT resolves to 0.
        panel?.visibility = if (panelVisible) View.VISIBLE else View.GONE
        panelRoot?.visibility = when {
            panelVisible -> View.VISIBLE
            windowState.hiddenForShot -> View.INVISIBLE
            else -> View.GONE
        }
    }

    /**
     * The service tracks the stable chat app. Only WeChat and QQ may expose any
     * overlay surface. A transient IME/system window never calls this with false.
     */
    fun setForegroundAllowed(allowed: Boolean) {
        val wasAllowed = foregroundAllowed
        sessionVisibility = sessionVisibility.foregroundAllowedChanged(wasAllowed, allowed)
        if (foregroundAllowed == allowed) return
        // Leaving a chat removes any panel state; returning may restore only the
        // bubble, never the old menu/content that was visible before the switch.
        if (!allowed) collapsePanel()
        foregroundAllowed = allowed
        applyOverlayVisibility()
    }

    /**
     * Hide the panel without deciding anything.
     *
     * This used to invoke [reviewCancel], so merely tapping the bubble to fold
     * the panel cancelled the pending review — and the backfill review's cancel
     * path tears the tracked conversation down, leaving the next open claiming
     * the chat was unbound. Hiding a panel is not a decision; explicit cancel
     * buttons and conversation switches own that.
     */
    /** Explicit cancellation owns dismissal; a later callback cannot reopen it. */
    private fun cancelAndClose(onCancel: () -> Unit) {
        finishReview()
        releaseFocus()
        collapsePanel()
        onCancel()
    }

    private fun collapsePanel() {
        panelPolicy.onPanelClosed()
        windowState = windowState.collapse()
        setPanelFocusable(false)
        applyOverlayVisibility()
        onPanelClosed?.invoke()
    }

    // ------------------------------------------------------------ public API

    /** Force the quick-action menu after leaving a panel-owned coach page. */
    fun showCoachMenu(title: String?, resetContext: Boolean = true) {
        if (resetContext) resetForNewConversation()
        lastTitle = title?.takeIf { it.isNotBlank() }
        ensureRoot(); ensurePanel(); bubble?.alpha = 0.55f
        setContent(listOf(
            hint(title?.let { "当前窗口：$it" } ?: "请进入聊天窗口"), hint(bindingSummary),
            bigButton("分析当前对话") { onManualAnalyze?.invoke() },
            actionGroup(listOf(
                "帮我回复" to { onManualAnalyze?.invoke() },
                "发起聊天" to { showCoachPrompt(CoachTask.OPEN) },
                "暂时离开会话" to { showCoachPrompt(CoachTask.END) },
                "问军师（连续咨询）" to { onConsult?.invoke() },
                "绑定对象 / 记忆设置" to { onSaveContact?.invoke() },
                "自动补录会话历史" to { onBackfill?.invoke() },
                "导入聊天截图" to { onImportScreenshot?.invoke() },
                "查看对象历史" to { onShowHistory?.invoke() },
                "设置标题识别区域" to { onCalibrateTitleRegion?.invoke() }))))
        revealIfAllowed()
    }

    /**
     * Restore the floating bubble after leaving and re-entering WeChat/QQ.
     * Unlike [showIdle], never opens or re-renders the panel: only an explicit
     * bubble/menu tap may do that. Content is refreshed on the next open.
     */
    fun showBubbleOnly() {
        ensureRoot(); ensurePanel(); bubble?.alpha = 0.55f
        // Returning to chat must not restore a panel left expanded by an older
        // conversation or an earlier menu. Only an explicit tap may open it.
        panelPolicy.onPanelClosed()
        windowState = windowState.collapse()
        setPanelFocusable(false)
        applyOverlayVisibility()
    }

    fun showIdle(title: String?) {
        lastTitle = title?.takeIf { it.isNotBlank() }
        ensureRoot(); ensurePanel(); bubble?.alpha = 0.55f
        // Either there is genuinely nothing to show yet, or the panel is empty
        // for some other reason (root got rebuilt after hide(), leaving
        // contentBox with zero children while lastJudgment still points at a
        // stale conversation) — either way an empty panel must never stay
        // literally blank.
        if (lastJudgment == null || contentBox?.childCount == 0) {
            setContent(listOf(
                hint(title?.let { "当前窗口：$it" } ?: "请进入聊天窗口"), hint(bindingSummary),
                bigButton("分析当前对话") { onManualAnalyze?.invoke() },
                actionGroup(listOf(
                    "帮我回复" to { onManualAnalyze?.invoke() },
                    "发起聊天" to { showCoachPrompt(CoachTask.OPEN) },
                    "暂时离开会话" to { showCoachPrompt(CoachTask.END) },
                    "问军师（连续咨询）" to { onConsult?.invoke() },
                    "绑定对象 / 记忆设置" to { onSaveContact?.invoke() },
                    "自动补录会话历史" to { onBackfill?.invoke() },
                    "导入聊天截图" to { onImportScreenshot?.invoke() },
                    "查看对象历史" to { onShowHistory?.invoke() },
                    "设置标题识别区域" to { onCalibrateTitleRegion?.invoke() }))))
        }
        revealIfOpened()
    }

    /**
     * OPEN and END prompt and render in this panel. REPLY starts the original
     * capture/review flow directly, while CONSULT keeps its standalone entry.
     */
    internal fun showCoachPrompt(
        task: CoachTask,
        initialGoal: String? = null,
        includeReviewedChat: Boolean? = null,
        includeStoredContext: Boolean? = null
    ) {
        if (!overlayCoachTask(task)) return
        ensureRoot(); ensurePanel(); bubble?.alpha = 1f
        val cancel: () -> Unit = {
            onOverlayCoachCancel?.invoke()
            showCoachMenu(lastTitle, resetContext = false)
        }
        reviewCancel = cancel
        val goal = EditText(ctx).apply {
            setText(initialGoal?.takeIf { it.isNotBlank() } ?: defaultOverlayCoachGoal(task))
            setTextColor(Color.parseColor("#24382d"))
            textSize = 14f
            minLines = 3
            maxLines = 7
            gravity = Gravity.TOP
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = card(10, Color.WHITE, stroke = true)
        }
        val reviewedMessages = evidenceSnapshot?.messages?.size ?: 0
        val sourceHint = if (reviewedMessages > 0) {
            "当前会话有 $reviewedMessages 条已经人工核对的消息，可以选择是否带入本轮。"
        } else {
            "当前没有已核对的会话原文；仍可按目标生成，或使用已绑定对象的已保存历史。"
        }
        val reviewedChat = CheckBox(ctx).apply {
            text = "带入当前已核对聊天（$reviewedMessages 条）"
            setTextColor(Color.parseColor("#24382d"))
            isChecked = reviewedMessages > 0 && (includeReviewedChat ?: true)
            visibility = if (reviewedMessages > 0) View.VISIBLE else View.GONE
        }
        val storedContext = CheckBox(ctx).apply {
            text = "使用已绑定对象与本机已核对历史（若已绑定）"
            setTextColor(Color.parseColor("#24382d"))
            isChecked = includeStoredContext ?: true
        }
        setContent(listOf(
            line(overlayCoachLabel(task), "#24382d", 17f, true),
            hint(lastTitle?.let { "当前会话：$it" } ?: "当前会话身份待确认"),
            hint(bindingSummary),
            hint(sourceHint),
            hint("确认要发送给模型的目标。原文、关系称呼和是否发送仍由你决定。"),
            goal,
            line("上下文选择", "#2B5245", 13f, true),
            reviewedChat,
            storedContext,
            bigButton("开始生成") {
                val request = goal.text.toString().trim()
                if (request.isBlank()) {
                    toast("请先写下这一轮想完成什么")
                } else {
                    val submit = onOverlayCoach
                    if (submit == null) {
                        toast("悬浮助手尚未连接，请重试")
                    } else {
                        val selectedReviewed = reviewedChat.isChecked && reviewedMessages > 0
                        val selectedStored = storedContext.isChecked
                        lastCoachReviewedChat = selectedReviewed
                        lastCoachStoredContext = selectedStored
                        releaseFocus()
                        showCoachLoading(task)
                        submit(task, OverlayCoachTurn(
                            goal = request,
                            includeReviewedChat = selectedReviewed,
                            includeStoredContext = selectedStored
                        ))
                    }
                }
            },
            actionGroup(listOf("取消本轮" to { cancelAndClose(cancel) }))))
        showBackControl { cancelAndClose(cancel) }
        revealIfAllowed()
        panelRoot?.post {
            schedulePanelPlacement()
            if (expanded) {
                setPanelFocusable(true)
                goal.requestFocus()
                goal.postDelayed({
                    runCatching {
                        (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                            ?.showSoftInput(goal, InputMethodManager.SHOW_IMPLICIT)
                    }
                }, 80)
            }
        }
    }

    internal fun showCoachLoading(task: CoachTask) {
        if (!overlayCoachTask(task)) return
        ensureRoot(); ensurePanel(); bubble?.alpha = 1f
        val cancel: () -> Unit = {
            // Invalidate the service run first, then replace loading content with
            // an explicit cancelled state. A late response can no longer paint.
            onOverlayCoachCancel?.invoke()
            showCoachCancelled(task)
        }
        reviewCancel = cancel
        setContent(listOf(
            line(overlayCoachLabel(task), "#24382d", 17f, true),
            hint(lastTitle?.let { "当前会话：$it" } ?: "正在结合本轮目标和可用档案"),
            hint("军师正在区分事实、推测、边界与下一步，并生成可复制的话术…"),
            hint("只生成草稿，不会自动发送。"),
            actionGroup(listOf("取消本轮" to { cancel() }))))
        showBackControl { cancel() }
        revealIfAllowed()
        panelRoot?.post { schedulePanelPlacement(); if (expanded) setPanelFocusable(false) }
    }

    /** Explicit notice replaces the loading screen; it never auto-opens a menu. */
    private fun showCoachCancelled(task: CoachTask) {
        reviewCancel = null
        setContent(listOf(
            line(overlayCoachLabel(task), "#24382d", 17f, true),
            line("本轮已取消", "#2B5245", 16f, true),
            hint("不会显示迟到的生成结果。需要时可重新开始。"),
            bigButton("返回菜单") { showCoachMenu(lastTitle, resetContext = false) }))
        revealIfOpened()
    }

    internal fun showCoachResponse(
        task: CoachTask,
        goal: String,
        response: CoachResponse,
        onFill: ((String) -> Unit)?
    ) {
        if (!overlayCoachTask(task)) return
        ensureRoot(); ensurePanel(); bubble?.alpha = 1f
        finishReview()
        val views = ArrayList<View>()
        views.add(line(overlayCoachLabel(task), "#24382d", 17f, true))
        views.add(hint(lastTitle?.let { "当前会话：$it" } ?: "本轮按输入目标生成"))
        views.add(hint(bindingSummary))
        if (response.error != null) {
            views.add(line("未能完成：${response.error}", "#DC2626", 14f, true))
        }
        response.candidates.forEachIndexed { index, candidate ->
            views.add(coachCandidateCard(index, candidate.text, candidate.reason, candidate.tradeoff, onFill))
        }
        if (response.consultation.isNotBlank()) {
            views.add(divider())
            views.add(line("军师建议", "#2B5245", 14f, true))
            views.add(line(response.consultation, "#374151", 13f))
        }
        if (response.candidates.isEmpty() && response.error == null) {
            views.add(hint("这轮不建议硬发消息。先处理眼前事实、安全或情绪，比凑一句更重要。"))
        }
        val followUps = listOf(
            "发送时机" to response.timing,
            "积极回应后" to response.positive,
            "含糊回应后" to response.ambiguous,
            "不回应时" to response.noReply,
            "拒绝或不适后" to response.rejection,
            "候选排序" to response.rankingNotice.orEmpty(),
            "记忆" to response.memoryNotice.orEmpty())
            .filter { it.second.isNotBlank() }
        if (followUps.isNotEmpty()) {
            views.add(divider())
            views.add(line("接下来", "#2B5245", 14f, true))
            followUps.forEach { views.add(hint("${it.first} · ${it.second}")) }
        }
        views.add(hint(if (onFill == null) {
            "当前没有可核验的聊天输入框，只能复制。"
        } else {
            "只复制或填入草稿；发送键始终由你操作。"
        }))
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += "修改要求" to {
            showCoachPrompt(task, goal, lastCoachReviewedChat, lastCoachStoredContext)
        }
        if (response.error != null) actions += "打开设置" to { openSettings() }
        actions += "返回菜单" to { showCoachMenu(lastTitle, resetContext = false) }
        views.add(actionGroup(actions))
        setContent(views)
        showBackControl { showCoachMenu(lastTitle, resetContext = false) }
        revealIfAllowed()
        panelRoot?.post { schedulePanelPlacement(); if (expanded) setPanelFocusable(false) }
    }

    internal fun showCoachFailure(task: CoachTask, goal: String, message: String) {
        showCoachResponse(task, goal, CoachResponse("", error = message), onFill = null)
    }

    private fun coachCandidateCard(
        index: Int,
        text: String,
        reason: String,
        tradeoff: String,
        onFill: ((String) -> Unit)?
    ): View {
        val primary = index == 0
        val cardView = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = card(12, if (primary) Color.parseColor("#EAF4EF") else Color.parseColor("#F3F4F2"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        cardView.addView(line(if (primary) "首选话术（可复制）" else "备选 ${index + 1}",
            "#2B5245", 12f, true))
        cardView.addView(line(text, "#111827", 14f))
        if (reason.isNotBlank()) cardView.addView(hint("为什么 · $reason"))
        if (tradeoff.isNotBlank()) cardView.addView(hint("代价 · $tradeoff"))
        val actions = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(pill(if (primary) "复制首选" else "复制", false) { copy(text) })
        if (onFill != null) {
            actions.addView(pill("填入草稿", true) {
                collapsePanel()
                onFill(text)
            })
        }
        cardView.addView(actions)
        return cardView
    }

    fun showBinding(title: String, contacts: List<Contact>, selectedId: String?, remember: Boolean,
                    onSave: (String?, String, Boolean) -> Unit, onUnbind: () -> Unit,
                    onClear: () -> Unit, onCancel: () -> Unit) {
        if (!title.isNullOrBlank()) lastTitle = title
        ensureRoot(); ensurePanel()
        var pickerState = BindingPickerState.create(contacts, selectedId)
        val pickerControl = TextView(ctx).apply {
            setTextColor(Color.parseColor("#24382d"))
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = card(10, Color.parseColor("#F3F4F2"), stroke = true)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            isClickable = true
        }
        val pickerRows = BindingPickerRows(ctx, contentScroll).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val name = EditText(ctx).apply { hint = "新对象称呼／无法识别时的本轮会话称呼"; setText(title) }
        val consent = CheckBox(ctx).apply { text = "保存核对后的消息并在分析时使用历史（本机存储）"; isChecked = remember }
        val identity = CheckBox(ctx).apply { text = "确认这是同一对象的一对一会话；同名会话请先在聊天软件设唯一备注" }
        // Changing the selected identity or its displayed name invalidates the
        // previous confirmation. Memory consent deliberately remains unchanged.
        name.doAfterTextChanged { if (identity.isChecked) identity.isChecked = false }
        reviewCancel = onCancel

        fun pickerChoiceRow(label: String, selected: Boolean, onClick: () -> Unit): TextView =
            TextView(ctx).apply {
                text = (if (selected) "✓ " else "") + label
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(Color.parseColor("#24382d"))
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = card(
                    9,
                    if (selected) Color.parseColor("#EAF4EF") else Color.WHITE,
                    stroke = true
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(5) }
                isClickable = true
                contentDescription = if (selected) "已选择，$label" else label
                setOnClickListener { onClick() }
            }

        fun renderPicker() {
            val selected = pickerState.selectedOption
            pickerControl.text = when {
                pickerState.expanded -> "收起已有对象列表"
                selected != null -> "选择已有对象 · ${selected.label}"
                contacts.isEmpty() -> "选择已有对象 · 暂无已有对象，当前新建"
                else -> "选择已有对象 · 当前新建对象"
            }
            pickerControl.contentDescription = pickerControl.text
            pickerControl.setOnClickListener {
                pickerState = pickerState.toggleExpanded()
                renderPicker()
            }

            pickerRows.removeAllViews()
            pickerRows.addView(pickerChoiceRow(
                label = "新建对象",
                selected = pickerState.selectionKind == BindingSelectionKind.NEW
            ) {
                pickerState = pickerState.selectNew()
                name.setText(title)
                renderPicker()
            })
            if (contacts.isEmpty()) {
                pickerRows.addView(hint("暂无已有对象。请在下方填写称呼后新建。"))
            } else {
                pickerState.options.forEach { option ->
                    pickerRows.addView(pickerChoiceRow(
                        label = option.label,
                        selected = option.id == pickerState.selectedId
                    ) {
                        pickerState = pickerState.select(option.id)
                        name.setText(if (title.isBlank()) option.name else title)
                        renderPicker()
                    })
                }
            }
            // Rows participate in the panel's existing outer ScrollView. A
            // nested scroller loses vertical drag ownership to that parent and
            // makes later contacts unreachable with long contact books.
            pickerRows.visibility = if (pickerState.expanded) View.VISIBLE else View.GONE
        }

        /** The binding page itself, so the sub-pages below have somewhere to return to. */
        fun renderBinding() {
            renderPicker()
            setContent(listOf(line("绑定：$title", "#24382d", 16f, true),
                pickerControl, pickerRows, name, consent, identity,
                hint("仅采集已核对的可见消息；不读取完整微信记录。跨应用只有手动选同一对象才共享档案。"),
                bigButton("确认绑定") {
                    val draft = BindingDraft(
                        sessionTitle = title,
                        picker = pickerState,
                        typedName = name.text.toString(),
                        identityConfirmed = identity.isChecked
                    )
                    val error = draft.validationError()
                    if (error != null) {
                        toast(error)
                        return@bigButton
                    }
                    finishReview(); releaseFocus()
                    onSave(draft.savedContactId(), draft.savedName(), consent.isChecked)
                },
                actionGroup(listOf(
                    "解除当前绑定" to { finishReview(); releaseFocus(); onUnbind() },
                    "清空此对象历史（需确认）" to {
                        setContent(listOf(hint("删除此对象已保存的聊天历史，不能恢复；绑定与档案保留。"),
                            bigButton("确认清空") { finishReview(); releaseFocus(); onClear() },
                            actionGroup(listOf("取消" to { renderBinding() }))))
                        // Back from the confirmation returns to the binding page.
                        showBackControl { renderBinding() }
                    },
                    "取消" to {
                        pickerState = pickerState.afterConfigurationChange()
                        cancelAndClose(onCancel)
                    }))))
            showBackControl { cancelAndClose(onCancel) }
        }

        renderBinding()
        revealIfAllowed()
        setPanelFocusable(true)
    }

    private fun releaseFocus() {
        setPanelFocusable(false)
    }

    /** OCR text is editable because both wording and speaker attribution can be wrong. */
    fun showReview(snapshot: ChatSnapshot, onConfirm: (ChatSnapshot) -> Unit,
                   onCancel: () -> Unit) {
        if (!snapshot.title.isNullOrBlank()) lastTitle = snapshot.title
        ensureRoot(); ensurePanel()
        reviewCancel = onCancel
        val editor = EditText(ctx).apply {
            setText(snapshot.messages.joinToString("\n") {
                (when (it.side) { "me" -> "我："; "other" -> "对方："; else -> "待确认：" }) + it.text
            })
            setTextColor(Color.parseColor("#24382d"))
            textSize = 14f
            minLines = 7
            maxLines = 12
            gravity = Gravity.TOP
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = card(10, Color.WHITE, stroke = true)
        }
        val speakerConfirmed = CheckBox(ctx).apply {
            text = "我已逐条核对并锁定：每行“我／对方”都是本轮说话人，程序不会按左右或昵称自动翻转"
            setTextColor(Color.parseColor("#24382d"))
        }
        val confirm = bigButton("确认原文并分析") {
            val messages = runCatching { ReviewedTranscript.parse(editor.text.toString()) }.getOrNull()
            if (messages == null) {
                toast("每行请以“我：”或“对方：”开头，并核对内容")
            } else if (!speakerConfirmed.isChecked) {
                toast("请先勾选确认并锁定说话人映射")
            } else {
                // Keep cancellation while focus is returning to the chat window.
                releaseFocus()
                onConfirm(SpeakerReview.lock(snapshot, messages, confirmedByUser = true))
            }
        }
        setContent(listOf(line("核对本轮对话", "#24382d", 16f, true),
            hint(bindingSummary),
            hint("只支持一对一聊天。请核对每行的我／对方和正文，确认后按记忆设置保存，再调用模型。"),
            editor, speakerConfirmed, confirm))
        // A way out that does not depend on finding the ✕.
        showBackControl { cancelAndClose(onCancel) }
        revealIfAllowed()
        // Re-place with the real measured height, then take focus for the editor.
        panelRoot?.post {
            schedulePanelPlacement()
            if (expanded) setPanelFocusable(true)
        }
    }

    // ------------------------------------------------------------ backfill

    /** Confirm the run before any scrolling happens. */
    fun showBackfillPrompt(title: String?, defaultTarget: Int,
                           onStart: (Int) -> Unit, onCancel: () -> Unit) {
        if (!title.isNullOrBlank()) lastTitle = title
        ensureRoot(); ensurePanel()
        reviewCancel = onCancel
        val count = EditText(ctx).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(defaultTarget.coerceIn(10, 100).toString())
            textSize = 15f
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = card(10, Color.WHITE, stroke = true)
        }
        setContent(listOf(
            line("自动补录会话历史", "#24382d", 16f, true),
            hint(title?.let { "当前会话：$it" } ?: "当前会话身份待确认"),
            hint("将从会话底部开始，自动向上翻页读取最近的消息，默认 50 条（10–100）。" +
                "只读取屏幕上的文字，不发送、不上传截图，结束后由你核对原文。"),
            hint("补录条数（10–100）"),
            count,
            bigButton("开始补录") {
                val n = count.text.toString().trim().toIntOrNull()?.coerceIn(10, 100) ?: defaultTarget
                releaseFocus()
                onStart(n)
            },
            actionGroup(listOf("取消" to { cancelAndClose(onCancel) }))))
        showBackControl { cancelAndClose(onCancel) }
        revealIfAllowed()
        panelRoot?.post { schedulePanelPlacement(); if (expanded) setPanelFocusable(true) }
    }

    /** Live progress while the run scrolls the chat. */
    internal fun showBackfillProgress() {
        ensureRoot(); ensurePanel(); bubble?.alpha = 1f
        setContent(listOf(
            line("自动补录中…", "#24382d", 16f, true),
            hint("正在回到会话底部并向上读取；请勿手动滑动聊天窗口。点一下悬浮球可停止。")))
        revealIfAllowed()
        setPanelFocusable(false)
    }

    internal fun updateBackfillProgress(state: BackfillState) {
        if (panelRoot == null) return
        setContent(listOf(
            line("自动补录中…", "#24382d", 16f, true),
            hint(state.progressText().ifBlank { "准备中…" }),
            hint("请勿手动滑动聊天窗口；点一下悬浮球可停止。")))
    }

    /**
     * Per-message review. Each message keeps its own editor, so a long bubble
     * with internal newlines round-trips intact. Split / merge-with-next / delete
     * let the user repair OCR and stitching mistakes before anything is saved.
     */
    internal fun showMessageReview(title: String?, result: BackfillResult,
                          onConfirm: (List<Msg>) -> Unit, onCancel: () -> Unit) {
        if (!title.isNullOrBlank()) lastTitle = title
        ensureRoot(); ensurePanel()
        reviewCancel = onCancel
        val container = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val model = ArrayList(result.messages.map {
            ReviewItem(it.side, it.text, it.completeness)
        })
        val rows = ArrayList<Row>()
        val usedOcr = result.messages.any { it.side == "unknown" }

        // Shown in the page (not as a fleeting toast) when the transcript is not
        // ready to analyse yet. The confirm button sits at the very bottom of a
        // long list, so a toast there was easy to miss entirely.
        val warning = TextView(ctx).apply {
            setTextColor(Color.parseColor("#B45309"))
            textSize = 12f
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = card(8, Color.parseColor("#FEF3C7"))
            visibility = View.GONE
        }


        /** Push every editor's current text back into the model. */
        fun capture() {
            rows.forEach { it.item.text = it.editor.text.toString() }
        }

        /** Rebuild the list after a structural edit. */
        fun render() {
            container.removeAllViews()
            rows.clear()
            model.forEachIndexed { index, item ->
                val header = TextView(ctx).apply {
                    textSize = 12f
                    setPadding(0, dp(8), 0, dp(2))
                    setTextColor(Color.parseColor("#2B5245"))
                    setTypeface(typeface, Typeface.BOLD)
                    text = reviewHeader(index, item.side, item.completeness)
                    setOnClickListener {
                        item.side = nextSide(item.side)
                        text = reviewHeader(index, item.side, item.completeness)
                        // The user is fixing exactly what the warning asked for.
                        if (model.none { it.side == "unknown" }) warning.visibility = View.GONE
                    }
                }
                val editor = EditText(ctx).apply {
                    setText(item.text)
                    setTextColor(Color.parseColor("#24382d"))
                    textSize = 13f
                    gravity = Gravity.TOP
                    maxLines = 8
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = card(8, Color.WHITE, stroke = true)
                }
                // The panel stays non-focusable so the WeChat list behind it
                // keeps scrolling for cross-checking. Only a tap on a message
                // body pulls window focus (and the IME) to that editor.
                editor.setOnTouchListener { v, e ->
                    if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                        setPanelFocusable(true)
                        v.post {
                            v.requestFocus()
                            (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                                ?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }
                    false
                }
                val actions = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                actions.addView(smallAction("拆分") {
                    capture()
                    val split = MessageEditing.split(item.text, editor.selectionStart)
                    if (split == null) {
                        toast("把光标放在正文中间再拆分")
                    } else {
                        model[index] = item.copy(text = split.first)
                        model.add(index + 1, item.copy(text = split.second))
                        render()
                    }
                })
                actions.addView(smallAction("合并下一条") {
                    if (index + 1 >= model.size) {
                        toast("后面没有可合并的消息")
                    } else {
                        capture()
                        val next = model[index + 1]
                        model[index] = item.copy(text = MessageEditing.merge(item.text, next.text))
                        model.removeAt(index + 1)
                        render()
                    }
                })
                actions.addView(smallAction("删除") {
                    capture()
                    model.removeAt(index)
                    render()
                })
                rows.add(Row(item, editor, header))
                container.addView(header)
                container.addView(editor)
                container.addView(actions)
            }
        }

        fun collect(): List<Msg> = model.mapNotNull { item ->
            val t = item.text.trim()
            if (t.isEmpty()) null else Msg(item.side, t)
        }

        render()

        val confirm = bigButton("确认原文并分析") {
            capture()
            val msgs = collect()
            val pending = msgs.count { it.side == "unknown" }
            runCatching {
                com.jev.probe.CrashLogger.diag(ctx, "review confirm tapped msgs=${msgs.size} unknown=$pending")
            }
            when {
                msgs.isEmpty() -> toast("至少保留一条消息")
                pending > 0 -> {
                    val first = model.indexOfFirst { it.side == "unknown" }.coerceAtLeast(0)
                    warning.text = "还有 $pending 条身份未确认（从第 ${first + 1} 条开始）。" +
                        "点每行标题切换「我／对方」，全部确认后这里才能开始分析。"
                    warning.visibility = View.VISIBLE
                    // Take the user to the first row that still needs a decision.
                    rows.getOrNull(first)?.header?.let { target ->
                        contentScroll?.post { contentScroll?.smoothScrollTo(0, target.top) }
                    }
                }
                else -> { releaseFocus(); onConfirm(msgs) }
            }
        }
        setContent(listOf(
            TextView(ctx).apply {
                text = "核对本轮对话"
                setTextColor(Color.parseColor("#24382d"))
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(2), 0, dp(2))
                setOnClickListener {
                    // Hand focus back so the chat list is scrollable again.
                    releaseFocus()
                    toast("已退出编辑，可滑动微信对照原文")
                }
            },
            hint(title?.let { "当前会话：$it" } ?: "当前会话身份待确认"),
            hint(result.summary()),
            hint("核对时可直接滑动微信对照原文；点某条正文才开始编辑，点标题「核对本轮对话」退出编辑。"),
            hint("点击每条标题切换 我／对方；正文下方可拆分、与下一条合并或删除。"),
            warning,
            if (usedOcr)
                hint("本次包含本地 OCR 结果：说话人无法自动判断，带「待确认」的每一条都必须手动指定我／对方。")
            else hint(""),
            container,
            confirm,
            actionGroup(listOf("放弃本轮" to { cancelAndClose(onCancel) }))))
        showBackControl { cancelAndClose(onCancel) }
        revealIfAllowed()
        // The window can receive BACK, while FLAG_NOT_TOUCH_MODAL keeps swipes
        // outside the review page available to the chat app underneath.
        panelRoot?.post { schedulePanelPlacement(); if (expanded) setPanelFocusable(false) }
    }

    private data class ReviewItem(
        var side: String,
        var text: String,
        val completeness: MessageCompleteness
    )

    private class Row(val item: ReviewItem, val editor: EditText, val header: TextView)

    /** Small inline button used by the split / merge / delete strip. */
    private fun smallAction(label: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#2B5245"))
        setPadding(dp(10), dp(4), dp(10), dp(4))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(6); topMargin = dp(2) }
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun nextSide(side: String): String = when (side) {
        "unknown" -> "other"
        "other" -> "me"
        else -> "unknown"
    }

    private fun sideWord(side: String): String = when (side) {
        "me" -> "我"
        "other" -> "对方"
        else -> "待确认"
    }

    private fun reviewHeader(index: Int, side: String, completeness: MessageCompleteness): String {
        val flag = when (completeness) {
            MessageCompleteness.COMPLETE -> ""
            MessageCompleteness.STITCHED -> "  [跨屏已拼接]"
            MessageCompleteness.PARTIAL -> "  [可能缺失]"
            MessageCompleteness.CONFLICT -> "  [存在冲突]"
            MessageCompleteness.UNKNOWN -> "  [非文本]"
        }
        return "${index + 1}. ${sideWord(side)}$flag"
    }

    /**
     * Drop whatever judgment/candidates/note belonged to the previous
     * conversation. Call this before showing anything for a different chat
     * window (a different app, or new content in the same one) — otherwise a
     * leftover [lastJudgment] from a prior conversation can keep [showIdle]
     * from putting the "分析当前对话" button back, and a leftover [lastFill]
     * could fill the wrong chat's input box.
     */
    fun resetForNewConversation() {
        runCatching { com.jev.probe.CrashLogger.diag(ctx, "overlay resetForNewConversation") }
        reviewCancel = null
        bindingSummary = "未绑定对象 · 不加载历史"
        lastJudgment = null
        lastFill = null
        lastCoachReviewedChat = true
        lastCoachStoredContext = true
        noteText = null
        evidenceSnapshot = null
        replyError = null
        contentBox?.removeAllViews()
    }

    /** Collapse the panel if open. Used when moving to a different conversation. */
    fun collapse() {
        if (expanded) collapsePanel()
    }

    fun finishReview() { reviewCancel = null }

    /** Primary call to action: one filled, rounded, full-width button. */
    private fun bigButton(label: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = label; textSize = 14f; gravity = Gravity.CENTER
        setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD)
        background = card(12, Color.parseColor("#2B5245"))
        setPadding(dp(12), dp(11), dp(12), dp(11))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setOnClickListener { onClick() }
    }

    /**
     * Secondary actions as ONE rounded card with hairline dividers. Stacking
     * independent rounded buttons produced a scalloped left/right edge and a
     * tall column of separate pills; a single clipped container keeps the
     * corners clean and the panel compact.
     */
    private fun actionGroup(items: List<Pair<String, () -> Unit>>): View {
        val group = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = card(12, Color.parseColor("#2B5245"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            clipToOutline = true
        }
        items.forEachIndexed { index, (label, action) ->
            if (index > 0) group.addView(View(ctx).apply {
                setBackgroundColor(Color.parseColor("#406353"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            })
            group.addView(TextView(ctx).apply {
                text = label; textSize = 14f; gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                isClickable = true
                setOnClickListener { action() }
            })
        }
        return group
    }

    fun showLoading(onCancel: (() -> Unit)? = null) {
        ensureRoot(); ensurePanel(); bubble?.alpha = 1f
        ctxNotes = 0; ctxHistory = 0   // counts for the round that is starting
        replyError = null              // this round has not failed (yet)
        val views = mutableListOf<View>(hint("分析中…"))
        if (onCancel != null) {
            views.add(actionGroup(listOf("取消本轮" to {
                releaseFocus()
                onCancel()
            })))
            showBackControl { releaseFocus(); onCancel() }
        }
        setContent(views)
        revealIfAllowed()
    }

    /** How many knowledge notes / history lines went into the pending analysis. */
    fun setContextInfo(notes: Int, history: Int) {
        ctxNotes = notes; ctxHistory = history
    }

    /** A caveat line for the panel (OCR mode); null clears it. */
    fun setNote(note: String?) {
        noteText = note
    }

    fun setSnapshot(snapshot: ChatSnapshot) {
        evidenceSnapshot = snapshot
    }

    /**
     * Take the overlay out of the picture for one screenshot. INVISIBLE, not
     * removed: the window (and everything on it) must survive the round trip.
     */
    /**
     * While a backfill is driving the chat, the progress panel must not swallow
     * the synthesized scroll gestures. NOT_TOUCHABLE lets them reach the chat
     * window underneath; the bubble still works as the stop affordance.
     */
    fun setPanelTouchPassthrough(enabled: Boolean) {
        windowState = windowState.touchPassthrough(enabled)
        applyPanelWindowFlags()
    }

    fun setHiddenForShot(hidden: Boolean) {
        windowState = windowState.hiddenForShot(hidden)
        applyPanelWindowFlags()
        applyOverlayVisibility()
    }

    /**
     * Record an error for the panel and surface it as a toast, but never force
     * the panel open: errors can be raised by merely switching chats (e.g.
     * landing on a group), and that must not pop the panel over the chat.
     */
    fun showError(msg: String) {
        // Record the reason so it can be read from Settings even when logcat is
        // restricted on the device.
        runCatching { com.jev.probe.CrashLogger.note(ctx, "showError: $msg") }
        ensureRoot(); ensurePanel(); bubble?.alpha = 1f
        setContent(listOf(
            line("出错了", "#DC2626", 14f, true),
            hint(msg),
            actionGroup(listOf(
                "重新识别" to { onOcrCapture?.invoke() },
                "自动补录会话历史" to { onBackfill?.invoke() },
                "导入聊天截图" to { onImportScreenshot?.invoke() },
                "打开设置" to { openSettings() }))))
        bubble?.alpha = 0.55f
        // Errors are reachable from any flow, so give them the same way back the
        // other sub-pages have instead of leaving ✕ as the only exit.
        showBackControl { showIdle(lastTitle) }
        toast(msg)
    }

    fun showJudgment(a: Analysis) {
        lastJudgment = a
        render(a, generating = true)
    }

    fun showReplies(ranked: List<RankedReply>, error: String? = null, onFill: (String) -> Unit) {
        lastFill = onFill
        replyError = error
        val a = lastJudgment?.copy(rankedReplies = ranked) ?: return
        lastJudgment = a
        render(a, generating = false)
    }

    /**
     * A read-only page: detailed analysis, reply rationale, or stored history.
     *
     * [onBack] is the way out when there is nothing to return to. The history page
     * can be opened before any analysis exists, and a button that only re-rendered
     * an existing judgment was then a dead end.
     */
    fun showDetails(
        text: String,
        heading: String = "详细分析",
        subtitle: String = "分析来自当前已核对的原文；推测与事实分开看。",
        onBack: (() -> Unit)? = null
    ) {
        ensureRoot(); ensurePanel()
        val judgment = lastJudgment
        val views = ArrayList<View>()
        views.add(line(heading, "#24382d", 17f, true))
        if (subtitle.isNotBlank()) views.add(hint(subtitle))
        views.add(line(text, "#374151", 13f))
        setContent(views)
        when (DetailBackAction.forPage(judgment != null, onBack != null)) {
            DetailBackAction.Kind.BACK_TO_REPLIES ->
                showBackControl { judgment?.let { render(it, generating = false) } }
            DetailBackAction.Kind.CALLBACK -> showBackControl { onBack?.invoke() }
            DetailBackAction.Kind.NONE -> Unit
        }
        revealIfAllowed()
    }

    fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

    fun hide() {
        sessionVisibility = OverlaySessionVisibility()
        removeOverlays()
    }

    private fun hideForSession() {
        sessionVisibility = sessionVisibility.hideForSession()
        removeOverlays()
    }

    private fun removeOverlays() {
        // Do not invoke the collapse callback here: it would recreate the idle overlay.
        panelPolicy.onPanelClosed()
        reviewCancel = null
        resetForNewConversation()
        panelRoot?.let { r -> runCatching { wm.removeView(r) } }
        root?.let { r -> runCatching { wm.removeView(r) } }
        root = null; bubble = null; dangerDot = null
        lp = null
        panelRoot = null; panel = null; contentBox = null; contentScroll = null
        panelLp = null; backButton = null
        windowState = OverlayWindowState()
        onHidden?.invoke()
    }

    // --------------------------------------------------------------- rendering

    private fun setContent(views: List<View>) {
        val c = contentBox ?: return
        c.removeAllViews(); views.forEach { c.addView(it) }
        // Every page starts without a back control; showDetails opts back in.
        backButton?.visibility = View.GONE
        backButton?.setOnClickListener(null)
    }

    /** Put the way out of a sub-page in the panel's top-left corner. */
    private fun showBackControl(onBack: () -> Unit) {
        backButton?.apply {
            visibility = View.VISIBLE
            setOnClickListener { onBack() }
        }
    }

    private fun render(a: Analysis, generating: Boolean) {
        ensureRoot(); ensurePanel(); bubble?.alpha = 1f
        panel?.background = card(18, panelBg(), stroke = true) // re-apply in case opacity changed
        val views = ArrayList<View>()

        // What context this read was based on (knowledge base / remembered history).
        views.add(hint(bindingSummary))
        views.add(hint(
            if (ctxNotes == 0 && ctxHistory == 0) "未用知识库"
            else "知识库 $ctxNotes 条 · 历史 $ctxHistory 条"))

        // How this snapshot was captured, when it changes how to read it.
        noteText?.let { if (it.isNotBlank()) views.add(hint(it)) }

        // Danger badge — the alarm signal, up top and color-coded.
        a.dangerLevel?.let {
            val lvl = it.score.roundToInt()
            views.add(dangerBadge(lvl, it.maxLevel))
            tintBubbleDanger(it.score)
        }
        // Intent headline.
        a.trueIntent?.let {
            views.add(line("对方可能的意图：${INTENT[it.choice] ?: it.choice}", "#24382d", 15f, true))
            if (it.confidence.isFinite() && it.confidence in 0.0..1.0 &&
                evidenceSnapshot?.messages?.isNotEmpty() == true) {
                views.add(hint("判断把握 ${(it.confidence * 100).roundToInt()}% · 模型估计"))
            }
        }
        a.strategy?.let { strategy ->
            val weight = a.strategyWeights[strategy]
            val detail = if (weight != null) "策略选择权重 ${(weight * 100).roundToInt()}%"
                         else "策略 token 权重暂不可用"
            views.add(hint("聊天模型主策略 · $strategy · $detail；不是回复成功率"))
        }
        // Compact secondary line: needs · action · reply-now.
        val bits = ArrayList<String>()
        a.sheNeeds?.let { bits.add("要${(NEEDS[it.choice] ?: it.choice)}") }
        a.bestAction?.let { bits.add(ACTION[it.choice] ?: it.choice) }
        a.shouldReplyNow?.let { bits.add(if (it >= 0.5) "可给实质" else "先别给实质") }
        if (bits.isNotEmpty()) views.add(line(bits.joinToString("  ·  "), "#374151", 13f))
        a.tensionResolved?.let { if (it >= 0.7) views.add(line("✓ 紧张已缓解", "#16A34A", 12f)) }

        evidenceSnapshot?.let { snap ->
            val quoted = snap.messages.takeLast(3).joinToString("\n") {
                (if (it.side == "me") "我" else "对方") + "：「" + it.text.take(80) + "」"
            }
            val facts = a.facts.takeIf { it.isNotEmpty() }?.joinToString("\n") ?: quoted
            if (facts.isNotBlank()) views.add(hint("已核对原文\n$facts"))
            views.add(hint("仍未知 · " + (a.unknowns.joinToString("；").ifBlank {
                "仅凭屏幕片段无法确认对方内心、完整上下文和线下情况。" })))
            val boundary = GoutouGuidance.explicitBoundary(snap)
            views.add(line("军师建议 · " + (if (boundary) "尊重停止联系要求" else
                GoutouGuidance.actionLabel(a.bestAction?.choice)), "#2B5245", 13f, true))
            views.add(hint("下一步 · " + (if (boundary) "先停止联系，等对方主动重启对话。" else
                GoutouGuidance.nextStep(a.bestAction?.choice))))
            views.add(hint("停止条件 · ${GoutouGuidance.stopCondition}"))
            views.add(hint("OCR 原文和说话人需核对；判断把握不是对方真实意图概率。"))
        }

        views.add(divider())
        views.add(line("候选回复排序（${if (a.strategy != null) "聊天模型" else "Jev"}）", "#68776F", 12f))
        if (generating) {
            views.add(hint("生成中…"))
        } else {
            val fill = lastFill ?: {}
            a.rankedReplies.forEachIndexed { i, r ->
                views.add(replyCard(i + 1, r.text, (r.prob * 100).roundToInt(), fill))
            }
            if (a.rankedReplies.isNotEmpty() && a.rankedReplies.all { it.prob == 0.0 })
                views.add(hint("排序暂不可用，候选保留生成顺序。"))
            if (a.rankedReplies.isEmpty()) {
                val msg = replyError?.let { "回复接口出错：$it" }
                    ?: if (evidenceSnapshot?.let { GoutouGuidance.explicitBoundary(it) } == true)
                        "对方明确要求停止联系，这轮建议不回复。" else "（未生成候选回复）"
                views.add(hint(msg))
            }
        }
        views.add(reAnalyzeBtn())
        if (!generating) {
            views.add(pill("详细分析", false) { onDetails?.invoke() })
            if (a.rankedReplies.isNotEmpty())
                views.add(pill("更像我一点", false) { onRewrite?.invoke() })
        }
        views.add(actionGroup(listOf(
            "发起聊天" to { showCoachPrompt(CoachTask.OPEN) },
            "暂时离开会话" to { showCoachPrompt(CoachTask.END) },
            "问军师（连续咨询）" to { onConsult?.invoke() })))

        setContent(views)
        revealIfAllowed()
    }

    private fun dangerBadge(lvl: Int, max: Int): View {
        val color = dangerColor(lvl)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        row.addView(TextView(ctx).apply {
            text = "危险 $lvl/$max"
            setTextColor(Color.WHITE); textSize = 13f; setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = card(20, color)
        })
        row.addView(TextView(ctx).apply {
            text = "  " + dangerWord(lvl); setTextColor(color); textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        })
        return row
    }

    private fun replyCard(rank: Int, text: String, pct: Int, onFill: (String) -> Unit): View {
        val top = rank == 1
        val cardBg = if (top) Color.parseColor("#EAF4EF") else Color.parseColor("#F3F4F2")
        val c = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = card(12, cardBg)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        c.addView(TextView(ctx).apply {
            this.text = if (pct > 0) "#$rank · 相对权重 ${pct}%" else "#$rank · 排序待定"
            setTextColor(Color.parseColor("#2B5245")); textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
        })
        c.addView(TextView(ctx).apply {
            this.text = text; setTextColor(Color.parseColor("#111827")); textSize = 14f
            setPadding(0, dp(3), 0, dp(7)); setLineSpacing(dp(2).toFloat(), 1f)
        })
        val btns = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(pill("复制", false) { copy(text) })
        // Return focus to the chat before the service starts its verification pass.
        btns.addView(pill("填入", true) {
            android.util.Log.d("JEVASSIST", "overlay: fill tapped")
            if (expanded) collapsePanel()
            onFill(text)
        })
        c.addView(btns)
        c.addView(pill("为什么这样回", false) { onExplain?.invoke(text) })
        return c
    }

    private fun pill(label: String, primary: Boolean, onClick: () -> Unit) = TextView(ctx).apply {
        text = label; textSize = 13f; gravity = Gravity.CENTER
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (primary) Color.WHITE else Color.parseColor("#2B5245"))
        background = card(18, if (primary) Color.parseColor("#2B5245") else Color.parseColor("#FFFFFF"), stroke = !primary)
        setPadding(dp(18), dp(6), dp(18), dp(6))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun reAnalyzeBtn() = TextView(ctx).apply {
        text = "重新分析"; textSize = 13f; gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#6B7280"))
        setPadding(dp(10), dp(10), dp(10), dp(4))
        setOnClickListener { onManualAnalyze?.invoke() }
    }

    private fun tintBubbleDanger(score: Double) {
        val color = dangerColor(score.roundToInt())
        dangerDot?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(color); setStroke(dp(2), Color.WHITE)
        }
    }

    // --------------------------------------------------------------- helpers

    private fun line(text: String, color: String, size: Float, bold: Boolean = false) =
        TextView(ctx).apply {
            this.text = text; setTextColor(Color.parseColor(color)); textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(2), 0, dp(2))
        }

    private fun hint(text: String) = line(text, "#9CA3AF", 12f)

    private fun divider() = View(ctx).apply {
        setBackgroundColor(Color.parseColor("#1F000000"))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(8); bottomMargin = dp(4)
        }
    }

    private fun copy(text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("jev_reply", text))
        toast("已复制")
    }

    private fun dangerColor(lvl: Int): Int = when {
        lvl >= 6 -> Color.parseColor("#DC2626")
        lvl >= 3 -> Color.parseColor("#D97706")
        else -> Color.parseColor("#16A34A")
    }

    private fun dangerWord(lvl: Int): String = when {
        lvl >= 8 -> "很危险"
        lvl >= 6 -> "偏危险"
        lvl >= 3 -> "留神"
        else -> "安全"
    }

    companion object {
        private const val BUBBLE_DP = 52
        private const val PANEL_WIDTH_DP = 316
        private const val LONG_PRESS_MS = 500L
        private const val BUBBLE_TAP_DEBOUNCE_MS = 280

        private val INTENT = mapOf(
            "confirm_you_care" to "确认你在不在乎", "vent_anger" to "在发泄情绪",
            "request_action" to "要你办事", "seek_explanation" to "要个解释",
            "casual_chat" to "随便聊聊", "close_topic" to "事情过去了")
        private val NEEDS = mapOf(
            "apology" to "道歉", "action" to "具体行动", "explanation" to "解释",
            "care" to "你的在乎", "nothing" to "（不用做什么）")
        private val ACTION = mapOf(
            "check_history" to "翻聊天记录", "apologize" to "先道歉", "give_commitment" to "给承诺",
            "explain" to "解释清楚", "acknowledge" to "接住情绪", "say_less" to "少说两句",
            "make_plan" to "定个安排")
    }
}

internal fun overlayCoachTask(task: CoachTask): Boolean =
    task == CoachTask.OPEN || task == CoachTask.END

internal fun defaultOverlayCoachGoal(task: CoachTask): String = when (task) {
    CoachTask.OPEN -> "帮我主动发起一次自然、低压力的聊天。"
    CoachTask.END -> "帮我自然地说一句暂时离开会话，不编造具体借口，也不暗示结束关系。"
    CoachTask.REPLY -> "帮我回复当前对话。"
    CoachTask.CONSULT -> "帮我看清当前局面，并给我一个现在能做的小动作。"
}

private fun overlayCoachLabel(task: CoachTask): String = when (task) {
    CoachTask.OPEN -> "发起聊天"
    CoachTask.END -> "暂时离开会话"
    CoachTask.REPLY -> "快速回复"
    CoachTask.CONSULT -> "完整咨询"
}

private class PanelFrameLayout(
    context: Context,
    private val onBack: () -> Unit
) : FrameLayout(context) {
    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) onBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

/**
 * Clickable contact rows otherwise win the touch target before the panel
 * ScrollView can claim a vertical drag. Relay row-originated vertical gestures
 * to the single outer scroller while leaving taps to the rows themselves.
 */
private class BindingPickerRows(
    context: Context,
    private val scroller: ScrollView?
) : LinearLayout(context) {
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downY = 0f
    private var lastY = 0f
    private var dragging = false

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = event.y
                lastY = event.y
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(event.y - downY) > touchSlop) dragging = true
                lastY = event.y
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                dragging = false
            }
        }
        return dragging
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = event.y
                lastY = event.y
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(event.y - downY) > touchSlop) dragging = true
                if (dragging) {
                    val dy = (lastY - event.y).roundToInt()
                    if (dy != 0) scroller?.scrollBy(0, dy)
                }
                lastY = event.y
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                dragging = false
            }
        }
        return true
    }
}
