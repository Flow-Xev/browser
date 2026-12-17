package com.bansify.browser.browser.gecko

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.bansify.browser.data.PasswordCrypto
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.WebExtension

/**
 * Native messaging bridge between Mozilla [GeckoRuntime] and the built-in system WebExtension
 * (`bansify-cookie-sync`) for live page zoom scaling, dark mode sync, tab-scoped credential
 * detection/autofill, DOM snapshot extraction, and live HTML5 DOM video playback sync.
 */
object EngineCookieSyncBridge {

    private const val TAG = "EngineCookieSyncBridge"
    const val BUILTIN_COOKIE_SYNC_ID = "cookie-sync@bansify.com"
    const val BUILTIN_COOKIE_SYNC_URI = "resource://android/assets/extensions/bansify-cookie-sync/"
    private const val NATIVE_APP_NAME = "bansifyCookieBridge"

    data class DomVideoState(
        val found: Boolean,
        val currentTimeMs: Long = 0L,
        val durationMs: Long = 0L,
        val paused: Boolean = true,
        val muted: Boolean = false,
        val playbackRate: Float = 1f
    )

    data class CapturedManifestInfo(
        val name: String,
        val shortName: String,
        val startUrl: String,
        val themeColor: String?
    )

    @Volatile
    private var boundRuntime: GeckoRuntime? = null

    @Volatile
    private var activePort: WebExtension.Port? = null

    @Volatile
    private var pageZoomPercent: Int = 100

    @Volatile
    private var websiteDarkMode: Boolean = false

    @Volatile
    private var forceDarkWebsites: Boolean = false

    val isPortConnected: Boolean
        get() = activePort != null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val geckoTabIdByTabId = ConcurrentHashMap<String, Int>()
    private val lastSubmitMsByTabAndOrigin = ConcurrentHashMap<String, Long>()
    private val pendingDomSnapshots = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private val pendingManifestQueries = ConcurrentHashMap<String, CompletableDeferred<CapturedManifestInfo?>>()
    private val pendingVideoQueries = ConcurrentHashMap<String, CompletableDeferred<DomVideoState>>()

    fun clearTabMapping(tabId: String) {
        geckoTabIdByTabId.remove(tabId)
        val prefix = "$tabId|"
        lastSubmitMsByTabAndOrigin.keys.filter { it.startsWith(prefix) }.forEach {
            lastSubmitMsByTabAndOrigin.remove(it)
        }
    }

    /**
     * Installs and binds the built-in system bridge WebExtension on [runtime].
     * Safe to call multiple times; no-ops if already bound to the same [GeckoRuntime].
     */
    fun bind(runtime: GeckoRuntime) {
        if (boundRuntime === runtime && activePort != null) return
        boundRuntime = runtime
        runCatching {
            runtime.webExtensionController
                .ensureBuiltIn(BUILTIN_COOKIE_SYNC_URI, BUILTIN_COOKIE_SYNC_ID)
                .accept(
                    { extension ->
                        if (extension != null) {
                            attachMessageDelegate(extension)
                            Log.i(TAG, "Built-in native bridge bound (${extension.id})")
                        }
                    },
                    { t ->
                        Log.w(TAG, "Failed to ensureBuiltIn native bridge extension", t)
                    }
                )
        }.onFailure { t ->
            Log.w(TAG, "Error binding EngineCookieSyncBridge", t)
        }
    }

    private fun attachMessageDelegate(extension: WebExtension) {
        val messageDelegate = object : WebExtension.MessageDelegate {
            override fun onConnect(port: WebExtension.Port) {
                activePort = port
                port.setDelegate(object : WebExtension.PortDelegate {
                    override fun onPortMessage(message: Any, port: WebExtension.Port) {
                        handleExtensionMessage(message)
                    }

                    override fun onDisconnect(port: WebExtension.Port) {
                        if (activePort === port) {
                            activePort = null
                        }
                        geckoTabIdByTabId.clear()
                    }
                })
                pushPageZoomToPort(port)
                pushDarkModeToPort(port)
            }
        }
        extension.setMessageDelegate(messageDelegate, NATIVE_APP_NAME)
    }

    fun updatePageZoomPercent(zoomPercent: Int) {
        val clamped = zoomPercent.coerceIn(50, 200)
        pageZoomPercent = clamped
        activePort?.let { pushPageZoomToPort(it) }
    }

    fun updateDarkModeState(isDark: Boolean, forceDark: Boolean) {
        websiteDarkMode = isDark
        forceDarkWebsites = forceDark
        activePort?.let { pushDarkModeToPort(it) }
    }

    private fun pushPageZoomToPort(port: WebExtension.Port) {
        runCatching {
            port.postMessage(
                JSONObject().apply {
                    put("type", "update_zoom_percent")
                    put("zoomPercent", pageZoomPercent)
                }
            )
        }
    }

    private fun pushDarkModeToPort(port: WebExtension.Port) {
        runCatching {
            port.postMessage(
                JSONObject().apply {
                    put("type", "update_dark_mode")
                    put("isDark", websiteDarkMode)
                    put("forceDark", forceDarkWebsites)
                }
            )
        }
    }

    /**
     * Requests the built-in GeckoView content script to fill a saved credential on the exact
     * target non-incognito HTTPS tab without broadcasting across sibling tabs.
     */
    fun fillCredentialInGecko(
        tabId: String,
        origin: String,
        tabUrl: String,
        username: String,
        plainPassword: String
    ): Boolean {
        if (!origin.startsWith("https://", ignoreCase = true)) return false
        val port = activePort ?: return false
        val geckoTabId = geckoTabIdByTabId[tabId] ?: -1
        return runCatching {
            port.postMessage(
                JSONObject().apply {
                    put("type", "fill_gecko_credential")
                    put("origin", origin)
                    put("geckoTabId", geckoTabId)
                    put("tabUrl", tabUrl)
                    put("username", username)
                    put("password", plainPassword)
                }
            )
            true
        }.getOrDefault(false)
    }

    suspend fun captureDomSnapshot(
        tabId: String,
        targetUrl: String,
        isIncognito: Boolean
    ): String? {
        val port = activePort ?: return null
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<String?>()
        pendingDomSnapshots[requestId] = deferred
        return try {
            val sent = runCatching {
                port.postMessage(
                    JSONObject().apply {
                        put("type", "capture_dom_snapshot")
                        put("requestId", requestId)
                        put("geckoTabId", geckoTabIdByTabId[tabId] ?: -1)
                        put("targetUrl", targetUrl)
                        put("incognito", isIncognito)
                    }
                )
                true
            }.getOrDefault(false)
            if (!sent) return null
            withTimeoutOrNull(2_500L) { deferred.await() }
        } finally {
            pendingDomSnapshots.remove(requestId)
        }
    }

    suspend fun inspectWebManifest(
        tabId: String,
        targetUrl: String,
        isIncognito: Boolean
    ): CapturedManifestInfo? {
        val port = activePort ?: return null
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<CapturedManifestInfo?>()
        pendingManifestQueries[requestId] = deferred
        return try {
            val sent = runCatching {
                port.postMessage(
                    JSONObject().apply {
                        put("type", "inspect_web_manifest")
                        put("requestId", requestId)
                        put("geckoTabId", geckoTabIdByTabId[tabId] ?: -1)
                        put("targetUrl", targetUrl)
                        put("incognito", isIncognito)
                    }
                )
                true
            }.getOrDefault(false)
            if (!sent) return null
            withTimeoutOrNull(2_500L) { deferred.await() }
        } finally {
            pendingManifestQueries.remove(requestId)
        }
    }

    suspend fun queryDomVideoState(
        tabId: String,
        targetUrl: String,
        isIncognito: Boolean
    ): DomVideoState? {
        val port = activePort ?: return null
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<DomVideoState>()
        pendingVideoQueries[requestId] = deferred
        return try {
            val sent = runCatching {
                port.postMessage(
                    JSONObject().apply {
                        put("type", "dom_video_query")
                        put("requestId", requestId)
                        put("geckoTabId", geckoTabIdByTabId[tabId] ?: -1)
                        put("targetUrl", targetUrl)
                        put("incognito", isIncognito)
                    }
                )
                true
            }.getOrDefault(false)
            if (!sent) return null
            withTimeoutOrNull(900L) { deferred.await() }
        } finally {
            pendingVideoQueries.remove(requestId)
        }
    }

    suspend fun controlDomVideo(
        tabId: String,
        targetUrl: String,
        isIncognito: Boolean,
        command: String,
        deltaMs: Long = 0L,
        positionMs: Long = 0L,
        muted: Boolean = false,
        speed: Float = 1f
    ): DomVideoState? {
        val port = activePort ?: return null
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<DomVideoState>()
        pendingVideoQueries[requestId] = deferred
        return try {
            val sent = runCatching {
                port.postMessage(
                    JSONObject().apply {
                        put("type", "dom_video_command")
                        put("requestId", requestId)
                        put("geckoTabId", geckoTabIdByTabId[tabId] ?: -1)
                        put("targetUrl", targetUrl)
                        put("incognito", isIncognito)
                        put("command", command)
                        put("deltaMs", deltaMs)
                        put("positionMs", positionMs)
                        put("muted", muted)
                        put("speed", speed.toDouble())
                    }
                )
                true
            }.getOrDefault(false)
            if (!sent) return null
            withTimeoutOrNull(900L) { deferred.await() }
        } finally {
            pendingVideoQueries.remove(requestId)
        }
    }

    // ---- Android TV pointer scrolling (tv_scroll.js content script) ----

    @Volatile
    var lastTvScrollAckMs: Long = 0L
        private set

    @Volatile
    var lastTvScrollAckScrolled: Boolean = false
        private set

    /** Sequence number of the request the last ack answered. */
    @Volatile
    var lastTvScrollAckSeq: Int = 0
        private set

    /** Sequence number of the last tv_scroll request sent (see [tvScroll]). */
    @Volatile
    var lastTvScrollSentSeq: Int = 0
        private set

    @Volatile
    private var tvScrollSeq: Int = 0

    /** Latest pointer hover answer from tv_scroll.js. */
    class TvHoverResult(
        val seq: Int,
        val over: Boolean,
        val found: Boolean,
        val cx: Float,
        val cy: Float,
        val atMs: Long
    )

    @Volatile
    var lastTvHover: TvHoverResult? = null
        private set

    @Volatile
    private var tvHoverSeq: Int = 0

    /**
     * Asks the page whether ([fx], [fy]) is over a clickable element and, when [snap], for the
     * nearest clickable within [radiusFrac] of the viewport width. Returns the request sequence
     * number, or -1 when the bridge is not connected. The answer lands in [lastTvHover].
     */
    fun tvHover(
        tabId: String,
        targetUrl: String,
        isIncognito: Boolean,
        fx: Float,
        fy: Float,
        snap: Boolean,
        radiusFrac: Float = 0.03f
    ): Int {
        val port = activePort ?: return -1
        val seq = ++tvHoverSeq
        return runCatching {
            port.postMessage(
                JSONObject().apply {
                    put("type", "tv_hover")
                    put("seq", seq)
                    put("geckoTabId", geckoTabIdByTabId[tabId] ?: -1)
                    put("targetUrl", targetUrl)
                    put("incognito", isIncognito)
                    put("fx", fx.toDouble())
                    put("fy", fy.toDouble())
                    put("snap", snap)
                    put("radiusFrac", radiusFrac.toDouble())
                }
            )
            seq
        }.getOrDefault(-1)
    }

    /**
     * Streams a TV-pointer scroll request to the page in [tabId]. Continuous mode ([step] = false)
     * keeps scrolling at ([vxFrac], [vyFrac]) viewport-fractions per second for [ttlMs]; step mode
     * scrolls once by ([dxFrac], [dyFrac]) of the viewport. ([fx], [fy]) is the pointer position as
     * a fraction of the page viewport. Returns false when the bridge port is not connected.
     */
    fun tvScroll(
        tabId: String,
        targetUrl: String,
        isIncognito: Boolean,
        fx: Float,
        fy: Float,
        vxFrac: Float = 0f,
        vyFrac: Float = 0f,
        dxFrac: Float = 0f,
        dyFrac: Float = 0f,
        step: Boolean = false,
        ttlMs: Int = 350
    ): Boolean {
        val port = activePort ?: return false
        val seq = ++tvScrollSeq
        lastTvScrollSentSeq = seq
        return runCatching {
            port.postMessage(
                JSONObject().apply {
                    put("type", "tv_scroll")
                    put("seq", seq)
                    put("geckoTabId", geckoTabIdByTabId[tabId] ?: -1)
                    put("targetUrl", targetUrl)
                    put("incognito", isIncognito)
                    put("fx", fx.toDouble())
                    put("fy", fy.toDouble())
                    put("vxFrac", vxFrac.toDouble())
                    put("vyFrac", vyFrac.toDouble())
                    put("dxFrac", dxFrac.toDouble())
                    put("dyFrac", dyFrac.toDouble())
                    put("step", step)
                    put("ttl", ttlMs)
                }
            )
            true
        }.getOrDefault(false)
    }

    private fun resolveTabIdForExtensionEvent(
        geckoTabId: Int,
        origin: String,
        tabUrl: String
    ): String? {
        if (geckoTabId >= 0) {
            val mappedTabId = geckoTabIdByTabId.entries.firstOrNull { it.value == geckoTabId }?.key
            if (mappedTabId != null) {
                val managed = GeckoSessionRegistry.getManaged(mappedTabId)
                if (managed != null && !managed.isIncognito &&
                    PasswordCrypto.extractOrigin(managed._url.value) == origin
                ) {
                    return mappedTabId
                }
            }
        }
        val resolved = GeckoSessionRegistry.findNonIncognitoTabIdForOrigin(origin, tabUrl) ?: return null
        if (geckoTabId >= 0) {
            geckoTabIdByTabId[resolved] = geckoTabId
        }
        return resolved
    }

    private fun handleExtensionMessage(message: Any) {
        val json = when (message) {
            is JSONObject -> message
            is String -> runCatching { JSONObject(message) }.getOrNull()
            else -> null
        } ?: return

        when (json.optString("type")) {
            "gecko_password_field" -> {
                val rawOrigin = json.optString("origin").trim()
                if (!rawOrigin.startsWith("https://", ignoreCase = true)) return
                val origin = PasswordCrypto.extractOrigin(rawOrigin)
                if (origin.isBlank()) return
                val geckoTabId = json.optInt("geckoTabId", -1)
                val tabUrl = json.optString("tabUrl").trim()
                val hasField = json.optBoolean("hasPasswordField", false)
                val tabId = resolveTabIdForExtensionEvent(geckoTabId, origin, tabUrl) ?: return
                mainHandler.post {
                    GeckoSessionRegistry.callbacks?.onPasswordFieldDetected(tabId, origin, hasField)
                }
            }
            "gecko_password_submitted" -> {
                val rawOrigin = json.optString("origin").trim()
                if (!rawOrigin.startsWith("https://", ignoreCase = true)) return
                val origin = PasswordCrypto.extractOrigin(rawOrigin)
                val username = json.optString("username").trim()
                val password = json.optString("password")
                if (origin.isBlank() || password.isBlank() || username.length > 256 || password.length > 512) return
                val geckoTabId = json.optInt("geckoTabId", -1)
                val tabUrl = json.optString("tabUrl").trim()
                val tabId = resolveTabIdForExtensionEvent(geckoTabId, origin, tabUrl) ?: return
                val now = System.currentTimeMillis()
                val debounceKey = "$tabId|$origin"
                val prevMs = lastSubmitMsByTabAndOrigin[debounceKey] ?: 0L
                if (now - prevMs < 1_500L) return
                lastSubmitMsByTabAndOrigin[debounceKey] = now
                mainHandler.post {
                    GeckoSessionRegistry.callbacks?.onPasswordCaptureSubmitted(tabId, origin, username, password)
                }
            }
            "dom_snapshot_result" -> {
                val requestId = json.optString("requestId")
                val deferred = pendingDomSnapshots.remove(requestId) ?: return
                val ok = json.optBoolean("ok", false)
                val html = json.optString("html")
                deferred.complete(if (ok && html.isNotBlank()) html else null)
            }
            "web_manifest_result" -> {
                val requestId = json.optString("requestId")
                val deferred = pendingManifestQueries.remove(requestId) ?: return
                val ok = json.optBoolean("ok", false)
                if (!ok) {
                    deferred.complete(null)
                } else {
                    deferred.complete(
                        CapturedManifestInfo(
                            name = json.optString("name").trim(),
                            shortName = json.optString("shortName").trim(),
                            startUrl = json.optString("startUrl").trim(),
                            themeColor = json.optString("themeColor").trim().takeIf { it.isNotBlank() }
                        )
                    )
                }
            }
            "tv_scroll_ack" -> {
                val seq = json.optInt("seq", 0)
                // Acks can arrive out of order; never let an older answer overwrite a newer one.
                if (seq >= lastTvScrollAckSeq || seq == 0) {
                    lastTvScrollAckSeq = seq
                    lastTvScrollAckScrolled = json.optBoolean("ok", false) && json.optBoolean("scrolled", false)
                    lastTvScrollAckMs = android.os.SystemClock.uptimeMillis()
                }
            }
            "tv_hover_result" -> {
                lastTvHover = TvHoverResult(
                    seq = json.optInt("seq", 0),
                    over = json.optBoolean("over", false),
                    found = json.optBoolean("found", false),
                    cx = json.optDouble("cx", 0.0).toFloat(),
                    cy = json.optDouble("cy", 0.0).toFloat(),
                    atMs = android.os.SystemClock.uptimeMillis()
                )
            }
            "dom_video_result" -> {
                val requestId = json.optString("requestId")
                val deferred = pendingVideoQueries.remove(requestId) ?: return
                val found = json.optBoolean("found", false)
                val state = DomVideoState(
                    found = found,
                    currentTimeMs = json.optLong("currentTimeMs", 0L).coerceAtLeast(0L),
                    durationMs = json.optLong("durationMs", 0L).coerceAtLeast(0L),
                    paused = json.optBoolean("paused", true),
                    muted = json.optBoolean("muted", false),
                    playbackRate = json.optDouble("playbackRate", 1.0).toFloat().coerceIn(0.25f, 4f)
                )
                deferred.complete(state)
            }
        }
    }
}
