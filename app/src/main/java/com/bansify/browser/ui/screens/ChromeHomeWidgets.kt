package com.bansify.browser.ui.screens

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bansify.browser.R
import com.bansify.browser.data.BookmarkEntity
import com.bansify.browser.data.DeviceFormFactor
import com.bansify.browser.data.SearchEngine
import com.bansify.browser.data.ServiceId
import com.bansify.browser.data.ShortcutEntity
import com.bansify.browser.feedback.BansifyFeedback
import com.bansify.browser.ui.components.BansifyPastelPalette
import com.bansify.browser.ui.components.FlowerSearchEnginePickerButton
import com.bansify.browser.ui.components.SiteAvatar
import com.bansify.browser.ui.components.buildScallop12Path
import com.bansify.browser.ui.components.buildWaveRibbonPath
import com.bansify.browser.ui.screens.settings.BansifyTokens
import com.bansify.browser.ui.theme.LocalDeviceFormFactor
import com.bansify.browser.ui.theme.LocalIsDarkBrowserTheme
import com.bansify.browser.ui.theme.LocalIsSimpleTheme
import com.bansify.browser.ui.theme.PlusJakartaSansFontFamily
import com.bansify.browser.ui.theme.SpaceGroteskFontFamily

internal data class HomeDefaultBookmarkItem(
    val title: String,
    val url: String
)

/**
 * Six built-in Home starter bookmarks displayed when the user has not saved any bookmarks yet.
 * Kept strictly separate from the Room [BookmarkEntity] table so they are NEVER synced to cloud accounts.
 */
private val HOME_DEFAULT_BOOKMARKS = listOf(
    HomeDefaultBookmarkItem(title = "Maps", url = "https://maps.google.com"),
    HomeDefaultBookmarkItem(title = "News", url = "https://news.google.com"),
    HomeDefaultBookmarkItem(title = "Weather", url = "https://weather.com"),
    HomeDefaultBookmarkItem(title = "Canva", url = "https://www.canva.com"),
    HomeDefaultBookmarkItem(title = "Notion", url = "https://www.notion.so"),
    HomeDefaultBookmarkItem(title = "IMDb", url = "https://www.imdb.com")
)

/**
 * External section header row placed outside above each Home card
 * (`Home Shortcuts`, `Bookmarks`, `Bansify Services`, `Quick Access`).
 */
@Composable
internal fun HomeCardSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
    headerTestTag: String? = null,
    actionTestTag: String? = null
) {
    val isDark = LocalIsDarkBrowserTheme.current
    val isSimple = LocalIsSimpleTheme.current
    val titleColor = when {
        isSimple -> MaterialTheme.colorScheme.onSurfaceVariant
        isDark -> BansifyTokens.DarkOnSurfaceVariant
        else -> BansifyTokens.LightOnSurfaceVariant
    }
    val actionColor = when {
        isSimple -> MaterialTheme.colorScheme.primary
        isDark -> BansifyTokens.DarkPrimary
        else -> BansifyTokens.LightPrimary
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 22.dp, end = 16.dp, bottom = 5.dp)
            .then(if (headerTestTag != null) Modifier.testTag(headerTestTag) else Modifier),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            fontFamily = PlusJakartaSansFontFamily,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = titleColor,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (!actionLabel.isNullOrBlank() && onActionClick != null) {
            Text(
                text = actionLabel,
                fontFamily = PlusJakartaSansFontFamily,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = actionColor,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                        BansifyFeedback.click()
                        onActionClick()
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp)
                    .then(if (actionTestTag != null) Modifier.testTag(actionTestTag) else Modifier)
            )
        }
    }
}

/**
 * Clean, card-free hero brand header on the Home Page:
 * - Renders **"Bansify Browser"** in crisp larger Title Case (`SpaceGroteskFontFamily`)
 *   with generous vertical breathing space above and below (no container card or border).
 * - Preserves the **"Made In India ❤️ Made For World"** tagline directly underneath.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun Wordmark(
    isIncognito: Boolean,
    currentSearchEngine: SearchEngine = SearchEngine.GOOGLE,
    onSelectSearchEngine: (SearchEngine) -> Unit = {},
    onVoiceSearchClick: () -> Unit = {}
) {
    val isDark = LocalIsDarkBrowserTheme.current
    val isSimple = LocalIsSimpleTheme.current
    val titleColor = when {
        isIncognito -> Color.White
        isSimple -> MaterialTheme.colorScheme.onSurface
        isDark -> Color.White
        else -> BansifyTokens.LightOnSurface
    }
    val taglineColor = when {
        isIncognito -> Color.White.copy(alpha = 0.74f)
        isSimple -> MaterialTheme.colorScheme.onSurfaceVariant
        isDark -> Color.White.copy(alpha = 0.76f)
        else -> BansifyTokens.LightOnSurfaceVariant
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 18.dp, bottom = 14.dp)
            .testTag("ntp_brand_big_pill")
    ) {
        val brandFontSize = when {
            maxWidth < 330.dp -> 26.sp
            maxWidth < 380.dp -> 29.5.sp
            else -> 33.sp
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Bansify Browser",
                fontFamily = SpaceGroteskFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = brandFontSize,
                letterSpacing = (-0.6).sp,
                color = titleColor,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(5.dp))

            Text(
                text = "Made In India ❤️ Made For World",
                fontFamily = PlusJakartaSansFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.5.sp,
                letterSpacing = 0.35.sp,
                color = taglineColor,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.testTag("ntp_made_in_india_pill")
            )
        }
    }
}

/**
 * Clean single unified Search Bar capsule on the Home Page:
 * - Zero internal fluid/wave pattern inside the pill.
 * - Left *inside* the pill: Plain circle Search Engine switcher (`useFlowerShape = false`, soft circle background)
 * - Middle *inside* the pill: `"Search With Bansify Browser"` prompt tapping directly to the Omnibox
 * - Right *inside* the pill: Plain circle Voice Microphone button (soft circle background, no flower shape)
 */
@Composable
internal fun SearchPill(
    isIncognito: Boolean,
    currentSearchEngine: SearchEngine = SearchEngine.GOOGLE,
    onSelectSearchEngine: (SearchEngine) -> Unit = {},
    onSearchClick: () -> Unit,
    onVoiceSearchClick: () -> Unit,
) {
    val isDark = LocalIsDarkBrowserTheme.current
    val isSimple = LocalIsSimpleTheme.current
    val surface = when {
        isIncognito -> Color(0xFF282633)
        isSimple -> MaterialTheme.colorScheme.surfaceContainer
        isDark -> BansifyTokens.DarkContainer
        else -> BansifyTokens.LightContainer
    }
    val pillBorder = when {
        isIncognito -> Color.White.copy(alpha = 0.14f)
        isSimple -> MaterialTheme.colorScheme.outlineVariant
        isDark -> BansifyTokens.CardPurple.copy(alpha = 0.24f)
        else -> BansifyTokens.OnCardPurple.copy(alpha = 0.12f)
    }
    val placeholderColor = when {
        isIncognito -> Color.White.copy(alpha = 0.72f)
        isSimple -> MaterialTheme.colorScheme.onSurfaceVariant
        isDark -> BansifyTokens.DarkOnSurfaceVariant
        else -> BansifyTokens.LightOnSurfaceVariant
    }
    val micPastel = BansifyPastelPalette.Purple
    val micCircleBg = when {
        isIncognito -> Color(0xFF3A3846)
        isSimple -> MaterialTheme.colorScheme.surfaceContainerHigh
        isDark -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> micPastel.container.copy(alpha = 0.45f)
    }
    val micTint = when {
        isIncognito -> Color(0xFFC2C0FF)
        isSimple -> MaterialTheme.colorScheme.onSurfaceVariant
        isDark -> micPastel.container
        else -> micPastel.onContainer
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(52.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(surface)
            .border(1.dp, pillBorder, RoundedCornerShape(26.dp))
            .clickable {
                BansifyFeedback.click()
                onSearchClick()
            }
            .testTag("ntp_search_bar")
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left inside pill: Clean circular Search Engine switcher (no flower petals)
        FlowerSearchEnginePickerButton(
            currentEngine = currentSearchEngine,
            onSelectEngine = onSelectSearchEngine,
            size = 40.dp,
            isIncognito = isIncognito,
            useFlowerShape = false,
            testTag = "ntp_search_engine_picker"
        )

        Spacer(Modifier.width(10.dp))

        // Center: "Search With Bansify Browser" prompt
        Text(
            text = if (isIncognito) {
                stringResource(R.string.home_search_incognito)
            } else {
                stringResource(R.string.home_search_with_bansify)
            },
            style = MaterialTheme.typography.bodyLarge.copy(
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            ),
            color = placeholderColor,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(Modifier.width(8.dp))

        // Right inside pill: Clean circular Voice Search Mic button (soft light background, no flower petals)
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(micCircleBg, CircleShape)
                .clickable {
                    BansifyFeedback.click()
                    onVoiceSearchClick()
                }
                .testTag("ntp_mic_button"),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Filled.Mic,
                contentDescription = stringResource(R.string.cd_voice_search),
                tint = micTint,
                modifier = Modifier.size(19.dp)
            )
        }
    }
}

/**
 * Bansify Apps Dock Card placed below Bookmarks.
 * Houses the 6 Bansify apps in a single horizontal row:
 * 1. Mail (`mail.bansify.com`)
 * 2. Drive (`drive.bansify.com`)
 * 3. Accounts (`accounts.bansify.com`)
 * 4. Notes (`notes.bansify.com`)
 * 5. Pay (`pay.bansify.com`)
 * 6. Files (File Manager)
 */
@Composable
internal fun BansifyWorkspaceSuiteSection(
    onOpenService: (ServiceId) -> Unit,
    onOpenFiles: () -> Unit = {}
) {
    val isDark = LocalIsDarkBrowserTheme.current
    val isSimple = LocalIsSimpleTheme.current
    val cardContainer = if (isSimple) MaterialTheme.colorScheme.surfaceContainer else if (isDark) BansifyTokens.DarkContainer else BansifyTokens.LightContainer
    val cardBorder = when {
        isSimple -> MaterialTheme.colorScheme.outlineVariant
        isDark -> BansifyTokens.CardPurple.copy(alpha = 0.20f)
        else -> BansifyTokens.OnCardPurple.copy(alpha = 0.10f)
    }
    val labelColor = if (isSimple) MaterialTheme.colorScheme.onSurfaceVariant else if (isDark) BansifyTokens.DarkOnSurfaceVariant else BansifyTokens.LightOnSurfaceVariant
    val dockShape = RoundedCornerShape(24.dp)

    val services = remember {
        listOf(
            ServiceId.MAIL,
            ServiceId.DRIVE,
            ServiceId.ACCOUNTS,
            ServiceId.NOTES,
            ServiceId.PAY
        )
    }

    Surface(
        shape = dockShape,
        color = cardContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(dockShape)
            .border(1.dp, cardBorder, dockShape)
            .then(
                if (isSimple) {
                    Modifier
                } else {
                    Modifier.drawBehind {
                        val waveColor = if (isDark) {
                            BansifyTokens.CardMint.copy(alpha = 0.07f)
                        } else {
                            BansifyTokens.CardMint.copy(alpha = 0.38f)
                        }
                        drawPath(
                            path = buildWaveRibbonPath(
                                width = size.width,
                                height = size.height,
                                startXRatio = 0.42f,
                                crestRatio = 0.26f
                            ),
                            color = waveColor
                        )
                    }
                }
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            services.forEach { service ->
                val pastel = service.pastel()
                val fill = when {
                    isSimple -> MaterialTheme.colorScheme.surfaceContainerHigh
                    isDark -> BansifyTokens.DarkContainerHighest
                    else -> pastel.container.copy(alpha = 0.85f)
                }
                val stroke = if (isDark) {
                    pastel.container.copy(alpha = 0.28f)
                } else {
                    pastel.onContainer.copy(alpha = 0.14f)
                }
                val iconTint = when {
                    isSimple -> MaterialTheme.colorScheme.onSurfaceVariant
                    isDark -> pastel.container
                    else -> pastel.onContainer
                }

                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            BansifyFeedback.click()
                            onOpenService(service)
                        }
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                        .testTag("ntp_service_${service.name.lowercase()}_tile"),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .then(if (isSimple) Modifier.clip(CircleShape).background(fill) else Modifier),
                        contentAlignment = Alignment.Center
                    ) {
                        if (!isSimple) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val flowerPath = buildScallop12Path(this.size)
                                drawPath(path = flowerPath, color = fill)
                                drawPath(
                                    path = flowerPath,
                                    color = stroke,
                                    style = Stroke(width = 1.1.dp.toPx())
                                )
                            }
                        }
                        Icon(
                            imageVector = service.icon(),
                            contentDescription = stringResource(service.labelRes()),
                            tint = iconTint,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        text = stringResource(service.labelRes()),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = labelColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }

            // 6th item: Files (File Manager)
            val filesPastel = BansifyPastelPalette.Rose
            val filesFill = when {
                isSimple -> MaterialTheme.colorScheme.surfaceContainerHigh
                isDark -> BansifyTokens.DarkContainerHighest
                else -> filesPastel.container.copy(alpha = 0.85f)
            }
            val filesStroke = if (isDark) {
                filesPastel.container.copy(alpha = 0.28f)
            } else {
                filesPastel.onContainer.copy(alpha = 0.14f)
            }
            val filesTint = when {
                isSimple -> MaterialTheme.colorScheme.onSurfaceVariant
                isDark -> filesPastel.container
                else -> filesPastel.onContainer
            }

            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .clickable {
                        BansifyFeedback.click()
                        onOpenFiles()
                    }
                    .padding(horizontal = 4.dp, vertical = 2.dp)
                    .testTag("ntp_service_files_tile"),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .then(if (isSimple) Modifier.clip(CircleShape).background(filesFill) else Modifier),
                    contentAlignment = Alignment.Center
                ) {
                    if (!isSimple) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val flowerPath = buildScallop12Path(this.size)
                            drawPath(path = flowerPath, color = filesFill)
                            drawPath(
                                path = flowerPath,
                                color = filesStroke,
                                style = Stroke(width = 1.1.dp.toPx())
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.Outlined.Folder,
                        contentDescription = stringResource(R.string.service_files),
                        tint = filesTint,
                        modifier = Modifier.size(19.dp)
                    )
                }
                Spacer(Modifier.height(5.dp))
                Text(
                    text = stringResource(R.string.service_files),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = labelColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * Quick Shortcuts Part 1 — Home Shortcuts Dock Card:
 * - External heading ("Home Shortcuts") lives cleanly outside above this card.
 * - Houses 2 horizontal rows together (**6 items per row**, up to **12 items per page**),
 *   with the "+ Add" tile always anchored at the end of the first page and remaining shortcuts
 *   flowing onto swipeable pages via [HorizontalPager] with centered animated dots when > 11 shortcuts exist.
 */
@Suppress("UNUSED_PARAMETER")
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HomeShortcutsDockCard(
    shortcuts: List<ShortcutEntity>,
    onOpenUrl: (String) -> Unit,
    onOpenService: (ServiceId) -> Unit = {},
    onAddClick: () -> Unit,
    onEditShortcut: (ShortcutEntity) -> Unit
) {
    val isDark = LocalIsDarkBrowserTheme.current
    val isSimple = LocalIsSimpleTheme.current
    val accent = if (isSimple) MaterialTheme.colorScheme.primary else if (isDark) BansifyTokens.DarkPrimary else BansifyTokens.LightPrimary
    val cardContainer = if (isSimple) MaterialTheme.colorScheme.surfaceContainer else if (isDark) BansifyTokens.DarkContainer else BansifyTokens.LightContainer
    val cardBorder = when {
        isSimple -> MaterialTheme.colorScheme.outlineVariant
        isDark -> BansifyTokens.CardPurple.copy(alpha = 0.20f)
        else -> BansifyTokens.OnCardPurple.copy(alpha = 0.10f)
    }
    val labelColor = if (isSimple) MaterialTheme.colorScheme.onSurfaceVariant else if (isDark) BansifyTokens.DarkOnSurfaceVariant else BansifyTokens.LightOnSurfaceVariant
    val activeDotColor = if (isSimple) MaterialTheme.colorScheme.primary else if (isDark) BansifyTokens.DarkPrimary else BansifyTokens.LightPrimary
    val inactiveDotColor = if (isSimple) {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    } else if (isDark) {
        BansifyTokens.DarkOnSurfaceVariant.copy(alpha = 0.35f)
    } else {
        BansifyTokens.LightOnSurfaceVariant.copy(alpha = 0.30f)
    }
    val dockShape = RoundedCornerShape(24.dp)

    val columnsPerRow = 6
    val itemsPerPage = columnsPerRow * 2

    // Keep the "+ Add" tile (null) at the end of the first page, with extra shortcuts overflowing to subsequent pages.
    val firstPageShortcutLimit = (itemsPerPage - 1).coerceAtLeast(0)
    val pages: List<List<ShortcutEntity?>> = remember(shortcuts) {
        buildList {
            val firstPageShortcuts = shortcuts.take(firstPageShortcutLimit)
            add(
                buildList<ShortcutEntity?> {
                    addAll(firstPageShortcuts)
                    add(null)
                }
            )
            val overflowShortcuts = shortcuts.drop(firstPageShortcutLimit)
            if (overflowShortcuts.isNotEmpty()) {
                addAll(overflowShortcuts.chunked(itemsPerPage))
            }
        }
    }
    val isTvMode = LocalDeviceFormFactor.current == DeviceFormFactor.ANDROID_TV
    val tvRows: List<List<ShortcutEntity?>> = remember(shortcuts, columnsPerRow) {
        (shortcuts.map<ShortcutEntity, ShortcutEntity?> { it } + listOf<ShortcutEntity?>(null)).chunked(columnsPerRow)
    }
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { pages.size })
    LaunchedEffect(pages.size) {
        if (pagerState.currentPage >= pages.size) {
            pagerState.scrollToPage((pages.size - 1).coerceAtLeast(0))
        }
    }

    Surface(
        shape = dockShape,
        color = cardContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(dockShape)
            .border(1.dp, cardBorder, dockShape)
            .then(
                if (isSimple) {
                    Modifier
                } else {
                    Modifier.drawBehind {
                        val waveColor = if (isDark) {
                            BansifyTokens.CardBlue.copy(alpha = 0.07f)
                        } else {
                            BansifyTokens.CardBlue.copy(alpha = 0.38f)
                        }
                        drawPath(
                            path = buildWaveRibbonPath(
                                width = size.width,
                                height = size.height,
                                startXRatio = 0.35f,
                                crestRatio = 0.30f
                            ),
                            color = waveColor
                        )
                    }
                }
            )
            .testTag("ntp_most_visited_section")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp)
                .testTag("ntp_most_visited_row"),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (isTvMode) {
                // Android TV: a static, fully laid-out grid. No HorizontalPager here: on TV the
                // pager's snap/fling animation was being re-triggered by focus bring-into-view
                // requests and injected pointer/wheel events, so the tiles kept sliding back and
                // forth by themselves. Every row has a fixed height and every tile a stable key.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ntp_shortcuts_tv_grid"),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    tvRows.forEachIndexed { rowIndex, rowItems ->
                        key(rowIndex) {
                            ShortcutSingleRowPage(
                                pageItems = rowItems,
                                columnsPerRow = columnsPerRow,
                                isDark = isDark,
                                accent = accent,
                                labelColor = labelColor,
                                onOpenUrl = onOpenUrl,
                                onAddClick = onAddClick,
                                onEditShortcut = onEditShortcut
                            )
                        }
                    }
                }
            } else if (pages.size <= 1) {
                val singlePage = pages.first()
                ShortcutTwoRowPage(
                    pageItems = singlePage,
                    columnsPerRow = columnsPerRow,
                    reserveSecondRow = singlePage.size > columnsPerRow,
                    isDark = isDark,
                    accent = accent,
                    labelColor = labelColor,
                    onOpenUrl = onOpenUrl,
                    onAddClick = onAddClick,
                    onEditShortcut = onEditShortcut
                )
            } else {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(128.dp)
                        .testTag("ntp_shortcuts_pager"),
                    verticalAlignment = Alignment.Top
                ) { pageIndex ->
                    ShortcutTwoRowPage(
                        pageItems = pages[pageIndex],
                        columnsPerRow = columnsPerRow,
                        reserveSecondRow = true,
                        isDark = isDark,
                        accent = accent,
                        labelColor = labelColor,
                        onOpenUrl = onOpenUrl,
                        onAddClick = onAddClick,
                        onEditShortcut = onEditShortcut
                    )
                }

                Spacer(Modifier.height(6.dp))

                Row(
                    modifier = Modifier
                        .testTag("ntp_shortcuts_pager_dots")
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    repeat(pages.size) { index ->
                        val isSelected = pagerState.currentPage == index
                        val dotWidth by animateDpAsState(
                            targetValue = if (isSelected) 20.dp else 7.dp,
                            label = "shortcut_page_dot_width"
                        )
                        Box(
                            modifier = Modifier
                                .width(dotWidth)
                                .height(7.dp)
                                .clip(CircleShape)
                                .background(if (isSelected) activeDotColor else inactiveDotColor)
                                .testTag("ntp_shortcut_page_dot_$index")
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ShortcutTwoRowPage(
    pageItems: List<ShortcutEntity?>,
    columnsPerRow: Int,
    reserveSecondRow: Boolean,
    isDark: Boolean,
    accent: Color,
    labelColor: Color,
    onOpenUrl: (String) -> Unit,
    onAddClick: () -> Unit,
    onEditShortcut: (ShortcutEntity) -> Unit
) {
    val row1 = pageItems.take(columnsPerRow)
    val row2 = pageItems.drop(columnsPerRow).take(columnsPerRow)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        ShortcutSingleRowPage(
            pageItems = row1,
            columnsPerRow = columnsPerRow,
            isDark = isDark,
            accent = accent,
            labelColor = labelColor,
            onOpenUrl = onOpenUrl,
            onAddClick = onAddClick,
            onEditShortcut = onEditShortcut
        )
        if (reserveSecondRow) {
            if (row2.isNotEmpty()) {
                ShortcutSingleRowPage(
                    pageItems = row2,
                    columnsPerRow = columnsPerRow,
                    isDark = isDark,
                    accent = accent,
                    labelColor = labelColor,
                    onOpenUrl = onOpenUrl,
                    onAddClick = onAddClick,
                    onEditShortcut = onEditShortcut
                )
            } else {
                Spacer(Modifier.height(61.dp))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ShortcutSingleRowPage(
    pageItems: List<ShortcutEntity?>,
    columnsPerRow: Int,
    isDark: Boolean,
    accent: Color,
    labelColor: Color,
    onOpenUrl: (String) -> Unit,
    onAddClick: () -> Unit,
    onEditShortcut: (ShortcutEntity) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(61.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        pageItems.forEach { shortcut ->
          key(shortcut?.id ?: "add_tile") {
            if (shortcut == null) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .height(61.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            BansifyFeedback.click()
                            onAddClick()
                        }
                        .padding(vertical = 2.dp)
                        .testTag("ntp_add_shortcut_tile"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(accent.copy(alpha = if (isDark) 0.16f else 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = stringResource(R.string.home_add_shortcut),
                            tint = accent,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = stringResource(R.string.home_add_shortcut).firstWordLabel(),
                        fontSize = 10.5.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = labelColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                val rawLabel = shortcut.title.ifBlank { shortcut.url.hostLabel() }
                val shortLabel = rawLabel.firstWordLabel()

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .height(61.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .combinedClickable(
                            onClick = {
                                BansifyFeedback.click()
                                onOpenUrl(shortcut.url)
                            },
                            onLongClick = { onEditShortcut(shortcut) }
                        )
                        .padding(vertical = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Box(
                        modifier = Modifier.size(40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        SiteAvatar(
                            title = rawLabel,
                            url = shortcut.url,
                            accentColor = shortcut.accentColor,
                            size = 40.dp
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = shortLabel,
                        fontSize = 10.5.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = labelColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
          }
        }

        val emptySlots = (columnsPerRow - pageItems.size).coerceAtLeast(0)
        repeat(emptySlots) {
            Spacer(modifier = Modifier.weight(1f))
        }
    }
}

/**
 * Quick Shortcuts Part 2 — Bookmarks Dock Card:
 * - External heading ("Bookmarks" + "See all") lives cleanly outside above this card.
 * - Controlled independently by `settings.showNtpBookmarks` (OFF by default).
 * - When the user has saved bookmarks, displays them (6 per row, swipeable if > 6).
 * - When no user bookmarks exist yet, displays 6 built-in local starter bookmarks (`HOME_DEFAULT_BOOKMARKS`)
 *   that remain strictly local and are NEVER inserted into Room or synced to any cloud account.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HomeBookmarksDockCard(
    bookmarks: List<BookmarkEntity>,
    onOpenUrl: (String) -> Unit
) {
    val isDark = LocalIsDarkBrowserTheme.current
    val isSimple = LocalIsSimpleTheme.current
    val cardContainer = if (isSimple) MaterialTheme.colorScheme.surfaceContainer else if (isDark) BansifyTokens.DarkContainer else BansifyTokens.LightContainer
    val cardBorder = when {
        isSimple -> MaterialTheme.colorScheme.outlineVariant
        isDark -> BansifyTokens.CardPurple.copy(alpha = 0.20f)
        else -> BansifyTokens.OnCardPurple.copy(alpha = 0.10f)
    }
    val labelColor = if (isSimple) MaterialTheme.colorScheme.onSurfaceVariant else if (isDark) BansifyTokens.DarkOnSurfaceVariant else BansifyTokens.LightOnSurfaceVariant
    val activeDotColor = if (isSimple) MaterialTheme.colorScheme.primary else if (isDark) BansifyTokens.DarkPrimary else BansifyTokens.LightPrimary
    val inactiveDotColor = if (isSimple) {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    } else if (isDark) {
        BansifyTokens.DarkOnSurfaceVariant.copy(alpha = 0.35f)
    } else {
        BansifyTokens.LightOnSurfaceVariant.copy(alpha = 0.30f)
    }
    val dockShape = RoundedCornerShape(24.dp)

    val columnsPerRow = 6
    val displayItems: List<HomeDefaultBookmarkItem> = remember(bookmarks) {
        if (bookmarks.isNotEmpty()) {
            bookmarks.map { bm ->
                HomeDefaultBookmarkItem(
                    title = bm.title.ifBlank { bm.url.hostLabel() },
                    url = bm.url
                )
            }
        } else {
            HOME_DEFAULT_BOOKMARKS
        }
    }
    val pages: List<List<HomeDefaultBookmarkItem>> = remember(displayItems) {
        displayItems.chunked(columnsPerRow)
    }
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { pages.size.coerceAtLeast(1) })
    LaunchedEffect(pages.size) {
        val safeMax = (pages.size - 1).coerceAtLeast(0)
        if (pagerState.currentPage > safeMax) {
            pagerState.scrollToPage(safeMax)
        }
    }

    Surface(
        shape = dockShape,
        color = cardContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(dockShape)
            .border(1.dp, cardBorder, dockShape)
            .then(
                if (isSimple) {
                    Modifier
                } else {
                    Modifier.drawBehind {
                        val waveColor = if (isDark) {
                            BansifyTokens.CardPurple.copy(alpha = 0.07f)
                        } else {
                            BansifyTokens.CardPurple.copy(alpha = 0.32f)
                        }
                        drawPath(
                            path = buildWaveRibbonPath(
                                width = size.width,
                                height = size.height,
                                startXRatio = 0.52f,
                                crestRatio = 0.28f
                            ),
                            color = waveColor
                        )
                    }
                }
            )
            .testTag("ntp_bookmarks_section")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (pages.size <= 1) {
                BookmarkSingleRowPage(
                    pageItems = pages.first(),
                    columnsPerRow = columnsPerRow,
                    labelColor = labelColor,
                    onOpenUrl = onOpenUrl
                )
            } else {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(61.dp)
                        .testTag("ntp_bookmarks_pager"),
                    verticalAlignment = Alignment.CenterVertically
                ) { pageIndex ->
                    BookmarkSingleRowPage(
                        pageItems = pages[pageIndex],
                        columnsPerRow = columnsPerRow,
                        labelColor = labelColor,
                        onOpenUrl = onOpenUrl
                    )
                }

                Spacer(Modifier.height(6.dp))

                Row(
                    modifier = Modifier
                        .testTag("ntp_bookmarks_pager_dots")
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    repeat(pages.size) { index ->
                        val isSelected = pagerState.currentPage == index
                        val dotWidth by animateDpAsState(
                            targetValue = if (isSelected) 20.dp else 7.dp,
                            label = "bookmark_page_dot_width"
                        )
                        Box(
                            modifier = Modifier
                                .width(dotWidth)
                                .height(7.dp)
                                .clip(CircleShape)
                                .background(if (isSelected) activeDotColor else inactiveDotColor)
                                .testTag("ntp_bookmark_page_dot_$index")
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BookmarkSingleRowPage(
    pageItems: List<HomeDefaultBookmarkItem>,
    columnsPerRow: Int,
    labelColor: Color,
    onOpenUrl: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(61.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        pageItems.forEach { bookmark ->
            val shortLabel = bookmark.title.firstWordLabel()

            Column(
                modifier = Modifier
                    .weight(1f)
                    .height(61.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable {
                        BansifyFeedback.click()
                        onOpenUrl(bookmark.url)
                    }
                    .padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                SiteAvatar(
                    title = bookmark.title,
                    url = bookmark.url,
                    size = 40.dp
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = shortLabel,
                    fontSize = 10.5.sp,
                    lineHeight = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = labelColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }

        val emptySlots = (columnsPerRow - pageItems.size).coerceAtLeast(0)
        repeat(emptySlots) {
            Spacer(modifier = Modifier.weight(1f))
        }
    }
}

internal fun String.hostLabel(): String =
    removePrefix("https://").removePrefix("http://").removePrefix("www.").substringBefore('/').ifBlank { this }

internal fun String.initial(): String =
    hostLabel().take(1).uppercase().ifBlank { "?" }

/**
 * Extracts only the clean first word of a site or tab title so every icon tile in the dock cards
 * displays a consistent single-word label.
 */
internal fun String.firstWordLabel(): String {
    val clean = trim()
        .removePrefix("https://")
        .removePrefix("http://")
        .removePrefix("www.")
    val token = clean.split(Regex("[\\s|\\-–—:•/._]+")).firstOrNull { it.isNotBlank() }.orEmpty()
    return token.ifBlank { clean.take(8) }
}
