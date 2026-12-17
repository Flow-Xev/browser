package com.bansify.browser.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.bansify.browser.R
import com.bansify.browser.browser.*
import com.bansify.browser.data.AddressBarPosition
import com.bansify.browser.data.BansifyAccountState
import com.bansify.browser.data.BookmarkEntity
import com.bansify.browser.data.BrowserOverlay
import com.bansify.browser.data.BrowserSettings
import com.bansify.browser.data.BrowserTab
import com.bansify.browser.data.CredentialEntity
import com.bansify.browser.data.DownloadEntity
import com.bansify.browser.data.FindInPageState
import com.bansify.browser.data.HistoryEntity
import com.bansify.browser.data.ReadingListEntity
import com.bansify.browser.data.SettingsSubScreen
import com.bansify.browser.data.ShortcutEntity
import com.bansify.browser.ui.components.ChromeToolbar
import com.bansify.browser.ui.components.PasswordFillSuggestionBar
import com.bansify.browser.ui.components.TabletTabStrip
import com.bansify.browser.ui.components.ToolbarDownloadChipState
import com.bansify.browser.ui.screens.ChromeHomeScreen
import com.bansify.browser.ui.theme.LocalIsDarkBrowserTheme
import com.bansify.browser.viewmodel.*

@Composable
internal fun BrowserAppMainScaffold(
    viewModel: BrowserViewModel,
    snackbarHostState: SnackbarHostState,
    tabs: List<BrowserTab>,
    activeTab: BrowserTab,
    tabCountForCurrentMode: Int,
    settings: BrowserSettings,
    accountState: BansifyAccountState,
    isBookmarked: Boolean,
    findInPage: FindInPageState,
    isBottomAddressBar: Boolean,
    isTabletLayout: Boolean,
    overflowMenuExpanded: Boolean,
    onOverflowMenuChange: (Boolean) -> Unit,
    downloadChipState: ToolbarDownloadChipState,
    activeTabFillableCredentials: List<CredentialEntity>,
    shortcuts: List<ShortcutEntity>,
    bookmarks: List<BookmarkEntity>,
    history: List<HistoryEntity>,
    downloads: List<DownloadEntity>,
    readingList: List<ReadingListEntity>,
    pageError: PageError?,
    onLaunchVoiceSearch: () -> Unit,
    onOpenReadingMode: () -> Unit = {}
) {
    val context = LocalContext.current
    var dismissedFillKey by remember { mutableStateOf<Pair<String, String>?>(null) }
    var dismissedSimplifiedUrl by remember { mutableStateOf<String?>(null) }

    val activeProfile by viewModel.activeProfile.collectAsState()
    val hasUnreadBrowserAlerts by viewModel.hasUnreadBrowserAlerts.collectAsState()
    val discoverState by viewModel.discoverState.collectAsState()
    val geckoFullscreenTabId =
        com.bansify.browser.browser.gecko.GeckoContextMenuBridge.fullscreenTabId.collectAsState().value

    val toolbarComposable: @Composable (Boolean) -> Unit = { inScrollableHome ->
        ChromeToolbar(
            activeTab = activeTab,
            tabCount = tabCountForCurrentMode,
            settings = settings,
            accountState = accountState,
            isBookmarked = isBookmarked,
            findInPage = findInPage,
            isBottomPlacement = isBottomAddressBar,
            isTabletTabStripVisible = isTabletLayout,
            overflowMenuExpanded = overflowMenuExpanded,
            onOverflowMenuChange = onOverflowMenuChange,
            onHomeClick = { viewModel.navigateHome() },
            onAccountClick = {
                viewModel.openOverlay(BrowserOverlay.Settings(SettingsSubScreen.BANSIFY_ACCOUNT))
            },
            onProfileSwitcherClick = {
                viewModel.setProfileSwitcherVisible(true)
            },
            onProfileLongClick = {
                viewModel.setProfileSwitcherVisible(true)
            },
            activeProfile = activeProfile,
            onOmniboxClick = { viewModel.openOverlay(BrowserOverlay.Omnibox()) },
            onVoiceSearchClick = onLaunchVoiceSearch,
            onQrScannerClick = { viewModel.setQrScannerVisible(true) },
            onOpenMailClick = {
                viewModel.openOverlay(BrowserOverlay.Service( com.bansify.browser.data.ServiceId.MAIL ))
            },
            downloadChipState = downloadChipState,
            onDownloadChipClick = { viewModel.openOverlay(BrowserOverlay.Downloads) },
            onPageInfoClick = { viewModel.setPageInfoVisible(true) },
            onTabSwitcherClick = {
                if (!activeTab.isNewTab) {
                    com.bansify.browser.browser.gecko.GeckoSessionRegistry.captureThumbnailAsync(activeTab.id) { bmp ->
                        viewModel.onThumbnailCaptured(activeTab.id, bmp)
                    }
                }
                viewModel.openOverlay(BrowserOverlay.TabSwitcher(showIncognito = activeTab.isIncognito))
            },
            onNewTabClick = { viewModel.createNewTab(isIncognito = false) },
            onNewIncognitoTabClick = { viewModel.createNewTab(isIncognito = true) },
            onCloseActiveTabClick = { viewModel.closeTab(activeTab.id) },
            onAddTabToNewGroupClick = { viewModel.addActiveTabToNewGroup() },
            onSwipeSwitchTab = { direction ->
                if (!activeTab.isNewTab) {
                    com.bansify.browser.browser.gecko.GeckoSessionRegistry.captureThumbnailAsync(activeTab.id) { bmp ->
                        viewModel.onThumbnailCaptured(activeTab.id, bmp)
                    }
                }
                viewModel.switchAdjacentTab(direction)
            },
            onCopyUrl = { url -> copyBrowserUrlToClipboard(context, viewModel, url) },
            onPasteAndGo = { input -> viewModel.openUrlInActiveTab(input) },
            onToggleAddressBarPosition = {
                val nextPos = if (isBottomAddressBar) AddressBarPosition.TOP else AddressBarPosition.BOTTOM
                if (activeTab.isNewTab) {
                    viewModel.updateSettings { it.copy(homeToolbarPosition = nextPos) }
                    val message = if (nextPos == AddressBarPosition.BOTTOM) {
                        "Home toolbar moved to bottom"
                    } else {
                        "Home toolbar moved to top"
                    }
                    viewModel.showSnackbar(message)
                } else {
                    viewModel.updateSettings { it.copy(addressBarPosition = nextPos) }
                    val message = if (nextPos == AddressBarPosition.BOTTOM) {
                        "Address bar moved to bottom"
                    } else {
                        "Address bar moved to top"
                    }
                    viewModel.showSnackbar(message)
                }
            },
            onEditUrlClick = {
                val seed = if (activeTab.isNewTab) "" else activeTab.url
                viewModel.openOverlay(BrowserOverlay.Omnibox(seed))
            },
            onShareClick = {
                if (!activeTab.isNewTab) shareBrowserText(context, activeTab.title, activeTab.url)
            },
            onToggleBookmarkClick = { viewModel.toggleBookmarkForActiveTab() },
            onFindQueryChange = { query ->
                viewModel.updateFindQuery(query)
                com.bansify.browser.browser.gecko.GeckoSessionRegistry.findInPage(activeTab.id, query)
            },
            onFindNext = { forward ->
                com.bansify.browser.browser.gecko.GeckoSessionRegistry.findNext(activeTab.id, forward)
            },
            onCloseFindInPage = {
                com.bansify.browser.browser.gecko.GeckoSessionRegistry.clearFindMatches(activeTab.id)
                viewModel.setFindInPageActive(false)
            },
            onShieldClick = {
                viewModel.openOverlay(BrowserOverlay.Settings(SettingsSubScreen.BLOCKING_PERMISSIONS))
            },
            onSelectSearchEngine = { engine ->
                viewModel.updateSettings { it.copy(searchEngine = engine) }
            },
            onExtensionsClick = {
                viewModel.setExtensionsToolbarSheetVisible(true)
            },
            inScrollableHome = inScrollableHome,
            overflowMenuContent = {}
        )
    }

    val captureActiveTabThumbnail: () -> Unit = {
        if (!activeTab.isNewTab) {
            com.bansify.browser.browser.gecko.GeckoSessionRegistry.captureThumbnailAsync(activeTab.id) { bmp ->
                viewModel.onThumbnailCaptured(activeTab.id, bmp)
            }
        }
    }

    val tabletStripComposable: @Composable () -> Unit = {
        TabletTabStrip(
            tabs = tabs,
            activeTab = activeTab,
            onSelectTab = { tabId ->
                if (tabId != activeTab.id) {
                    captureActiveTabThumbnail()
                }
                viewModel.selectTab(tabId)
            },
            onCloseTab = { tabId -> viewModel.closeTab(tabId) },
            onNewTabClick = {
                captureActiveTabThumbnail()
                viewModel.createNewTab(isIncognito = activeTab.isIncognito)
            },
            onReorderTab = { fromTabId, toTabId -> viewModel.reorderTab(fromTabId, toTabId) },
            onOpenTabGroupsGrid = {
                captureActiveTabThumbnail()
                viewModel.openOverlay(BrowserOverlay.TabSwitcher(showIncognito = activeTab.isIncognito))
            }
        )
    }

    val isStandaloneApp by viewModel.isStandaloneWebAppMode.collectAsState()
    val isGeckoFullscreen = geckoFullscreenTabId != null && geckoFullscreenTabId == activeTab.id && !activeTab.isNewTab
    val hideChromeForWebApp = (isStandaloneApp && !activeTab.isNewTab) || isGeckoFullscreen

    val scaffoldBg = when {
        isGeckoFullscreen -> Color.Black
        activeTab.isIncognito -> com.bansify.browser.ui.theme.IncognitoBackground
        !activeTab.isNewTab && (isBottomAddressBar || hideChromeForWebApp) -> MaterialTheme.colorScheme.surface
        else -> com.bansify.browser.ui.components.expressiveCanvasColor()
    }

    // Android TV: auto-hiding top bar while browsing (hide on scroll down, show on scroll up).
    val isTvChrome = com.bansify.browser.ui.theme.LocalDeviceFormFactor.current ==
        com.bansify.browser.data.DeviceFormFactor.ANDROID_TV
    val currentOverlay by viewModel.overlay.collectAsState()
    val imeVisibleNow = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
    val tvAutoHideAllowed = isTvChrome &&
        !activeTab.isNewTab &&
        currentOverlay == BrowserOverlay.None &&
        !overflowMenuExpanded &&
        !imeVisibleNow &&
        !findInPage.isActive &&
        !hideChromeForWebApp &&
        !isBottomAddressBar
    val tvFocusManager = androidx.compose.ui.platform.LocalFocusManager.current
    androidx.compose.runtime.SideEffect {
        com.bansify.browser.ui.tv.TvChrome.activeTabId = activeTab.id
        com.bansify.browser.ui.tv.TvChrome.setAutoHideAllowed(tvAutoHideAllowed)
        com.bansify.browser.ui.tv.TvChrome.clearFocusHook = { tvFocusManager.clearFocus(force = true) }
    }
    androidx.compose.runtime.LaunchedEffect(activeTab.id, activeTab.url) {
        com.bansify.browser.ui.tv.TvChrome.show()
    }
    // TV browsing: the top bar overlays a fixed, full-height page (never resizes the GeckoView).
    val tvOverlayChrome = isTvChrome && !activeTab.isNewTab && !hideChromeForWebApp && !isBottomAddressBar
    val tvToolbarHidden = tvOverlayChrome && com.bansify.browser.ui.tv.TvChrome.toolbarHidden
    androidx.compose.runtime.SideEffect {
        com.bansify.browser.ui.tv.TvChrome.overlayInsetActive = tvOverlayChrome && currentOverlay == BrowserOverlay.None
    }
    androidx.compose.runtime.LaunchedEffect(tvToolbarHidden, tvOverlayChrome) {
        val bar = com.bansify.browser.ui.tv.TvChrome.barShown
        if (!tvOverlayChrome) {
            bar.snapTo(1f)
        } else {
            bar.animateTo(
                targetValue = if (tvToolbarHidden) 0f else 1f,
                animationSpec = androidx.compose.animation.core.tween(
                    durationMillis = 220,
                    easing = if (tvToolbarHidden) {
                        androidx.compose.animation.core.FastOutSlowInEasing
                    } else {
                        androidx.compose.animation.core.LinearOutSlowInEasing
                    }
                )
            )
        }
    }

    val topSystemBarInsetHeight = WindowInsets.statusBars
        .union(WindowInsets.displayCutout)
        .asPaddingValues()
        .calculateTopPadding()
        .coerceAtLeast(24.dp)

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        containerColor = scaffoldBg,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = if (isBottomAddressBar) Modifier else Modifier.navigationBarsPadding()
            ) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = if (LocalIsDarkBrowserTheme.current) {
                        Color(0xFF2A2D31)
                    } else {
                        Color(0xFF1F2226)
                    },
                    contentColor = Color.White,
                    actionColor = Color(0xFF8AB4F8)
                )
            }
        },
        topBar = {
            // TV browsing draws its bar as an overlay inside the page box instead (see below).
            if (!tvOverlayChrome) Column(modifier = Modifier.fillMaxWidth()) {
                if (!hideChromeForWebApp && isTabletLayout) {
                    tabletStripComposable()
                }
                if (!hideChromeForWebApp && !isBottomAddressBar && !activeTab.isNewTab) {
                    toolbarComposable(false)
                } else if (!isTabletLayout && (isBottomAddressBar || hideChromeForWebApp || activeTab.isNewTab)) {
                    // Dedicated status-bar + display-cutout shield so webpages and Home never bleed into phone top header
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(topSystemBarInsetHeight)
                            .background(scaffoldBg)
                    )
                }
            }
        },
        bottomBar = {
            if (!hideChromeForWebApp && isBottomAddressBar) toolbarComposable(false)
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .then(
                    if (!isBottomAddressBar) {
                        Modifier.navigationBarsPadding()
                    } else {
                        Modifier
                    }
                )
                .imePadding()
        ) {
            val pageBanners: @Composable () -> Unit = {
                val activeOrigin = remember(activeTab.url) {
                    com.bansify.browser.data.PasswordCrypto.extractOrigin(activeTab.url)
                }
                val currentFillKey = activeTab.id to activeOrigin
                if (!activeTab.isNewTab &&
                    !activeTab.isIncognito &&
                    activeTabFillableCredentials.isNotEmpty() &&
                    dismissedFillKey != currentFillKey
                ) {
                    PasswordFillSuggestionBar(
                        credentials = activeTabFillableCredentials,
                        onSelectCredential = { username, plainPassword ->
                            com.bansify.browser.browser.gecko.GeckoJsBridge.fillCredentialInTab(
                                activeTab.id,
                                username,
                                plainPassword
                            )
                            dismissedFillKey = currentFillKey
                        },
                        onDismiss = {
                            dismissedFillKey = currentFillKey
                        }
                    )
                }

                if (!activeTab.isNewTab &&
                    !isGeckoFullscreen &&
                    !activeTab.isLoading &&
                    settings.simplifiedViewEnabled &&
                    pageError == null &&
                    dismissedSimplifiedUrl != activeTab.url &&
                    com.bansify.browser.browser.gecko.GeckoPageHelper.isLikelyReadableArticleUrl(activeTab.url)
                ) {
                    com.bansify.browser.ui.components.SimplifiedViewBanner(
                        onOpenSimplified = {
                            dismissedSimplifiedUrl = activeTab.url
                            onOpenReadingMode()
                        },
                        onDismiss = {
                            dismissedSimplifiedUrl = activeTab.url
                        }
                    )
                }
            }
            if (!tvOverlayChrome) pageBanners()

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (activeTab.isNewTab) {
                    ChromeHomeScreen(
                        isIncognito = activeTab.isIncognito,
                        settings = settings,
                        shortcuts = shortcuts,
                        bookmarks = bookmarks,
                        topHeaderBar = if (!isBottomAddressBar) {
                            { toolbarComposable(true) }
                        } else {
                            null
                        },
                        onSearchClick = { viewModel.openOverlay(BrowserOverlay.Omnibox()) },
                        onVoiceSearchClick = onLaunchVoiceSearch,
                        onOpenUrl = { url -> viewModel.openUrlInActiveTab(url) },
                        onAddShortcut = { title, url -> viewModel.addShortcut(title, url) },
                        onUpdateShortcut = { shortcut -> viewModel.updateShortcut(shortcut) },
                        onDeleteShortcut = { id -> viewModel.deleteShortcut(id) },
                        onToggleIncognitoBlockThirdParty = { block ->
                            viewModel.toggleIncognitoBlockThirdPartyCookies(block)
                        },
                        onOpenDownloads = { viewModel.openOverlay(BrowserOverlay.Downloads) },
                        onOpenBookmarks = { viewModel.openOverlay(BrowserOverlay.Bookmarks) },
                        onOpenService = { serviceId -> viewModel.openOverlay(BrowserOverlay.Service(serviceId)) },
                        onSelectSearchEngine = { engine ->
                            viewModel.updateSettings { it.copy(searchEngine = engine) }
                        },
                        onCustomizeHomeClick = {
                            viewModel.openOverlay(BrowserOverlay.Settings(SettingsSubScreen.HOMEPAGE))
                        },
                        onOpenBugReport = {
                            viewModel.openOverlay(
                                BrowserOverlay.Settings(
                                    subScreen = SettingsSubScreen.BUG_REPORT,
                                    closeOnBack = true
                                )
                            )
                        },
                        onOpenFeatureFeedback = {
                            viewModel.openOverlay(
                                BrowserOverlay.Settings(
                                    subScreen = SettingsSubScreen.FEEDBACK,
                                    closeOnBack = true
                                )
                            )
                        },
                        onOpenBrowserAlerts = {
                            viewModel.openOverlay(BrowserOverlay.BrowserAlerts)
                        },
                        hasUnreadBrowserAlerts = hasUnreadBrowserAlerts,
                        discoverState = discoverState,
                        onHydrateDiscoverCache = { viewModel.hydrateDiscoverCacheIfPresent() },
                        onDiscoverVisible = { viewModel.onDiscoverVisible() },
                        onRefreshDiscoverMore = { scrollBack -> viewModel.refreshDiscoverMore(scrollBack) },
                        onOpenHelpSupport = {
                            viewModel.openOverlay(
                                BrowserOverlay.Settings(
                                    subScreen = SettingsSubScreen.HELP_SUPPORT,
                                    closeOnBack = true
                                )
                            )
                        },
                        onOpenSettings = {
                            viewModel.openOverlay(BrowserOverlay.Settings())
                        }
                    )
                } else {
                    com.bansify.browser.ui.gecko.GeckoViewContainer(
                        activeTab = activeTab,
                        settings = settings,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                if (!activeTab.isNewTab) {
                    val detectedVideo by viewModel.activeTabDetectedVideo.collectAsState()
                    val activeNativeVideo by viewModel.activeNativeVideoPlayer.collectAsState()
                    val video = detectedVideo
                    if (video != null && activeNativeVideo == null && pageError == null) {
                        com.bansify.browser.ui.components.FloatingNativeVideoPill(
                            video = video,
                            onOpenNativePlayer = { viewModel.openNativeVideoPlayer(video) },
                            onDismiss = { viewModel.dismissDetectedVideoForTab(activeTab.id) },
                            modifier = Modifier
                                .align(androidx.compose.ui.Alignment.BottomEnd)
                                .padding(end = 16.dp, bottom = 16.dp)
                        )
                    }
                }

                if (isGeckoFullscreen) {
                    com.bansify.browser.ui.components.GeckoFullscreenExitPill(
                        onExit = { com.bansify.browser.browser.gecko.GeckoContextMenuBridge.exitFullscreen() },
                        modifier = Modifier.align(androidx.compose.ui.Alignment.TopEnd)
                    )
                }

                if (pageError != null && pageError.tabId == activeTab.id) {
                    PageErrorOverlay(
                        error = pageError,
                        onRetry = {
                            viewModel.dismissPageError()
                            com.bansify.browser.browser.gecko.GeckoSessionRegistry.reload(pageError.tabId)
                        },
                        onClose = {
                            viewModel.dismissPageError()
                            viewModel.closeTab(pageError.tabId)
                        }
                    )
                }

                if (tvOverlayChrome) {
                    // Overlay top bar: slides/fades on a graphics layer only, so the page
                    // underneath never relayouts, moves or exposes an unpainted strip.
                    Column(
                        modifier = Modifier
                            .align(androidx.compose.ui.Alignment.TopCenter)
                            .fillMaxWidth()
                            .onSizeChanged { com.bansify.browser.ui.tv.TvChrome.toolbarHeightPx = it.height }
                            .graphicsLayer {
                                val shown = com.bansify.browser.ui.tv.TvChrome.barShown.value.coerceIn(0f, 1f)
                                translationY = -size.height * (1f - shown)
                                alpha = shown
                            }
                            .background(scaffoldBg)
                    ) {
                        if (isTabletLayout) tabletStripComposable()
                        // D-pad focus target for "move into the top bar" (pointer mode).
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(com.bansify.browser.ui.tv.TvChrome.toolbarFocusRequester)
                                .onFocusChanged { com.bansify.browser.ui.tv.TvChrome.onToolbarFocusChanged(it.hasFocus) }
                                .focusGroup()
                        ) {
                            if (findInPage.isActive) {
                                toolbarComposable(false)
                            } else {
                                com.bansify.browser.ui.tv.TvBrowsingToolbar(
                                    tab = activeTab,
                                    tabCount = tabCountForCurrentMode,
                                    onBack = {
                                        val wentBack = com.bansify.browser.browser.gecko.GeckoSessionRegistry.goBack(activeTab.id)
                                        if (!wentBack) {
                                            val openerId = activeTab.openerTabId
                                            if (openerId != null && tabs.any { it.id == openerId }) {
                                                viewModel.closeTab(activeTab.id, allowUndo = false)
                                            } else {
                                                viewModel.openUrlInActiveTab(BrowserTab.NEW_TAB_URL)
                                            }
                                        }
                                    },
                                    onForward = { com.bansify.browser.browser.gecko.GeckoSessionRegistry.goForward(activeTab.id) },
                                    onReloadOrStop = {
                                        if (activeTab.isLoading) {
                                            com.bansify.browser.browser.gecko.GeckoSessionRegistry.stopLoading(activeTab.id)
                                        } else {
                                            com.bansify.browser.browser.gecko.GeckoSessionRegistry.reload(activeTab.id)
                                        }
                                    },
                                    onHome = { viewModel.navigateHome() },
                                    onOmnibox = { viewModel.openOverlay(BrowserOverlay.Omnibox(activeTab.url)) },
                                    onTabs = {
                                        captureActiveTabThumbnail()
                                        viewModel.openOverlay(BrowserOverlay.TabSwitcher(showIncognito = activeTab.isIncognito))
                                    },
                                    onMenu = { onOverflowMenuChange(true) }
                                )
                            }
                        }
                        pageBanners()
                    }
                }
            }
        }
    }
}
