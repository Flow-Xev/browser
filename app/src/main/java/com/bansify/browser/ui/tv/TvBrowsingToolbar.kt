package com.bansify.browser.ui.tv

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bansify.browser.data.BrowserTab
import com.bansify.browser.ui.theme.LocalIsDarkBrowserTheme

/** High-contrast focus colours readable from across the room. */
private data class TvBarColors(
    val accent: Color,
    val onAccent: Color,
    val ring: Color,
    val idleBg: Color,
    val idleFg: Color,
    val pillBg: Color,
    val pillFocusedBg: Color,
    val text: Color,
    val dimText: Color
)

@Composable
private fun tvBarColors(): TvBarColors {
    val dark = LocalIsDarkBrowserTheme.current
    return if (dark) {
        TvBarColors(
            accent = Color(0xFF8AB4F8),
            onAccent = Color(0xFF0B1A33),
            ring = Color.White,
            idleBg = Color.White.copy(alpha = 0.08f),
            idleFg = Color(0xFFE3E3E3),
            pillBg = Color.White.copy(alpha = 0.08f),
            pillFocusedBg = Color(0xFF26354F),
            text = Color(0xFFF1F3F4),
            dimText = Color(0xFFB0B5BA)
        )
    } else {
        TvBarColors(
            accent = Color(0xFF1A73E8),
            onAccent = Color.White,
            ring = Color(0xFF0B1A33),
            idleBg = Color.Black.copy(alpha = 0.05f),
            idleFg = Color(0xFF3C4043),
            pillBg = Color.Black.copy(alpha = 0.05f),
            pillFocusedBg = Color(0xFFE3EDFD),
            text = Color(0xFF202124),
            dimText = Color(0xFF5F6368)
        )
    }
}

/**
 * Android TV top bar for web pages, built for D-pad use: Back, Forward, Reload, Home, the
 * address pill (lock + domain), Tabs and Menu. The focused item gets a filled accent
 * background, a 2.5dp contrast ring, a 1.08x scale and a label underneath, all animated.
 * Every item stays focusable (disabled ones are dimmed) so focus can never vanish.
 */
@Composable
internal fun TvBrowsingToolbar(
    tab: BrowserTab,
    tabCount: Int,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onReloadOrStop: () -> Unit,
    onHome: () -> Unit,
    onOmnibox: () -> Unit,
    onTabs: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = tvBarColors()
    Column(modifier = modifier.fillMaxWidth().animateContentSize(tween(160))) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TvBarButton(Icons.AutoMirrored.Outlined.ArrowBack, "Back", c, enabled = tab.canGoBack || !tab.isNewTab, onClick = onBack, tag = "tv_bar_back")
            TvBarButton(Icons.AutoMirrored.Outlined.ArrowForward, "Forward", c, enabled = tab.canGoForward, onClick = onForward, tag = "tv_bar_forward")
            TvBarButton(
                if (tab.isLoading) Icons.Outlined.Close else Icons.Outlined.Refresh,
                if (tab.isLoading) "Stop" else "Reload",
                c,
                onClick = onReloadOrStop,
                tag = "tv_bar_reload"
            )
            TvBarButton(Icons.Outlined.Home, "Home", c, onClick = onHome, tag = "tv_bar_home")
            TvAddressPill(tab = tab, colors = c, onClick = onOmnibox, modifier = Modifier.weight(1f))
            TvBarButton(null, "Tabs", c, onClick = onTabs, tag = "tv_bar_tabs", badgeText = if (tabCount > 99) "99+" else tabCount.toString())
            TvBarButton(Icons.Filled.MoreVert, "Menu", c, onClick = onMenu, tag = "tv_bar_menu")
        }
        // Loading progress line.
        val progress by animateFloatAsState(
            targetValue = if (tab.isLoading) (tab.progress.coerceIn(5, 100) / 100f) else 0f,
            animationSpec = tween(220),
            label = "tvBarProgress"
        )
        Box(modifier = Modifier.fillMaxWidth().height(2.dp)) {
            if (progress > 0.001f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress)
                        .height(2.dp)
                        .background(c.accent)
                )
            }
        }
    }
}

@Composable
private fun TvBarButton(
    icon: ImageVector?,
    label: String,
    c: TvBarColors,
    onClick: () -> Unit,
    tag: String,
    enabled: Boolean = true,
    badgeText: String? = null
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.08f else 1f, tween(150), label = "tvBtnScale")
    val bg by animateColorAsState(if (focused) c.accent else c.idleBg, tween(150), label = "tvBtnBg")
    val fg by animateColorAsState(
        when {
            focused -> c.onAccent
            enabled -> c.idleFg
            else -> c.idleFg.copy(alpha = 0.38f)
        },
        tween(150),
        label = "tvBtnFg"
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.widthIn(min = 44.dp)) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(CircleShape)
                .background(bg)
                .then(if (focused) Modifier.border(2.5.dp, c.ring, CircleShape) else Modifier)
                .onFocusChanged { focused = it.isFocused }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { if (enabled) onClick() }
                .testTag(tag),
            contentAlignment = Alignment.Center
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = label, tint = fg, modifier = Modifier.size(21.dp))
            } else if (badgeText != null) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .border(2.dp, fg, RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(badgeText, color = fg, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
            }
        }
        if (focused) {
            Spacer(Modifier.height(5.dp))
            Text(
                text = label,
                color = c.onAccent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.accent)
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
private fun TvAddressPill(
    tab: BrowserTab,
    colors: TvBarColors,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.02f else 1f, tween(150), label = "tvPillScale")
    val bg by animateColorAsState(if (focused) colors.pillFocusedBg else colors.pillBg, tween(150), label = "tvPillBg")
    val host = remember(tab.url) {
        runCatching { android.net.Uri.parse(tab.url).host }.getOrNull()
            ?.removePrefix("www.")
            ?.takeIf { it.isNotBlank() }
            ?: tab.url.removePrefix("https://").removePrefix("http://").removePrefix("www.").substringBefore('/')
    }
    val shape = RoundedCornerShape(22.dp)
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(shape)
                .background(bg)
                .border(if (focused) 2.5.dp else 1.dp, if (focused) colors.accent else colors.idleBg, shape)
                .focusRequester(TvChrome.omniboxFocusRequester)
                .onFocusChanged { focused = it.isFocused }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick
                )
                .padding(horizontal = 14.dp)
                .testTag("tv_bar_omnibox"),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (tab.isSecure) Icons.Outlined.Lock else Icons.Outlined.Info,
                contentDescription = if (tab.isSecure) "Secure connection" else "Not secure",
                tint = if (focused) colors.accent else colors.dimText,
                modifier = Modifier.size(17.dp)
            )
            Spacer(Modifier.width(9.dp))
            Text(
                text = host,
                color = colors.text,
                fontSize = 15.sp,
                fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (focused) {
                Text("OK to edit", color = colors.dimText, fontSize = 12.sp, maxLines = 1)
            }
        }
    }
}
