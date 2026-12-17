package com.bansify.browser.ui.tv

import android.app.Activity
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
            TvWebScroller.stepScroll(web, x, y, dxPx, dyPx)
            return
        }
        val now = SystemClock.uptimeMillis()
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            setAxisValue(MotionEvent.AXIS_VSCROLL, -dyPx / 48f)
            setAxisValue(MotionEvent.AXIS_HSCROLL, -dxPx / 48f)
        })
        val scrollEvent = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_SCROLL,
            1, props, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_MOUSE, 0
        )
        decorView.dispatchGenericMotionEvent(scrollEvent)
        scrollEvent.recycle()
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
        var lastFrameNs = 0L
        var lastWebTarget: java.lang.ref.WeakReference<org.mozilla.geckoview.GeckoView>? = null

        fun endEdgeScroll() {
            if (controller.edgeHoldStartMs != 0L || controller.edgeScrollDir != TvEdgeScrollDirection.NONE) {
                TvWebScroller.stopEdgeScroll(lastWebTarget?.get())
            }
            controller.edgeHoldStartMs = 0L
            controller.edgeScrollDir = TvEdgeScrollDirection.NONE
        }

        try {
            while (isActive) {
                if (!controller.hasActiveDirection()) {
                    endEdgeScroll()
                    lastFrameNs = 0L
                    val hideSec = settings.tvPointerAutoHideSec
                    val nowMs = SystemClock.uptimeMillis()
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
                    val heldMs = (nowMs - controller.holdStartMs).coerceAtLeast(0L)
                    val accel = if (settings.tvPointerAcceleration) {
                        val t = (heldMs / 650f).coerceIn(0f, 1f)
                        0.72f + (t * t * 1.65f)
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

                    // Holding UP at the top of a scrolled web page keeps the pointer parked on
                    // the page edge (instead of sliding into the toolbar) while it scrolls. Once
                    // the document is back at the top the pointer can continue to the toolbar.
                    val parkAtWebTop = web != null && dirY < 0f &&
                        controller.cursorY >= top && TvWebScroller.rootScrollY(web) > 0

                    controller.nudge(dirX * speed * norm * dt, dirY * speed * norm * dt)
                    if (parkAtWebTop && controller.cursorY < top + edgeZonePx * 0.5f) {
                        controller.cursorY = (top + edgeZonePx * 0.5f).coerceAtMost(h)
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
                        return@withFrameNanos
                    }
                    if (controller.edgeHoldStartMs == 0L) controller.edgeHoldStartMs = nowMs
                    // Edge scroll accelerates the longer it is held: 1x -> 3.2x over ~1.6s.
                    val edgeHeld = ((nowMs - controller.edgeHoldStartMs) / 1600f).coerceIn(0f, 1f)
                    val edgeAccel = if (settings.tvPointerAcceleration) 1f + edgeHeld * edgeHeld * 2.2f else 1f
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
                        // Scroll at the pointer, clamped into the page.
                        val winX = controller.windowOffsetX + cx.coerceIn(left + 4f, (right - 4f).coerceAtLeast(left + 4f))
                        val winY = controller.windowOffsetY + cy.coerceIn(top + 4f, (bottom - 4f).coerceAtLeast(top + 4f))
                        TvWebScroller.edgeScrollFrame(web, winX, winY, vx, vy, dt, controller.edgeHoldStartMs)
                    } else {
                        controller.dispatchScroll(activity, vx * dt, vy * dt)
                    }
                }
            }
        } finally {
            TvWebScroller.stopEdgeScroll(lastWebTarget?.get())
        }
    }

    SideEffect {
        val menuOpen = overflowMenuExpanded
        controller.webTargetAllowed = {
            val ov = viewModel.overlay.value
            !menuOpen && (ov == BrowserOverlay.None || ov is BrowserOverlay.Service)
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
                viewModel.openOverlay(BrowserOverlay.Settings(SettingsSubScreen.TV_SETTINGS))
                return true
            }
        }
    }

    if (!settings.tvPointerEnabled) return false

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
            controller.handleDirectionKey(isDown, isUp, 0f, -nudgeStepPx) { controller.holdUp = it }
            return true
        }
        KeyEvent.KEYCODE_DPAD_DOWN -> {
            controller.handleDirectionKey(isDown, isUp, 0f, nudgeStepPx) { controller.holdDown = it }
            return true
        }
        KeyEvent.KEYCODE_DPAD_LEFT -> {
            controller.handleDirectionKey(isDown, isUp, -nudgeStepPx, 0f) { controller.holdLeft = it }
            return true
        }
        KeyEvent.KEYCODE_DPAD_RIGHT -> {
            controller.handleDirectionKey(isDown, isUp, nudgeStepPx, 0f) { controller.holdRight = it }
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
    dx: Float,
    dy: Float,
    setHeld: (Boolean) -> Unit
) {
    if (isDown) {
        if (!hasActiveDirection()) holdStartMs = SystemClock.uptimeMillis()
        setHeld(true)
        wakeCursor()
        nudge(dx, dy)
    } else if (isUp) {
        setHeld(false)
        if (!hasActiveDirection()) holdStartMs = 0L
    }
}

