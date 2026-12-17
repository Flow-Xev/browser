/*
 * Bansify Android TV pointer scrolling content script.
 *
 * Native (TvPointerController) streams "tv_scroll" messages while the virtual pointer is held
 * against a page edge (or a scroll key is pressed). This script picks the element that should
 * scroll and scrolls it smoothly on requestAnimationFrame, so SPA pages whose window never
 * scrolls (chatgpt.com, Gmail, Discord, docs sites with app shells) scroll like on a desktop.
 *
 * Target selection, in order:
 *  1. Every element stacked under the pointer (document.elementsFromPoint, so a fixed/sticky
 *     header or composer on top does not hide the list underneath), walking up each one's
 *     ancestors (crossing shadow roots) to the first element that can scroll in the requested
 *     direction (overflow auto/scroll/overlay and scrollHeight > clientHeight).
 *  2. The document scroller, when it can still scroll that way.
 *  3. The largest visible scrollable element on the page that can scroll that way.
 * When nothing can scroll, a synthetic WheelEvent is dispatched at the pointer so pages with
 * their own wheel handlers (virtualised lists, carousels) still react, and native falls back to
 * a real APZ wheel event.
 */
(function () {
  "use strict";
  if (window.__bansifyTvScrollInstalled) return;
  window.__bansifyTvScrollInstalled = true;

  const SCROLLABLE_OVERFLOW = { auto: 1, scroll: 1, overlay: 1 };

  function viewportSize() {
    const vv = window.visualViewport;
    return {
      w: (vv && vv.width) || window.innerWidth || document.documentElement.clientWidth || 1,
      h: (vv && vv.height) || window.innerHeight || document.documentElement.clientHeight || 1
    };
  }

  function rootScroller() {
    return document.scrollingElement || document.documentElement || document.body;
  }

  function isRoot(el) {
    return el === rootScroller() || el === document.documentElement || el === document.body;
  }

  function parentOf(el) {
    if (!el) return null;
    if (el.parentElement) return el.parentElement;
    const root = el.getRootNode ? el.getRootNode() : null;
    if (root && root.host) return root.host; // cross shadow DOM boundary
    return null;
  }

  function hasScrollableOverflow(el, axis) {
    let cs;
    try {
      cs = getComputedStyle(el);
    } catch (_) {
      return false;
    }
    if (!cs) return false;
    const ov = axis === "y" ? cs.overflowY : cs.overflowX;
    if (SCROLLABLE_OVERFLOW[ov]) return true;
    return false;
  }

  function rootCanScroll(axis) {
    const se = rootScroller();
    if (!se) return false;
    try {
      const htmlCs = getComputedStyle(document.documentElement);
      const bodyCs = document.body ? getComputedStyle(document.body) : null;
      const key = axis === "y" ? "overflowY" : "overflowX";
      if (htmlCs[key] === "hidden" || htmlCs[key] === "clip") return false;
      if (bodyCs && (bodyCs[key] === "hidden" || bodyCs[key] === "clip") && htmlCs[key] === "visible") return false;
    } catch (_) {}
    return axis === "y" ? se.scrollHeight > se.clientHeight + 1 : se.scrollWidth > se.clientWidth + 1;
  }

  function isScrollable(el, axis) {
    if (!el || el.nodeType !== 1) return false;
    if (isRoot(el)) return rootCanScroll(axis);
    const overflowing = axis === "y" ? el.scrollHeight > el.clientHeight + 1 : el.scrollWidth > el.clientWidth + 1;
    if (!overflowing) return false;
    return hasScrollableOverflow(el, axis);
  }

  function canMove(el, axis, delta) {
    if (!el) return false;
    const se = isRoot(el) ? rootScroller() : el;
    if (axis === "y") {
      const max = se.scrollHeight - se.clientHeight;
      return delta > 0 ? se.scrollTop < max - 1 : se.scrollTop > 0.5;
    }
    const maxX = se.scrollWidth - se.clientWidth;
    // RTL scrollers use negative scrollLeft; accept movement whenever there is room.
    if (maxX <= 1) return false;
    if (se.scrollLeft < 0 || getComputedStyle(se).direction === "rtl") return true;
    return delta > 0 ? se.scrollLeft < maxX - 1 : se.scrollLeft > 0.5;
  }

  function visibleArea(el) {
    try {
      const r = el.getBoundingClientRect();
      const vp = viewportSize();
      const w = Math.max(0, Math.min(r.right, vp.w) - Math.max(r.left, 0));
      const h = Math.max(0, Math.min(r.bottom, vp.h) - Math.max(r.top, 0));
      if (w <= 0 || h <= 0) return 0;
      const cs = getComputedStyle(el);
      if (cs.visibility === "hidden" || cs.display === "none" || Number(cs.opacity) === 0) return 0;
      return w * h;
    } catch (_) {
      return 0;
    }
  }

  function isIdleEditable(el) {
    if (!el || el === document.activeElement) return false;
    const tag = el.tagName;
    if (tag === "TEXTAREA" || tag === "INPUT" || tag === "SELECT") return true;
    return el.isContentEditable === true && !(el.parentElement && el.parentElement.isContentEditable);
  }

  function chainTarget(x, y, axis, delta) {
    let stack = [];
    try {
      stack = document.elementsFromPoint(x, y) || [];
    } catch (_) {
      const top = document.elementFromPoint(x, y);
      if (top) stack = [top];
    }
    const seen = new Set();
    for (let i = 0; i < stack.length; i++) {
      let el = stack[i];
      // Dive into open shadow roots at this point.
      try {
        while (el && el.shadowRoot && el.shadowRoot.elementFromPoint) {
          const inner = el.shadowRoot.elementFromPoint(x, y);
          if (!inner || inner === el) break;
          el = inner;
        }
      } catch (_) {}
      while (el && !seen.has(el)) {
        seen.add(el);
        if (isRoot(el)) break;
        // A composer / text field that is not being edited must not swallow page scrolling.
        if (isIdleEditable(el)) {
          el = parentOf(el);
          continue;
        }
        if (isScrollable(el, axis) && canMove(el, axis, delta)) return el;
        el = parentOf(el);
      }
    }
    return null;
  }

  // Largest visible scroller that can move; scrollers under the pointer's column (x for vertical,
  // y for horizontal) win, so a fixed composer/header over a chat list scrolls the list and not
  // an unrelated sidebar.
  function largestTarget(axis, delta, px, py) {
    let best = null;
    let bestArea = 0;
    let bestAligned = false;
    let all;
    try {
      all = document.body ? document.body.getElementsByTagName("*") : [];
    } catch (_) {
      return null;
    }
    const limit = Math.min(all.length, 20000);
    for (let i = 0; i < limit; i++) {
      const el = all[i];
      // Cheap geometry test first; computed style only for real overflow candidates.
      const overflowing = axis === "y" ? el.scrollHeight > el.clientHeight + 1 : el.scrollWidth > el.clientWidth + 1;
      if (!overflowing) continue;
      if (!hasScrollableOverflow(el, axis)) continue;
      if (!canMove(el, axis, delta)) continue;
      const area = visibleArea(el);
      if (area <= 0) continue;
      let aligned = false;
      if (typeof px === "number") {
        try {
          const r = el.getBoundingClientRect();
          aligned = axis === "y" ? px >= r.left && px <= r.right : py >= r.top && py <= r.bottom;
        } catch (_) {}
      }
      if ((aligned && !bestAligned) || (aligned === bestAligned && area > bestArea)) {
        bestArea = area;
        best = el;
        bestAligned = aligned;
      }
    }
    return best;
  }

  function pickTarget(x, y, axis, delta) {
    const chained = chainTarget(x, y, axis, delta);
    if (chained) return chained;
    if (rootCanScroll(axis) && canMove(rootScroller(), axis, delta)) return rootScroller();
    return largestTarget(axis, delta, x, y);
  }

  function applyDelta(el, axis, amount) {
    const se = isRoot(el) ? rootScroller() : el;
    const before = axis === "y" ? se.scrollTop : se.scrollLeft;
    try {
      if (axis === "y") se.scrollBy({ top: amount, left: 0, behavior: "instant" });
      else se.scrollBy({ top: 0, left: amount, behavior: "instant" });
    } catch (_) {
      if (axis === "y") se.scrollTop = before + amount;
      else se.scrollLeft = before + amount;
    }
    let after = axis === "y" ? se.scrollTop : se.scrollLeft;
    if (Math.abs(after - before) < 0.5 && Math.abs(amount) >= 1) {
      // Some pages force `scroll-behavior: smooth`; set the position directly instead.
      if (axis === "y") se.scrollTop = before + amount;
      else se.scrollLeft = before + amount;
      after = axis === "y" ? se.scrollTop : se.scrollLeft;
    }
    return Math.abs(after - before) >= 0.5;
  }

  function dispatchWheel(x, y, dx, dy) {
    try {
      const target = document.elementFromPoint(x, y) || document.body || document.documentElement;
      if (!target) return;
      target.dispatchEvent(
        new WheelEvent("wheel", {
          deltaX: dx,
          deltaY: dy,
          deltaMode: 0,
          clientX: x,
          clientY: y,
          bubbles: true,
          cancelable: true,
          composed: true,
          view: window
        })
      );
    } catch (_) {}
  }

  // Chat apps (chatgpt.com etc.) keep a list pinned to the bottom until they see a *user*
  // scroll gesture. A programmatic scrollTop change alone can be undone by that logic, so tell
  // the page once, with a tiny wheel event on the scroller, that the user is scrolling up.
  function notifyUserScroll(target, amount) {
    try {
      const el = isRoot(target) ? (document.body || document.documentElement) : target;
      el.dispatchEvent(
        new WheelEvent("wheel", {
          deltaX: 0,
          deltaY: amount < 0 ? -1 : 1,
          deltaMode: 0,
          clientX: state.x,
          clientY: state.y,
          bubbles: true,
          cancelable: true,
          composed: true,
          view: window
        })
      );
    } catch (_) {}
  }

  // ---- Continuous (held) scrolling state ----
  const state = {
    vx: 0, // CSS px per second
    vy: 0,
    x: 0,
    y: 0,
    until: 0,
    raf: 0,
    lastTs: 0,
    targetY: null,
    targetX: null,
    accY: 0,
    accX: 0,
    wheelAccX: 0,
    wheelAccY: 0,
    lastWheelTs: 0
  };

  function stopLoop() {
    if (state.raf) cancelAnimationFrame(state.raf);
    state.raf = 0;
    state.lastTs = 0;
    state.targetX = null;
    state.targetY = null;
    state.accX = 0;
    state.accY = 0;
  }

  function stepAxis(axis, amount, ts) {
    if (!amount) return true;
    const key = axis === "y" ? "targetY" : "targetX";
    let target = state[key];
    if (!target || !target.isConnected || !canMove(target, axis, amount)) {
      target = pickTarget(state.x, state.y, axis, amount);
      state[key] = target;
      if (target && axis === "y" && amount < 0) notifyUserScroll(target, amount);
    }
    let moved = false;
    if (target) moved = applyDelta(target, axis, amount);
    if (!moved) {
      state[key] = null;
      // Feed page wheel handlers in ~60px chunks, at most every 50ms.
      const accKey = axis === "y" ? "wheelAccY" : "wheelAccX";
      state[accKey] += amount;
      if (Math.abs(state[accKey]) >= 40 && ts - state.lastWheelTs > 50) {
        dispatchWheel(state.x, state.y, axis === "x" ? state[accKey] : 0, axis === "y" ? state[accKey] : 0);
        state[accKey] = 0;
        state.lastWheelTs = ts;
      }
    }
    return moved;
  }

  function frame(ts) {
    state.raf = 0;
    const now = performance.now();
    if (now > state.until || (state.vx === 0 && state.vy === 0)) {
      stopLoop();
      return;
    }
    const dt = state.lastTs ? Math.min(0.05, Math.max(0.001, (ts - state.lastTs) / 1000)) : 1 / 60;
    state.lastTs = ts;
    state.accY += state.vy * dt;
    state.accX += state.vx * dt;
    const wholeY = state.accY >= 0 ? Math.floor(state.accY) : Math.ceil(state.accY);
    const wholeX = state.accX >= 0 ? Math.floor(state.accX) : Math.ceil(state.accX);
    state.accY -= wholeY;
    state.accX -= wholeX;
    if (wholeY) stepAxis("y", wholeY, ts);
    if (wholeX) stepAxis("x", wholeX, ts);
    state.raf = requestAnimationFrame(frame);
  }

  function probe(axis, delta) {
    if (!delta) return false;
    const t = pickTarget(state.x, state.y, axis, delta);
    return Boolean(t);
  }

  function handleScroll(msg) {
    const vp = viewportSize();
    const rawFx = Number(msg.fx);
    const rawFy = Number(msg.fy);
    const fx = Math.max(0, Math.min(1, Number.isFinite(rawFx) ? rawFx : 0.5));
    const fy = Math.max(0, Math.min(1, Number.isFinite(rawFy) ? rawFy : 0.5));
    state.x = Math.max(1, Math.min(vp.w - 2, fx * vp.w));
    state.y = Math.max(1, Math.min(vp.h - 2, fy * vp.h));

    if (msg.step) {
      // One-shot scroll (channel/page keys, HUD buttons): smooth jump by a viewport fraction.
      const dy = (Number(msg.dyFrac) || 0) * vp.h;
      const dx = (Number(msg.dxFrac) || 0) * vp.w;
      let scrolled = false;
      [["y", dy], ["x", dx]].forEach(([axis, amount]) => {
        if (!amount) return;
        const t = pickTarget(state.x, state.y, axis, amount);
        if (t) {
          const se = isRoot(t) ? rootScroller() : t;
          try {
            if (axis === "y") se.scrollBy({ top: amount, left: 0, behavior: "smooth" });
            else se.scrollBy({ top: 0, left: amount, behavior: "smooth" });
            scrolled = true;
          } catch (_) {
            scrolled = applyDelta(t, axis, amount) || scrolled;
          }
        } else {
          dispatchWheel(state.x, state.y, axis === "x" ? amount : 0, axis === "y" ? amount : 0);
        }
      });
      return { ok: true, scrolled: scrolled };
    }

    const vy = (Number(msg.vyFrac) || 0) * vp.h;
    const vx = (Number(msg.vxFrac) || 0) * vp.w;
    const ttl = Math.max(80, Math.min(1000, Number(msg.ttl) || 350));
    const directionChanged = Math.sign(vy) !== Math.sign(state.vy) || Math.sign(vx) !== Math.sign(state.vx);
    state.vx = vx;
    state.vy = vy;
    state.until = performance.now() + ttl;
    if (directionChanged) {
      state.targetX = null;
      state.targetY = null;
    }
    if (vx === 0 && vy === 0) {
      stopLoop();
      return { ok: true, scrolled: false };
    }
    const scrollable = probe("y", vy) || probe("x", vx);
    if (!state.raf) state.raf = requestAnimationFrame(frame);
    return { ok: true, scrolled: scrollable };
  }

  // ---- Pointer hover / snap support ----
  const CLICKABLE_SELECTOR =
    'a[href],button,input:not([type="hidden"]),select,textarea,summary,label[for],' +
    '[role="button"],[role="link"],[role="tab"],[role="menuitem"],[role="option"],[role="checkbox"],' +
    '[role="switch"],[onclick],[contenteditable="true"],[tabindex]:not([tabindex="-1"])';

  function clickableAt(x, y) {
    let el = null;
    try {
      el = document.elementFromPoint(x, y);
    } catch (_) {}
    for (let i = 0; el && i < 12; i++) {
      try {
        if (el.matches && el.matches(CLICKABLE_SELECTOR)) return el;
        const cs = getComputedStyle(el);
        if (cs && cs.cursor === "pointer") return el;
      } catch (_) {}
      el = parentOf(el);
    }
    return null;
  }

  function handleHover(msg) {
    const vp = viewportSize();
    const fx = Math.max(0, Math.min(1, Number(msg.fx) || 0));
    const fy = Math.max(0, Math.min(1, Number(msg.fy) || 0));
    const x = fx * vp.w;
    const y = fy * vp.h;
    const over = Boolean(clickableAt(x, y));
    const res = { ok: true, over: over, found: false, cx: 0, cy: 0 };
    if (over || !msg.snap) return res;
    const radius = Math.max(8, (Number(msg.radiusFrac) || 0.03) * vp.w);
    let best = null;
    let bestD = Infinity;
    let nodes;
    try {
      nodes = document.querySelectorAll(CLICKABLE_SELECTOR);
    } catch (_) {
      return res;
    }
    const limit = Math.min(nodes.length, 4000);
    for (let i = 0; i < limit; i++) {
      let r;
      try {
        r = nodes[i].getBoundingClientRect();
      } catch (_) {
        continue;
      }
      if (r.width < 2 || r.height < 2) continue;
      if (r.right < x - radius || r.left > x + radius || r.bottom < y - radius || r.top > y + radius) continue;
      if (r.width * r.height > vp.w * vp.h * 0.25) continue;
      const dx = Math.max(r.left - x, 0, x - r.right);
      const dy = Math.max(r.top - y, 0, y - r.bottom);
      const d = Math.sqrt(dx * dx + dy * dy);
      if (d > radius || d >= bestD) continue;
      // Skip elements hidden under something else.
      const tx = Math.max(r.left + 1, Math.min(r.right - 1, x));
      const ty = Math.max(r.top + 1, Math.min(r.bottom - 1, y));
      const top = clickableAt(tx, ty);
      if (top !== nodes[i] && !(top && nodes[i].contains(top)) && !(top && top.contains(nodes[i]))) continue;
      bestD = d;
      best = r;
    }
    if (best) {
      const inset = Math.min(best.width, best.height) * 0.3;
      const cx = Math.max(best.left + inset, Math.min(best.right - inset, x));
      const cy = Math.max(best.top + inset, Math.min(best.bottom - inset, y));
      res.found = true;
      res.cx = cx / vp.w;
      res.cy = cy / vp.h;
    }
    return res;
  }

  // Exposed for tests / debugging.
  window.__bansifyTvScroll = { handleScroll: handleScroll, pickTarget: pickTarget, handleHover: handleHover };

  try {
    browser.runtime.onMessage.addListener((msg) => {
      if (!msg || typeof msg !== "object") return undefined;
      if (msg.type === "tv_hover") {
        try {
          return Promise.resolve(handleHover(msg));
        } catch (e) {
          return Promise.resolve({ ok: false, over: false, found: false });
        }
      }
      if (msg.type !== "tv_scroll") return undefined;
      try {
        return Promise.resolve(handleScroll(msg));
      } catch (e) {
        return Promise.resolve({ ok: false, scrolled: false });
      }
    });
  } catch (_) {}
})();
