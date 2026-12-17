package com.bansify.browser.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bansify.browser.browser.UrlUtils
import com.bansify.browser.ui.screens.settings.BansifyTokens
import com.bansify.browser.ui.theme.LocalIsDarkBrowserTheme
import com.bansify.browser.ui.theme.LocalIsSimpleTheme

/**
 * Authentic Chrome Android Incognito Hat & Glasses vector drawn crisp on Canvas.
 */
@Composable
fun IncognitoIcon(
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
    tint: Color = MaterialTheme.colorScheme.onSurface
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height

        // Hat crown (trapezoid)
        val hatPath = Path().apply {
            moveTo(w * 0.27f, h * 0.44f)
            lineTo(w * 0.35f, h * 0.14f)
            lineTo(w * 0.65f, h * 0.14f)
            lineTo(w * 0.73f, h * 0.44f)
            close()
        }
        drawPath(path = hatPath, color = tint)

        // Hat brim
        drawLine(
            color = tint,
            start = Offset(w * 0.10f, h * 0.48f),
            end = Offset(w * 0.90f, h * 0.48f),
            strokeWidth = h * 0.085f,
            cap = StrokeCap.Round
        )

        // Glasses left & right lenses
        val lensRadius = w * 0.145f
        val lensY = h * 0.72f
        val leftCenter = Offset(w * 0.31f, lensY)
        val rightCenter = Offset(w * 0.69f, lensY)
        val strokeW = h * 0.075f

        drawCircle(
            color = tint,
            radius = lensRadius,
            center = leftCenter,
            style = Stroke(width = strokeW)
        )
        drawCircle(
            color = tint,
            radius = lensRadius,
            center = rightCenter,
            style = Stroke(width = strokeW)
        )

        // Glasses bridge
        drawLine(
            color = tint,
            start = Offset(leftCenter.x + lensRadius, lensY - h * 0.02f),
            end = Offset(rightCenter.x - lensRadius, lensY - h * 0.02f),
            strokeWidth = strokeW,
            cap = StrokeCap.Round
        )
    }
}

/**
 * Authentic Chrome Android rounded-square tab counter badge.
 * Displays ":D" when count >= 100 just like real Chrome!
 */
@Composable
fun ChromeTabCountBadge(
    count: Int,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    filled: Boolean = false,
    contentColor: Color = color,
    size: Dp = 20.dp
) {
    val label = if (count > 99) ":D" else count.coerceAtLeast(0).toString()
    val fontSize = when {
        count > 99 -> 9.5.sp
        count >= 10 -> 10.sp
        else -> 11.5.sp
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(5.dp))
            .then(
                if (filled) {
                    Modifier.background(color)
                } else {
                    Modifier.border(
                        border = BorderStroke(1.8.dp, color),
                        shape = RoundedCornerShape(5.dp)
                    )
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = contentColor,
            fontSize = fontSize,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

private sealed interface FaviconVisualStyle {
    data object DarkOnTransparent : FaviconVisualStyle
    data object LightOnTransparent : FaviconVisualStyle
    data object ColorfulTransparent : FaviconVisualStyle
    data class OpaqueUniformEdge(val edgeColor: Color) : FaviconVisualStyle
    data object OpaqueFullBleed : FaviconVisualStyle
}

private fun classifyFaviconBitmap(bitmap: Bitmap): FaviconVisualStyle {
    if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
        return FaviconVisualStyle.OpaqueFullBleed
    }
    return runCatching {
        val w = bitmap.width
        val h = bitmap.height
        val stepX = (w / 16).coerceAtLeast(1)
        val stepY = (h / 16).coerceAtLeast(1)

        var totalSamples = 0
        var transparentSamples = 0
        var opaqueSamples = 0
        var luminanceSum = 0f

        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val pixel = bitmap.getPixel(x, y)
                val alpha = (pixel ushr 24) and 0xFF
                totalSamples++
                if (alpha < 210) {
                    transparentSamples++
                }
                if (alpha >= 110) {
                    val r = ((pixel ushr 16) and 0xFF) / 255f
                    val g = ((pixel ushr 8) and 0xFF) / 255f
                    val b = (pixel and 0xFF) / 255f
                    luminanceSum += (0.299f * r + 0.587f * g + 0.114f * b)
                    opaqueSamples++
                }
                x += stepX
            }
            y += stepY
        }

        if (totalSamples == 0 || opaqueSamples == 0) {
            return@runCatching FaviconVisualStyle.ColorfulTransparent
        }

        val transparentRatio = transparentSamples.toFloat() / totalSamples.toFloat()
        val avgLuminance = luminanceSum / opaqueSamples.toFloat()

        if (transparentRatio > 0.08f) {
            return@runCatching when {
                avgLuminance < 0.34f -> FaviconVisualStyle.DarkOnTransparent
                avgLuminance > 0.84f -> FaviconVisualStyle.LightOnTransparent
                else -> FaviconVisualStyle.ColorfulTransparent
            }
        }

        // Check if opaque icon has uniform corners (square logo on solid background like Notion,
        // Weather, IMDb, Google G on white, Wikipedia, News). If so, blend the sampled corner
        // color seamlessly into the circle and use Fit+small inset so square marks are never clipped!
        val c1 = bitmap.getPixel(0, 0)
        val c2 = bitmap.getPixel(w - 1, 0)
        val c3 = bitmap.getPixel(0, h - 1)
        val c4 = bitmap.getPixel(w - 1, h - 1)
        val cornersOpaque = listOf(c1, c2, c3, c4).all { ((it ushr 24) and 0xFF) > 220 }
        if (cornersOpaque) {
            val dr = maxOf(
                kotlin.math.abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF)),
                kotlin.math.abs(((c1 ushr 16) and 0xFF) - ((c3 ushr 16) and 0xFF)),
                kotlin.math.abs(((c1 ushr 16) and 0xFF) - ((c4 ushr 16) and 0xFF))
            )
            val dg = maxOf(
                kotlin.math.abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF)),
                kotlin.math.abs(((c1 ushr 8) and 0xFF) - ((c3 ushr 8) and 0xFF)),
                kotlin.math.abs(((c1 ushr 8) and 0xFF) - ((c4 ushr 8) and 0xFF))
            )
            val db = maxOf(
                kotlin.math.abs((c1 and 0xFF) - (c2 and 0xFF)),
                kotlin.math.abs((c1 and 0xFF) - (c3 and 0xFF)),
                kotlin.math.abs((c1 and 0xFF) - (c4 and 0xFF))
            )
            if (dr <= 22 && dg <= 22 && db <= 22) {
                return@runCatching FaviconVisualStyle.OpaqueUniformEdge(Color(c1))
            }
        }

        FaviconVisualStyle.OpaqueFullBleed
    }.getOrDefault(FaviconVisualStyle.OpaqueFullBleed)
}

private fun colorLuminance(color: Color): Float =
    0.299f * color.red + 0.587f * color.green + 0.114f * color.blue

/**
 * Renders a live or cached website favicon bitmap if present, or a crisp theme-adaptive
 * monogram badge while loading / offline — borderless, unclipped, and full-size.
 */
@Composable
fun SiteAvatar(
    title: String,
    url: String,
    favicon: Bitmap? = null,
    accentColor: Long? = null,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier
) {
    val isDark = LocalIsDarkBrowserTheme.current
    val isSimple = LocalIsSimpleTheme.current
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val cacheRevision by com.bansify.browser.browser.FaviconCache.revision.collectAsState()
    // Keyed only on url/favicon: a cache revision bump (any favicon anywhere finishing loading)
    // must never reset this tile back to the monogram, which made home tiles flicker between
    // monogram and icon (and re-measure) every time another favicon arrived or the LRU evicted.
    var cachedFavicon by remember(url, favicon) {
        mutableStateOf(favicon ?: com.bansify.browser.browser.FaviconCache.get(url))
    }
    if (cachedFavicon == null && cacheRevision >= 0) {
        com.bansify.browser.browser.FaviconCache.get(url)?.let { fresh -> cachedFavicon = fresh }
    }
    LaunchedEffect(url, favicon) {
        if (favicon != null) {
            com.bansify.browser.browser.FaviconCache.put(url, favicon)
            cachedFavicon = favicon
        } else {
            val existing = com.bansify.browser.browser.FaviconCache.get(url)
            if (existing != null) {
                cachedFavicon = existing
            } else if (url.isNotBlank() && !url.startsWith("bansify://") && !url.startsWith("about:")) {
                val fetched = com.bansify.browser.browser.FaviconCache.loadOrFetch(
                    url = url,
                    context = appContext
                )
                if (fetched != null) {
                    cachedFavicon = fetched
                }
            }
        }
    }

    val rawBitmap = cachedFavicon
    val imageBitmap = remember(rawBitmap) { rawBitmap?.asImageBitmap() }
    val visualStyle = remember(rawBitmap) {
        if (rawBitmap != null) classifyFaviconBitmap(rawBitmap) else FaviconVisualStyle.OpaqueFullBleed
    }

    if (imageBitmap != null) {
        when (visualStyle) {
            FaviconVisualStyle.DarkOnTransparent -> {
                // Dark transparent marks (e.g. black GitHub/X on transparent) stay crisp in Dark
                // theme on a soft light pill without an outer border ring, and direct in Light theme.
                if (isDark) {
                    Box(
                        modifier = modifier
                            .size(size)
                            .clip(CircleShape)
                            .background(Color(0xFFECEEF3), CircleShape)
                            .padding((size * 0.12f).coerceAtLeast(3.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            bitmap = imageBitmap,
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                    }
                } else {
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = null,
                        modifier = modifier.size(size),
                        contentScale = ContentScale.Fit
                    )
                }
            }

            FaviconVisualStyle.LightOnTransparent -> {
                if (!isDark) {
                    Box(
                        modifier = modifier
                            .size(size)
                            .clip(CircleShape)
                            .background(Color(0xFF232633), CircleShape)
                            .padding((size * 0.12f).coerceAtLeast(3.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            bitmap = imageBitmap,
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                    }
                } else {
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = null,
                        modifier = modifier.size(size),
                        contentScale = ContentScale.Fit
                    )
                }
            }

            FaviconVisualStyle.ColorfulTransparent -> {
                // Colorful transparent icons (Maps pin, YouTube icon, transparent logos) render
                // directly at full size without an unwanted background disc or circle boundary!
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    modifier = modifier
                        .size(size)
                        .clip(CircleShape),
                    contentScale = ContentScale.Fit
                )
            }

            is FaviconVisualStyle.OpaqueUniformEdge -> {
                // Square logos (Notion, Weather, Wikipedia, Google on white, IMDb) fill the circle
                // seamlessly using their own corner color and ContentScale.Fit so nothing gets zoomed or sliced!
                Box(
                    modifier = modifier
                        .size(size)
                        .clip(CircleShape)
                        .background(visualStyle.edgeColor, CircleShape)
                        .padding((size * 0.10f).coerceAtLeast(2.5.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit
                    )
                }
            }

            FaviconVisualStyle.OpaqueFullBleed -> {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    modifier = modifier
                        .size(size)
                        .clip(CircleShape),
                    contentScale = ContentScale.Crop
                )
            }
        }
        return
    }

    val pastel = remember(url, title) {
        bansifyPastelPairForKey(url.ifBlank { title })
    }
    val containerColor = remember(accentColor, pastel, isDark, isSimple) {
        val accent = accentColor?.let { Color(it) }
        when {
            accent != null && isDark -> {
                if (colorLuminance(accent) < 0.38f) {
                    BansifyTokens.DarkContainerHighest
                } else {
                    accent.copy(alpha = 0.22f)
                }
            }
            accent != null -> accent.copy(alpha = 0.16f)
            isDark && isSimple -> Color(0xFF2B2D39)
            isDark -> pastel.container.copy(alpha = 0.20f)
            else -> pastel.container
        }
    }
    val fgColor = remember(accentColor, pastel, isDark) {
        val accent = accentColor?.let { Color(it) }
        when {
            accent != null && isDark -> {
                if (colorLuminance(accent) < 0.45f) {
                    lerp(accent, Color.White, 0.74f)
                } else {
                    accent
                }
            }
            accent != null -> {
                if (colorLuminance(accent) > 0.72f) {
                    lerp(accent, Color(0xFF1A1C22), 0.55f)
                } else {
                    accent
                }
            }
            isDark -> pastel.container
            else -> pastel.onContainer
        }
    }
    val monogramBorder = remember(accentColor, pastel, isDark) {
        if (isDark) {
            Color.White.copy(alpha = 0.14f)
        } else {
            Color.Black.copy(alpha = 0.06f)
        }
    }
    val letter = remember(title, url) {
        UrlUtils.extractFirstLetter(title, url)
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(containerColor, CircleShape)
            .border(0.8.dp, monogramBorder, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = letter,
            color = fgColor,
            fontSize = (size.value * 0.42f).sp,
            fontWeight = FontWeight.Bold
        )
    }
}
