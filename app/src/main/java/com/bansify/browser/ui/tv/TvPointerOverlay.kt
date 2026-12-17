package com.bansify.browser.ui.tv

import android.app.Activity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AdsClick
import androidx.compose.material.icons.outlined.Gamepad
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bansify.browser.data.BrowserOverlay
import com.bansify.browser.data.BrowserSettings
import com.bansify.browser.data.SettingsSubScreen
import com.bansify.browser.data.TvPointerColor
import com.bansify.browser.data.TvPointerSize
import com.bansify.browser.data.TvPointerStyle
import com.bansify.browser.feedback.BansifyFeedback
import com.bansify.browser.ui.components.BansifyPastelPalette
import com.bansify.browser.ui.screens.settings.BansifyTokens
import com.bansify.browser.ui.theme.LocalIsDarkBrowserTheme
import com.bansify.browser.viewmodel.BrowserViewModel
import com.bansify.browser.viewmodel.openOverlay
import com.bansify.browser.viewmodel.updateSettings

/**
 * Hosts the zero-recomposition 60fps Virtual Pointer canvas and the sleek TV Quick Control HUD
 * on top of the root Compose tree when Android TV mode is active.
 */
@Composable
internal fun TvRemoteAndPointerHost(
    isTvMode: Boolean,
    onVoiceSearch: () -> Unit = {},
    settings: BrowserSettings,
    viewModel: BrowserViewModel,
    overflowMenuExpanded: Boolean,
    onOverflowMenuChange: (Boolean) -> Unit,
    onNavigateBackInCurrentTab: () -> Unit
) {
    val controller = rememberTvPointerController(
        isTvMode = isTvMode,
        onVoiceSearch = onVoiceSearch,
        settings = settings,
        viewModel = viewModel,
        overflowMenuExpanded = overflowMenuExpanded,
        onOverflowMenuChange = onOverflowMenuChange,
        onNavigateBackInCurrentTab = onNavigateBackInCurrentTab
    )

    if (!isTvMode) return

    val context = LocalContext.current
    val activity = context as? Activity
    val density = LocalDensity.current
    val scrollJumpPx = with(density) { 280.dp.toPx() } * settings.tvEdgeScrollSpeed

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                val pos = coords.positionInWindow()
                controller.updateViewport(
                    width = coords.size.width.toFloat(),
                    height = coords.size.height.toFloat(),
                    offsetX = pos.x,
                    offsetY = pos.y
                )
            }
    ) {
        if (settings.tvShowQuickBar) {
            TvQuickControlHud(
                pointerEnabled = settings.tvPointerEnabled,
                isImePaused = controller.isImePaused,
                onTogglePointer = {
                    val next = !settings.tvPointerEnabled
                    controller.clearHeldDirections()
                    BansifyFeedback.selection()
                    viewModel.updateSettings { it.copy(tvPointerEnabled = next) }
                },
                onScrollUp = {
                    BansifyFeedback.dialTick()
                    controller.dispatchScroll(activity, 0f, -scrollJumpPx)
                },
                onScrollDown = {
                    BansifyFeedback.dialTick()
                    controller.dispatchScroll(activity, 0f, scrollJumpPx)
                },
                onOpenTvSettings = {
                    BansifyFeedback.click()
                    viewModel.openOverlay(BrowserOverlay.Settings(SettingsSubScreen.TV_SETTINGS))
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 14.dp, bottom = 12.dp)
            )
        }

        // Virtual Pointer Canvas Overlay — strictly non-clickable so all injected touches hit UI below!
        if (settings.tvPointerEnabled && !controller.isImePaused && !TvChrome.toolbarFocusMode) {
            TvVirtualPointerCanvas(
                controller = controller,
                style = settings.tvPointerStyle,
                size = settings.tvPointerSize,
                color = settings.tvPointerColor
            )
        }
    }
}

@Composable
private fun TvVirtualPointerCanvas(
    controller: TvPointerController,
    style: TvPointerStyle,
    size: TvPointerSize,
    color: TvPointerColor
) {
    val rippleProgress = remember { Animatable(1f) }
    LaunchedEffect(controller.clickRippleToken) {
        if (controller.clickRippleToken > 0) {
            rippleProgress.snapTo(0f)
            rippleProgress.animateTo(1f, animationSpec = tween(260))
        }
    }

    val hoverProgress by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (controller.isHoveringClickable && controller.edgeScrollDir == TvEdgeScrollDirection.NONE) 1f else 0f,
        animationSpec = tween(140),
        label = "tvPointerHover"
    )

    AnimatedVisibility(
        visible = controller.isCursorVisible,
        enter = fadeIn(tween(120)),
        exit = fadeOut(tween(320))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .testTag("tv_virtual_pointer_canvas")
        ) {
            val x = controller.cursorX
            val y = controller.cursorY
            val pointerPx = size.sizeDp.dp.toPx()
            val pressScale = if (controller.isPressed) 0.88f else 1f
            val rProg = rippleProgress.value

            // Click ripple ring
            if (rProg < 1f) {
                val rippleRadius = pointerPx * (0.45f + rProg * 1.15f)
                drawCircle(
                    color = color.fillColor.copy(alpha = (1f - rProg) * 0.55f),
                    radius = rippleRadius,
                    center = Offset(x, y),
                    style = Stroke(width = 3.dp.toPx())
                )
            }

            // Edge scroll glow indicator
            if (controller.edgeScrollDir != TvEdgeScrollDirection.NONE) {
                drawCircle(
                    color = color.fillColor.copy(alpha = 0.22f),
                    radius = pointerPx * 0.95f,
                    center = Offset(x, y)
                )
            }

            // Hover ring: grows softly around the tip over links / buttons.
            if (hoverProgress > 0.01f) {
                val ringR = pointerPx * (0.30f + 0.26f * hoverProgress)
                drawCircle(
                    color = color.fillColor.copy(alpha = 0.16f * hoverProgress),
                    radius = ringR,
                    center = Offset(x, y)
                )
                drawCircle(
                    color = Color.White.copy(alpha = 0.85f * hoverProgress),
                    radius = ringR,
                    center = Offset(x, y),
                    style = Stroke(width = 1.6.dp.toPx())
                )
            }

            drawTvPointerGraphic(
                origin = Offset(x, y),
                pointerPx = pointerPx * pressScale * (1f + 0.06f * hoverProgress),
                style = style,
                fillColor = color.fillColor,
                strokeColor = color.strokeColor
            )
        }
    }
}

internal fun DrawScope.drawTvPointerGraphic(
    origin: Offset,
    pointerPx: Float,
    style: TvPointerStyle,
    fillColor: Color,
    strokeColor: Color
) {
    val shadowOffset = Offset(2.dp.toPx(), 2.5.dp.toPx())
    val strokeW = (pointerPx * 0.085f).coerceIn(1.8.dp.toPx(), 3.6.dp.toPx())

    when (style) {
        TvPointerStyle.ARROW -> {
            // Modern rounded arrow: soft layered shadow, crisp white outline, gently shaded fill.
            fun arrowPath(base: Offset): Path = Path().apply {
                val p = pointerPx
                moveTo(base.x, base.y)
                lineTo(base.x, base.y + p * 0.86f)
                lineTo(base.x + p * 0.235f, base.y + p * 0.655f)
                lineTo(base.x + p * 0.385f, base.y + p * 0.985f)
                lineTo(base.x + p * 0.535f, base.y + p * 0.92f)
                lineTo(base.x + p * 0.39f, base.y + p * 0.60f)
                lineTo(base.x + p * 0.665f, base.y + p * 0.595f)
                close()
            }
            val outlineW = (pointerPx * 0.11f).coerceIn(2.2.dp.toPx(), 4.dp.toPx())
            val outlineColor = if (fillColor.luminance() > 0.8f) strokeColor else Color.White
            // Soft shadow: three widening translucent layers (cheap, no blur filter needed).
            val s1 = Offset(1.dp.toPx(), 1.6.dp.toPx())
            drawPath(arrowPath(origin + s1 * 2.2f), Color.Black.copy(alpha = 0.10f), style = Stroke(width = outlineW * 2.6f, join = StrokeJoin.Round))
            drawPath(arrowPath(origin + s1 * 1.6f), Color.Black.copy(alpha = 0.16f), style = Stroke(width = outlineW * 1.8f, join = StrokeJoin.Round))
            drawPath(arrowPath(origin + s1), Color.Black.copy(alpha = 0.22f))
            val main = arrowPath(origin)
            // White outline first (outer half shows), rounded joins soften every corner.
            drawPath(main, color = outlineColor, style = Stroke(width = outlineW * 2f, join = StrokeJoin.Round, cap = StrokeCap.Round))
            drawPath(
                main,
                brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(
                        androidx.compose.ui.graphics.lerp(fillColor, Color.White, 0.18f),
                        fillColor,
                        androidx.compose.ui.graphics.lerp(fillColor, Color.Black, 0.22f)
                    ),
                    startY = origin.y,
                    endY = origin.y + pointerPx
                )
            )
            drawPath(main, color = fillColor, style = Stroke(width = outlineW * 0.35f, join = StrokeJoin.Round))
        }

        TvPointerStyle.RING -> {
            val radius = pointerPx * 0.42f
            drawCircle(Color.Black.copy(alpha = 0.30f), radius = radius + strokeW * 0.4f, center = origin + shadowOffset, style = Stroke(width = strokeW * 1.5f))
            drawCircle(strokeColor, radius = radius, center = origin, style = Stroke(width = strokeW * 1.6f))
            drawCircle(fillColor, radius = radius, center = origin, style = Stroke(width = strokeW))
            drawCircle(strokeColor, radius = pointerPx * 0.13f, center = origin)
            drawCircle(fillColor, radius = pointerPx * 0.09f, center = origin)
        }

        TvPointerStyle.DOT -> {
            val radius = pointerPx * 0.36f
            drawCircle(fillColor.copy(alpha = 0.24f), radius = radius * 1.55f, center = origin)
            drawCircle(Color.Black.copy(alpha = 0.32f), radius = radius, center = origin + shadowOffset)
            drawCircle(fillColor, radius = radius, center = origin)
            drawCircle(strokeColor, radius = radius, center = origin, style = Stroke(width = strokeW))
        }

        TvPointerStyle.CROSSHAIR -> {
            val arm = pointerPx * 0.46f
            val gap = pointerPx * 0.14f
            fun drawArms(center: Offset, c: Color, w: Float) {
                drawLine(c, Offset(center.x - arm, center.y), Offset(center.x - gap, center.y), w, StrokeCap.Round)
                drawLine(c, Offset(center.x + gap, center.y), Offset(center.x + arm, center.y), w, StrokeCap.Round)
                drawLine(c, Offset(center.x, center.y - arm), Offset(center.x, center.y - gap), w, StrokeCap.Round)
                drawLine(c, Offset(center.x, center.y + gap), Offset(center.x, center.y + arm), w, StrokeCap.Round)
            }
            drawArms(origin + shadowOffset, Color.Black.copy(alpha = 0.32f), strokeW * 1.7f)
            drawArms(origin, strokeColor, strokeW * 1.8f)
            drawArms(origin, fillColor, strokeW * 1.05f)
            drawCircle(strokeColor, radius = pointerPx * 0.09f, center = origin)
            drawCircle(fillColor, radius = pointerPx * 0.06f, center = origin)
        }
    }
}

@Composable
private fun TvQuickControlHud(
    pointerEnabled: Boolean,
    isImePaused: Boolean,
    onTogglePointer: () -> Unit,
    onScrollUp: () -> Unit,
    onScrollDown: () -> Unit,
    onOpenTvSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = LocalIsDarkBrowserTheme.current
    val pastel = if (pointerEnabled) BansifyPastelPalette.Purple else BansifyPastelPalette.Mint
    val surfaceColor = if (isDark) BansifyTokens.DarkContainer.copy(alpha = 0.92f) else BansifyTokens.LightContainer.copy(alpha = 0.94f)
    val borderColor = if (isDark) pastel.container.copy(alpha = 0.34f) else pastel.onContainer.copy(alpha = 0.18f)
    val pillBg = if (isDark) pastel.container.copy(alpha = 0.22f) else pastel.container
    val pillFg = if (isDark) pastel.container else pastel.onContainer

    Surface(
        shape = BansifyTokens.FullShape,
        color = surfaceColor,
        shadowElevation = 10.dp,
        modifier = modifier
            .border(1.1.dp, borderColor, BansifyTokens.FullShape)
            .testTag("tv_quick_control_hud")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier
                    .height(30.dp)
                    .clip(BansifyTokens.FullShape)
                    .background(pillBg)
                    .clickable(onClick = onTogglePointer)
                    .padding(horizontal = 10.dp)
                    .testTag("tv_hud_mode_toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = if (pointerEnabled) Icons.Outlined.AdsClick else Icons.Outlined.Gamepad,
                    contentDescription = "Toggle TV pointer mode",
                    tint = pillFg,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = when {
                        isImePaused -> "Keyboard"
                        pointerEnabled -> "Pointer"
                        else -> "D-Pad"
                    },
                    color = pillFg,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            TvHudIconPill(
                icon = Icons.Outlined.KeyboardArrowUp,
                contentDescription = "Scroll up",
                bg = pillBg,
                fg = pillFg,
                testTag = "tv_hud_scroll_up",
                onClick = onScrollUp
            )
            TvHudIconPill(
                icon = Icons.Outlined.KeyboardArrowDown,
                contentDescription = "Scroll down",
                bg = pillBg,
                fg = pillFg,
                testTag = "tv_hud_scroll_down",
                onClick = onScrollDown
            )
            TvHudIconPill(
                icon = Icons.Outlined.Tune,
                contentDescription = "Android TV settings",
                bg = pillBg,
                fg = pillFg,
                testTag = "tv_hud_settings",
                onClick = onOpenTvSettings
            )
        }
    }
}

@Composable
private fun TvHudIconPill(
    icon: ImageVector,
    contentDescription: String,
    bg: Color,
    fg: Color,
    testTag: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(onClick = onClick)
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = fg,
            modifier = Modifier.size(16.dp)
        )
    }
}
