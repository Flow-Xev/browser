/*
 * Bansify GeckoView Native Bridge (Page Zoom, Native/Force Dark Mode & Autofill).
 * Uses `browser.runtime.connectNative` + `browser.browserSettings.overrideContentColorScheme`
 * so GeckoView content always honors active dark/light preference and coordinates subframes.
 */
(function () {
  "use strict";

  const NATIVE_APP = "bansifyCookieBridge";
  let port = null;
  let pageZoomPercent = 100;
  let websiteDarkMode = false;
  let forceDarkWebsites = false;
  const topFrameModeByTab = Object.create(null);

  function syncNativeContentColorScheme(isDark) {
    try {
      const api =
        browser.browserSettings &&
        browser.browserSettings.overrideContentColorScheme;
      if (api && typeof api.set === "function") {
        const result = api.set({ value: isDark ? "dark" : "light" });
        if (result && typeof result.catch === "function") {
          result.catch(() => {});
        }
      }
    } catch (_) {}
  }

  async function findSingleTargetTab(geckoTabId, targetUrl, origin, incognitoFilter) {
    if (typeof geckoTabId === "number" && geckoTabId >= 0) {
      try {
        const direct = await browser.tabs.get(geckoTabId);
        if (direct && (incognitoFilter === null || Boolean(direct.incognito) === Boolean(incognitoFilter))) {
          if (!origin || (direct.url && new URL(direct.url).origin === origin)) {
            return direct;
          }
        }
      } catch (_) {}
    }
    const allTabs = await browser.tabs.query({});
    const candidates = [];
    for (let i = 0; i < allTabs.length; i++) {
      const tab = allTabs[i];
      if (!tab || typeof tab.id !== "number" || !tab.url) continue;
      if (incognitoFilter !== null && Boolean(tab.incognito) !== Boolean(incognitoFilter)) continue;
      if (origin) {
        let tabOrigin = "";
        try {
          tabOrigin = new URL(tab.url).origin;
        } catch (_) {
          continue;
        }
        if (tabOrigin !== origin) continue;
      }
      candidates.push(tab);
    }
    if (!candidates.length) return null;
    if (targetUrl) {
      const exactActive = candidates.find((t) => t.active && t.url === targetUrl);
      if (exactActive) return exactActive;
      const exactAny = candidates.find((t) => t.url === targetUrl);
      if (exactAny) return exactAny;
    }
    const activeMatch = candidates.find((t) => t.active);
    if (activeMatch) return activeMatch;
    candidates.sort((a, b) => (b.lastAccessed || 0) - (a.lastAccessed || 0));
    return candidates[0];
  }

  async function fillGeckoCredential(msg) {
    try {
      const origin = String(msg.origin || "");
      if (!origin.startsWith("https://")) return;
      const geckoTabId = typeof msg.geckoTabId === "number" ? msg.geckoTabId : -1;
      const targetUrl = String(msg.tabUrl || "");
      const tab = await findSingleTargetTab(geckoTabId, targetUrl, origin, false);
      if (!tab || typeof tab.id !== "number") return;
      await browser.tabs.sendMessage(tab.id, {
        type: "fill_gecko_credential",
        origin: origin,
        username: String(msg.username || ""),
        password: String(msg.password || "")
      });
    } catch (_) {}
  }

  async function handleDomSnapshotRequest(msg) {
    const requestId = String(msg.requestId || "");
    if (!requestId || !port) return;
    try {
      const tab = await findSingleTargetTab(
        typeof msg.geckoTabId === "number" ? msg.geckoTabId : -1,
        String(msg.targetUrl || ""),
        "",
        typeof msg.incognito === "boolean" ? msg.incognito : null
      );
      if (!tab || typeof tab.id !== "number") {
        port.postMessage({ type: "dom_snapshot_result", requestId: requestId, ok: false, html: "" });
        return;
      }
      const res = await browser.tabs.sendMessage(tab.id, { type: "capture_dom_snapshot" });
      port.postMessage({
        type: "dom_snapshot_result",
        requestId: requestId,
        ok: Boolean(res && res.ok && res.html),
        html: res && res.html ? String(res.html) : ""
      });
    } catch (_) {
      try {
        if (port) port.postMessage({ type: "dom_snapshot_result", requestId: requestId, ok: false, html: "" });
      } catch (_) {}
    }
  }

  async function handleInspectWebManifestRequest(msg) {
    const requestId = String(msg.requestId || "");
    if (!requestId || !port) return;
    try {
      const tab = await findSingleTargetTab(
        typeof msg.geckoTabId === "number" ? msg.geckoTabId : -1,
        String(msg.targetUrl || ""),
        "",
        typeof msg.incognito === "boolean" ? msg.incognito : null
      );
      if (!tab || typeof tab.id !== "number") {
        port.postMessage({ type: "web_manifest_result", requestId: requestId, ok: false });
        return;
      }
      const res = await browser.tabs.sendMessage(tab.id, { type: "inspect_web_manifest" });
      port.postMessage(
        Object.assign(
          { type: "web_manifest_result", requestId: requestId, ok: false },
          res && typeof res === "object" ? res : {}
        )
      );
    } catch (_) {
      try {
        if (port) port.postMessage({ type: "web_manifest_result", requestId: requestId, ok: false });
      } catch (_) {}
    }
  }

  async function handleDomVideoRequest(msg) {
    const requestId = String(msg.requestId || "");
    if (!requestId || !port) return;
    try {
      const tab = await findSingleTargetTab(
        typeof msg.geckoTabId === "number" ? msg.geckoTabId : -1,
        String(msg.targetUrl || ""),
        "",
        typeof msg.incognito === "boolean" ? msg.incognito : null
      );
      if (!tab || typeof tab.id !== "number") {
        port.postMessage({ type: "dom_video_result", requestId: requestId, found: false });
        return;
      }
      const payload =
        msg.type === "dom_video_command"
          ? {
              type: "dom_video_command",
              command: String(msg.command || ""),
              deltaMs: Number(msg.deltaMs || 0),
              positionMs: Number(msg.positionMs || 0),
              muted: Boolean(msg.muted),
              speed: Number(msg.speed || 1.0)
            }
          : { type: "dom_video_query" };
      const res = await browser.tabs.sendMessage(tab.id, payload);
      port.postMessage(
        Object.assign(
          { type: "dom_video_result", requestId: requestId, found: false },
          res && typeof res === "object" ? res : {}
        )
      );
    } catch (_) {
      try {
        if (port) port.postMessage({ type: "dom_video_result", requestId: requestId, found: false });
      } catch (_) {}
    }
  }

  // Android TV virtual pointer scrolling: native streams tv_scroll messages while the pointer
  // is held at a page edge; the tv_scroll.js content script performs the actual scrolling.
  let tvScrollTabCache = { key: "", tabId: -1, at: 0 };
  async function handleTvScroll(msg) {
    try {
      const geckoTabId = typeof msg.geckoTabId === "number" ? msg.geckoTabId : -1;
      const targetUrl = String(msg.targetUrl || "");
      const incognito = typeof msg.incognito === "boolean" ? msg.incognito : null;
      const key = geckoTabId + "|" + targetUrl + "|" + incognito;
      const now = Date.now();
      let tabId = -1;
      if (tvScrollTabCache.key === key && now - tvScrollTabCache.at < 3000) {
        tabId = tvScrollTabCache.tabId;
      } else {
        const tab = await findSingleTargetTab(geckoTabId, targetUrl, "", incognito);
        if (tab && typeof tab.id === "number") tabId = tab.id;
        tvScrollTabCache = { key: key, tabId: tabId, at: now };
      }
      if (tabId < 0) {
        if (port) port.postMessage({ type: "tv_scroll_ack", seq: msg.seq || 0, ok: false, scrolled: false });
        return;
      }
      const res = await browser.tabs.sendMessage(tabId, {
        type: "tv_scroll",
        step: Boolean(msg.step),
        fx: Number(msg.fx),
        fy: Number(msg.fy),
        vxFrac: Number(msg.vxFrac || 0),
        vyFrac: Number(msg.vyFrac || 0),
        dxFrac: Number(msg.dxFrac || 0),
        dyFrac: Number(msg.dyFrac || 0),
        ttl: Number(msg.ttl || 350)
      });
      if (port) {
        port.postMessage({
          type: "tv_scroll_ack",
          seq: msg.seq || 0,
          ok: Boolean(res && res.ok),
          scrolled: Boolean(res && res.scrolled)
        });
      }
    } catch (_) {
      tvScrollTabCache = { key: "", tabId: -1, at: 0 };
      try {
        if (port) port.postMessage({ type: "tv_scroll_ack", seq: msg.seq || 0, ok: false, scrolled: false });
      } catch (_) {}
    }
  }

  async function handleTvHover(msg) {
    const reply = (res) => {
      try {
        if (port) {
          port.postMessage({
            type: "tv_hover_result",
            seq: msg.seq || 0,
            over: Boolean(res && res.over),
            found: Boolean(res && res.found),
            cx: Number((res && res.cx) || 0),
            cy: Number((res && res.cy) || 0)
          });
        }
      } catch (_) {}
    };
    try {
      const geckoTabId = typeof msg.geckoTabId === "number" ? msg.geckoTabId : -1;
      const targetUrl = String(msg.targetUrl || "");
      const incognito = typeof msg.incognito === "boolean" ? msg.incognito : null;
      const key = geckoTabId + "|" + targetUrl + "|" + incognito;
      const now = Date.now();
      let tabId = -1;
      if (tvScrollTabCache.key === key && now - tvScrollTabCache.at < 3000) {
        tabId = tvScrollTabCache.tabId;
      } else {
        const tab = await findSingleTargetTab(geckoTabId, targetUrl, "", incognito);
        if (tab && typeof tab.id === "number") tabId = tab.id;
        tvScrollTabCache = { key: key, tabId: tabId, at: now };
      }
      if (tabId < 0) {
        reply(null);
        return;
      }
      const res = await browser.tabs.sendMessage(tabId, {
        type: "tv_hover",
        fx: Number(msg.fx),
        fy: Number(msg.fy),
        snap: Boolean(msg.snap),
        radiusFrac: Number(msg.radiusFrac || 0.03)
      });
      reply(res);
    } catch (_) {
      reply(null);
    }
  }

  async function broadcastPageZoom(percent) {
    const numeric = Number(percent);
    pageZoomPercent = Number.isFinite(numeric)
      ? Math.max(50, Math.min(200, Math.round(numeric)))
      : 100;
    try {
      const tabs = await browser.tabs.query({});
      for (let i = 0; i < tabs.length; i++) {
        const tab = tabs[i];
        if (!tab || typeof tab.id !== "number") continue;
        try {
          await browser.tabs.sendMessage(tab.id, {
            type: "apply_page_zoom",
            zoomPercent: pageZoomPercent
          });
        } catch (_) {}
      }
    } catch (_) {}
  }

  async function broadcastDarkMode(isDark, forceDark) {
    websiteDarkMode = Boolean(isDark);
    forceDarkWebsites = Boolean(forceDark);
    syncNativeContentColorScheme(websiteDarkMode);
    try {
      const tabs = await browser.tabs.query({});
      for (let i = 0; i < tabs.length; i++) {
        const tab = tabs[i];
        if (!tab || typeof tab.id !== "number") continue;
        try {
          await browser.tabs.sendMessage(tab.id, {
            type: "apply_dark_mode",
            isDark: websiteDarkMode,
            forceDark: forceDarkWebsites
          });
        } catch (_) {}
      }
    } catch (_) {}
  }

  function connectNativePort() {
    try {
      port = browser.runtime.connectNative(NATIVE_APP);
      port.onMessage.addListener((msg) => {
        if (!msg || typeof msg !== "object") return;
        if (msg.type === "fill_gecko_credential") {
          fillGeckoCredential(msg);
        } else if (msg.type === "update_zoom_percent") {
          broadcastPageZoom(msg.zoomPercent);
        } else if (msg.type === "update_dark_mode") {
          broadcastDarkMode(msg.isDark, msg.forceDark);
        } else if (msg.type === "capture_dom_snapshot") {
          handleDomSnapshotRequest(msg);
        } else if (msg.type === "inspect_web_manifest") {
          handleInspectWebManifestRequest(msg);
        } else if (msg.type === "tv_scroll") {
          handleTvScroll(msg);
        } else if (msg.type === "tv_hover") {
          handleTvHover(msg);
        } else if (msg.type === "dom_video_query" || msg.type === "dom_video_command") {
          handleDomVideoRequest(msg);
        }
      });
      port.onDisconnect.addListener(() => {
        port = null;
        setTimeout(connectNativePort, 1500);
      });
    } catch (e) {
      setTimeout(connectNativePort, 2000);
    }
  }

  try {
    if (browser.tabs && browser.tabs.onRemoved) {
      browser.tabs.onRemoved.addListener((tabId) => {
        delete topFrameModeByTab[tabId];
      });
    }
  } catch (_) {}

  browser.runtime.onMessage.addListener((msg, sender) => {
    if (!msg || typeof msg !== "object") return undefined;
    if (msg.type === "get_zoom_percent") {
      return Promise.resolve({ zoomPercent: pageZoomPercent });
    }
    if (msg.type === "get_dark_mode_state") {
      const tabId = sender && sender.tab ? sender.tab.id : undefined;
      const topMode =
        typeof tabId === "number" && topFrameModeByTab[tabId]
          ? topFrameModeByTab[tabId]
          : "unknown";
      return Promise.resolve({
        isDark: websiteDarkMode,
        forceDark: forceDarkWebsites,
        topMode: topMode
      });
    }
    if (msg.type === "report_top_frame_mode") {
      if (sender && sender.tab && typeof sender.tab.id === "number" && sender.frameId === 0) {
        const mode = String(msg.mode || "off");
        const tabId = sender.tab.id;
        topFrameModeByTab[tabId] = mode;
        try {
          const p = browser.tabs.sendMessage(tabId, {
            type: "top_frame_fd_mode",
            mode: mode
          });
          if (p && typeof p.catch === "function") p.catch(() => {});
        } catch (_) {}
      }
      return undefined;
    }
    if (!port) return undefined;
    if (!sender || !sender.tab || sender.tab.incognito) return undefined;
    const senderUrl = String(sender.url || sender.tab.url || "");
    if (!senderUrl.startsWith("https://")) return undefined;
    let verifiedOrigin = "";
    try {
      verifiedOrigin = new URL(senderUrl).origin;
    } catch (_) {
      return undefined;
    }
    if (String(msg.origin || "") !== verifiedOrigin) return undefined;

    const geckoTabId = typeof sender.tab.id === "number" ? sender.tab.id : -1;
    const tabUrl = String(msg.tabUrl || sender.tab.url || senderUrl);

    if (msg.type === "gecko_password_field") {
      try {
        port.postMessage({
          type: "gecko_password_field",
          origin: verifiedOrigin,
          geckoTabId: geckoTabId,
          tabUrl: tabUrl,
          hasPasswordField: Boolean(msg.hasPasswordField)
        });
      } catch (_) {}
    } else if (msg.type === "gecko_password_submitted") {
      const password = String(msg.password || "");
      const username = String(msg.username || "").trim();
      if (!password || password.length > 512 || username.length > 256) return undefined;
      try {
        port.postMessage({
          type: "gecko_password_submitted",
          origin: verifiedOrigin,
          geckoTabId: geckoTabId,
          tabUrl: tabUrl,
          username: username,
          password: password
        });
      } catch (_) {}
    }
    return undefined;
  });

  connectNativePort();
})();
