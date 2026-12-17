package com.bansify.browser.ui.tv

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode

/**
 * Scrolls native Compose screens (Home / new tab page, Settings and other overlays) for the TV
 * virtual pointer.
 *
 * Compose on the TV boxes ignores synthetic mouse-wheel events dispatched into the decor view,
 * so this drives the screens with a synthetic one-finger touch drag instead: the finger moves
 * opposite to the scroll direction at the requested speed, restarts near the screen edge, and
 * every drag ends with ACTION_CANCEL. A cancelled drag never flings (Compose stops the drag
 * with zero velocity, so scrolling stops the instant the key is released) and never turns into
 * a click on whatever sits under the finger.
 */
internal class TvNativeTouchScroller {
    private var root: View? = null
    private var active = false
    private var downTime = 0L
    private var fingerX = 0f
    private var fingerY = 0f
    private var vertical = true
    private var dirSign = 0
    private var lastEventMs = 0L

    // One-shot (Channel/Page key) drags.
    private var stepRemaining = 0f
    private var stepTick: Runnable? = null

    private fun dispatch(action: Int, x: Float, y: Float, eventTime: Long) {
        val target = root ?: return
        val ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        try {
            target.dispatchTouchEvent(ev)
        } catch (_: Throwable) {
        } finally {
            ev.recycle()
        }
    }

    private fun begin(view: View, cursorWinX: Float, cursorWinY: Float, isVertical: Boolean, sign: Int) {
        val w = view.width.toFloat().coerceAtLeast(1f)
        val h = view.height.toFloat().coerceAtLeast(1f)
        root = view
        vertical = isVertical
        dirSign = sign
        if (isVertical) {
            fingerX = cursorWinX.coerceIn(w * 0.08f, w * 0.92f)
            // Scrolling down moves the finger up, so start low; scrolling up starts high.
            fingerY = if (sign > 0) h * 0.75f else h * 0.30f
        } else {
            fingerY = cursorWinY.coerceIn(h * 0.12f, h * 0.88f)
            fingerX = if (sign > 0) w * 0.75f else w * 0.25f
        }
        val now = SystemClock.uptimeMillis()
        downTime = now
        lastEventMs = now
        active = true
        dispatch(MotionEvent.ACTION_DOWN, fingerX, fingerY, now)
    }

    /** Ends the current drag with zero velocity (no fling, no click). */
    fun end() {
        if (!active) return
        active = false
        val now = SystemClock.uptimeMillis().coerceAtLeast(lastEventMs)
        dispatch(MotionEvent.ACTION_CANCEL, fingerX, fingerY, now)
    }

    /** Stops everything, including a running Channel-key step. */
    fun stop() {
        stepTick?.let { r -> runCatching { root?.removeCallbacks(r) } }
        stepTick = null
        stepRemaining = 0f
        end()
    }

    /**
     * Moves the content by [delta] px along the active axis (positive = reveal content further
     * down / right). Returns false when the finger reached the screen edge and the drag ended.
     */
    private fun moveBy(delta: Float): Boolean {
        val view = root ?: return false
        val w = view.width.toFloat().coerceAtLeast(1f)
        val h = view.height.toFloat().coerceAtLeast(1f)
        if (vertical) fingerY -= delta else fingerX -= delta
        val now = SystemClock.uptimeMillis().coerceAtLeast(lastEventMs + 1)
        lastEventMs = now
        dispatch(MotionEvent.ACTION_MOVE, fingerX, fingerY, now)
        val pos = if (vertical) fingerY / h else fingerX / w
        if (pos <= 0.12f || pos >= 0.88f) {
            end()
            return false
        }
        return true
    }

    /** Continuous edge-hold scrolling for one frame: ([vx], [vy]) px per second, [dt] seconds. */
    fun frame(view: View, cursorWinX: Float, cursorWinY: Float, vx: Float, vy: Float, dt: Float) {
        if (stepTick != null) {
            stepTick?.let { r -> runCatching { root?.removeCallbacks(r) } }
            stepTick = null
            stepRemaining = 0f
        }
        val isVertical = vy != 0f
        val v = if (isVertical) vy else vx
        if (v == 0f) {
            end()
            return
        }
        val sign = if (v > 0f) 1 else -1
        if (active && (root !== view || vertical != isVertical || dirSign != sign)) end()
        if (!active) {
            begin(view, cursorWinX, cursorWinY, isVertical, sign)
            return
        }
        moveBy(v * dt)
    }

    /** One-shot smooth scroll by ([dx], [dy]) px (Channel/Page keys, HUD buttons). */
    fun step(view: View, cursorWinX: Float, cursorWinY: Float, dx: Float, dy: Float) {
        val isVertical = dy != 0f
        val d = if (isVertical) dy else dx
        if (d == 0f) return
        val sign = if (d > 0f) 1 else -1
        if (active && (root !== view || vertical != isVertical || dirSign != sign)) {
            stop()
        }
        if (!active) {
            begin(view, cursorWinX, cursorWinY, isVertical, sign)
            // The first touch-slop of movement only starts the drag.
            stepRemaining = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat() + 2f
        }
        stepRemaining += kotlin.math.abs(d)
        if (stepTick == null) {
            val tick = object : Runnable {
                override fun run() {
                    if (stepTick !== this) return
                    if (!active) {
                        if (stepRemaining > 1f) {
                            begin(view, cursorWinX, cursorWinY, vertical, dirSign)
                            view.postOnAnimation(this)
                        } else {
                            stepTick = null
                        }
                        return
                    }
                    if (stepRemaining <= 0.5f) {
                        stepTick = null
                        stepRemaining = 0f
                        end()
                        return
                    }
                    // Ease-out: big moves first, settling over ~10 frames.
                    val move = (stepRemaining * 0.26f).coerceAtLeast(6f).coerceAtMost(stepRemaining)
                    stepRemaining -= move
                    moveBy(move * dirSign)
                    view.postOnAnimation(this)
                }
            }
            stepTick = tick
            view.postOnAnimation(tick)
        }
    }
}

/**
 * Read-only queries over the Compose semantics tree, used by the pointer to know whether it is
 * over something clickable and to snap to a nearby button on native screens.
 */
internal object TvComposeSemantics {

    private fun findRoots(v: View, out: MutableList<RootForTest>) {
        if (v.visibility != View.VISIBLE) return
        if (v is RootForTest) {
            out.add(v)
            return
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) findRoots(v.getChildAt(i), out)
    }

    private class Hit(val bounds: Rect, val index: Int)

    /**
     * Collects clickable nodes on the top-most surface under ([x], [y]) (window coordinates).
     * A surface is approximated as the last (top-most) large node containing the point; nodes
     * laid out before it are treated as covered.
     */
    private fun clickables(decor: View, x: Float, y: Float): List<Hit> {
        val roots = ArrayList<RootForTest>(2)
        findRoots(decor, roots)
        if (roots.isEmpty()) return emptyList()
        val screenArea = (decor.width.toFloat() * decor.height.toFloat()).coerceAtLeast(1f)
        val all = ArrayList<Hit>(64)
        var coverIndex = -1
        var index = 0
        for (root in roots) {
            val start = runCatching { root.semanticsOwner.unmergedRootSemanticsNode }.getOrNull() ?: continue
            val stack = ArrayDeque<SemanticsNode>()
            stack.addLast(start)
            var guard = 0
            while (stack.isNotEmpty() && guard < 4000) {
                guard++
                val node = stack.removeLast()
                val i = index++
                val b = runCatching { node.boundsInWindow }.getOrNull()
                if (b != null && b.width > 1f && b.height > 1f) {
                    if (i > 0 && b.contains(androidx.compose.ui.geometry.Offset(x, y)) &&
                        b.width * b.height >= screenArea * 0.45f
                    ) {
                        coverIndex = i
                    }
                    val clickable = runCatching { node.config.contains(SemanticsActions.OnClick) }.getOrDefault(false)
                    if (clickable && b.width * b.height < screenArea * 0.45f) all.add(Hit(b, i))
                }
                val kids = runCatching { node.children }.getOrNull() ?: emptyList()
                // Push in reverse so children pop in layout order (pre-order traversal).
                for (k in kids.indices.reversed()) stack.addLast(kids[k])
            }
        }
        return if (coverIndex < 0) all else all.filter { it.index > coverIndex }
    }

    /** True when ([x], [y]) is over a clickable element of a native screen. */
    fun isOverClickable(decor: View, x: Float, y: Float): Boolean = runCatching {
        clickables(decor, x, y).any { it.bounds.contains(androidx.compose.ui.geometry.Offset(x, y)) }
    }.getOrDefault(false)

    /** Center of the nearest clickable within [radius] px, or null (also null when already over one). */
    fun nearestClickableCenter(decor: View, x: Float, y: Float, radius: Float): androidx.compose.ui.geometry.Offset? =
        runCatching {
            val hits = clickables(decor, x, y)
            val p = androidx.compose.ui.geometry.Offset(x, y)
            if (hits.any { it.bounds.contains(p) }) return@runCatching null
            var best: Hit? = null
            var bestD = Float.MAX_VALUE
            for (h in hits) {
                val dx = maxOf(h.bounds.left - x, 0f, x - h.bounds.right)
                val dy = maxOf(h.bounds.top - y, 0f, y - h.bounds.bottom)
                val d = kotlin.math.sqrt(dx * dx + dy * dy)
                if (d < bestD) {
                    bestD = d
                    best = h
                }
            }
            val b = best ?: return@runCatching null
            if (bestD > radius) return@runCatching null
            // Move only as far as needed to land safely inside the target.
            val inset = minOf(b.bounds.width, b.bounds.height) * 0.3f
            androidx.compose.ui.geometry.Offset(
                x.coerceIn(b.bounds.left + inset, b.bounds.right - inset),
                y.coerceIn(b.bounds.top + inset, b.bounds.bottom - inset)
            )
        }.getOrNull()
}
