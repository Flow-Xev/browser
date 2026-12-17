package com.bansify.browser.ui.tv

import android.graphics.RectF
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import com.bansify.browser.browser.gecko.EngineCookieSyncBridge
import com.bansify.browser.browser.gecko.GeckoSessionRegistry
import java.lang.ref.WeakReference
import org.mozilla.geckoview.GeckoView

/**
 * Direct, reliable page scrolling for the Android TV virtual pointer.
 *
 * The previous implementation injected an ACTION_SCROLL MotionEvent into the activity decor
 * view at the pointer position. Two things broke it on real TV boxes:
 *  1. The event has to travel through Compose's AndroidView interop to reach the GeckoView,
 *     which does not reliably forward generic (wheel) motion events to the hosted View.
 *  2. Edge scrolling fires when the pointer sits at the very top of the screen, which is the
 *     browser toolbar, not the page, so the wheel event hit the toolbar and nothing scrolled.
 *
 * This helper finds the visible [GeckoView] under (or nearest to) the pointer and feeds the
 * wheel event straight into its APZ [org.mozilla.geckoview.PanZoomController], with the point
 * clamped into the page area. APZ hit-tests that point, so nested scroll containers
 * (overflow:auto divs, app shells like Gmail/YouTube) scroll too, handing off to the
 * document when they reach their end.
 */
internal object TvWebScroller {

    private var cachedView: WeakReference<GeckoView>? = null
    private var cachedAtMs: Long = 0L
    private val loc = IntArray(2)

    private fun isUsable(view: GeckoView): Boolean {
        if (!view.isAttachedToWindow || !view.isShown) return false
        if (view.width <= 1 || view.height <= 1) return false
        val session = view.session ?: return false
        return session.isOpen
    }

    /** Window-space bounds of [view]. */
    fun boundsInWindow(view: View, out: RectF = RectF()): RectF {
        view.getLocationInWindow(loc)
        out.set(
            loc[0].toFloat(),
            loc[1].toFloat(),
            (loc[0] + view.width).toFloat(),
            (loc[1] + view.height).toFloat()
        )
        return out
    }

    /**
     * Finds the visible GeckoView that contains ([winX], [winY]) in window coordinates, or the
     * largest visible GeckoView when the point lies outside every page (e.g. over the toolbar).
     */
    fun findTarget(root: View?, winX: Float, winY: Float): GeckoView? {
        root ?: return null
        val now = SystemClock.uptimeMillis()
        cachedView?.get()?.let { cached ->
            if (now - cachedAtMs < 350L && isUsable(cached)) return cached
        }
        var containing: GeckoView? = null
        var largest: GeckoView? = null
        var largestArea = 0L
        val tmp = RectF()

        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is GeckoView) {
                if (isUsable(v)) {
                    boundsInWindow(v, tmp)
                    // Later views in traversal order draw on top, so the last hit wins.
                    if (tmp.contains(winX, winY)) containing = v
                    val area = v.width.toLong() * v.height.toLong()
                    if (area > largestArea) {
                        largestArea = area
                        largest = v
                    }
                }
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)

        val result = containing ?: largest
        cachedView = result?.let { WeakReference(it) }
        cachedAtMs = now
        return result
    }

    fun invalidateCache() {
        cachedView = null
        cachedAtMs = 0L
    }

    /** Root document scrollY for the session shown in [view] (0 when unknown). */
    fun rootScrollY(view: GeckoView): Int {
        val session = view.session ?: return 0
        return runCatching {
            GeckoSessionRegistry.getAllManaged().firstOrNull { it.session === session }?.scrollY ?: 0
        }.getOrDefault(0)
    }

    /**
     * Scrolls the content of [view] under window point ([winX], [winY]) by ([dxPx], [dyPx])
     * device pixels (positive = reveal content further down / right).
     * Returns true when the event was delivered to Gecko.
     */
    fun scroll(view: GeckoView, winX: Float, winY: Float, dxPx: Float, dyPx: Float): Boolean {
        if (dxPx == 0f && dyPx == 0f) return true
        val session = view.session ?: return false
        if (!session.isOpen) return false
        val bounds = boundsInWindow(view)
        val inset = 6f
        val localX = (winX - bounds.left).coerceIn(inset, (view.width - inset).coerceAtLeast(inset))
        val localY = (winY - bounds.top).coerceIn(inset, (view.height - inset).coerceAtLeast(inset))

        return runCatching {
            val pzc = session.panZoomController
            val factor = pzc.scrollFactor.takeIf { it > 0.5f } ?: 64f
            val now = SystemClock.uptimeMillis()
            val props = arrayOf(MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            })
            val coords = arrayOf(MotionEvent.PointerCoords().apply {
                x = localX
                y = localY
                // GeckoView negates wheel axes on Android (ui.scrolling.negate_wheel_scroll),
                // so a negative axis value scrolls content down / right.
                setAxisValue(MotionEvent.AXIS_VSCROLL, -dyPx / factor)
                setAxisValue(MotionEvent.AXIS_HSCROLL, -dxPx / factor)
            })
            val ev = MotionEvent.obtain(
                now, now, MotionEvent.ACTION_SCROLL,
                1, props, coords, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_MOUSE, 0
            )
            try {
                pzc.onMotionEvent(ev)
            } finally {
                ev.recycle()
            }
            true
        }.getOrElse {
            // Last resort: APZ root scroll (does not reach nested scroll containers).
            runCatching {
                session.panZoomController.scrollBy(
                    org.mozilla.geckoview.ScreenLength.fromPixels(dxPx.toDouble()),
                    org.mozilla.geckoview.ScreenLength.fromPixels(dyPx.toDouble()),
                    org.mozilla.geckoview.PanZoomController.SCROLL_BEHAVIOR_AUTO
                )
                true
            }.getOrDefault(false)
        }
    }

    // ---------------------------------------------------------------------------------------
    // DOM-aware scrolling through the built-in bridge extension (tv_scroll.js).
    //
    // APZ wheel events only scroll what Gecko hit-tests under the point. On SPA pages such as
    // chatgpt.com the window never scrolls, the message list is an inner overflow:auto div and
    // fixed headers / composers sit on top of it, so a wheel event at the pointer often lands
    // on something that cannot scroll. The content script walks every element stacked under
    // the pointer, then the document, then the largest visible scroller, and scrolls that.
    // APZ wheel stays as the fallback whenever the script is not present or finds nothing.
    // ---------------------------------------------------------------------------------------

    private var lastJsSendMs = 0L
    private var lastJsVx = 0f
    private var lastJsVy = 0f
    private var jsStreamActive = false
    /** First tv_scroll sequence number of the current edge hold (acks before it are stale). */
    private var holdFirstSeq = Int.MAX_VALUE
    private var holdStartedAtMs = 0L
    private var streamView: WeakReference<GeckoView>? = null

    /** True when the page script recently confirmed that the current hold really scrolls. */
    fun jsScrollConfirmedRecently(): Boolean {
        val now = SystemClock.uptimeMillis()
        return jsStreamActive &&
            EngineCookieSyncBridge.lastTvScrollAckSeq >= holdFirstSeq &&
            EngineCookieSyncBridge.lastTvScrollAckScrolled &&
            now - EngineCookieSyncBridge.lastTvScrollAckMs < 450L
    }

    private fun managedFor(view: GeckoView): GeckoSessionRegistry.ManagedGeckoSession? {
        val session = view.session ?: return null
        return runCatching {
            GeckoSessionRegistry.getAllManaged().firstOrNull { it.session === session }
        }.getOrNull()
    }

    private fun sign(v: Float): Int = if (v > 0f) 1 else if (v < 0f) -1 else 0

    /**
     * Continuous edge scroll for one frame. [vxPx]/[vyPx] are device px per second, [dtSec] the
     * frame time and [holdStartMs] the uptime when this edge hold began.
     */
    fun edgeScrollFrame(
        view: GeckoView,
        winX: Float,
        winY: Float,
        vxPx: Float,
        vyPx: Float,
        dtSec: Float,
        holdStartMs: Long
    ) {
        val now = SystemClock.uptimeMillis()
        streamView = WeakReference(view)
        val managed = managedFor(view)
        val width = view.width.coerceAtLeast(1).toFloat()
        val height = view.height.coerceAtLeast(1).toFloat()
        var jsSent = false
        if (holdStartedAtMs != holdStartMs) {
            holdStartedAtMs = holdStartMs
            holdFirstSeq = Int.MAX_VALUE
        }
        if (managed != null && EngineCookieSyncBridge.isPortConnected) {
            val directionChanged = sign(vxPx) != sign(lastJsVx) || sign(vyPx) != sign(lastJsVy)
            if (!jsStreamActive || directionChanged || now - lastJsSendMs >= 70L) {
                val bounds = boundsInWindow(view)
                jsSent = EngineCookieSyncBridge.tvScroll(
                    tabId = managed.tabId,
                    targetUrl = managed.url.value,
                    isIncognito = managed.isIncognito,
                    fx = ((winX - bounds.left) / width).coerceIn(0f, 1f),
                    fy = ((winY - bounds.top) / height).coerceIn(0f, 1f),
                    vxFrac = vxPx / width,
                    vyFrac = vyPx / height,
                    ttlMs = 240
                )
                if (jsSent) {
                    if (holdFirstSeq == Int.MAX_VALUE || directionChanged) {
                        holdFirstSeq = EngineCookieSyncBridge.lastTvScrollSentSeq
                    }
                    lastJsSendMs = now
                    lastJsVx = vxPx
                    lastJsVy = vyPx
                    jsStreamActive = true
                }
            } else {
                jsSent = true
            }
        }
        val ackMs = EngineCookieSyncBridge.lastTvScrollAckMs
        val ackForThisHold = EngineCookieSyncBridge.lastTvScrollAckSeq >= holdFirstSeq
        val jsConfirmed = jsSent && ackForThisHold && now - ackMs < 700L &&
            EngineCookieSyncBridge.lastTvScrollAckScrolled
        // Give the page script a short head start before falling back to APZ, so the two never
        // scroll the same thing at once (doubled speed) on a slow box.
        val waitingForFirstAck = jsSent && !ackForThisHold && now - holdStartMs < 380L
        if (!jsConfirmed && !waitingForFirstAck) {
            scroll(view, winX, winY, vxPx * dtSec, vyPx * dtSec)
        }
    }

    /** Ends a continuous edge scroll started by [edgeScrollFrame]. */
    fun stopEdgeScroll(view: GeckoView?) {
        holdFirstSeq = Int.MAX_VALUE
        holdStartedAtMs = 0L
        if (!jsStreamActive) return
        jsStreamActive = false
        lastJsVx = 0f
        lastJsVy = 0f
        val target = view ?: streamView?.get() ?: return
        val managed = managedFor(target) ?: return
        EngineCookieSyncBridge.tvScroll(
            tabId = managed.tabId,
            targetUrl = managed.url.value,
            isIncognito = managed.isIncognito,
            fx = 0.5f,
            fy = 0.5f,
            vxFrac = 0f,
            vyFrac = 0f,
            ttlMs = 80
        )
    }

    /** One-shot scroll (channel / page keys, HUD buttons) by ([dxPx], [dyPx]) device pixels. */
    fun stepScroll(view: GeckoView, winX: Float, winY: Float, dxPx: Float, dyPx: Float) {
        val managed = managedFor(view)
        val width = view.width.coerceAtLeast(1).toFloat()
        val height = view.height.coerceAtLeast(1).toFloat()
        val sentAt = SystemClock.uptimeMillis()
        val bounds = boundsInWindow(view)
        val sent = managed != null && EngineCookieSyncBridge.isPortConnected &&
            EngineCookieSyncBridge.tvScroll(
                tabId = managed.tabId,
                targetUrl = managed.url.value,
                isIncognito = managed.isIncognito,
                fx = ((winX - bounds.left) / width).coerceIn(0f, 1f),
                fy = ((winY - bounds.top) / height).coerceIn(0f, 1f),
                dxFrac = dxPx / width,
                dyFrac = dyPx / height,
                step = true
            )
        if (!sent) {
            scroll(view, winX, winY, dxPx, dyPx)
            return
        }
        val sentSeq = EngineCookieSyncBridge.lastTvScrollSentSeq
        view.postDelayed({
            val ackSeq = EngineCookieSyncBridge.lastTvScrollAckSeq
            val answered = ackSeq >= sentSeq && EngineCookieSyncBridge.lastTvScrollAckMs >= sentAt
            if (!answered || !EngineCookieSyncBridge.lastTvScrollAckScrolled) {
                scroll(view, winX, winY, dxPx, dyPx)
            }
        }, 380L)
    }
}
