package com.bansify.browser.ui.tv

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester

/**
 * Android TV browsing chrome state: auto-hiding top bar and D-pad focus inside the bar.
 *
 * The bar is drawn as an OVERLAY above a fixed, full-height GeckoView: the page view is never
 * resized or translated (resizing made the weak TV box show a black strip at the bottom until
 * Gecko repainted). Showing/hiding only animates the bar's translationY + alpha on a graphics
 * layer, so nothing relayouts and the page never jumps.
 *
 * The bar hides while the page scrolls down and comes back on any scroll up, with hysteresis so
 * small scrolls or key-repeat jitter never make it flicker. Hiding never happens on Home,
 * overlays (Settings...), menus, the omnibox or while the keyboard is open: [autoHideAllowed]
 * is kept up to date by the main scaffold.
 */
object TvChrome {
    /** True while the top bar is hidden by scrolling. */
    var toolbarHidden by mutableStateOf(false)
        private set

    /** True while D-pad focus is inside the top bar (pointer parked and hidden). */
    var toolbarFocusMode by mutableStateOf(false)
        private set

    /** 1 = bar fully shown, 0 = fully hidden. Animated by the scaffold (~220ms). */
    val barShown = Animatable(1f)

    /** Measured height of the overlay bar in px. */
    var toolbarHeightPx by mutableIntStateOf(0)

    /**
     * True while the bar overlays the main browsing page (TV, web page, nothing on top). The
     * pointer then treats the bar's visible height as the top of the page.
     */
    @Volatile
    var overlayInsetActive: Boolean = false

    /** Visible bar height over the page right now, in px (0 when not overlaying). */
    fun overlayInsetPx(): Float =
        if (overlayInsetActive) toolbarHeightPx * barShown.value.coerceIn(0f, 1f) else 0f

    /** Whether hiding is currently allowed (TV, browsing a web page, nothing open on top). */
    @Volatile
    var autoHideAllowed: Boolean = false
        private set

    /** Tab whose root scroll drives the bar. */
    @Volatile
    var activeTabId: String? = null

    val toolbarFocusRequester = FocusRequester()

    /** The address pill of the TV bar: D-pad focus lands here first when entering the bar. */
    val omniboxFocusRequester = FocusRequester()

    /**
     * Called whenever bar focus mode ends, with true when focus should go back to the page.
     * The pointer controller uses it to make the page view focusable again.
     */
    @Volatile
    var onFocusModeEnded: ((returnToPage: Boolean) -> Unit)? = null

    /** Called right before bar focus mode starts (takes Android view focus off the page). */
    @Volatile
    var onFocusModeStarting: (() -> Unit)? = null

    private fun endFocusMode(returnToPage: Boolean) {
        if (!toolbarFocusMode) return
        toolbarFocusMode = false
        runCatching { onFocusModeEnded?.invoke(returnToPage) }
    }

    /** Clears Compose focus (set by the scaffold). */
    @Volatile
    var clearFocusHook: (() -> Unit)? = null

    // ---- Hysteresis ----
    private var accumulated = 0
    private var lastToggleMs = 0L
    private var intentSign = 0
    private var intentSinceMs = 0L
    private var lastIntentMs = 0L

    /** Root-scroll distance (px) that must build up in one direction before hiding / showing. */
    private const val HIDE_AFTER_PX = 48
    private const val SHOW_AFTER_PX = 32
    /** Single deltas this small (jitter, sub-pixel APZ updates) are ignored entirely. */
    private const val JITTER_PX = 2
    /** Minimum time between two toggles, so key-repeat can never make the bar flicker. */
    private const val MIN_TOGGLE_GAP_MS = 320L
    /** A held remote scroll must keep its direction this long before the bar reacts. */
    private const val INTENT_HOLD_MS = 120L

    fun setAutoHideAllowed(allowed: Boolean) {
        autoHideAllowed = allowed
        if (!allowed) {
            accumulated = 0
            if (toolbarHidden) toolbarHidden = false
            // Something opened on top (omnibox, menu, settings): it owns focus now.
            endFocusMode(returnToPage = false)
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
            // Focus left the bar by itself (e.g. D-pad moved out of it): back to the page.
            endFocusMode(returnToPage = false)
        }
        toolbarHadFocus = false
    }

    private fun canToggle(): Boolean = SystemClock.uptimeMillis() - lastToggleMs >= MIN_TOGGLE_GAP_MS

    /** Shows the bar now (navigation, focus entry, overlays). */
    fun show() {
        accumulated = 0
        if (toolbarHidden) {
            toolbarHidden = false
            lastToggleMs = SystemClock.uptimeMillis()
        }
    }

    private fun showFromScroll() {
        accumulated = 0
        if (toolbarHidden && canToggle()) {
            toolbarHidden = false
            lastToggleMs = SystemClock.uptimeMillis()
        }
    }

    private fun hideFromScroll() {
        accumulated = 0
        if (!autoHideAllowed || toolbarFocusMode) return
        if (!toolbarHidden && canToggle()) {
            toolbarHidden = true
            lastToggleMs = SystemClock.uptimeMillis()
        }
    }

    /** Root document scroll change reported by Gecko (UI thread). */
    fun onRootScroll(tabId: String, oldY: Int, newY: Int) {
        if (tabId != activeTabId) return
        if (newY <= 0) {
            showFromScroll()
            return
        }
        val d = newY - oldY
        if (kotlin.math.abs(d) <= JITTER_PX) return
        if ((d > 0) != (accumulated > 0)) accumulated = 0
        accumulated += d
        if (accumulated >= HIDE_AFTER_PX) {
            hideFromScroll()
        } else if (accumulated <= -SHOW_AFTER_PX) {
            showFromScroll()
        }
    }

    /**
     * A scroll request from the TV remote. [continuous] = edge hold (called every frame; the
     * direction has to hold for a moment), otherwise a single Channel/Page key step.
     */
    fun onScrollIntent(dy: Float, continuous: Boolean = false) {
        val sign = if (dy > 0f) 1 else if (dy < 0f) -1 else 0
        if (sign == 0) return
        val now = SystemClock.uptimeMillis()
        if (continuous) {
            if (sign != intentSign || now - lastIntentMs > 220L) {
                intentSign = sign
                intentSinceMs = now
            }
            lastIntentMs = now
            if (now - intentSinceMs < INTENT_HOLD_MS) return
        }
        if (sign < 0) showFromScroll() else hideFromScroll()
    }

    /** Moves D-pad focus into the bar. Returns true when the bar took focus. */
    fun enterToolbarFocus(): Boolean {
        if (!autoHideAllowed) return false
        show()
        // Android view focus must leave the GeckoView first, otherwise the Compose view never
        // receives the D-pad keys (they go to the focused page) even though the pill looks focused.
        runCatching { onFocusModeStarting?.invoke() }
        toolbarHadFocus = false
        toolbarFocusMode = true
        val ok = runCatching { omniboxFocusRequester.requestFocus() }.isSuccess ||
            runCatching { toolbarFocusRequester.requestFocus() }.isSuccess
        if (!ok) endFocusMode(returnToPage = true)
        return ok
    }

    fun exitToolbarFocus() {
        if (!toolbarFocusMode) return
        endFocusMode(returnToPage = true)
        runCatching { clearFocusHook?.invoke() }
    }
}
