package com.bansify.browser.ui.tv

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.layout

/**
 * Android TV browsing chrome state: auto-hiding top bar and D-pad focus inside the bar.
 *
 * The bar hides while the page scrolls down and comes back on any scroll up. Hiding never
 * happens on Home, overlays (Settings...), menus, the omnibox or while the keyboard is open:
 * [autoHideAllowed] is kept up to date by the main scaffold.
 *
 * Layout cost: the bar's slot height snaps once per show/hide (one page resize) while the bar
 * itself slides on a graphics layer, so the weak TV box never relayouts the page every frame.
 */
object TvChrome {
    /** True while the top bar is hidden by scrolling. */
    var toolbarHidden by mutableStateOf(false)
        private set

    /** True while D-pad focus is inside the top bar (pointer parked and hidden). */
    var toolbarFocusMode by mutableStateOf(false)
        private set

    /** Whether hiding is currently allowed (TV, browsing a web page, nothing open on top). */
    @Volatile
    var autoHideAllowed: Boolean = false
        private set

    /** Tab whose root scroll drives the bar. */
    @Volatile
    var activeTabId: String? = null

    val toolbarFocusRequester = FocusRequester()

    /** Clears Compose focus (set by the scaffold). */
    @Volatile
    var clearFocusHook: (() -> Unit)? = null

    private var accumulated = 0
    private var lastToggleMs = 0L
    private const val THRESHOLD_PX = 40
    private const val SETTLE_MS = 450L

    fun setAutoHideAllowed(allowed: Boolean) {
        autoHideAllowed = allowed
        if (!allowed) {
            accumulated = 0
            if (toolbarHidden) toolbarHidden = false
            // Something opened on top (omnibox, menu, settings): it owns focus now.
            if (toolbarFocusMode) toolbarFocusMode = false
        }
    }

    private var toolbarHadFocus = false

    /** Focus state of the top bar group (from the scaffold). */
    fun onToolbarFocusChanged(hasFocus: Boolean) {
        if (hasFocus) {
            toolbarHadFocus = true
            return
        }
        if (toolbarHadFocus && toolbarFocusMode) {
            // Focus left the bar by itself (e.g. D-pad moved out of it): back to the pointer.
            toolbarFocusMode = false
        }
        toolbarHadFocus = false
    }

    fun show() {
        accumulated = 0
        if (toolbarHidden) {
            toolbarHidden = false
            lastToggleMs = SystemClock.uptimeMillis()
        }
    }

    fun hide() {
        if (!autoHideAllowed || toolbarFocusMode) return
        if (!toolbarHidden) {
            toolbarHidden = true
            lastToggleMs = SystemClock.uptimeMillis()
        }
    }

    /** Root document scroll change reported by Gecko (UI thread). */
    fun onRootScroll(tabId: String, oldY: Int, newY: Int) {
        if (tabId != activeTabId) return
        if (newY <= 0) {
            show()
            return
        }
        // Ignore the scroll adjustments caused by our own resize (e.g. at the page bottom).
        if (SystemClock.uptimeMillis() - lastToggleMs < SETTLE_MS) {
            accumulated = 0
            return
        }
        val d = newY - oldY
        if (d == 0) return
        if ((d > 0) != (accumulated > 0)) accumulated = 0
        accumulated += d
        if (accumulated > THRESHOLD_PX) {
            accumulated = 0
            hide()
        } else if (accumulated < -THRESHOLD_PX) {
            accumulated = 0
            show()
        }
    }

    /** A scroll request from the TV remote (pointer edge, Channel/Page keys). */
    fun onScrollIntent(dy: Float) {
        if (dy < 0f) show() else if (dy > 0f) hide()
    }

    /** Moves D-pad focus into the bar. Returns true when the bar took focus. */
    fun enterToolbarFocus(): Boolean {
        if (!autoHideAllowed) return false
        show()
        val ok = runCatching { toolbarFocusRequester.requestFocus() }.isSuccess
        toolbarFocusMode = ok
        return ok
    }

    fun exitToolbarFocus() {
        if (!toolbarFocusMode) return
        toolbarFocusMode = false
        runCatching { clearFocusHook?.invoke() }
    }

    fun reset() {
        accumulated = 0
        toolbarHidden = false
        if (toolbarFocusMode) exitToolbarFocus()
    }
}

/**
 * Slot for the auto-hiding top chrome: reports zero height while hidden (one resize) and slides
 * the bar on a layer, so it overlaps the page during the animation instead of resizing it.
 */
internal fun Modifier.tvAutoHideSlot(hidden: Boolean): Modifier = composed {
    val progress by animateFloatAsState(
        targetValue = if (hidden) 1f else 0f,
        animationSpec = tween(durationMillis = 190),
        label = "tvToolbarHide"
    )
    this.layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val slotHeight = if (hidden) 0 else placeable.height
        layout(placeable.width, slotHeight) {
            placeable.placeWithLayer(0, 0) {
                translationY = -placeable.height * progress
                alpha = if (progress >= 0.999f) 0f else 1f
            }
        }
    }
}
