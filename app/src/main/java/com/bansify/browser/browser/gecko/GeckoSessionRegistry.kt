package com.bansify.browser.browser.gecko

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import com.bansify.browser.browser.GeckoEngineController
import com.bansify.browser.browser.handleExternalBrowserScheme
import com.bansify.browser.data.BansifyOAuth
import com.bansify.browser.data.BrowserSettings
import com.bansify.browser.data.BrowserTab
import com.bansify.browser.data.PasswordCrypto
import com.bansify.browser.data.SitePermission
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebResponse

/**
 * Isolated Mozilla [GeckoSession] lifecycle registry per tab ID.
 *
 * - Owns active [GeckoSession] instances across normal, Incognito, and service tabs.
 * - Every `getOrCreate()` has a paired `destroy(tabId)` called on tab close or profile switch.
 * - Wires `NavigationDelegate`, `ContentDelegate`, `ProgressDelegate`, `ContentBlocking.Delegate`,
 *   `PermissionDelegate`, and `SessionFinder` to reactive [StateFlow]s and [SessionCallbacks].
 */
object GeckoSessionRegistry {

    private const val TAG = "GeckoSessionRegistry"
    const val MAX_CONCURRENT_SESSIONS = 8
    private val INTERNAL_GECKO_SCHEMES = setOf(
        "http",
        "https",
        "about",
        "data",
        "blob",
        "moz-extension",
        "javascript",
        "resource",
        "chrome",
        "view-source"
    )

    interface SessionCallbacks {
        fun onPageStarted(tabId: String, url: String)
        fun onPageFinished(tabId: String, url: String, title: String, canGoBack: Boolean, canGoForward: Boolean, isSecure: Boolean)
        fun onLocationChanged(tabId: String, url: String, canGoBack: Boolean, canGoForward: Boolean, isSecure: Boolean = false)
        fun onTitleChanged(tabId: String, title: String)
        fun onProgressChanged(tabId: String, progress: Int)
        fun onSecurityChanged(tabId: String, isSecure: Boolean)
        fun onFaviconReceived(tabId: String, icon: Bitmap?) {}
        fun onOpenNewTabRequest(url: String, isIncognito: Boolean)
        /** A site called window.open() in GeckoView: a linked GeckoSession is already registered under [tabId]. */
        fun onPopupTabCreated(tabId: String, url: String, isIncognito: Boolean, openerTabId: String) {}
        /** A popup or script called window.close() inside GeckoView. */
        fun onCloseTabRequest(tabId: String) {}
        fun onPageError(tabId: String, url: String, message: String, isSslError: Boolean)
        fun onExternalUrlError(message: String) {}
        fun onFindResults(activeMatchOrdinal: Int, numberOfMatches: Int) {}
        fun onDownloadStarted(fileName: String, url: String, mimeType: String, sizeBytes: Long, localPath: String, managerId: Long, isIncognito: Boolean = false) {}
        fun onDownloadFailed(fileName: String, url: String, mimeType: String, sizeBytes: Long, isIncognito: Boolean = false) {}
        suspend fun onStreamDownloadStarted(fileName: String, url: String, mimeType: String, totalBytes: Long, isIncognito: Boolean = false): Long = -1L
        fun onStreamDownloadProgress(downloadId: Long, progress: Float) {}
        fun onStreamDownloadFinished(downloadId: Long, fileName: String, success: Boolean, cancelled: Boolean, sizeBytes: Long, localPath: String, isIncognito: Boolean = false) {}
        fun onRequestDownloadConfirmation(request: PendingGeckoDownload) {
            request.onConfirm(request.suggestedFileName)
        }
        fun onSitePermissionRequest(tabId: String, origin: String, permission: SitePermission, onResult: (Boolean) -> Unit) {
            onResult(false)
        }
        fun onPasswordFieldDetected(tabId: String, origin: String, hasPasswordField: Boolean) {}
        fun onPasswordCaptureSubmitted(tabId: String, origin: String, username: String, plainPassword: String) {}
    }

    class ManagedGeckoSession(
        val tabId: String,
        val isIncognito: Boolean,
        val session: GeckoSession
    ) {
        internal val _canGoBack = MutableStateFlow(false)
        val canGoBack: StateFlow<Boolean> = _canGoBack.asStateFlow()
        internal val _canGoForward = MutableStateFlow(false)
        val canGoForward: StateFlow<Boolean> = _canGoForward.asStateFlow()
        internal val _isLoading = MutableStateFlow(false)
        val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()
        internal val _url = MutableStateFlow("")
        val url: StateFlow<String> = _url.asStateFlow()
        internal val _title = MutableStateFlow("")
        val title: StateFlow<String> = _title.asStateFlow()
        internal val _progress = MutableStateFlow(0)
        val progress: StateFlow<Int> = _progress.asStateFlow()
        internal val _isSecure = MutableStateFlow(false)
        val isSecure: StateFlow<Boolean> = _isSecure.asStateFlow()
        @Volatile var attachedView: GeckoView? = null
        @Volatile var lastAccessedAt: Long = System.currentTimeMillis()
        @Volatile var lastLoadRequestUrl: String = ""
        @Volatile var lastLoadRequestTimeMs: Long = 0L
        @Volatile var scrollY: Int = 0
        @Volatile var awaitingExternalOpen: Boolean = false
        @Volatile var isDestroyed: Boolean = false
        @Volatile var lastSavedSessionState: GeckoSession.SessionState? = null
        @Volatile var lastSecurityOrigin: String = ""
        internal val crashTimestamps = ArrayDeque<Long>()
    }

    private const val MAX_SAVED_STATE_BYTES = 180 * 1024
    private const val MAX_SAVED_STATE_TABS = 3
    private const val MAX_PENDING_SESSION_STATES = 24
    private const val STATE_KEY_PREFIX = "gecko_state_"

    private val managedSessions = ConcurrentHashMap<String, ManagedGeckoSession>()
    private val pendingSessionStates = ConcurrentHashMap<String, GeckoSession.SessionState>()
    private val lock = Any()
    private val popupCounter = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    var activeProfileId: String = com.bansify.browser.data.BrowserProfileStore.DEFAULT_PROFILE_ID

    @Volatile
    var callbacks: SessionCallbacks? = null

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var latestSettings: BrowserSettings = BrowserSettings()

    @Volatile
    private var lastSyncedZoomPercent: Int = 100

    val count: Int
        get() = managedSessions.size

    /**
     * Saves up to [MAX_SAVED_STATE_TABS] non-incognito [GeckoSession.SessionState] snapshots
     * (strictly size-bounded below [MAX_SAVED_STATE_BYTES]) so rotation or OS process recreation
     * preserves scroll position, form inputs, and back/forward history in GeckoView tabs.
     */
    fun saveStateTo(outState: android.os.Bundle, activeTabId: String? = null) {
        val candidates = managedSessions.values
            .filter { !it.isIncognito && it.lastSavedSessionState != null }
            .sortedByDescending { managed ->
                if (managed.tabId == activeTabId) Long.MAX_VALUE else managed.lastAccessedAt
            }
            .take(MAX_SAVED_STATE_TABS)

        var totalBytes = 0
        for (managed in candidates) {
            val state = managed.lastSavedSessionState ?: continue
            runCatching {
                val parcel = android.os.Parcel.obtain()
                val sizeBytes = try {
                    parcel.writeParcelable(state, 0)
                    parcel.dataSize()
                } finally {
                    parcel.recycle()
                }
                if (totalBytes + sizeBytes <= MAX_SAVED_STATE_BYTES) {
                    outState.putParcelable("$STATE_KEY_PREFIX${managed.tabId}", state)
                    totalBytes += sizeBytes
                }
            }
        }
    }

    /**
     * Loads previously saved [GeckoSession.SessionState] parcelables from [savedState] so
     * [getOrCreate] restores them cleanly when the tab's session is opened.
     */
    fun restorePendingStatesFrom(savedState: android.os.Bundle?) {
        if (savedState == null || savedState.isEmpty) return
        runCatching {
            savedState.classLoader = GeckoSession.SessionState::class.java.classLoader
            for (key in savedState.keySet()) {
                if (!key.startsWith(STATE_KEY_PREFIX)) continue
                val tabId = key.removePrefix(STATE_KEY_PREFIX)
                if (tabId.isBlank()) continue
                val state = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    savedState.getParcelable(key, GeckoSession.SessionState::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    savedState.getParcelable(key) as? GeckoSession.SessionState
                }
                if (state != null) {
                    pendingSessionStates[tabId] = state
                }
            }
        }.onFailure { t ->
            Log.w(TAG, "Failed to restore pending GeckoSession states", t)
        }
    }

    /**
     * Pauses active GeckoView rendering when the activity moves to background (unless background
     * media playback is enabled for the active tab) to reduce CPU/battery drain.
     */
    fun onActivityPaused(activeTabId: String?, allowBackgroundMedia: Boolean) {
        if (!allowBackgroundMedia) {
            GeckoMediaSessionController.pausePlayingSessionsOnBackground()
        }
        managedSessions.values.forEach { managed ->
            val keepActive = allowBackgroundMedia &&
                (managed.tabId == activeTabId || GeckoMediaSessionController.isTabPlaying(managed.tabId))
            if (!keepActive && !managed.isDestroyed && managed.session.isOpen) {
                runCatching { managed.session.setActive(false) }
            }
        }
    }

    /**
     * Re-activates the currently attached foreground GeckoSession on activity resume so
     * surface rendering and extension tab focus resume without blank frames.
     */
    fun onActivityResumed(activeTabId: String?) {
        val active = activeTabId?.let { managedSessions[it] }
            ?: managedSessions.values.firstOrNull { !it.isDestroyed && it.attachedView != null }
            ?: return
        if (active.isDestroyed) return
        if (active.attachedView != null) {
            runCatching {
                val rt = GeckoRuntimeProvider.currentOrNull
                if (rt != null) {
                    reopenManagedSessionIfNeeded(active, rt)
                } else if (active.session.isOpen) {
                    active.awaitingExternalOpen = false
                }
                if (!active.isDestroyed && active.session.isOpen) {
                    active.session.setActive(true)
                    ExtensionActionController.setTabActive(active.tabId, active.session, true)
                }
            }
        }
    }

    private fun reopenManagedSessionIfNeeded(
        managed: ManagedGeckoSession,
        runtime: org.mozilla.geckoview.GeckoRuntime
    ) {
        if (managed.session.isOpen) {
            managed.awaitingExternalOpen = false
            return
        }
        if (managed.awaitingExternalOpen || managed.isDestroyed) return
        managed.session.open(runtime)
        val pending = if (!managed.isIncognito) {
            managed.lastSavedSessionState ?: pendingSessionStates.remove(managed.tabId)
        } else {
            null
        }
        if (pending != null) {
            GeckoRuntimeProvider.whenClearComplete {
                if (!managed.isDestroyed && managed.session.isOpen) {
                    runCatching { managed.session.restoreState(pending) }
                        .onFailure {
                            val lastUrl = managed._url.value
                            if (lastUrl.isNotBlank() && lastUrl != BrowserTab.NEW_TAB_URL) {
                                runCatching { managed.session.loadUri(lastUrl) }
                            }
                        }
                }
            }
        } else {
            val lastUrl = managed._url.value
            if (lastUrl.isNotBlank() && lastUrl != BrowserTab.NEW_TAB_URL) {
                GeckoRuntimeProvider.whenClearComplete {
                    if (!managed.isDestroyed && managed.session.isOpen) {
                        runCatching { managed.session.loadUri(lastUrl) }
                    }
                }
            }
        }
    }

    fun getAllManaged(): List<ManagedGeckoSession> = managedSessions.values.toList()

    fun findTabIdForSession(session: GeckoSession): String? =
        managedSessions.values.firstOrNull { it.session === session }?.tabId

    fun getManaged(tabId: String): ManagedGeckoSession? = managedSessions[tabId]?.also {
        it.lastAccessedAt = System.currentTimeMillis()
    }

    fun getSession(tabId: String): GeckoSession? = getManaged(tabId)?.session

    /**
     * Safely attaches [managed] to [view], clearing any previous session's `attachedView`
     * reference first so a later `DisposableEffect.onDispose` for the previous tab can never
     * accidentally release [managed]'s active session and freeze the tab.
     */
    fun attachView(managed: ManagedGeckoSession, view: GeckoView) {
        if (managed.isDestroyed || managedSessions[managed.tabId] !== managed) return
        runCatching {
            val previousSession = view.session
            if (previousSession != null && previousSession !== managed.session) {
                val prevManaged = managedSessions.values.firstOrNull { it.session === previousSession }
                if (prevManaged != null) {
                    if (prevManaged.attachedView === view) {
                        prevManaged.attachedView = null
                    }
                    ExtensionActionController.setTabActive(prevManaged.tabId, previousSession, false)
                }
                if (previousSession.isOpen) {
                    runCatching { previousSession.setActive(false) }
                }
                runCatching { view.releaseSession() }
            }
            if (managed.isDestroyed) return
            if (view.session !== managed.session) {
                val rt = GeckoRuntimeProvider.currentOrNull
                if (rt != null) {
                    reopenManagedSessionIfNeeded(managed, rt)
                } else if (managed.session.isOpen) {
                    managed.awaitingExternalOpen = false
                }
                if (managed.isDestroyed) return
                if (managed.session.isOpen) {
                    managed.session.setActive(true)
                }
                view.setSession(managed.session)
            } else {
                if (managed.session.isOpen) {
                    managed.awaitingExternalOpen = false
                    managed.session.setActive(true)
                }
            }
            if (!managed.isDestroyed) {
                managed.attachedView = view
                managed.lastAccessedAt = System.currentTimeMillis()
                ExtensionActionController.setTabActive(managed.tabId, managed.session, true)
            }
        }.onFailure { t ->
            Log.w(TAG, "attachView failed for tab=${managed.tabId}", t)
        }
    }

    /**
     * Detaches [managed] from its `GeckoView` ONLY if that view is still displaying [managed]'s
     * own [GeckoSession]. Prevents a disposed previous tab from releasing the newly active tab.
     */
    fun detachViewIfAttached(managed: ManagedGeckoSession) {
        runCatching {
            val view = managed.attachedView
            managed.attachedView = null
            if (view != null && view.session === managed.session) {
                view.releaseSession()
            }
            if (!managed.isDestroyed && managed.session.isOpen) {
                managed.session.setActive(false)
            }
            ExtensionActionController.setTabActive(managed.tabId, managed.session, false)
        }
    }

    /**
     * Releases whichever [GeckoSession] is currently attached to [view] when the view itself
     * leaves the Compose hierarchy (e.g. switching to Home or opening an overlay).
     */
    fun detachAnyView(view: GeckoView) {
        runCatching {
            val currentSession = view.session
            if (currentSession != null) {
                val owner = managedSessions.values.firstOrNull { it.session === currentSession }
                if (owner != null) {
                    if (owner.attachedView === view) {
                        owner.attachedView = null
                    }
                    ExtensionActionController.setTabActive(owner.tabId, currentSession, false)
                }
                if (currentSession.isOpen) {
                    runCatching { currentSession.setActive(false) }
                }
                view.releaseSession()
            }
        }
    }

    /**
     * Creates and registers an UNOPENED [GeckoSession] for `WebExtension.TabDelegate.onNewTab`
     * (e.g. uBlock Origin opening Dashboard or Logger via `browser.tabs.create`). GeckoView
     * opens and navigates the returned session itself.
     */
    fun createSessionForExtensionTab(
        context: Context,
        initialUrl: String,
        isIncognito: Boolean,
        settings: BrowserSettings,
        profileId: String = activeProfileId
    ): Pair<String, GeckoSession>? {
        val appContext = context.applicationContext
        appContextRef = appContext
        latestSettings = settings
        GeckoRuntimeProvider.get(appContext, settings) ?: return null
        return try {
            val tabId = "gecko_ext_${System.currentTimeMillis()}_${popupCounter.incrementAndGet()}"
            val cleanUrl = initialUrl.trim().ifBlank { "about:blank" }
            val expectedContextId = GeckoSessionSettingsMapper.resolveSessionContextId(profileId, isIncognito)
            val sessionSettings = GeckoSessionSettings.Builder()
                .usePrivateMode(isIncognito)
                .allowJavascript(settings.javascriptEnabled)
                .useTrackingProtection(
                    settings.geckoEtpLevel != com.bansify.browser.data.GeckoEtpLevel.OFF
                )
                .displayMode(GeckoSessionSettings.DISPLAY_MODE_BROWSER)
                .userAgentMode(
                    if (settings.defaultDesktopSite) {
                        GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                    } else {
                        GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                    }
                )
                .viewportMode(
                    if (settings.defaultDesktopSite) {
                        GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                    } else {
                        GeckoSessionSettings.VIEWPORT_MODE_MOBILE
                    }
                )
                .apply {
                    if (!expectedContextId.isNullOrBlank()) {
                        contextId(expectedContextId)
                    }
                }
                .build()
            val session = GeckoSession(sessionSettings)
            val managed = ManagedGeckoSession(
                tabId = tabId,
                isIncognito = isIncognito,
                session = session
            ).apply {
                awaitingExternalOpen = true
                _url.value = cleanUrl
                _isLoading.value = true
                _isSecure.value = cleanUrl.startsWith("https://", ignoreCase = true) ||
                    cleanUrl.startsWith("moz-extension://", ignoreCase = true) ||
                    cleanUrl.startsWith("about:", ignoreCase = true)
            }
            synchronized(lock) {
                evictLruBackgroundSessionIfNeeded(keepTabId = tabId)
                wireDelegates(appContext, managed)
                managedSessions[tabId] = managed
            }
            ExtensionActionController.attachSessionDelegates(managed)
            tabId to session
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to create GeckoSession for extension tab url=$initialUrl", t)
            null
        }
    }

    /**
     * Resolves the best matching non-incognito tab ID currently displaying [origin] (preferring
     * the foreground attached view, then the most recently accessed session).
     */
    fun findNonIncognitoTabIdForOrigin(origin: String, preferredUrl: String = ""): String? {
        if (origin.isBlank()) return null
        val matches = managedSessions.values.filter { managed ->
            !managed.isIncognito && PasswordCrypto.extractOrigin(managed._url.value) == origin
        }
        if (matches.isEmpty()) return null
        val cleanPreferred = preferredUrl.trim()
        if (cleanPreferred.isNotBlank()) {
            matches.firstOrNull { it.attachedView != null && it._url.value.trim() == cleanPreferred }?.let { return it.tabId }
            matches.firstOrNull { it._url.value.trim() == cleanPreferred }?.let { return it.tabId }
        }
        return matches.firstOrNull { it.attachedView != null }?.tabId
            ?: matches.maxByOrNull { it.lastAccessedAt }?.tabId
    }

    /**
     * Gets an existing [ManagedGeckoSession] for [tab] or creates and opens a new one
     * on the shared [GeckoRuntimeProvider]. Returns `null` if the runtime cannot be initialized.
     */
    fun getOrCreate(
        context: Context,
        tab: BrowserTab,
        settings: BrowserSettings,
        autoLoadInitialUrl: Boolean = true,
        profileId: String = activeProfileId
    ): ManagedGeckoSession? {
        appContextRef = context.applicationContext
        latestSettings = settings
        GeckoPromptBridge.popupsAllowed = settings.popupsAllowed
        GeckoRuntimeProvider.syncCookieBehaviorForActiveTab(settings, tab.isIncognito)
        val expectedContextId = GeckoSessionSettingsMapper.resolveSessionContextId(profileId, tab.isIncognito)
        managedSessions[tab.id]?.let { existing ->
            val contextMismatch = !tab.isIncognito && existing.session.settings.contextId != expectedContextId
            if (contextMismatch) {
                destroy(tab.id, preserveState = false)
            } else {
                if (existing.session.isOpen) {
                    existing.awaitingExternalOpen = false
                    existing.lastAccessedAt = System.currentTimeMillis()
                    applyTabAndSettings(existing, tab, settings)
                    return existing
                }
                if (existing.awaitingExternalOpen) {
                    existing.lastAccessedAt = System.currentTimeMillis()
                    return existing
                }
            }
        }
        val runtime = GeckoRuntimeProvider.get(context, settings) ?: return null
        GeckoRuntimeProvider.syncCookieBehaviorForActiveTab(settings, tab.isIncognito)
        synchronized(lock) {
            managedSessions[tab.id]?.let { existing ->
                val contextMismatch = !tab.isIncognito && existing.session.settings.contextId != expectedContextId
                if (contextMismatch) {
                    destroy(tab.id, preserveState = false)
                } else {
                    if (existing.awaitingExternalOpen && !existing.session.isOpen) {
                        existing.lastAccessedAt = System.currentTimeMillis()
                        return existing
                    }
                    if (!existing.session.isOpen) {
                        val reopened = runCatching {
                            existing.session.open(runtime)
                            true
                        }.getOrDefault(false)
                        if (!reopened) {
                            managedSessions.remove(tab.id)
                        }
                    }
                    if (existing.session.isOpen && managedSessions[tab.id] === existing) {
                        existing.awaitingExternalOpen = false
                        existing.lastAccessedAt = System.currentTimeMillis()
                        applyTabAndSettings(existing, tab, settings)
                        return existing
                    }
                }
            }
            evictLruBackgroundSessionIfNeeded(keepTabId = tab.id)
            return try {
                val useEtp = GeckoSessionSettingsMapper.shouldUseTrackingProtectionForTab(tab, settings)
                val wantDesktop = tab.isDesktopSite ||
                    tab.userAgentPreset == com.bansify.browser.data.UserAgentPreset.DESKTOP_CHROME ||
                    tab.userAgentPreset == com.bansify.browser.data.UserAgentPreset.DESKTOP_FIREFOX
                val uaOverride = GeckoSessionSettingsMapper.resolveUserAgentOverride(tab)
                val sessionSettings = GeckoSessionSettings.Builder()
                    .usePrivateMode(tab.isIncognito)
                    .allowJavascript(settings.javascriptEnabled)
                    .useTrackingProtection(useEtp)
                    .displayMode(GeckoSessionSettings.DISPLAY_MODE_BROWSER)
                    .userAgentMode(
                        if (wantDesktop) {
                            GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                        } else {
                            GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                        }
                    )
                    .viewportMode(
                        if (wantDesktop) {
                            GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                        } else {
                            GeckoSessionSettings.VIEWPORT_MODE_MOBILE
                        }
                    )
                    .apply {
                        if (!expectedContextId.isNullOrBlank()) {
                            contextId(expectedContextId)
                        }
                        if (!uaOverride.isNullOrBlank()) {
                            userAgentOverride(uaOverride)
                        }
                    }
                    .build()

                val geckoSession = GeckoSession(sessionSettings)
                val managed = ManagedGeckoSession(
                    tabId = tab.id,
                    isIncognito = tab.isIncognito,
                    session = geckoSession
                )
                wireDelegates(context.applicationContext, managed)
                geckoSession.open(runtime)
                managedSessions[tab.id] = managed
                ExtensionActionController.attachSessionDelegates(managed)

                val savedState = if (!tab.isIncognito) pendingSessionStates.remove(tab.id) else null
                if (savedState != null) {
                    managed._url.value = tab.url
                    managed.lastSavedSessionState = savedState
                    GeckoRuntimeProvider.whenClearComplete {
                        if (!managed.isDestroyed && geckoSession.isOpen) {
                            runCatching { geckoSession.restoreState(savedState) }
                                .onFailure {
                                    if (autoLoadInitialUrl && !tab.isNewTab) {
                                        loadUrl(tab.id, tab.url, settings)
                                    }
                                }
                        }
                    }
                } else if (autoLoadInitialUrl && !tab.isNewTab) {
                    loadUrl(tab.id, tab.url, settings)
                }
                Log.i(TAG, "Created real GeckoSession for tab=${tab.id} (incognito=${tab.isIncognito})")
                managed
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to create GeckoSession for tab=${tab.id}", t)
                null
            }
        }
    }

    private fun evictLruBackgroundSessionIfNeeded(keepTabId: String) {
        if (managedSessions.size < MAX_CONCURRENT_SESSIONS) return
        val candidate = managedSessions.values
            .filter { it.tabId != keepTabId && it.attachedView == null }
            .minByOrNull { it.lastAccessedAt }
            ?: managedSessions.values
                .filter { it.tabId != keepTabId }
                .minByOrNull { it.lastAccessedAt }
        if (candidate != null) {
            Log.i(TAG, "LRU evicting background GeckoSession for tab=${candidate.tabId} (limit=$MAX_CONCURRENT_SESSIONS)")
            destroy(candidate.tabId, preserveState = true)
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun shouldEvictBackgroundSessionsForTrimLevel(level: Int): Boolean {
        // ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN (20) is numerically greater than
        // TRIM_MEMORY_RUNNING_LOW (10) and fires on every normal Home/app switch;
        // only evict on critical running pressure or genuine background LRU trim.
        return level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
    }

    /**
     * Releases unattached background [GeckoSession]s when the OS signals real memory pressure.
     */
    fun onTrimMemory(level: Int) {
        if (managedSessions.isEmpty()) return
        if (!shouldEvictBackgroundSessionsForTrimLevel(level)) return
        val backgroundTabIds = managedSessions.values
            .filter { managed ->
                managed.attachedView == null &&
                    (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                        !GeckoMediaSessionController.isTabPlaying(managed.tabId))
            }
            .map { it.tabId }
        backgroundTabIds.forEach { tabId ->
            Log.i(TAG, "onTrimMemory($level): closing background GeckoSession tab=$tabId")
            destroy(tabId, preserveState = true)
        }
    }

    /**
     * Re-applies [BrowserSettings] across all open [ManagedGeckoSession]s when settings or
     * per-domain ETP bypasses change.
     */
    fun updateSettingsForAll(tabs: List<BrowserTab>, settings: BrowserSettings) {
        latestSettings = settings
        GeckoRuntimeProvider.syncSettingsIfInitialized(settings)
        val normalizedZoom = settings.textZoomPercent.coerceIn(50, 200)
        if (normalizedZoom != lastSyncedZoomPercent) {
            lastSyncedZoomPercent = normalizedZoom
            setPageZoomPercent(normalizedZoom, settings)
        } else {
            EngineCookieSyncBridge.updatePageZoomPercent(normalizedZoom)
        }
        val tabMap = tabs.associateBy { it.id }
        managedSessions.forEach { (tabId, managed) ->
            val tab = tabMap[tabId] ?: return@forEach
            applyTabAndSettings(managed, tab, settings)
        }
    }

    private fun applyTabAndSettings(
        managed: ManagedGeckoSession,
        tab: BrowserTab,
        settings: BrowserSettings
    ) {
        val currentUrl = managed._url.value.ifBlank { tab.url }
        GeckoSessionSettingsMapper.applySessionSettings(managed.session, tab, settings, currentUrl)
    }

    private fun wireDelegates(appContext: Context, managed: ManagedGeckoSession) {
        val tabId = managed.tabId
        val session = managed.session

        session.promptDelegate = GeckoPromptBridge.createDelegate()
        session.mediaSessionDelegate = GeckoMediaSessionController.createDelegate(appContext, tabId)
        session.scrollDelegate = object : GeckoSession.ScrollDelegate {
            override fun onScrollChanged(session: GeckoSession, scrollX: Int, scrollY: Int) {
                val oldY = managed.scrollY
                managed.scrollY = scrollY
                runCatching { com.bansify.browser.ui.tv.TvChrome.onRootScroll(tabId, oldY, scrollY) }
            }
        }

        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny>? {
                val targetUri = request.uri.trim()
                if (ExtensionManager.isAmoInstallUrl(targetUri)) {
                    ExtensionManager.install(appContext, targetUri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                val parsedUri = runCatching { Uri.parse(targetUri) }.getOrNull()
                if (parsedUri != null && BansifyOAuth.isCallback(parsedUri)) {
                    runCatching {
                        val callbackIntent = Intent(Intent.ACTION_VIEW, parsedUri).apply {
                            setPackage(appContext.packageName)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                        appContext.startActivity(callbackIntent)
                    }.onFailure { t ->
                        Log.w(TAG, "Failed dispatching Bansify OAuth callback from GeckoView", t)
                    }
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                val scheme = parsedUri?.scheme?.lowercase().orEmpty()
                if (parsedUri != null && scheme.isNotBlank() && scheme !in INTERNAL_GECKO_SCHEMES) {
                    val handled = handleExternalBrowserScheme(
                        context = appContext,
                        uri = parsedUri,
                        onFallbackUrl = { fallback -> loadUrl(tabId, fallback, latestSettings) },
                        onError = { msg -> callbacks?.onExternalUrlError(msg) }
                    )
                    if (handled) {
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                }
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }

            override fun onLoadError(
                session: GeckoSession,
                uri: String?,
                error: org.mozilla.geckoview.WebRequestError
            ): GeckoResult<String>? {
                val failedUrl = uri.orEmpty().ifBlank { managed._url.value }
                val isSsl = error.category == org.mozilla.geckoview.WebRequestError.ERROR_CATEGORY_SECURITY
                val message = when (error.category) {
                    org.mozilla.geckoview.WebRequestError.ERROR_CATEGORY_SECURITY ->
                        "Secure connection failed — SSL/TLS certificate is invalid or untrusted"
                    org.mozilla.geckoview.WebRequestError.ERROR_CATEGORY_NETWORK ->
                        "Unable to connect — check your internet connection and try again"
                    org.mozilla.geckoview.WebRequestError.ERROR_CATEGORY_URI ->
                        "Invalid or unreachable web address"
                    org.mozilla.geckoview.WebRequestError.ERROR_CATEGORY_PROXY ->
                        "Proxy server refused the connection"
                    else -> "This page could not be loaded (error ${error.code})"
                }
                callbacks?.onPageError(tabId, failedUrl, message, isSsl)
                return GeckoResult.fromValue(null)
            }

            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                val cleanUrl = url.orEmpty().trim()
                val isTransientBlank = cleanUrl.isBlank() ||
                    cleanUrl.startsWith("data:text/html", ignoreCase = true) ||
                    (cleanUrl.equals("about:blank", ignoreCase = true) &&
                        managed._url.value.isNotBlank() &&
                        !managed._url.value.equals("about:blank", ignoreCase = true))
                if (!isTransientBlank) {
                    managed._url.value = cleanUrl
                    val nextIsSecure = when {
                        cleanUrl.startsWith("moz-extension://", ignoreCase = true) ||
                            cleanUrl.startsWith("about:", ignoreCase = true) ||
                            GeckoEngineController.isGeckoDiagnosticUrl(cleanUrl) -> true
                        cleanUrl.startsWith("https://", ignoreCase = true) -> {
                            val newOrigin = PasswordCrypto.extractOrigin(cleanUrl)
                            if (newOrigin.isNotEmpty() && managed.lastSecurityOrigin == newOrigin) {
                                managed._isSecure.value
                            } else {
                                managed.lastSecurityOrigin = ""
                                true
                            }
                        }
                        else -> {
                            managed.lastSecurityOrigin = ""
                            false
                        }
                    }
                    managed._isSecure.value = nextIsSecure
                    // Dynamically update ETP from user settings & per-site ETP bypasses
                    runCatching {
                        session.settings.useTrackingProtection =
                            GeckoSessionSettingsMapper.shouldUseTrackingProtection(
                                url = cleanUrl,
                                isIncognito = managed.isIncognito,
                                settings = latestSettings
                            )
                    }
                    callbacks?.onLocationChanged(
                        tabId = tabId,
                        url = cleanUrl,
                        canGoBack = managed._canGoBack.value,
                        canGoForward = managed._canGoForward.value,
                        isSecure = nextIsSecure
                    )
                }
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                managed._canGoBack.value = canGoBack
                callbacks?.onLocationChanged(
                    tabId = tabId,
                    url = managed._url.value,
                    canGoBack = canGoBack,
                    canGoForward = managed._canGoForward.value,
                    isSecure = managed._isSecure.value
                )
            }

            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                managed._canGoForward.value = canGoForward
                callbacks?.onLocationChanged(
                    tabId = tabId,
                    url = managed._url.value,
                    canGoBack = managed._canGoBack.value,
                    canGoForward = canGoForward,
                    isSecure = managed._isSecure.value
                )
            }

            override fun onNewSession(
                session: GeckoSession,
                uri: String
            ): GeckoResult<GeckoSession>? {
                if (uri.isNotBlank() && ExtensionManager.isAmoInstallUrl(uri)) {
                    ExtensionManager.install(appContext, uri)
                    return GeckoResult.fromValue(null)
                }
                return try {
                    val popupTabId = "gecko_popup_${System.currentTimeMillis()}_${popupCounter.incrementAndGet()}"
                    val currentSettings = latestSettings
                    val initialUrl = uri.ifBlank { "about:blank" }
                    val useEtp = GeckoSessionSettingsMapper.shouldUseTrackingProtection(
                        url = initialUrl,
                        isIncognito = managed.isIncognito,
                        settings = currentSettings
                    )
                    val parentContextId = if (!managed.isIncognito) {
                        managed.session.settings.contextId
                    } else {
                        null
                    }
                    val popupSessionSettings = GeckoSessionSettings.Builder()
                        .usePrivateMode(managed.isIncognito)
                        .allowJavascript(currentSettings.javascriptEnabled)
                        .useTrackingProtection(useEtp)
                        .displayMode(GeckoSessionSettings.DISPLAY_MODE_BROWSER)
                        .userAgentMode(managed.session.settings.userAgentMode)
                        .viewportMode(managed.session.settings.viewportMode)
                        .apply {
                            if (!parentContextId.isNullOrBlank()) {
                                contextId(parentContextId)
                            }
                        }
                        .build()
                    // Return an UNOPENED GeckoSession so GeckoView opens and links it to the
                    // opener (preserving window.opener, OAuth postMessage, and dFPI login heuristics).
                    val popupSession = GeckoSession(popupSessionSettings)
                    val popupManaged = ManagedGeckoSession(
                        tabId = popupTabId,
                        isIncognito = managed.isIncognito,
                        session = popupSession
                    ).apply {
                        awaitingExternalOpen = true
                        _url.value = initialUrl
                        _isLoading.value = true
                        if (initialUrl != "about:blank") {
                            _isSecure.value = initialUrl.startsWith("https://", ignoreCase = true) ||
                                initialUrl.startsWith("moz-extension://", ignoreCase = true)
                        }
                    }
                    synchronized(lock) {
                        evictLruBackgroundSessionIfNeeded(keepTabId = popupTabId)
                        wireDelegates(appContext, popupManaged)
                        managedSessions[popupTabId] = popupManaged
                    }
                    ExtensionActionController.attachSessionDelegates(popupManaged)
                    callbacks?.onPopupTabCreated(
                        tabId = popupTabId,
                        url = initialUrl,
                        isIncognito = managed.isIncognito,
                        openerTabId = tabId
                    )
                    GeckoResult.fromValue(popupSession)
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to create linked popup GeckoSession for uri=$uri", t)
                    if (uri.isNotBlank()) {
                        callbacks?.onOpenNewTabRequest(uri, managed.isIncognito)
                    }
                    GeckoResult.fromValue(null)
                }
            }
        }

        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCloseRequest(session: GeckoSession) {
                callbacks?.onCloseTabRequest(tabId)
            }

            override fun onTitleChange(session: GeckoSession, title: String?) {
                val cleanTitle = title.orEmpty()
                if (cleanTitle.isNotBlank()) {
                    managed._title.value = cleanTitle
                    callbacks?.onTitleChanged(tabId, cleanTitle)
                }
            }

            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                GeckoContextMenuBridge.setFullscreen(tabId, fullScreen)
            }

            override fun onContextMenu(
                session: GeckoSession,
                screenX: Int,
                screenY: Int,
                element: GeckoSession.ContentDelegate.ContextElement
            ) {
                GeckoContextMenuBridge.showContextMenu(
                    GeckoContextMenuRequest(
                        tabId = tabId,
                        linkUrl = element.linkUri,
                        srcUrl = element.srcUri,
                        title = element.title,
                        altText = element.altText,
                        isImage = element.type == GeckoSession.ContentDelegate.ContextElement.TYPE_IMAGE,
                        isIncognito = managed.isIncognito
                    )
                )
            }

            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                val downloadUrl = response.uri
                if (ExtensionManager.isAmoInstallUrl(downloadUrl)) {
                    ExtensionManager.install(appContext, downloadUrl)
                    return
                }
                val currentSettings = latestSettings
                val isDesktopMode = managed.session.settings.userAgentMode ==
                    GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                val uaOverride = managed.session.settings.userAgentOverride
                GeckoDownloadHelper.handleExternalResponse(
                    context = appContext,
                    response = response,
                    isIncognito = managed.isIncognito,
                    isDesktopSite = isDesktopMode,
                    userAgentOverride = uaOverride,
                    httpsOnly = currentSettings.geckoHttpsOnlyMode,
                    notificationsEnabled = currentSettings.downloadNotificationsEnabled,
                    askBeforeSaving = currentSettings.askWhereToSaveDownloads,
                    onRequestConfirm = { req ->
                        val cb = callbacks
                        if (cb != null) {
                            cb.onRequestDownloadConfirmation(req)
                        } else {
                            req.onConfirm(req.suggestedFileName)
                        }
                    },
                    onDownloadRecorded = { fileName, url, mimeType, sizeBytes, localPath, managerId ->
                        callbacks?.onDownloadStarted(fileName, url, mimeType, sizeBytes, localPath, managerId, managed.isIncognito)
                    },
                    onDownloadFailed = { fileName, url, mimeType, sizeBytes ->
                        callbacks?.onDownloadFailed(fileName, url, mimeType, sizeBytes, managed.isIncognito)
                    },
                    onStreamStarted = { fileName, url, mimeType, totalBytes ->
                        callbacks?.onStreamDownloadStarted(fileName, url, mimeType, totalBytes, managed.isIncognito) ?: -1L
                    },
                    onStreamProgress = { downloadId, progress ->
                        callbacks?.onStreamDownloadProgress(downloadId, progress)
                    },
                    onStreamFinished = { downloadId, fileName, success, cancelled, sizeBytes, localPath ->
                        callbacks?.onStreamDownloadFinished(downloadId, fileName, success, cancelled, sizeBytes, localPath, managed.isIncognito)
                    }
                )
            }

            override fun onCrash(session: GeckoSession) {
                val now = System.currentTimeMillis()
                val recentCrashes = synchronized(managed.crashTimestamps) {
                    while (managed.crashTimestamps.isNotEmpty() && now - managed.crashTimestamps.first() > 60_000L) {
                        managed.crashTimestamps.removeFirst()
                    }
                    managed.crashTimestamps.addLast(now)
                    managed.crashTimestamps.size
                }
                val lastUrl = managed._url.value
                if (managed.attachedView == null) {
                    Log.w(TAG, "Background Gecko content process crashed for tab=$tabId; deferring reopen")
                    return
                }
                if (recentCrashes > 2) {
                    Log.e(TAG, "Gecko tab=$tabId crashed $recentCrashes times in 60s; halting auto-reload")
                    callbacks?.onPageError(
                        tabId = tabId,
                        url = lastUrl,
                        message = "This tab crashed repeatedly. Tap Try again to reload.",
                        isSslError = false
                    )
                    return
                }
                Log.w(TAG, "Gecko content process crashed for tab=$tabId (attempt $recentCrashes); reopening")
                runCatching {
                    val rt = GeckoRuntimeProvider.currentOrNull
                    if (rt != null && !session.isOpen) {
                        session.open(rt)
                        if (lastUrl.isNotBlank()) {
                            session.loadUri(lastUrl)
                        }
                    }
                }
            }

            override fun onKill(session: GeckoSession) {
                if (managed.attachedView == null) {
                    Log.i(TAG, "Background Gecko content process killed by OS for tab=$tabId; will reopen lazily")
                    return
                }
                Log.i(TAG, "Foreground Gecko content process killed by OS for tab=$tabId; reopening")
                runCatching {
                    val rt = GeckoRuntimeProvider.currentOrNull
                    if (rt != null && !session.isOpen) {
                        session.open(rt)
                        val lastUrl = managed._url.value
                        if (lastUrl.isNotBlank()) {
                            session.loadUri(lastUrl)
                        }
                    }
                }
            }
        }

        session.contentBlockingDelegate = object : ContentBlocking.Delegate {
            override fun onContentBlocked(
                session: GeckoSession,
                event: ContentBlocking.BlockEvent
            ) {
                GeckoEngineController.recordNativeGeckoContentBlock(event.antiTrackingCategory)
            }
        }

        session.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onAndroidPermissionsRequest(
                session: GeckoSession,
                permissions: Array<out String>?,
                callback: GeckoSession.PermissionDelegate.Callback
            ) {
                val permList = permissions?.filter { it.isNotBlank() }.orEmpty()
                if (permList.isEmpty()) {
                    callback.grant()
                    return
                }
                GeckoContextMenuBridge.requestAndroidPermissions(tabId, permList) { granted ->
                    if (granted) callback.grant() else callback.reject()
                }
            }

            override fun onMediaPermissionRequest(
                session: GeckoSession,
                uri: String,
                video: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                callback: GeckoSession.PermissionDelegate.MediaCallback
            ) {
                val selectedVideo = video?.firstOrNull()
                val selectedAudio = audio?.firstOrNull()
                val cb = callbacks
                if ((selectedVideo == null && selectedAudio == null) || cb == null) {
                    callback.reject()
                    return
                }
                val host = runCatching { Uri.parse(uri).host }.getOrNull().orEmpty().ifBlank { uri }
                when {
                    selectedVideo != null && selectedAudio != null -> {
                        cb.onSitePermissionRequest(tabId, host, SitePermission.CAMERA) { camAllowed ->
                            cb.onSitePermissionRequest(tabId, host, SitePermission.MICROPHONE) { micAllowed ->
                                val grantVideo = if (camAllowed) selectedVideo else null
                                val grantAudio = if (micAllowed) selectedAudio else null
                                if (grantVideo != null || grantAudio != null) {
                                    callback.grant(grantVideo, grantAudio)
                                } else {
                                    callback.reject()
                                }
                            }
                        }
                    }
                    selectedVideo != null -> {
                        cb.onSitePermissionRequest(tabId, host, SitePermission.CAMERA) { camAllowed ->
                            if (camAllowed) callback.grant(selectedVideo, null) else callback.reject()
                        }
                    }
                    else -> {
                        cb.onSitePermissionRequest(tabId, host, SitePermission.MICROPHONE) { micAllowed ->
                            if (micAllowed) callback.grant(null, selectedAudio) else callback.reject()
                        }
                    }
                }
            }

            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission
            ): GeckoResult<Int>? {
                val sitePerm = when (perm.permission) {
                    GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> SitePermission.LOCATION
                    GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> SitePermission.NOTIFICATIONS
                    GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS,
                    GeckoSession.PermissionDelegate.PERMISSION_TRACKING,
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE -> {
                        val decision = GeckoSessionSettingsMapper.resolveContentPermissionValue(
                            permission = perm.permission,
                            pageUri = perm.uri,
                            thirdPartyOrigin = perm.thirdPartyOrigin,
                            privateMode = perm.privateMode || managed.isIncognito,
                            settings = latestSettings
                        )
                        return GeckoResult.fromValue(decision)
                    }
                    else -> return GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_PROMPT)
                }
                val host = runCatching { Uri.parse(perm.uri).host }.getOrNull().orEmpty().ifBlank { perm.uri }
                val res = GeckoResult<Int>()
                val cb = callbacks
                if (cb == null) {
                    res.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
                } else {
                    cb.onSitePermissionRequest(tabId, host, sitePerm) { allowed ->
                        res.complete(
                            if (allowed) {
                                GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                            } else {
                                GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                            }
                        )
                    }
                }
                return res
            }
        }

        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                managed.awaitingExternalOpen = false
                managed.scrollY = 0
                managed._isLoading.value = true
                managed._progress.value = 15
                val cleanUrl = url.trim()
                val isTransientBlank = cleanUrl.isBlank() ||
                    cleanUrl.equals("about:blank", ignoreCase = true) ||
                    cleanUrl.startsWith("data:text/html", ignoreCase = true)
                if (!isTransientBlank) {
                    managed._url.value = cleanUrl
                    if (!managed.isIncognito) {
                        callbacks?.onPasswordFieldDetected(tabId, PasswordCrypto.extractOrigin(cleanUrl), false)
                    }
                    callbacks?.onPageStarted(tabId, cleanUrl)
                } else {
                    // Preserve the existing tab URL during transient about:blank redirects so
                    // the active tab never flips to isNewTab and flashes the Home screen.
                    callbacks?.onProgressChanged(tabId, 15)
                }
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                val clamped = progress.coerceIn(0, 100)
                managed._progress.value = clamped
                managed._isLoading.value = clamped in 1..99
                callbacks?.onProgressChanged(tabId, clamped)
            }

            override fun onSecurityChange(
                session: GeckoSession,
                securityInfo: GeckoSession.ProgressDelegate.SecurityInformation
            ) {
                managed.lastSecurityOrigin = PasswordCrypto.extractOrigin(managed._url.value)
                managed._isSecure.value = securityInfo.isSecure
                callbacks?.onSecurityChanged(tabId, securityInfo.isSecure)
            }

            override fun onSessionStateChange(
                session: GeckoSession,
                sessionState: GeckoSession.SessionState
            ) {
                if (!managed.isIncognito) {
                    managed.lastSavedSessionState = sessionState
                }
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                managed._isLoading.value = false
                managed._progress.value = 100
                val currentUrl = managed._url.value.trim()
                if (currentUrl.isBlank() || currentUrl.equals("about:blank", ignoreCase = true)) {
                    // Initial about:blank popup/redirect document finished before the target URL arrived;
                    // never overwrite the tab's URL with blank (which would flash the Home page).
                    return
                }
                val currentTitle = managed._title.value
                callbacks?.onPageFinished(
                    tabId = tabId,
                    url = currentUrl,
                    title = currentTitle,
                    canGoBack = managed._canGoBack.value,
                    canGoForward = managed._canGoForward.value,
                    isSecure = managed._isSecure.value
                )
                GeckoFaviconFetcher.fetchForPage(
                    url = currentUrl,
                    isIncognito = managed.isIncognito
                ) { iconBmp ->
                    callbacks?.onFaviconReceived(tabId, iconBmp)
                }
                val isDesktopMode = session.settings.userAgentMode ==
                    GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                GeckoJsBridge.injectPrivacyDomHardeningIfEnabled(
                    tabId = tabId,
                    isDesktop = isDesktopMode,
                    settings = latestSettings
                )
            }
        }
    }

    fun loadUrl(tabId: String, url: String, settings: BrowserSettings? = null) {
        if (settings != null) latestSettings = settings
        val managed = managedSessions[tabId] ?: return
        if (managed.isDestroyed) return
        if (url.isBlank() || url == BrowserTab.NEW_TAB_URL) {
            if (managed.session.isOpen) {
                runCatching { managed.session.stop() }
            }
            return
        }
        runCatching {
            val rt = GeckoRuntimeProvider.currentOrNull
            if (!managed.session.isOpen && rt != null) {
                managed.session.open(rt)
            }
            if (GeckoEngineController.isGeckoDiagnosticUrl(url)) {
                managed._url.value = GeckoEngineController.ABOUT_GECKO_URL
                managed._title.value = "about:gecko"
                managed._isSecure.value = true
                val html = GeckoEngineController.buildAboutGeckoHtml(
                    settings = settings ?: BrowserSettings()
                )
                val encoded = android.util.Base64.encodeToString(
                    html.toByteArray(Charsets.UTF_8),
                    android.util.Base64.NO_WRAP
                )
                managed.session.loadUri("data:text/html;charset=utf-8;base64,$encoded")
                return
            }
            if (settings != null) {
                managed.session.settings.useTrackingProtection =
                    GeckoSessionSettingsMapper.shouldUseTrackingProtection(
                        url = url,
                        isIncognito = managed.isIncognito,
                        settings = settings
                    )
            }
            val now = System.currentTimeMillis()
            if (managed.lastLoadRequestUrl == url &&
                (now - managed.lastLoadRequestTimeMs) < 900L &&
                managed._isLoading.value
            ) {
                return
            }
            managed.lastLoadRequestUrl = url
            managed.lastLoadRequestTimeMs = now
            managed._url.value = url
            managed._isLoading.value = true
            GeckoRuntimeProvider.whenClearComplete {
                if (!managed.isDestroyed && managed.session.isOpen) {
                    runCatching { managed.session.loadUri(url) }
                }
            }
        }.onFailure { t ->
            Log.e(TAG, "loadUrl failed for tab=$tabId url=$url", t)
        }
    }

    fun reloadOpenNonIncognitoSessions() {
        managedSessions.values.forEach { managed ->
            val currentUrl = managed._url.value
            if (!managed.isIncognito &&
                currentUrl.isNotBlank() &&
                currentUrl != BrowserTab.NEW_TAB_URL &&
                !GeckoEngineController.isGeckoDiagnosticUrl(currentUrl)
            ) {
                runCatching { managed.session.reload() }
            }
        }
    }

    fun findInPage(tabId: String, query: String) {
        val session = managedSessions[tabId]?.session ?: return
        runCatching {
            if (query.isBlank()) {
                session.finder.clear()
                callbacks?.onFindResults(0, 0)
            } else {
                session.finder.find(query, 0).accept(
                    { res -> callbacks?.onFindResults(res?.current ?: 0, res?.total ?: 0) },
                    { _ -> }
                )
            }
        }
    }

    fun findNext(tabId: String, forward: Boolean) {
        val session = managedSessions[tabId]?.session ?: return
        runCatching {
            val flag = if (forward) 0 else GeckoSession.FINDER_FIND_BACKWARDS
            session.finder.find(null, flag).accept(
                { res -> callbacks?.onFindResults(res?.current ?: 0, res?.total ?: 0) },
                { _ -> }
            )
        }
    }

    fun clearFindMatches(tabId: String) {
        val session = managedSessions[tabId]?.session ?: return
        runCatching {
            session.finder.clear()
            callbacks?.onFindResults(0, 0)
        }
    }

    fun goBack(tabId: String): Boolean {
        val managed = managedSessions[tabId] ?: return false
        if (!managed._canGoBack.value) return false
        runCatching { managed.session.goBack() }
        return true
    }

    fun goForward(tabId: String): Boolean {
        val managed = managedSessions[tabId] ?: return false
        if (!managed._canGoForward.value) return false
        runCatching { managed.session.goForward() }
        return true
    }

    fun reload(tabId: String) {
        managedSessions[tabId]?.let { runCatching { it.session.reload() } }
    }

    fun stopLoading(tabId: String) {
        managedSessions[tabId]?.let { runCatching { it.session.stop() } }
    }

    fun setDesktopSite(tabId: String, enabled: Boolean) {
        val managed = managedSessions[tabId] ?: return
        runCatching {
            managed.session.settings.userAgentOverride = null
            managed.session.settings.userAgentMode = if (enabled) {
                GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
            } else {
                GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            }
            managed.session.settings.viewportMode = if (enabled) {
                GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
            } else {
                GeckoSessionSettings.VIEWPORT_MODE_MOBILE
            }
            val currentUrl = managed._url.value
            val targetUrl = if (enabled && currentUrl.isNotBlank() && currentUrl != BrowserTab.NEW_TAB_URL) {
                com.bansify.browser.browser.rewriteMobileHostToDesktop(currentUrl)
            } else {
                currentUrl
            }
            if (targetUrl.isNotBlank() && targetUrl != currentUrl) {
                managed.session.loadUri(targetUrl)
            } else {
                managed.session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
            }
        }
    }

    /**
     * Applies [tab]'s User-Agent preset / custom string to its live [GeckoSession] and reloads if open.
     */
    fun applyUserAgentForTab(
        tab: BrowserTab,
        settings: BrowserSettings = latestSettings,
        reloadIfOpen: Boolean = true
    ) {
        val managed = managedSessions[tab.id] ?: return
        applyTabAndSettings(managed, tab, settings)
        if (reloadIfOpen && managed.session.isOpen) {
            val currentUrl = managed._url.value
            if (currentUrl.isNotBlank() && currentUrl != BrowserTab.NEW_TAB_URL) {
                runCatching { managed.session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE) }
            }
        }
    }

    /**
     * Applies live page zoom ([zoomPercent] in 50..200) across GeckoView sessions.
     * Uses the built-in extension's CSS `:root { zoom }` for smooth full-page scaling when JS is
     * enabled, with an immediate inline fallback for `about:gecko` or before the extension port
     * connects, and native `GeckoRuntimeSettings.fontSizeFactor` when JS is disabled.
     */
    fun setPageZoomPercent(
        zoomPercent: Int,
        settings: BrowserSettings = latestSettings
    ) {
        val clamped = zoomPercent.coerceIn(50, 200)
        lastSyncedZoomPercent = clamped
        latestSettings = settings.copy(textZoomPercent = clamped)
        EngineCookieSyncBridge.updatePageZoomPercent(clamped)
        GeckoRuntimeProvider.currentOrNull?.let { rt ->
            runCatching {
                val rs = rt.settings
                if (rs.automaticFontSizeAdjustment) {
                    rs.automaticFontSizeAdjustment = false
                }
                rs.fontSizeFactor = if (settings.javascriptEnabled) 1.0f else (clamped / 100f)
            }
        }
        if (!settings.javascriptEnabled) return
        val portReady = EngineCookieSyncBridge.isPortConnected
        val factorStr = String.format(java.util.Locale.US, "%.2f", clamped / 100f)
        val jsUri = if (clamped == 100) {
            "javascript:(function(){try{var el=document.getElementById('__bansify_page_zoom__');if(el&&el.parentNode)el.parentNode.removeChild(el);}catch(_){}})();"
        } else {
            "javascript:(function(){try{var id='__bansify_page_zoom__';var css=':root{zoom:$factorStr!important;}';var el=document.getElementById(id);if(el){el.textContent=css;}else{el=document.createElement('style');el.id=id;el.textContent=css;(document.head||document.documentElement).appendChild(el);}}catch(_){}})();"
        }
        managedSessions.values.forEach { managed ->
            val currentUrl = managed._url.value
            val isDiagnostic = GeckoEngineController.isGeckoDiagnosticUrl(currentUrl)
            if (managed.session.isOpen && (isDiagnostic || !portReady)) {
                runCatching { managed.session.loadUri(jsUri) }
            }
        }
    }

    /**
     * Synchronizes website dark mode and optional force-dark CSS darkening across open tabs.
     * Native `prefers-color-scheme: dark` is handled by GeckoRuntimeSettings.preferredColorScheme
     * plus the built-in extension's `browserSettings.overrideContentColorScheme`;
     * force-dark only activates when BOTH [isDark] and [forceDark] are enabled.
     */
    fun setDarkModeState(
        isDark: Boolean,
        forceDark: Boolean,
        settings: BrowserSettings = latestSettings
    ) {
        latestSettings = settings.copy(forceDarkWebsites = forceDark)
        EngineCookieSyncBridge.updateDarkModeState(isDark, forceDark)
        if (!settings.javascriptEnabled) return
        val portReady = EngineCookieSyncBridge.isPortConnected
        if (portReady) return

        val jsUri = if (!isDark || !forceDark) {
            "javascript:(function(){try{document.documentElement&&document.documentElement.removeAttribute('data-bansify-fd');var s=document.getElementById('__bansify_force_dark__');if(s&&s.parentNode)s.parentNode.removeChild(s);}catch(_){}})();"
        } else {
            "javascript:(function(){try{var id='__bansify_force_dark__';var parse=function(c){var m=String(c||'').match(/rgba?\\(\\s*([\\d.]+)\\s*,\\s*([\\d.]+)\\s*,\\s*([\\d.]+)(?:\\s*,\\s*([\\d.]+))?\\s*\\)/i);if(!m)return null;var a=m[4]!==undefined?Number(m[4]):1;if(!isFinite(a)||a<=0.08)return null;return(0.2126*Number(m[1])+0.7152*Number(m[2])+0.0722*Number(m[3]))/255;};var bg=(document.body&&parse(getComputedStyle(document.body).backgroundColor))??parse(getComputedStyle(document.documentElement).backgroundColor);if(bg!==null&&bg<0.44){document.documentElement&&document.documentElement.removeAttribute('data-bansify-fd');var ex=document.getElementById(id);if(ex&&ex.parentNode)ex.parentNode.removeChild(ex);return;}document.documentElement&&document.documentElement.setAttribute('data-bansify-fd','dynamic');var css='html[data-bansify-fd=\"dynamic\"],html[data-bansify-fd=\"dynamic\"] body{background-color:#131318!important;color:#e6e6ee!important;color-scheme:dark!important;min-height:100vh!important;}html[data-bansify-fd=\"dynamic\"] a{color:#8ab4f8!important;}html[data-bansify-fd=\"dynamic\"] input,html[data-bansify-fd=\"dynamic\"] textarea,html[data-bansify-fd=\"dynamic\"] select{background-color:#202028!important;color:#f1f1f6!important;border-color:#444452!important;}';var el=document.getElementById(id);if(el){el.textContent=css;}else{el=document.createElement('style');el.id=id;el.textContent=css;(document.head||document.documentElement).appendChild(el);}}catch(_){}})();"
        }

        managedSessions.values.forEach { managed ->
            val currentUrl = managed._url.value
            val isWebUrl = currentUrl.startsWith("http://", ignoreCase = true) ||
                currentUrl.startsWith("https://", ignoreCase = true)
            if (managed.session.isOpen && isWebUrl) {
                runCatching { managed.session.loadUri(jsUri) }
            }
        }
    }

    /**
     * Captures a real GPU-rendered snapshot from [GeckoView.capturePixels] asynchronously,
     * scaling it down to thumbnail dimensions so the Tab Switcher displays real previews instead
     * of blank hardware SurfaceView frames.
     */
    fun captureThumbnailAsync(tabId: String, onCaptured: (Bitmap) -> Unit) {
        val managed = managedSessions[tabId] ?: return
        if (managed.isDestroyed || !managed.session.isOpen) return
        val view = managed.attachedView ?: return
        if (view.width <= 0 || view.height <= 0) return
        runCatching {
            view.capturePixels().accept(
                { rawBitmap ->
                    if (managed.isDestroyed || managedSessions[tabId] !== managed) return@accept
                    if (rawBitmap == null || rawBitmap.isRecycled || rawBitmap.width <= 0 || rawBitmap.height <= 0) return@accept
                    runCatching {
                        val scale = (440f / rawBitmap.width.toFloat()).coerceIn(0.24f, 0.65f)
                        val targetW = (rawBitmap.width * scale).toInt().coerceAtLeast(1)
                        val targetH = (rawBitmap.height * scale).toInt()
                            .coerceAtLeast(1)
                            .coerceAtMost((targetW * 1.5f).toInt().coerceAtLeast(1))
                        val scaled = Bitmap.createScaledBitmap(rawBitmap, targetW, targetH, true)
                        if (scaled !== rawBitmap) rawBitmap.recycle()
                        if (!scaled.isRecycled && !managed.isDestroyed && managedSessions[tabId] === managed) {
                            onCaptured(scaled)
                        }
                    }
                },
                { _ -> }
            )
        }
    }

    fun destroy(tabId: String, preserveState: Boolean = false) {
        if (GeckoContextMenuBridge.fullscreenTabId.value == tabId) {
            GeckoContextMenuBridge.setFullscreen(tabId, false)
        }
        EngineCookieSyncBridge.clearTabMapping(tabId)
        GeckoMediaSessionController.clearIfMatches(tabId)
        synchronized(lock) {
            val managed = managedSessions.remove(tabId)
            if (preserveState && managed != null && !managed.isIncognito) {
                val saved = managed.lastSavedSessionState
                if (saved != null) {
                    if (pendingSessionStates.size >= MAX_PENDING_SESSION_STATES &&
                        !pendingSessionStates.containsKey(tabId)
                    ) {
                        val oldestKey = pendingSessionStates.keys.firstOrNull { it != tabId }
                        if (oldestKey != null) pendingSessionStates.remove(oldestKey)
                    }
                    pendingSessionStates[tabId] = saved
                }
            } else {
                pendingSessionStates.remove(tabId)
            }
            managed?.let { target ->
                target.isDestroyed = true
                GeckoPromptBridge.dismissPromptsForSession(target.session)
                ExtensionActionController.detachSessionDelegates(tabId, target.session)
                val view = target.attachedView
                target.attachedView = null
                if (view != null && view.session === target.session) {
                    runCatching { view.releaseSession() }
                }
                if (target.session.isOpen) {
                    runCatching { target.session.setActive(false) }
                }
                runCatching { target.session.close() }
                    .onFailure { Log.w(TAG, "Error closing GeckoSession for tab=$tabId", it) }
                Log.i(TAG, "Destroyed GeckoSession for tab=$tabId (preserveState=$preserveState)")
            }
        }
    }

    fun destroyIncognitoSessions() {
        val incognitoIds = managedSessions.values.filter { it.isIncognito }.map { it.tabId }
        incognitoIds.forEach { destroy(it) }
    }

    fun destroyAll() {
        GeckoMediaSessionController.clearAll()
        pendingSessionStates.clear()
        synchronized(lock) {
            val allIds = managedSessions.keys.toList()
            allIds.forEach { destroy(it) }
        }
    }
}
