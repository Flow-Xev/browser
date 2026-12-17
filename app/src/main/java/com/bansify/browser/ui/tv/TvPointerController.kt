package com.bansify.browser.ui.tv

import android.app.Activity
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.bansify.browser.data.BrowserOverlay
import com.bansify.browser.data.BrowserSettings
import com.bansify.browser.data.SettingsSubScreen
import com.bansify.browser.feedback.BansifyFeedback
import com.bansify.browser.viewmodel.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Activity-level Android TV remote & virtual pointer dispatcher.
 * Hooked inside [com.bansify.browser.MainActivity.dispatchKeyEvent] before browser views consume keys.
 */
object TvRemoteInputDispatcher {
    @Volatile
    var activeHandler: ((KeyEvent) -> Boolean)? = null

    /** Stops every held-key motion/scroll (window focus loss, pause). */
    @Volatile
    var cancelHolds: (() -> Unit)? = null
}

enum class TvEdgeScrollDirection {
    NONE, UP, DOWN, LEFT, RIGHT
}

@Stable
class TvPointerController(
    private val scope: CoroutineScope
) {
    var cursorX by mutableFloatStateOf(480f)
    var cursorY by mutableFloatStateOf(270f)
    var viewportWidth by mutableFloatStateOf(0f)
    var viewportHeight by mutableFloatStateOf(0f)
    var windowOffsetX by mutableFloatStateOf(0f)
    var windowOffsetY by mutableFloatStateOf(0f)

    var isCursorVisible by mutableStateOf(true)
    var isPressed by mutableStateOf(false)
    var clickRippleToken by mutableIntStateOf(0)
    var edgeScrollDir by mutableStateOf(TvEdgeScrollDirection.NONE)
    var isImePaused by mutableStateOf(false)
    var lastActivityMs by mutableStateOf(SystemClock.uptimeMillis())

    internal var holdUp = false
    internal var holdDown = false
    internal var holdLeft = false
    internal var holdRight = false
    internal var holdStartMs = 0L

    private var longPressJob: Job? = null
    private var longPressTriggered = false
    private var initializedPosition = false
    private val pendingTouchRunnables = mutableListOf<Pair<android.view.View, Runnable>>()

    private class PendingGesture(val downTime: Long, val x: Float, val y: Float)
    private var pendingGesture: Pair<android.view.View, PendingGesture>? = null

    /** Uptime when the pointer started pressing against a scroll edge (0 = not at an edge). */
    internal var edgeHoldStartMs = 0L

    /** Whether edge/remote scrolling may target the web page (false while menus/overlays are open). */
    internal var webTargetAllowed: () -> Boolean = { true }

    private val tmpRect = android.graphics.RectF()

    /** Touch-drag scroller for native Compose screens (Home, Settings, overlays). */
    internal val nativeScroller = TvNativeTouchScroller()

    /** True while the pointer hovers something clickable (drives the hover ring). */
    var isHoveringClickable by mutableStateOf(false)

    /** Uptime of the last D-pad direction key event (dead-man for lost ACTION_UPs). */
    internal var lastDirKeyMs = 0L
    /** Whether the current hold already produced key repeats (tightens the dead-man). */
    internal var holdRepeatSeen = false

    // ---- D-pad mode (pointer off) hold-to-scroll on web pages ----
    /** -1 = scrolling up, 1 = down, 0 = idle. */
    internal var holdScrollDir = 0
    internal var holdScrollStartMs = 0L
    internal var holdScrollWeb: java.lang.ref.WeakReference<org.mozilla.geckoview.GeckoView>? = null
    internal var holdScrollMoved = false
    internal var lastUpHoldEndedMs = 0L
    internal var lastUpHoldMoved = true

    /** Dead-man limit: before the first key repeat allow the system repeat delay, then ~200ms. */
    internal fun deadManExpired(now: Long): Boolean {
        val limit = if (holdRepeatSeen) 200L else (ViewConfiguration.getKeyRepeatTimeout().toLong() + 150L)
        return now - lastDirKeyMs > limit
    }

    fun stopHoldScroll() {
        if (holdScrollDir == 0) return
        if (holdScrollDir < 0) {
            lastUpHoldEndedMs = SystemClock.uptimeMillis()
            lastUpHoldMoved = holdScrollMoved
        }
        holdScrollDir = 0
        holdRepeatSeen = false
        TvWebScroller.stopEdgeScroll(holdScrollWeb?.get())
    }

    fun updateViewport(width: Float, height: Float, offsetX: Float, offsetY: Float) {
        if (width <= 0f || height <= 0f) return
        viewportWidth = width
        viewportHeight = height
        windowOffsetX = offsetX
        windowOffsetY = offsetY
        if (!initializedPosition) {
            cursorX = width * 0.5f
            cursorY = height * 0.45f
            initializedPosition = true
        } else {
            cursorX = cursorX.coerceIn(0f, width)
            cursorY = cursorY.coerceIn(0f, height)
        }
    }

    fun clearHeldDirections() {
        holdUp = false
        holdDown = false
        holdLeft = false
        holdRight = false
        holdStartMs = 0L
        edgeScrollDir = TvEdgeScrollDirection.NONE
        isPressed = false
        longPressJob?.cancel()
        longPressJob = null
        longPressTriggered = false
        if (pendingTouchRunnables.isNotEmpty()) {
            val pending = pendingTouchRunnables.toList()
            pendingTouchRunnables.clear()
            pending.forEach { (view, runnable) ->
                runCatching { view.removeCallbacks(runnable) }
            }
            // Never leave an injected finger "down": a DOWN without UP/CANCEL makes Compose
            // (pager, lazy lists) and Gecko think a drag is still in progress, which shows up
            // as stuck pointers and content that keeps moving on its own.
            pendingGesture?.let { (view, gesture) ->
                val now = SystemClock.uptimeMillis()
                val cancel = MotionEvent.obtain(gesture.downTime, now, MotionEvent.ACTION_CANCEL, gesture.x, gesture.y, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                runCatching { view.dispatchTouchEvent(cancel) }
                cancel.recycle()
            }
        }
        pendingGesture = null
        edgeHoldStartMs = 0L
        holdRepeatSeen = false
        nativeScroller.stop()
        stopHoldScroll()
    }

    fun wakeCursor() {
        lastActivityMs = SystemClock.uptimeMillis()
        isCursorVisible = true
    }

    fun hasActiveDirection(): Boolean = holdUp || holdDown || holdLeft || holdRight

    fun nudge(dx: Float, dy: Float) {
        if (viewportWidth <= 0f || viewportHeight <= 0f) return
        cursorX = (cursorX + dx).coerceIn(0f, viewportWidth)
        cursorY = (cursorY + dy).coerceIn(0f, viewportHeight)
    }

    fun dispatchTap(activity: Activity?) {
        val decorView = activity?.window?.decorView ?: return
        val x = windowOffsetX + cursorX
        val y = windowOffsetY + cursorY
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        decorView.dispatchTouchEvent(down)
        var entry: Pair<android.view.View, Runnable>? = null
        val upRunnable = Runnable {
            entry?.let { pendingTouchRunnables.remove(it) }
            if (pendingGesture?.second?.downTime == downTime) pendingGesture = null
            val upTime = SystemClock.uptimeMillis()
            val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            decorView.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }
        entry = decorView to upRunnable
        pendingTouchRunnables.add(entry)
        pendingGesture = decorView to PendingGesture(downTime, x, y)
        decorView.postDelayed(upRunnable, 32L)
    }

    fun dispatchLongPress(activity: Activity?) {
        val decorView = activity?.window?.decorView ?: return
        val x = windowOffsetX + cursorX
        val y = windowOffsetY + cursorY
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        decorView.dispatchTouchEvent(down)
        var entry: Pair<android.view.View, Runnable>? = null
        val upRunnable = Runnable {
            entry?.let { pendingTouchRunnables.remove(it) }
            if (pendingGesture?.second?.downTime == downTime) pendingGesture = null
            val upTime = SystemClock.uptimeMillis()
            val up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            decorView.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }
        entry = decorView to upRunnable
        pendingTouchRunnables.add(entry)
        pendingGesture = decorView to PendingGesture(downTime, x, y)
        decorView.postDelayed(upRunnable, 620L)
    }

    /**
     * The visible web page (GeckoView) the pointer should scroll, or null when a native Compose
     * screen (home, settings, menus) is in front.
     */
    internal fun webTarget(activity: Activity?): org.mozilla.geckoview.GeckoView? {
        if (!runCatching { webTargetAllowed() }.getOrDefault(true)) return null
        val decorView = activity?.window?.decorView ?: return null
        return TvWebScroller.findTarget(decorView, windowOffsetX + cursorX, windowOffsetY + cursorY)
    }

    /** Page bounds of [target] in this controller's (host) coordinates. */
    internal fun webBoundsInHost(target: android.view.View): android.graphics.RectF {
        TvWebScroller.boundsInWindow(target, tmpRect)
        tmpRect.offset(-windowOffsetX, -windowOffsetY)
        // The TV top bar overlays the (fixed, full-height) page: the visible page starts below it.
        val inset = TvChrome.overlayInsetPx()
        if (inset > 0f) tmpRect.top = minOf(tmpRect.top + inset, tmpRect.bottom - 1f)
        return tmpRect
    }

    fun dispatchScroll(
        activity: Activity?,
        dxPx: Float,
        dyPx: Float
    ) {
        val decorView = activity?.window?.decorView ?: return
        val x = windowOffsetX + cursorX
        val y = windowOffsetY + cursorY
        val web = webTarget(activity)
        if (web != null) {
            TvChrome.onScrollIntent(dyPx)
            TvWebScroller.stepScroll(web, x, y, dxPx, dyPx)
            return
        }
        // Native Compose screens ignore synthetic wheel events on TV: use a short touch drag.
        nativeScroller.step(decorView, x, y, dxPx, dyPx)
    }

    /** Whether the pointer sits on the top edge of the visible web page. */
    internal fun isAtWebTopEdge(activity: Activity?, edgePx: Float): Boolean {
        val web = webTarget(activity) ?: return false
        val area = webBoundsInHost(web)
        val top = area.top.coerceAtLeast(0f)
        return cursorY <= top + edgePx && cursorX in area.left..area.right
    }

    private var suspendedWeb: java.lang.ref.WeakReference<android.view.View>? = null

    /**
     * Takes Android view focus off the page so the Compose bar receives D-pad keys: the page view
     * becomes temporarily non-focusable and the Compose root view takes focus.
     */
    internal fun suspendWebFocus(activity: Activity?) {
        val decor = activity?.window?.decorView ?: return
        val focused = activity.currentFocus
        val web: android.view.View? = (focused as? org.mozilla.geckoview.GeckoView) ?: webTarget(activity)
        if (web != null) {
            suspendedWeb = java.lang.ref.WeakReference(web)
            web.isFocusable = false
            web.isFocusableInTouchMode = false
            web.clearFocus()
        }
        findComposeRoot(decor)?.let { root ->
            root.isFocusable = true
            root.requestFocus()
        }
    }

    /** Undoes [suspendWebFocus]; [requestFocus] puts focus back on the page. */
    internal fun restoreWebFocus(requestFocus: Boolean) {
        val web = suspendedWeb?.get() ?: return
        suspendedWeb = null
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        if (requestFocus) runCatching { web.requestFocus() }
    }

    private fun findComposeRoot(v: android.view.View): android.view.View? {
        if (v is androidx.compose.ui.node.RootForTest) return v
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) findComposeRoot(v.getChildAt(i))?.let { return it }
        }
        return null
    }

    /** Hands D-pad focus to the top bar (pointer hidden until DOWN brings it back). */
    internal fun enterToolbarFocus(): Boolean {
        if (!TvChrome.autoHideAllowed) return false
        clearHeldDirections()
        if (!TvChrome.enterToolbarFocus()) return false
        isCursorVisible = false
        BansifyFeedback.selection()
        return true
    }

    /** Leaves the top bar and puts the pointer back on the page just below it. */
    internal fun exitToolbarFocus(activity: Activity?, belowPx: Float) {
        TvChrome.exitToolbarFocus()
        val web = webTarget(activity)
        val top = web?.let { webBoundsInHost(it).top.coerceAtLeast(0f) } ?: 0f
        if (viewportHeight > 0f) cursorY = (top + belowPx).coerceIn(0f, viewportHeight)
        wakeCursor()
    }

    internal fun onCenterKeyDown(activity: Activity?) {
        wakeCursor()
        isPressed = true
        longPressTriggered = false
        clickRippleToken++
        longPressJob?.cancel()
        longPressJob = scope.launch {
            delay(520L)
            longPressTriggered = true
            BansifyFeedback.click()
            dispatchLongPress(activity)
        }
    }

    internal fun onCenterKeyUp(activity: Activity?) {
        isPressed = false
        longPressJob?.cancel()
        longPressJob = null
        if (!longPressTriggered) {
            BansifyFeedback.click()
            dispatchTap(activity)
        }
        longPressTriggered = false
    }
}

@Composable
internal fun rememberTvPointerController(
    isTvMode: Boolean,
    onVoiceSearch: () -> Unit = {},
    settings: BrowserSettings,
    viewModel: BrowserViewModel,
    overflowMenuExpanded: Boolean,
    onOverflowMenuChange: (Boolean) -> Unit,
    onNavigateBackInCurrentTab: () -> Unit
): TvPointerController {
    val scope = rememberCoroutineScope()
    val controller = remember(scope) { TvPointerController(scope) }
    val context = LocalContext.current
    val activity = context as? Activity
    val density = LocalDensity.current

    // Virtual pointer physics & edge auto-scroll loop. Runs on display frames only while a
    // direction is held; when idle it just polls cheaply for auto-hide, so the UI (and weak
    // 32-bit TV boxes) are not woken up 60 times a second for nothing.
    LaunchedEffect(
        isTvMode,
        settings.tvPointerEnabled,
        settings.tvPointerSpeed,
        settings.tvPointerAcceleration,
        settings.tvEdgeScrollSpeed,
        settings.tvPointerAutoHideSec
    ) {
        if (!isTvMode || !settings.tvPointerEnabled) {
            controller.clearHeldDirections()
            return@LaunchedEffect
        }
        val basePxPerSec = with(density) { 420.dp.toPx() }
        val edgeZonePx = with(density) { 48.dp.toPx() }
        val scrollPxPerSec = with(density) { 560.dp.toPx() } * settings.tvEdgeScrollSpeed
        val snapRadiusPx = with(density) { 26.dp.toPx() }
        var lastFrameNs = 0L
        var lastWebTarget: java.lang.ref.WeakReference<org.mozilla.geckoview.GeckoView>? = null
        var lastTop = Float.NaN
        var lastHoverCheckMs = 0L
        var pendingSnapSeq = -1
        var pendingSnapAtMs = 0L
        var wasMoving = false

        fun endEdgeScroll() {
            if (controller.edgeHoldStartMs != 0L || controller.edgeScrollDir != TvEdgeScrollDirection.NONE) {
                TvWebScroller.stopEdgeScroll(lastWebTarget?.get())
            }
            controller.nativeScroller.end()
            controller.edgeHoldStartMs = 0L
            controller.edgeScrollDir = TvEdgeScrollDirection.NONE
        }

        // Hover ring + snap-to-nearby-target. Web pages answer through tv_scroll.js (async);
        // native screens are read from the Compose semantics tree.
        fun hoverCheck(snap: Boolean) {
            val decor = activity?.window?.decorView ?: return
            val winX = controller.windowOffsetX + controller.cursorX
            val winY = controller.windowOffsetY + controller.cursorY
            val web = controller.webTarget(activity)
            if (web != null) {
                val b = controller.webBoundsInHost(web)
                if (controller.cursorY < b.top || controller.cursorY > b.bottom) {
                    controller.isHoveringClickable = false
                    return
                }
                val managed = runCatching {
                    com.bansify.browser.browser.gecko.GeckoSessionRegistry.getAllManaged()
                        .firstOrNull { it.session === web.session }
                }.getOrNull() ?: return
                val w = b.width().coerceAtLeast(1f)
                val h = b.height().coerceAtLeast(1f)
                val seq = com.bansify.browser.browser.gecko.EngineCookieSyncBridge.tvHover(
                    tabId = managed.tabId,
                    targetUrl = managed.url.value,
                    isIncognito = managed.isIncognito,
                    fx = ((controller.cursorX - b.left) / w).coerceIn(0f, 1f),
                    fy = ((controller.cursorY - b.top) / h).coerceIn(0f, 1f),
                    snap = snap,
                    radiusFrac = snapRadiusPx / w
                )
                if (snap && seq > 0) {
                    pendingSnapSeq = seq
                    pendingSnapAtMs = SystemClock.uptimeMillis()
                }
            } else {
                if (snap) {
                    val target = TvComposeSemantics.nearestClickableCenter(decor, winX, winY, snapRadiusPx)
                    if (target != null) {
                        controller.cursorX = (target.x - controller.windowOffsetX).coerceIn(0f, controller.viewportWidth)
                        controller.cursorY = (target.y - controller.windowOffsetY).coerceIn(0f, controller.viewportHeight)
                        controller.isHoveringClickable = true
                        return
                    }
                }
                controller.isHoveringClickable = TvComposeSemantics.isOverClickable(decor, winX, winY)
            }
        }

        fun applyWebHoverResult() {
            val res = com.bansify.browser.browser.gecko.EngineCookieSyncBridge.lastTvHover ?: return
            if (SystemClock.uptimeMillis() - res.atMs > 1500L) return
            if (pendingSnapSeq > 0 && res.seq == pendingSnapSeq) {
                pendingSnapSeq = -1
                if (res.found && !controller.hasActiveDirection()) {
                    val web = controller.webTarget(activity) ?: return
                    val b = controller.webBoundsInHost(web)
                    controller.cursorX = (b.left + res.cx * b.width()).coerceIn(0f, controller.viewportWidth)
                    controller.cursorY = (b.top + res.cy * b.height()).coerceIn(0f, controller.viewportHeight)
                    controller.isHoveringClickable = true
                    return
                }
            }
            controller.isHoveringClickable = res.over
        }

        try {
            while (isActive) {
                // Dead-man: a direction whose key-up got lost (focus change, IME) must not keep
                // the pointer flying or the page scrolling. Held keys auto-repeat every ~50ms.
                if (controller.hasActiveDirection() && controller.deadManExpired(SystemClock.uptimeMillis())) {
                    controller.clearHeldDirections()
                }
                if (!controller.hasActiveDirection()) {
                    endEdgeScroll()
                    lastFrameNs = 0L
                    lastTop = Float.NaN
                    val nowMs = SystemClock.uptimeMillis()
                    if (wasMoving) {
                        wasMoving = false
                        // Pointer just stopped: snap onto a nearby link/button.
                        if (!TvChrome.toolbarFocusMode && controller.isCursorVisible) hoverCheck(snap = true)
                        lastHoverCheckMs = nowMs
                    } else if (pendingSnapSeq > 0 || nowMs - lastHoverCheckMs < 2000L) {
                        applyWebHoverResult()
                        if (pendingSnapSeq > 0 && nowMs - pendingSnapAtMs > 800L) pendingSnapSeq = -1
                    }
                    // ~3s idle fade (8s was the old default; an explicit other choice is respected).
                    val hideSec = settings.tvPointerAutoHideSec.let { if (it == 8) 3 else it }
                    if (hideSec > 0 && controller.isCursorVisible && (nowMs - controller.lastActivityMs) > hideSec * 1000L) {
                        controller.isCursorVisible = false
                    }
                    delay(16L)
                    continue
                }
                withFrameNanos { frameNs ->
                    val dt = if (lastFrameNs == 0L) 0.016f else ((frameNs - lastFrameNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    lastFrameNs = frameNs

                    val nowMs = SystemClock.uptimeMillis()
                    val dirX = (if (controller.holdRight) 1f else 0f) - (if (controller.holdLeft) 1f else 0f)
                    val dirY = (if (controller.holdDown) 1f else 0f) - (if (controller.holdUp) 1f else 0f)
                    if (dirX == 0f && dirY == 0f) return@withFrameNanos

                    controller.wakeCursor()
                    wasMoving = true
                    val heldMs = (nowMs - controller.holdStartMs).coerceAtLeast(0L)
                    // Precise first steps, then a smooth ramp: 0.55x for ~180ms, up to ~2.4x.
                    val accel = if (settings.tvPointerAcceleration) {
                        val t = ((heldMs - 180L).coerceAtLeast(0L) / 900f).coerceIn(0f, 1f)
                        val eased = t * t * (3f - 2f * t)
                        0.55f + eased * 1.85f
                    } else {
                        1.0f
                    }
                    val speed = basePxPerSec * settings.tvPointerSpeed * accel
                    val norm = if (dirX != 0f && dirY != 0f) 0.7071f else 1f

                    val w = controller.viewportWidth
                    val h = controller.viewportHeight
                    if (w <= 0f || h <= 0f) {
                        controller.nudge(dirX * speed * norm * dt, dirY * speed * norm * dt)
                        return@withFrameNanos
                    }

                    // Page area: the visible web page when one is in front, else the whole screen.
                    val web = controller.webTarget(activity)
                    if (web != null) lastWebTarget = java.lang.ref.WeakReference(web)
                    val area = web?.let { controller.webBoundsInHost(it) }
                    val top = area?.top?.coerceAtLeast(0f) ?: 0f
                    val bottom = area?.bottom?.coerceAtMost(h) ?: h
                    val left = area?.left?.coerceAtLeast(0f) ?: 0f
                    val right = area?.right?.coerceAtMost(w) ?: w
                    val topMoved = !lastTop.isNaN() && kotlin.math.abs(top - lastTop) > 1f
                    lastTop = top

                    // The bar sliding in pushes the page down: keep the pointer on the page.
                    if (web != null && topMoved && controller.cursorY < top && dirY <= 0f) {
                        controller.cursorY = (top + edgeZonePx * 0.5f).coerceAtMost(h)
                    }

                    val prevY = controller.cursorY
                    // Holding UP on the top edge keeps the pointer parked on the page while
                    // something is still scrolling (the document, or an inner scroller confirmed
                    // by the page script, with a short grace period for its first answer).
                    val edgeGrace = controller.edgeHoldStartMs != 0L && nowMs - controller.edgeHoldStartMs < 380L
                    val parkAtWebTop = web != null && dirY < 0f && controller.cursorY >= top &&
                        (TvWebScroller.rootScrollY(web) > 0 || TvWebScroller.jsScrollConfirmedRecently() || edgeGrace)

                    controller.nudge(dirX * speed * norm * dt, dirY * speed * norm * dt)
                    if (parkAtWebTop && controller.cursorY < top + edgeZonePx * 0.5f) {
                        controller.cursorY = (top + edgeZonePx * 0.5f).coerceAtMost(h)
                    }

                    // Pointer pushed off the top of the page with nothing left to scroll:
                    // move D-pad focus into the (visible) top bar.
                    if (web != null && dirY < 0f && !topMoved && prevY >= top && controller.cursorY < top &&
                        TvChrome.autoHideAllowed && !TvChrome.toolbarHidden
                    ) {
                        if (controller.enterToolbarFocus()) return@withFrameNanos
                    }

                    val cx = controller.cursorX
                    val cy = controller.cursorY
                    val inPageX = cx in left..right
                    val inPageY = cy in top..bottom
                    val atTop = dirY < 0f && ((inPageY && cy <= top + edgeZonePx) || cy <= edgeZonePx)
                    val atBottom = dirY > 0f && ((inPageY && cy >= bottom - edgeZonePx) || cy >= h - edgeZonePx)
                    val atLeft = dirX < 0f && ((inPageX && cx <= left + edgeZonePx) || cx <= edgeZonePx)
                    val atRight = dirX > 0f && ((inPageX && cx >= right - edgeZonePx) || cx >= w - edgeZonePx)

                    if (!(atTop || atBottom || atLeft || atRight)) {
                        endEdgeScroll()
                        if (nowMs - lastHoverCheckMs > 180L) {
                            lastHoverCheckMs = nowMs
                            hoverCheck(snap = false)
                        } else {
                            applyWebHoverResult()
                        }
                        return@withFrameNanos
                    }
                    controller.isHoveringClickable = false
                    if (controller.edgeHoldStartMs == 0L) controller.edgeHoldStartMs = nowMs
                    // Edge scroll ramps up gently while held: 1x -> 2.4x over ~2s.
                    val edgeHeld = ((nowMs - controller.edgeHoldStartMs) / 2000f).coerceIn(0f, 1f)
                    val edgeAccel = if (settings.tvPointerAcceleration) 1f + edgeHeld * edgeHeld * 1.4f else 1f
                    val v = scrollPxPerSec * edgeAccel
                    val vx = when {
                        atLeft -> -v
                        atRight -> v
                        else -> 0f
                    }
                    val vy = when {
                        atTop -> -v
                        atBottom -> v
                        else -> 0f
                    }
                    controller.edgeScrollDir = when {
                        vy < 0f -> TvEdgeScrollDirection.UP
                        vy > 0f -> TvEdgeScrollDirection.DOWN
                        vx < 0f -> TvEdgeScrollDirection.LEFT
                        vx > 0f -> TvEdgeScrollDirection.RIGHT
                        else -> TvEdgeScrollDirection.NONE
                    }
                    if (web != null) {
                        TvChrome.onScrollIntent(vy, continuous = true)
                        // Scroll at the pointer, clamped into the page.
                        val winX = controller.windowOffsetX + cx.coerceIn(left + 4f, (right - 4f).coerceAtLeast(left + 4f))
                        val winY = controller.windowOffsetY + cy.coerceIn(top + 4f, (bottom - 4f).coerceAtLeast(top + 4f))
                        TvWebScroller.edgeScrollFrame(web, winX, winY, vx, vy, dt, controller.edgeHoldStartMs)
                    } else {
                        val decor = activity?.window?.decorView
                        if (decor != null) {
                            controller.nativeScroller.frame(
                                decor,
                                controller.windowOffsetX + cx,
                                controller.windowOffsetY + cy,
                                vx, vy, dt
                            )
                        }
                    }
                }
            }
        } finally {
            TvWebScroller.stopEdgeScroll(lastWebTarget?.get())
            controller.nativeScroller.stop()
        }
    }

    // D-pad mode (pointer off): continuous hold-to-scroll on web pages. Scrolls only while the
    // key is held, ramps up gently, stops on ACTION_UP or when the dead-man expires.
    LaunchedEffect(isTvMode, settings.tvPointerEnabled, settings.tvEdgeScrollSpeed, settings.tvPointerAcceleration) {
        if (!isTvMode || settings.tvPointerEnabled) {
            controller.stopHoldScroll()
            return@LaunchedEffect
        }
        val baseV = with(density) { 620.dp.toPx() } * settings.tvEdgeScrollSpeed
        var lastNs = 0L
        try {
            while (isActive) {
                if (controller.holdScrollDir == 0) {
                    lastNs = 0L
                    delay(16L)
                    continue
                }
                withFrameNanos { ns ->
                    val dt = if (lastNs == 0L) 0.016f else ((ns - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    lastNs = ns
                    val now = SystemClock.uptimeMillis()
                    if (controller.deadManExpired(now)) {
                        controller.stopHoldScroll()
                        return@withFrameNanos
                    }
                    val web = controller.holdScrollWeb?.get()
                    if (web == null || !web.isAttachedToWindow) {
                        controller.stopHoldScroll()
                        return@withFrameNanos
                    }
                    val held = ((now - controller.holdScrollStartMs) / 2000f).coerceIn(0f, 1f)
                    val accel = if (settings.tvPointerAcceleration) 1f + held * held * 1.4f else 1f
                    val vy = controller.holdScrollDir * baseV * accel
                    val b = TvWebScroller.boundsInWindow(web)
                    val beforeY = TvWebScroller.rootScrollY(web)
                    TvChrome.onScrollIntent(vy, continuous = true)
                    TvWebScroller.edgeScrollFrame(web, b.centerX(), b.centerY(), 0f, vy, dt, controller.holdScrollStartMs)
                    if (TvWebScroller.jsScrollConfirmedRecently() || TvWebScroller.rootScrollY(web) != beforeY) {
                        controller.holdScrollMoved = true
                    }
                }
            }
        } finally {
            controller.stopHoldScroll()
        }
    }

    // Window focus loss / pause / tab switch: never keep moving or scrolling.
    SideEffect {
        TvRemoteInputDispatcher.cancelHolds = { controller.clearHeldDirections() }
        TvChrome.onFocusModeStarting = { controller.suspendWebFocus(activity) }
        TvChrome.onFocusModeEnded = { back -> controller.restoreWebFocus(requestFocus = back) }
    }
    val activeTabIdForHolds = viewModel.activeTab.collectAsState().value.id
    LaunchedEffect(activeTabIdForHolds) {
        controller.clearHeldDirections()
    }

    SideEffect {
        val menuOpen = overflowMenuExpanded
        controller.webTargetAllowed = {
            val ov = viewModel.overlay.value
            // Service overlays host their own web page; Home (new tab) and every other overlay
            // (Settings, bookmarks, tabs...) are native screens, even if a GeckoView is behind.
            !menuOpen && (ov is BrowserOverlay.Service ||
                (ov == BrowserOverlay.None && !viewModel.activeTab.value.isNewTab))
        }
    }

    SideEffect {
        TvRemoteInputDispatcher.activeHandler = if (!isTvMode) {
            null
        } else {
            { event ->
                handleTvRemoteKeyEvent(
                    event = event,
                    controller = controller,
                    activity = activity,
                    settings = settings,
                    viewModel = viewModel,
                    overflowMenuExpanded = overflowMenuExpanded,
                    onOverflowMenuChange = onOverflowMenuChange,
                    onNavigateBackInCurrentTab = onNavigateBackInCurrentTab,
                    onVoiceSearch = onVoiceSearch,
                    nudgeStepPx = with(density) { 10.dp.toPx() } * settings.tvPointerSpeed,
                    channelScrollPx = with(density) { 320.dp.toPx() } * settings.tvEdgeScrollSpeed
                )
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            controller.clearHeldDirections()
            TvRemoteInputDispatcher.activeHandler = null
        }
    }

    return controller
}

private fun handleTvRemoteKeyEvent(
    event: KeyEvent,
    controller: TvPointerController,
    activity: Activity?,
    settings: BrowserSettings,
    viewModel: BrowserViewModel,
    overflowMenuExpanded: Boolean,
    onOverflowMenuChange: (Boolean) -> Unit,
    onNavigateBackInCurrentTab: () -> Unit,
    onVoiceSearch: () -> Unit,
    nudgeStepPx: Float,
    channelScrollPx: Float
): Boolean {
    // Let Ctrl/Alt hardware keyboard shortcuts fall through to BrowserShortcutDispatcher
    if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false

    val keyCode = event.keyCode
    val isDown = event.action == KeyEvent.ACTION_DOWN
    val isUp = event.action == KeyEvent.ACTION_UP

    // Channel / Page keys scroll the page (repeat while held, a bit faster each repeat).
    when (keyCode) {
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP,
        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
            if (isDown) {
                val sign = if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP) -1f else 1f
                val repeatBoost = 1f + (event.repeatCount.coerceAtMost(6) * 0.15f)
                controller.wakeCursor()
                controller.dispatchScroll(activity, 0f, sign * channelScrollPx * repeatBoost)
            }
            return true
        }
    }

    // Dedicated TV Remote Buttons (work in BOTH Virtual Pointer & D-Pad Focus modes)
    if (isDown && event.repeatCount == 0) {
        when (keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_PROG_BLUE, KeyEvent.KEYCODE_BUTTON_Y -> {
                val nextPointer = !settings.tvPointerEnabled
                controller.clearHeldDirections()
                BansifyFeedback.selection()
                viewModel.updateSettings { it.copy(tvPointerEnabled = nextPointer) }
                viewModel.showSnackbar(
                    if (nextPointer) "TV Virtual Pointer ON (Press Menu for D-Pad)"
                    else "TV D-Pad Focus Mode ON (Press Menu for Pointer)"
                )
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_NAVIGATE_PREVIOUS, KeyEvent.KEYCODE_BUTTON_B -> {
                if (viewModel.overlay.value is BrowserOverlay.Service &&
                    com.bansify.browser.ui.screens.ServiceBackDispatcher.activeBackHandler?.invoke() == true
                ) {
                    return true
                }
                onNavigateBackInCurrentTab()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_NAVIGATE_NEXT -> {
                com.bansify.browser.browser.gecko.GeckoSessionRegistry.goForward(viewModel.activeTab.value.id)
                return true
            }
            KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_ASSIST, KeyEvent.KEYCODE_SEARCH -> {
                // Remote mic button: start in-app voice search instead of only opening the omnibox.
                controller.clearHeldDirections()
                onVoiceSearch()
                return true
            }
            KeyEvent.KEYCODE_BOOKMARK -> {
                if (!viewModel.activeTab.value.isNewTab) {
                    viewModel.toggleBookmarkForActiveTab()
                }
                return true
            }
            KeyEvent.KEYCODE_PROG_RED -> {
                onOverflowMenuChange(!overflowMenuExpanded)
                return true
            }
            KeyEvent.KEYCODE_PROG_GREEN -> {
                val tab = viewModel.activeTab.value
                viewModel.openOverlay(BrowserOverlay.TabSwitcher(showIncognito = tab.isIncognito))
                return true
            }
            KeyEvent.KEYCODE_PROG_YELLOW -> {
                // Yellow = jump straight to the address bar (pre-filled with the current URL,
                // all text selected, keyboard up). Leave it alone while a text field / IME has it.
                val decor = activity?.window?.decorView
                val imeOpen = decor != null &&
                    ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                if (imeOpen || viewModel.overlay.value is BrowserOverlay.Omnibox) return false
                controller.clearHeldDirections()
                TvChrome.exitToolbarFocus()
                TvChrome.show()
                val tab = viewModel.activeTab.value
                BansifyFeedback.selection()
                viewModel.openOverlay(BrowserOverlay.Omnibox(if (tab.isNewTab) "" else tab.url))
                return true
            }
        }
    }

    if (!settings.tvPointerEnabled) {
        return handleDpadModeKey(event, controller, activity, holdTapStepPx = channelScrollPx * 0.42f)
    }

    // D-pad focus is inside the top bar: LEFT/RIGHT/OK/UP navigate the bar (Compose focus),
    // DOWN or BACK return to the page and the pointer.
    if (TvChrome.toolbarFocusMode) {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (isDown && event.repeatCount == 0) controller.exitToolbarFocus(activity, belowPx = nudgeStepPx * 4f)
                return true
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (isUp) controller.exitToolbarFocus(activity, belowPx = nudgeStepPx * 4f)
                return true
            }
        }
        return false
    }

    // Auto-yield D-pad to the TV on-screen keyboard whenever IME is open
    val decorView = activity?.window?.decorView
    val imeOpen = decorView != null &&
        ViewCompat.getRootWindowInsets(decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
    controller.isImePaused = imeOpen && settings.tvAutoPausePointerOnKeyboard
    if (controller.isImePaused) {
        if (controller.hasActiveDirection()) controller.clearHeldDirections()
        return false
    }

    // Virtual Pointer D-Pad directional movement & OK/Enter click injection
    when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> {
            // A fresh UP press while the pointer already rests on the page's top edge (and the
            // bar is showing) moves D-pad focus into the top bar. Holding UP keeps scrolling.
            if (isDown && event.repeatCount == 0 && !controller.hasActiveDirection() &&
                TvChrome.autoHideAllowed && !TvChrome.toolbarHidden &&
                controller.isAtWebTopEdge(activity, edgePx = nudgeStepPx * 2.6f) &&
                controller.enterToolbarFocus()
            ) {
                return true
            }
            controller.handleDirectionKey(isDown, isUp, event.repeatCount, 0f, -nudgeStepPx) { controller.holdUp = it }
            return true
        }
        KeyEvent.KEYCODE_DPAD_DOWN -> {
            controller.handleDirectionKey(isDown, isUp, event.repeatCount, 0f, nudgeStepPx) { controller.holdDown = it }
            return true
        }
        KeyEvent.KEYCODE_DPAD_LEFT -> {
            controller.handleDirectionKey(isDown, isUp, event.repeatCount, -nudgeStepPx, 0f) { controller.holdLeft = it }
            return true
        }
        KeyEvent.KEYCODE_DPAD_RIGHT -> {
            controller.handleDirectionKey(isDown, isUp, event.repeatCount, nudgeStepPx, 0f) { controller.holdRight = it }
            return true
        }
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER,
        KeyEvent.KEYCODE_BUTTON_A -> {
            if (isDown && event.repeatCount == 0) {
                controller.onCenterKeyDown(activity)
            } else if (isUp) {
                controller.onCenterKeyUp(activity)
            }
            return true
        }
    }

    return false
}

private inline fun TvPointerController.handleDirectionKey(
    isDown: Boolean,
    isUp: Boolean,
    repeatCount: Int,
    dx: Float,
    dy: Float,
    setHeld: (Boolean) -> Unit
) {
    lastDirKeyMs = SystemClock.uptimeMillis()
    if (isDown) {
        if (repeatCount > 0) holdRepeatSeen = true
        if (!hasActiveDirection()) {
            holdStartMs = SystemClock.uptimeMillis()
            if (repeatCount == 0) holdRepeatSeen = false
        }
        setHeld(true)
        wakeCursor()
        // Only the first press nudges; key repeats are covered by the smooth per-frame motion
        // (nudging on every repeat made held movement and edge scrolling stutter).
        if (repeatCount == 0) nudge(dx, dy)
    } else if (isUp) {
        setHeld(false)
        if (!hasActiveDirection()) {
            holdStartMs = 0L
            holdRepeatSeen = false
            // Stop edge scrolling the instant the key is released (no coasting).
            nativeScroller.end()
            TvWebScroller.stopEdgeScroll(null)
            edgeHoldStartMs = 0L
            edgeScrollDir = TvEdgeScrollDirection.NONE
        }
    }
}



/**
 * D-pad focus mode (pointer off). On a focused web page, UP/DOWN scroll continuously while held
 * (our own stream instead of Gecko's key scrolling, which queues key repeats on weak boxes and
 * keeps scrolling long after release) and stop the instant the key is released. A fresh UP at
 * the top of a page that cannot scroll further moves focus into the top bar; DOWN returns.
 */
private fun handleDpadModeKey(
    event: KeyEvent,
    controller: TvPointerController,
    activity: Activity?,
    holdTapStepPx: Float
): Boolean {
    val keyCode = event.keyCode
    val isDown = event.action == KeyEvent.ACTION_DOWN
    val isUp = event.action == KeyEvent.ACTION_UP

    if (TvChrome.toolbarFocusMode) {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                val trigger = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) isDown && event.repeatCount == 0 else isUp
                if (trigger) {
                    TvChrome.exitToolbarFocus()
                    runCatching { controller.webTarget(activity)?.requestFocus() }
                }
                return true
            }
        }
        return false
    }

    if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
        val sign = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
        if (isUp) {
            if (controller.holdScrollDir == 0) return false
            val web = controller.holdScrollWeb?.get()
            val quickTap = SystemClock.uptimeMillis() - controller.holdScrollStartMs < 180L
            controller.stopHoldScroll()
            // A short tap still moves the page by a comfortable step.
            if (quickTap && web != null) {
                val b = TvWebScroller.boundsInWindow(web)
                TvChrome.onScrollIntent(sign * holdTapStepPx)
                TvWebScroller.stepScroll(web, b.centerX(), b.centerY(), 0f, sign * holdTapStepPx)
            }
            return true
        }
        if (!isDown) return false
        val decor = activity?.window?.decorView
        val imeOpen = decor != null &&
            ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        val focused = activity?.currentFocus
        val web = controller.webTarget(activity)
        if (imeOpen || web == null || focused !is org.mozilla.geckoview.GeckoView) {
            controller.stopHoldScroll()
            return false
        }
        val now = SystemClock.uptimeMillis()
        if (event.repeatCount == 0 && sign < 0 && controller.holdScrollDir == 0 &&
            TvChrome.autoHideAllowed && !TvChrome.toolbarHidden &&
            TvWebScroller.rootScrollY(web) <= 0 &&
            (!com.bansify.browser.browser.gecko.EngineCookieSyncBridge.isPortConnected ||
                (now - controller.lastUpHoldEndedMs < 5000L && !controller.lastUpHoldMoved))
        ) {
            if (TvChrome.enterToolbarFocus()) {
                BansifyFeedback.selection()
                return true
            }
        }
        controller.lastDirKeyMs = now
        if (event.repeatCount > 0) controller.holdRepeatSeen = true
        if (controller.holdScrollDir != sign) {
            if (controller.holdScrollDir != 0) controller.stopHoldScroll()
            controller.holdScrollDir = sign
            controller.holdScrollStartMs = now
            controller.holdScrollMoved = false
            controller.holdRepeatSeen = event.repeatCount > 0
            controller.holdScrollWeb = java.lang.ref.WeakReference(web)
        }
        return true
    }

    // Any other key ends a hold-scroll.
    if (isDown && controller.holdScrollDir != 0) controller.stopHoldScroll()
    return false
}
