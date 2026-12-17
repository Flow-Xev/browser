package com.bansify.browser.ui.gecko

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.bansify.browser.browser.gecko.GeckoContextMenuBridge
import com.bansify.browser.browser.gecko.GeckoRuntimeProvider
import com.bansify.browser.browser.gecko.GeckoSessionRegistry
import com.bansify.browser.data.BrowserSettings
import com.bansify.browser.data.BrowserTab
import com.bansify.browser.feedback.BansifyFeedback
import com.bansify.browser.feedback.SoundEvent
import com.bansify.browser.ui.screens.settings.BansifyTokens
import com.bansify.browser.ui.theme.LocalIsDarkBrowserTheme
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.PanZoomController

/**
 * [GeckoView] subclass that inspects Gecko's APZ [PanZoomController.InputResultDetail] on every
 * gesture so nested scrollable containers (`overflow: auto`, extension dashboards, iframes, or
 * custom JS scrollers) cleanly block pull-to-refresh when content can still scroll upward.
 */
internal class BansifyGeckoView(context: Context) : GeckoView(context) {
    @Volatile
    var apzDetailReceived: Boolean = false
        private set

    @Volatile
    var apzBlocksPullRefresh: Boolean = false
        private set

    private var activeGestureToken: Int = 0

    fun beginGestureTracking() {
        activeGestureToken++
        apzDetailReceived = false
        apzBlocksPullRefresh = true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (session == null) return false
        val mask = event.actionMasked
        if (mask == MotionEvent.ACTION_DOWN) {
            beginGestureTracking()
        }
        val token = activeGestureToken
        if (mask == MotionEvent.ACTION_DOWN || (mask == MotionEvent.ACTION_MOVE && !apzDetailReceived)) {
            onTouchEventForDetailResult(event).accept(
                { detail ->
                    if (token == activeGestureToken && detail != null) {
                        apzDetailReceived = true
                        val handled = detail.handledResult()
                        val scrollableDirs = detail.scrollableDirections()
                        val canInnerScrollUp =
                            (scrollableDirs and PanZoomController.SCROLLABLE_FLAG_TOP) != 0
                        apzBlocksPullRefresh =
                            handled == PanZoomController.INPUT_RESULT_HANDLED_CONTENT ||
                                handled == PanZoomController.INPUT_RESULT_IGNORED ||
                                canInnerScrollUp
                    }
                },
                { _ ->
                    if (token == activeGestureToken) {
                        apzDetailReceived = true
                        apzBlocksPullRefresh = false
                    }
                }
            )
            return true
        }
        return super.onTouchEvent(event)
    }
}

private fun isPullRefreshDisabledUrl(url: String): Boolean {
    val clean = url.trim().lowercase()
    return clean.startsWith("moz-extension://") ||
        clean.startsWith("about:") ||
        clean.startsWith("data:") ||
        clean.startsWith("chrome:") ||
        clean.startsWith("resource:")
}

/**
 * Custom [FrameLayout] hosting a [BansifyGeckoView] and intercepting only deliberate downward
 * pull-to-refresh gestures started while the Gecko page is strictly at the top and not inside a
 * scrollable container or extension dashboard.
 */
internal class PullRefreshGeckoLayout(
    context: Context,
    useTextureView: Boolean = false
) : FrameLayout(context) {

    private val touchSlop: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val density: Float = context.resources.displayMetrics.density
    val triggerDistancePx: Float = 96f * density
    private val maxPullDistancePx: Float = 156f * density

    val geckoView: BansifyGeckoView = BansifyGeckoView(context).apply {
        layoutParams = LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        if (useTextureView) {
            setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)
        }
        isFocusable = true
        isFocusableInTouchMode = true
    }

    var pullRefreshEnabled: Boolean = true
    var isAtTopProvider: () -> Boolean = { true }
    var onPullChanged: ((pullPx: Float, armed: Boolean) -> Unit)? = null
    var onRefreshTriggered: (() -> Unit)? = null

    private var downX: Float = 0f
    private var downY: Float = 0f
    private var dragOriginY: Float = 0f
    private var eligibleForPull: Boolean = false
    private var isBeingDragged: Boolean = false
    private var currentPullPx: Float = 0f
    private var wasArmedInGesture: Boolean = false

    init {
        addView(geckoView)
    }

    private fun canInterceptPullNow(): Boolean {
        if (!pullRefreshEnabled) return false
        if (!isAtTopProvider()) return false
        if (geckoView.apzDetailReceived && geckoView.apzBlocksPullRefresh) return false
        return true
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isBeingDragged = false
                currentPullPx = 0f
                wasArmedInGesture = false
                downX = ev.x
                downY = ev.y
                eligibleForPull = pullRefreshEnabled && ev.pointerCount == 1 && isAtTopProvider()
                onPullChanged?.invoke(0f, false)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                eligibleForPull = false
                isBeingDragged = false
                currentPullPx = 0f
                onPullChanged?.invoke(0f, false)
            }

            MotionEvent.ACTION_MOVE -> {
                if (!eligibleForPull) return false
                if (ev.pointerCount > 1 || !canInterceptPullNow()) {
                    eligibleForPull = false
                    return false
                }
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (dy < -touchSlop * 0.4f || (abs(dx) > touchSlop && abs(dx) * 1.25f > dy)) {
                    eligibleForPull = false
                    return false
                }
                if (dy > touchSlop * 2.0f && dy > abs(dx) * 1.8f) {
                    // Wait until Gecko APZ reports whether the touched node is a scrollable
                    // inner container (e.g. dashboard/SPA scroller) before stealing the gesture.
                    if (!geckoView.apzDetailReceived) {
                        return false
                    }
                    if (!canInterceptPullNow()) {
                        eligibleForPull = false
                        return false
                    }
                    isBeingDragged = true
                    dragOriginY = ev.y
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                eligibleForPull = false
                isBeingDragged = false
            }
        }
        return isBeingDragged
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!isBeingDragged) return super.onTouchEvent(ev)
        if (!canInterceptPullNow()) {
            resetPullState()
            return false
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val rawDelta = (ev.y - dragOriginY).coerceAtLeast(0f)
                currentPullPx = (rawDelta * 0.48f).coerceIn(0f, maxPullDistancePx)
                val armed = currentPullPx >= triggerDistancePx
                if (armed && !wasArmedInGesture) {
                    wasArmedInGesture = true
                    BansifyFeedback.event(SoundEvent.PULL_ARMED)
                } else if (!armed && wasArmedInGesture) {
                    wasArmedInGesture = false
                }
                onPullChanged?.invoke(currentPullPx, armed)
                return true
            }

            MotionEvent.ACTION_UP -> {
                val trigger = currentPullPx >= triggerDistancePx
                resetPullState()
                if (trigger) {
                    BansifyFeedback.event(SoundEvent.PULL_REFRESH)
                    onRefreshTriggered?.invoke()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                resetPullState()
                return true
            }
        }
        return true
    }

    private fun resetPullState() {
        eligibleForPull = false
        isBeingDragged = false
        currentPullPx = 0f
        wasArmedInGesture = false
        onPullChanged?.invoke(0f, false)
    }
}

/**
 * Isolated Jetpack Compose host for real Mozilla [GeckoView] rendering with Chrome-style
 * pull-to-refresh support.
 */
@Composable
fun GeckoViewContainer(
    activeTab: BrowserTab,
    settings: BrowserSettings,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val runtimeStatus by GeckoRuntimeProvider.status.collectAsState()
    val fullscreenTabId by GeckoContextMenuBridge.fullscreenTabId.collectAsState()
    val isDark = LocalIsDarkBrowserTheme.current
    val density = LocalDensity.current
    val triggerPx = with(density) { 96.dp.toPx() }
    val hiddenOffsetPx = with(density) { (-48).dp.toPx() }
    val restingRefreshOffsetPx = with(density) { 28.dp.toPx() }

    val liveManaged = GeckoSessionRegistry.getManaged(activeTab.id)
    val managedSession = remember(
        activeTab.id,
        activeTab.isIncognito,
        liveManaged
    ) {
        GeckoSessionRegistry.getOrCreate(
            context = context,
            tab = activeTab,
            settings = settings
        )
    }

    if (managedSession == null) {
        Surface(
            modifier = modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Box(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Unable to start GeckoView engine",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Button(
                        onClick = { GeckoSessionRegistry.reload(activeTab.id) }
                    ) {
                        Text("Retry")
                    }
                }
            }
        }
        return
    }

    val liveSessionUrl by managedSession.url.collectAsState()
    val pullRefreshAllowed = remember(activeTab.id, activeTab.url, liveSessionUrl, fullscreenTabId) {
        fullscreenTabId != activeTab.id &&
            !isPullRefreshDisabledUrl(activeTab.url) &&
            !isPullRefreshDisabledUrl(liveSessionUrl)
    }

    var livePullPx by remember(activeTab.id) { mutableFloatStateOf(0f) }
    var isArmed by remember(activeTab.id) { mutableStateOf(false) }
    var isRefreshingSpinner by remember(activeTab.id) { mutableStateOf(false) }
    val animatedOffsetPx = remember(activeTab.id) { Animatable(hiddenOffsetPx) }

    LaunchedEffect(livePullPx, isRefreshingSpinner) {
        if (isRefreshingSpinner) {
            animatedOffsetPx.animateTo(
                targetValue = restingRefreshOffsetPx,
                animationSpec = tween(durationMillis = 180)
            )
            delay(550)
            isRefreshingSpinner = false
            animatedOffsetPx.animateTo(
                targetValue = hiddenOffsetPx,
                animationSpec = tween(durationMillis = 200)
            )
        } else if (livePullPx > 0f) {
            val targetY = (hiddenOffsetPx + livePullPx).coerceAtMost(with(density) { 74.dp.toPx() })
            animatedOffsetPx.snapTo(targetY)
        } else {
            animatedOffsetPx.animateTo(
                targetValue = hiddenOffsetPx,
                animationSpec = tween(durationMillis = 180)
            )
        }
    }

    DisposableEffect(activeTab.id, managedSession) {
        runCatching { managedSession.session.setActive(true) }
        onDispose {
            GeckoSessionRegistry.detachViewIfAttached(managedSession)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            factory = { ctx ->
                PullRefreshGeckoLayout(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    // Never flash black behind a not-yet-painted page area.
                    setBackgroundColor(if (isDark) 0xFF2A2A2E.toInt() else android.graphics.Color.WHITE)
                }
            },
            update = { layout ->
                layout.pullRefreshEnabled = pullRefreshAllowed
                layout.isAtTopProvider = { managedSession.scrollY <= 0 }
                layout.onPullChanged = { pullPx, armed ->
                    livePullPx = pullPx
                    isArmed = armed
                }
                layout.onRefreshTriggered = {
                    isRefreshingSpinner = true
                    GeckoSessionRegistry.reload(activeTab.id)
                }
                GeckoSessionRegistry.attachView(managedSession, layout.geckoView)
            },
            onRelease = { layout ->
                GeckoSessionRegistry.detachAnyView(layout.geckoView)
            },
            modifier = Modifier
                .fillMaxSize()
                .testTag("geckoview_tab_container_${activeTab.id}")
        )

        val currentOffset = animatedOffsetPx.value
        if (currentOffset > hiddenOffsetPx + 2f || isRefreshingSpinner) {
            val progress = (livePullPx / triggerPx.coerceAtLeast(1f)).coerceIn(0f, 1.25f)
            val badgeBg = if (isDark) BansifyTokens.DarkContainerHighest else Color.White
            val accentColor = if (isDark) BansifyTokens.DarkPrimary else BansifyTokens.LightPrimary
            val borderColor = if (isArmed || isRefreshingSpinner) {
                accentColor.copy(alpha = 0.55f)
            } else {
                accentColor.copy(alpha = 0.20f)
            }

            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset { IntOffset(x = 0, y = currentOffset.roundToInt()) }
                    .size(42.dp)
                    .graphicsLayer {
                        val scale = if (isRefreshingSpinner) 1f else (0.7f + 0.3f * progress.coerceIn(0f, 1f))
                        scaleX = scale
                        scaleY = scale
                        alpha = if (isRefreshingSpinner) 1f else (0.35f + 0.65f * progress.coerceIn(0f, 1f))
                    }
                    .shadow(elevation = 6.dp, shape = CircleShape)
                    .clip(CircleShape)
                    .background(badgeBg)
                    .border(1.2.dp, borderColor, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                if (isRefreshingSpinner) {
                    CircularProgressIndicator(
                        color = accentColor,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(22.dp)
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        tint = if (isArmed) accentColor else accentColor.copy(alpha = 0.78f),
                        modifier = Modifier
                            .size(22.dp)
                            .graphicsLayer {
                                rotationZ = progress * 240f
                            }
                    )
                }
            }
        }

        if (runtimeStatus == GeckoRuntimeProvider.RuntimeStatus.INITIALIZING) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 4.dp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Starting Firefox Gecko Engine…",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}
