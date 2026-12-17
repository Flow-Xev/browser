package com.bansify.browser.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bansify.browser.R
import com.bansify.browser.browser.*
import com.bansify.browser.data.AddressBarPosition
import com.bansify.browser.data.BrowserOverlay
import com.bansify.browser.data.BrowserTab
import com.bansify.browser.data.DeviceFormFactor
import com.bansify.browser.data.ReadingModeContent
import com.bansify.browser.feedback.BansifyFeedback
import com.bansify.browser.ui.components.ToolbarDownloadChipState
import com.bansify.browser.ui.onboarding.OnboardingFlow
import com.bansify.browser.ui.theme.BansifyBrowserTheme
import com.bansify.browser.ui.theme.LocalIsDarkBrowserTheme
import com.bansify.browser.ui.theme.resolveDeviceFormFactor
import com.bansify.browser.ui.tv.TvRemoteAndPointerHost
import com.bansify.browser.viewmodel.*
import java.util.Locale

@Composable
fun BrowserApp(viewModel: BrowserViewModel) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val isSettingsLoaded by viewModel.isSettingsLoaded.collectAsStateWithLifecycle()
    val signInError by viewModel.signInError.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()
    val autoCheckUpdates by viewModel.autoCheckUpdates.collectAsStateWithLifecycle()
    val showUpdatePopup by viewModel.showUpdatePopup.collectAsStateWithLifecycle()
    val accountState by viewModel.accountState.collectAsStateWithLifecycle()
    val tabs by viewModel.tabs.collectAsStateWithLifecycle()
    val activeTab by viewModel.activeTab.collectAsStateWithLifecycle()
    BansifyFeedback.updateState(settings, activeTab.isIncognito)
    val currentConfig = LocalConfiguration.current
    val resolvedFormFactor = resolveDeviceFormFactor(settings.deviceFormFactor, context, currentConfig)

    LaunchedEffect(viewModel) {
        viewModel.destroyedTabIds.collect { tabId ->
            com.bansify.browser.browser.gecko.GeckoSessionRegistry.destroy(tabId)
        }
    }
    LaunchedEffect(viewModel) {
        viewModel.loadUrlCommands.collect { (tabId, url) ->
            val tab = viewModel.tabs.value.firstOrNull { it.id == tabId }
            if (tab != null) {
                val currentSettings = viewModel.settings.value
                com.bansify.browser.browser.gecko.GeckoSessionRegistry.getOrCreate(
                    context = context,
                    tab = tab,
                    settings = currentSettings,
                    autoLoadInitialUrl = false,
                    profileId = viewModel.activeProfile.value.id
                )
                com.bansify.browser.browser.gecko.GeckoSessionRegistry.loadUrl(tabId, url, currentSettings)
            }
        }
    }

    val systemDarkTheme = androidx.compose.foundation.isSystemInDarkTheme()
    val websiteDarkModeActive = com.bansify.browser.browser.gecko.GeckoSessionSettingsMapper
        .isWebsiteDarkModeActive(settings, systemDarkTheme)
    LaunchedEffect(isSettingsLoaded, websiteDarkModeActive, settings.forceDarkWebsites, settings.javascriptEnabled, systemDarkTheme) {
        if (isSettingsLoaded) {
            com.bansify.browser.browser.gecko.GeckoRuntimeProvider.syncDarkMode(
                context = context,
                settings = settings,
                isSystemDark = systemDarkTheme
            )
            com.bansify.browser.browser.gecko.GeckoSessionRegistry.setDarkModeState(
                isDark = websiteDarkModeActive,
                forceDark = settings.forceDarkWebsites,
                settings = settings
            )
        }
    }

    if (!isSettingsLoaded || !settings.onboardingCompleted) {
        BansifyBrowserTheme(
            themeMode = settings.themeMode,
            themeStyle = settings.themeStyle,
            accentPalette = settings.accentPalette,
            expressivePastelCards = settings.expressivePastelCards,
            compactDensity = settings.compactDensity,
            deviceFormFactor = resolvedFormFactor,
            followDeviceDpi = settings.followDeviceDpi,
            customDpi = settings.customDpi,
            isIncognito = false,
            useDynamicColor = settings.useDynamicColor
        ) {
            if (!isSettingsLoaded) {
                Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
            } else {
                OnboardingFlow(
                    onFinish = { viewModel.completeOnboarding() },
                    onSignIn = { viewModel.startBansifySignIn() },
                    onSetDefaultBrowser = {},
                    settings = settings,
                    onUpdateSettings = { transform -> viewModel.updateSettings(transform) }
                )
            }
        }
        return
    }
    val pageError by viewModel.pageError.collectAsStateWithLifecycle()
    val pendingPermission by viewModel.pendingPermission.collectAsStateWithLifecycle()
    val sitePermissionDecisions by viewModel.sitePermissionDecisions.collectAsStateWithLifecycle()
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()
    val downloadChipSavedVisible by viewModel.downloadChipSavedVisible.collectAsStateWithLifecycle()
    val bookmarks by viewModel.bookmarks.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val shortcuts by viewModel.shortcuts.collectAsStateWithLifecycle()
    val recentlyClosed by viewModel.recentlyClosedTabs.collectAsStateWithLifecycle()
    val recentSearches by viewModel.recentSearches.collectAsStateWithLifecycle()
    val overlay by viewModel.overlay.collectAsStateWithLifecycle()
    val findInPage by viewModel.findInPage.collectAsStateWithLifecycle()
    val showPageInfo by viewModel.showPageInfoSheet.collectAsStateWithLifecycle()
    val showQrScanner by viewModel.showQrScannerSheet.collectAsStateWithLifecycle()
    val readingMode by viewModel.readingModeContent.collectAsStateWithLifecycle()
    val editingBookmark by viewModel.editingBookmark.collectAsStateWithLifecycle()
    val credentials by viewModel.credentials.collectAsStateWithLifecycle()
    val readingList by viewModel.readingList.collectAsStateWithLifecycle()
    val pendingPasswordCapture by viewModel.pendingPasswordCapture.collectAsStateWithLifecycle()
    val activeTabFillableCredentials by viewModel.activeTabFillableCredentials.collectAsStateWithLifecycle()
    val pendingHomeScreenShortcut by viewModel.pendingHomeScreenShortcut.collectAsStateWithLifecycle()
    val consoleEntries by viewModel.consoleEntries.collectAsStateWithLifecycle()
    val devErrorEntries by viewModel.devErrorEntries.collectAsStateWithLifecycle()

    var overflowMenuExpanded by remember { mutableStateOf(false) }

    var pendingOsPermission by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val osPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val rememberDecision = pendingOsPermission?.second ?: false
        pendingOsPermission = null
        viewModel.answerPendingPermission(granted, rememberDecision)
    }

    val voiceScope = androidx.compose.runtime.rememberCoroutineScope()
    var voiceControllerRef by remember { mutableStateOf<com.bansify.browser.ui.voice.VoiceSearchController?>(null) }

    val voiceSearchLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = if (result.resultCode == Activity.RESULT_OK) {
            result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
        } else {
            null
        }
        voiceControllerRef?.onIntentResult(spoken)
    }

    val voiceController = remember(viewModel) {
        com.bansify.browser.ui.voice.VoiceSearchController(
            context = context.applicationContext,
            scope = voiceScope,
            onResult = { spoken -> viewModel.openUrlInActiveTab(spoken) },
            launchRecognizerIntent = { intent ->
                try {
                    voiceSearchLauncher.launch(intent)
                    true
                } catch (_: ActivityNotFoundException) {
                    false
                } catch (_: SecurityException) {
                    false
                }
            }
        )
    }
    voiceControllerRef = voiceController

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) voiceController.start() else voiceController.onPermissionDenied()
    }

    DisposableEffect(voiceController) {
        onDispose { voiceController.dismiss() }
    }

    fun launchVoiceSearch() {
        BansifyFeedback.click()
        if (voiceController.hasMicPermission()) {
            voiceController.start()
        } else {
            try {
                micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
            } catch (_: Throwable) {
                voiceController.onPermissionDenied()
            }
        }
    }

    DisposableEffect(viewModel) {
        val geckoCallbacks = object : com.bansify.browser.browser.gecko.GeckoSessionRegistry.SessionCallbacks {
            override fun onPageStarted(tabId: String, url: String) {
                viewModel.onWebPageStarted(tabId, url)
            }

            override fun onPageFinished(
                tabId: String,
                url: String,
                title: String,
                canGoBack: Boolean,
                canGoForward: Boolean,
                isSecure: Boolean
            ) {
                viewModel.onWebPageFinished(tabId, url, title, canGoBack, canGoForward, isSecure)
            }

            override fun onLocationChanged(
                tabId: String,
                url: String,
                canGoBack: Boolean,
                canGoForward: Boolean,
                isSecure: Boolean
            ) {
                viewModel.onGeckoLocationChanged(tabId, url, canGoBack, canGoForward, isSecure)
            }

            override fun onTitleChanged(tabId: String, title: String) {
                viewModel.onWebTitleReceived(tabId, title)
            }

            override fun onProgressChanged(tabId: String, progress: Int) {
                viewModel.onWebProgressChanged(tabId, progress)
            }

            override fun onSecurityChanged(tabId: String, isSecure: Boolean) {
                viewModel.onGeckoSecurityChanged(tabId, isSecure)
            }

            override fun onFaviconReceived(tabId: String, icon: android.graphics.Bitmap?) {
                viewModel.onWebFaviconReceived(tabId, icon)
            }

            override fun onOpenNewTabRequest(url: String, isIncognito: Boolean) {
                viewModel.createNewTab(
                    url = url,
                    isIncognito = isIncognito,
                    openerTabId = viewModel.activeTab.value.id
                )
            }

            override fun onPopupTabCreated(
                tabId: String,
                url: String,
                isIncognito: Boolean,
                openerTabId: String
            ) {
                viewModel.adoptPopupTab(
                    tabId = tabId,
                    isIncognito = isIncognito,
                    initialUrl = url,
                    openerTabId = openerTabId
                )
            }

            override fun onCloseTabRequest(tabId: String) {
                viewModel.closePopupTab(tabId)
            }

            override fun onPageError(tabId: String, url: String, message: String, isSslError: Boolean) {
                viewModel.onPageError(tabId, url, message, isSslError)
            }

            override fun onExternalUrlError(message: String) {
                viewModel.showSnackbar(message)
            }

            override fun onFindResults(activeMatchOrdinal: Int, numberOfMatches: Int) {
                viewModel.updateFindResults(activeMatchOrdinal, numberOfMatches)
            }

            override fun onDownloadStarted(
                fileName: String,
                url: String,
                mimeType: String,
                sizeBytes: Long,
                localPath: String,
                managerId: Long,
                isIncognito: Boolean
            ) {
                viewModel.onDownloadRecorded(fileName, url, mimeType, sizeBytes, localPath, managerId, isIncognito)
            }

            override fun onDownloadFailed(
                fileName: String,
                url: String,
                mimeType: String,
                sizeBytes: Long,
                isIncognito: Boolean
            ) {
                viewModel.onDownloadFailed(fileName, url, mimeType, sizeBytes, isIncognito)
            }

            override suspend fun onStreamDownloadStarted(
                fileName: String,
                url: String,
                mimeType: String,
                totalBytes: Long,
                isIncognito: Boolean
            ): Long {
                return viewModel.onStreamDownloadStarted(fileName, url, mimeType, totalBytes, isIncognito)
            }

            override fun onStreamDownloadProgress(downloadId: Long, progress: Float) {
                viewModel.onStreamDownloadProgress(downloadId, progress)
            }

            override fun onStreamDownloadFinished(
                downloadId: Long,
                fileName: String,
                success: Boolean,
                cancelled: Boolean,
                sizeBytes: Long,
                localPath: String,
                isIncognito: Boolean
            ) {
                viewModel.onStreamDownloadFinished(
                    downloadId = downloadId,
                    fileName = fileName,
                    success = success,
                    cancelled = cancelled,
                    sizeBytes = sizeBytes,
                    localPath = localPath,
                    isIncognito = isIncognito
                )
            }

            override fun onRequestDownloadConfirmation(
                request: com.bansify.browser.browser.gecko.PendingGeckoDownload
            ) {
                viewModel.requestDownloadConfirmation(
                    PendingDownloadConfirmRequest(
                        suggestedFileName = request.suggestedFileName,
                        url = request.url,
                        mimeType = request.mimeType,
                        sizeBytes = request.sizeBytes,
                        onConfirm = request.onConfirm,
                        onCancel = request.onCancel
                    )
                )
            }

            override fun onSitePermissionRequest(
                tabId: String,
                origin: String,
                permission: com.bansify.browser.data.SitePermission,
                onResult: (Boolean) -> Unit
            ) {
                viewModel.onSitePermissionRequest(tabId, origin, permission, onResult)
            }

            override fun onPasswordFieldDetected(
                tabId: String,
                origin: String,
                hasPasswordField: Boolean
            ) {
                if (viewModel.settings.value.saveFormDataEnabled) {
                    viewModel.onPasswordFieldDetected(tabId, origin, hasPasswordField)
                }
            }

            override fun onPasswordCaptureSubmitted(
                tabId: String,
                origin: String,
                username: String,
                plainPassword: String
            ) {
                if (viewModel.settings.value.saveFormDataEnabled) {
                    viewModel.onPasswordCaptureSubmitted(tabId, origin, username, plainPassword)
                }
            }
        }
        com.bansify.browser.browser.gecko.GeckoSessionRegistry.callbacks = geckoCallbacks
        val extensionTabBridge = object : com.bansify.browser.browser.gecko.ExtensionActionController.TabBridge {
            override fun onOpenExtensionTab(
                url: String,
                title: String?,
                selectTab: Boolean,
                isIncognito: Boolean,
                openerTabId: String?
            ): org.mozilla.geckoview.GeckoSession? {
                val created = com.bansify.browser.browser.gecko.GeckoSessionRegistry.createSessionForExtensionTab(
                    context = context,
                    initialUrl = url,
                    isIncognito = isIncognito,
                    settings = viewModel.settings.value
                ) ?: return null
                val (newTabId, newSession) = created
                viewModel.adoptPopupTab(
                    tabId = newTabId,
                    isIncognito = isIncognito,
                    initialUrl = url,
                    openerTabId = openerTabId,
                    initialTitle = title,
                    selectTab = selectTab
                )
                return newSession
            }

            override fun onOpenOptionsPage(url: String, title: String?, isIncognito: Boolean) {
                viewModel.createNewTab(
                    url = url,
                    isIncognito = isIncognito,
                    initialTitle = title,
                    openerTabId = viewModel.activeTab.value.id
                )
            }

            override fun onSelectTab(tabId: String) {
                viewModel.selectTab(tabId)
            }

            override fun onCloseTab(tabId: String) {
                viewModel.closePopupTab(tabId)
            }

            override fun isActiveTabIncognito(): Boolean = viewModel.activeTab.value.isIncognito

            override fun activeTabId(): String = viewModel.activeTab.value.id
        }
        com.bansify.browser.browser.gecko.ExtensionActionController.tabBridge = extensionTabBridge
        onDispose {
            if (com.bansify.browser.browser.gecko.GeckoSessionRegistry.callbacks === geckoCallbacks) {
                com.bansify.browser.browser.gecko.GeckoSessionRegistry.callbacks = null
            }
            if (com.bansify.browser.browser.gecko.ExtensionActionController.tabBridge === extensionTabBridge) {
                com.bansify.browser.browser.gecko.ExtensionActionController.tabBridge = null
                com.bansify.browser.browser.gecko.ExtensionActionController.dismissPopup()
            }
        }
    }

    LaunchedEffect(settings) {
        com.bansify.browser.browser.gecko.GeckoSessionRegistry.updateSettingsForAll(tabs, settings)
        com.bansify.browser.browser.gecko.GeckoRuntimeProvider.syncDarkMode(
            context = context,
            settings = settings,
            isSystemDark = systemDarkTheme
        )
    }
    LaunchedEffect(activeTab.id, activeTab.isIncognito, settings.cookiesEnabled, settings.thirdPartyCookiePolicy, settings.geckoTotalCookieProtection) {
        com.bansify.browser.browser.gecko.GeckoRuntimeProvider.syncCookieBehaviorForActiveTab(
            settings = settings,
            isIncognitoTab = activeTab.isIncognito
        )
    }

    val isIncognitoLocked by viewModel.isIncognitoLocked.collectAsStateWithLifecycle()
    val hasIncognitoTab = tabs.any { it.isIncognito }
    DisposableEffect(hasIncognitoTab) {
        val window = (context as? Activity)?.window
        if (hasIncognitoTab) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    var hadIncognitoTab by remember { mutableStateOf(false) }
    LaunchedEffect(hasIncognitoTab) {
        if (!hasIncognitoTab && isIncognitoLocked) {
            viewModel.unlockIncognitoTabs()
        }
        if (hadIncognitoTab && !hasIncognitoTab) {
            com.bansify.browser.browser.gecko.GeckoSessionRegistry.destroyIncognitoSessions()
        }
        hadIncognitoTab = hasIncognitoTab
    }
    LaunchedEffect(Unit) { viewModel.checkForUpdatesOnLaunch() }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { event ->
            snackbarHostState.currentSnackbarData?.dismiss()
            val result = snackbarHostState.showSnackbar(
                message = event.message,
                actionLabel = event.actionLabel,
                duration = SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed) {
                event.onAction?.invoke()
            }
        }
    }

    val isBookmarked = remember(bookmarks, activeTab.url) {
        if (activeTab.isNewTab) {
            false
        } else {
            val activeNorm = UrlUtils.normalizeBookmarkUrl(activeTab.url)
            bookmarks.any { UrlUtils.normalizeBookmarkUrl(it.url) == activeNorm }
        }
    }

    val tabCountForCurrentMode = remember(tabs, activeTab.isIncognito) {
        tabs.count { it.isIncognito == activeTab.isIncognito }
    }

    val downloadChipState: ToolbarDownloadChipState = remember(downloadProgress, downloadChipSavedVisible) {
        when {
            downloadProgress.isNotEmpty() -> {
                val avg = downloadProgress.values.average().toFloat().coerceIn(0f, 1f)
                ToolbarDownloadChipState.Active(
                    progress = avg,
                    activeCount = downloadProgress.size
                )
            }
            downloadChipSavedVisible -> ToolbarDownloadChipState.Saved
            else -> ToolbarDownloadChipState.Hidden
        }
    }

    fun pinCurrentPageToHomeScreen() {
        if (activeTab.isNewTab) return
        com.bansify.browser.browser.gecko.GeckoPageHelper.inspectWebAppManifest(activeTab, settings) { manifestInfo ->
            viewModel.showAddToHomeScreenSheet(manifestInfo)
        }
    }

    fun addCurrentPageToReadingList() {
        if (activeTab.isNewTab) return
        com.bansify.browser.browser.gecko.GeckoPageHelper.extractReadableArticle(activeTab, settings) { extractedTitle, paragraphs ->
            viewModel.addActiveTabToReadingList(extractedTitle, paragraphs)
        }
    }

    fun navigateBackInCurrentTab() {
        val wentBack = com.bansify.browser.browser.gecko.GeckoSessionRegistry.goBack(activeTab.id)
        if (!wentBack) {
            val openerId = activeTab.openerTabId
            val hasLivingOpener = openerId != null && tabs.any { it.id == openerId }
            if (hasLivingOpener || UrlUtils.isExtensionUrl(activeTab.url)) {
                viewModel.closeTab(activeTab.id, allowUndo = false)
            } else {
                viewModel.openUrlInActiveTab(BrowserTab.NEW_TAB_URL)
            }
        }
    }

    fun openReadingModeForCurrentTab() {
        if (activeTab.isNewTab) return
        com.bansify.browser.browser.gecko.GeckoPageHelper.extractReadableArticle(activeTab, settings) { title, paragraphs ->
            viewModel.showReadingMode(
                ReadingModeContent(
                    title = title.ifBlank { activeTab.title },
                    domain = UrlUtils.extractDisplayHost(activeTab.url),
                    url = activeTab.url,
                    paragraphs = paragraphs
                )
            )
        }
    }

    BackHandler(enabled = readingMode == null && findInPage.isActive && overlay == BrowserOverlay.None) {
        com.bansify.browser.browser.gecko.GeckoSessionRegistry.clearFindMatches(activeTab.id)
        viewModel.setFindInPageActive(false)
    }

    BackHandler(enabled = readingMode == null && !findInPage.isActive && overlay == BrowserOverlay.None && !activeTab.isNewTab) {
        navigateBackInCurrentTab()
    }

    BackHandler(
        enabled = settings.clearDataOnExitEnabled &&
            readingMode == null &&
            !findInPage.isActive &&
            overlay == BrowserOverlay.None &&
            activeTab.isNewTab
    ) {
        val hostActivity = generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<android.app.Activity>()
            .firstOrNull()
        com.bansify.browser.browser.ExitDataCleaner.performExitCleanupAndThen(
            context = context.applicationContext,
            onInMemoryClear = { clearHistory, clearTabs ->
                viewModel.onExitDataCleared(clearHistory = clearHistory, clearTabs = clearTabs)
            },
            onComplete = {
                if (hostActivity != null && !hostActivity.isFinishing && !hostActivity.isDestroyed) {
                    runCatching { hostActivity.finishAndRemoveTask() }
                        .onFailure { hostActivity.finish() }
                }
            }
        )
    }

    val isTvMode = resolvedFormFactor == DeviceFormFactor.ANDROID_TV

    val useIncognitoTheme = activeTab.isIncognito &&
        (overlay == BrowserOverlay.None || overlay is BrowserOverlay.Omnibox)

    val canUseBottomChrome = resolvedFormFactor != DeviceFormFactor.DESKTOP && !isTvMode
    val isBottomAddressBar = canUseBottomChrome && if (activeTab.isNewTab) {
        settings.homeToolbarPosition == AddressBarPosition.BOTTOM
    } else {
        settings.addressBarPosition == AddressBarPosition.BOTTOM
    }
    val isTabletLayout = when (resolvedFormFactor) {
        DeviceFormFactor.TABLET, DeviceFormFactor.DESKTOP, DeviceFormFactor.ANDROID_TV -> true
        DeviceFormFactor.PHONE -> false
        DeviceFormFactor.AUTO -> currentConfig.screenWidthDp >= 600
    }

    val etpBlockedCount by GeckoEngineController.etpBlockedCount.collectAsStateWithLifecycle()

    BindBrowserKeyboardShortcuts(
        viewModel = viewModel,
        overflowMenuExpanded = overflowMenuExpanded,
        onOverflowMenuChange = { overflowMenuExpanded = it },
        onNavigateBackInCurrentTab = { navigateBackInCurrentTab() }
    )

    BansifyBrowserTheme(
        themeMode = settings.themeMode,
        themeStyle = settings.themeStyle,
        accentPalette = settings.accentPalette,
        expressivePastelCards = settings.expressivePastelCards,
        compactDensity = settings.compactDensity,
        deviceFormFactor = resolvedFormFactor,
        followDeviceDpi = settings.followDeviceDpi,
        customDpi = settings.customDpi,
        isIncognito = useIncognitoTheme,
        useDynamicColor = settings.useDynamicColor
    ) {
        val isDarkNow = LocalIsDarkBrowserTheme.current
        val tvOverscan = if (isTvMode && settings.tvOverscanMarginDp > 0) settings.tvOverscanMarginDp.dp else 0.dp

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (tvOverscan > 0.dp) {
                        Modifier.background(MaterialTheme.colorScheme.background).padding(tvOverscan)
                    } else Modifier
                )
        ) {
            BrowserAppMainScaffold(
                viewModel = viewModel,
                snackbarHostState = snackbarHostState,
                tabs = tabs,
                activeTab = activeTab,
                tabCountForCurrentMode = tabCountForCurrentMode,
                settings = settings,
                accountState = accountState,
                isBookmarked = isBookmarked,
                findInPage = findInPage,
                isBottomAddressBar = isBottomAddressBar,
                isTabletLayout = isTabletLayout,
                overflowMenuExpanded = overflowMenuExpanded,
                onOverflowMenuChange = { overflowMenuExpanded = it },
                downloadChipState = downloadChipState,
                activeTabFillableCredentials = activeTabFillableCredentials,
                shortcuts = shortcuts,
                bookmarks = bookmarks,
                history = history,
                downloads = downloads,
                readingList = readingList,
                pageError = pageError,
                onLaunchVoiceSearch = { launchVoiceSearch() },
                onOpenReadingMode = { openReadingModeForCurrentTab() }
            )

            BrowserAppOverflowMenuHost(
                overflowMenuExpanded = overflowMenuExpanded,
                onDismissOverflow = { overflowMenuExpanded = false },
                activeTab = activeTab,
                isBookmarked = isBookmarked,
                isBottomAddressBar = isBottomAddressBar,
                settings = settings,
                viewModel = viewModel,
                onNavigateBackInCurrentTab = { navigateBackInCurrentTab() },
                onOpenReadingModeForCurrentTab = { openReadingModeForCurrentTab() },
                onAddCurrentPageToReadingList = { addCurrentPageToReadingList() },
                onPinCurrentPageToHomeScreen = { pinCurrentPageToHomeScreen() }
            )

            BrowserAppOverlaysHost(
                overlay = overlay,
                viewModel = viewModel,
                activeTab = activeTab,
                tabs = tabs,
                bookmarks = bookmarks,
                history = history,
                downloads = downloads,
                shortcuts = shortcuts,
                readingList = readingList,
                recentlyClosed = recentlyClosed,
                recentSearches = recentSearches,
                settings = settings,
                accountState = accountState,
                updateState = updateState,
                autoCheckUpdates = autoCheckUpdates,
                showUpdatePopup = showUpdatePopup,
                downloadProgress = downloadProgress,
                etpBlockedCount = etpBlockedCount,
                sitePermissionDecisions = sitePermissionDecisions,
                credentials = credentials,
                consoleEntries = consoleEntries,
                devErrorEntries = devErrorEntries,
                onLaunchVoiceSearch = { launchVoiceSearch() },
                onAddCurrentPageToReadingList = { addCurrentPageToReadingList() }
            )

            BrowserAppDialogsAndSheetsHost(
                viewModel = viewModel,
                activeTab = activeTab,
                settings = settings,
                isDarkNow = isDarkNow,
                pendingPermission = pendingPermission,
                onRequestOsPermission = { perm, rememberDecision ->
                    if (perm.isBlank()) {
                        viewModel.answerPendingPermission(false, rememberDecision)
                    } else {
                        pendingOsPermission = perm to rememberDecision
                        runCatching { osPermissionLauncher.launch(perm) }
                            .onFailure {
                                pendingOsPermission = null
                                viewModel.answerPendingPermission(false, rememberDecision)
                            }
                    }
                },
                signInError = signInError,
                readingMode = readingMode,
                showPageInfo = showPageInfo,
                showQrScanner = showQrScanner,
                editingBookmark = editingBookmark,
                pendingPasswordCapture = pendingPasswordCapture,
                pendingHomeScreenShortcut = pendingHomeScreenShortcut
            )

            com.bansify.browser.ui.voice.VoiceSearchOverlay(
                controller = voiceController,
                onTypeInstead = {
                    val tab = viewModel.activeTab.value
                    viewModel.openOverlay(BrowserOverlay.Omnibox(if (tab.isNewTab) "" else tab.url))
                }
            )

            BackHandler(enabled = voiceController.visible) { voiceController.dismiss() }

            TvRemoteAndPointerHost(
                isTvMode = isTvMode,
                onVoiceSearch = { launchVoiceSearch() },
                settings = settings,
                viewModel = viewModel,
                overflowMenuExpanded = overflowMenuExpanded,
                onOverflowMenuChange = { overflowMenuExpanded = it },
                onNavigateBackInCurrentTab = { navigateBackInCurrentTab() }
            )

            val viewingIncognitoContent = (overlay == BrowserOverlay.None && activeTab.isIncognito) ||
                (overlay is BrowserOverlay.Omnibox && activeTab.isIncognito) ||
                (overlay is BrowserOverlay.TabSwitcher && (overlay as BrowserOverlay.TabSwitcher).showIncognito)
            if (isIncognitoLocked && hasIncognitoTab && viewingIncognitoContent) {
                com.bansify.browser.ui.components.IncognitoLockOverlay(
                    incognitoTabCount = tabs.count { it.isIncognito },
                    onUnlocked = { viewModel.unlockIncognitoTabs() },
                    onSwitchToNormalTabs = { viewModel.switchToNormalTabFromIncognitoLock() }
                )
            }
        }
    }
}
