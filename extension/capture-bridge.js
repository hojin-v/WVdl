(() => {
  if (window.__wvdlBridge) return;
  window.__wvdlBridge = 1;
  const isTop = (() => {
    try { return window === window.top; } catch (_) { return false; }
  })();

  window.addEventListener("message", (ev) => {
    if (ev.source !== window || !ev.data || ev.data.__wvdl !== 1 || !ev.data.payload) return;
    chrome.runtime.sendMessage({ command: "capture", payload: ev.data.payload }).catch(() => {});
  });

  const ROOT_ID = "__wvdl_picker_root";
  let pickerCleanup = null;

  function hidePicker() {
    if (pickerCleanup) {
      try { pickerCleanup(); } catch (_) {}
      pickerCleanup = null;
    }
    const existing = document.getElementById(ROOT_ID);
    if (existing) existing.remove();
  }

  function showPicker(items, autoScroll) {
    hidePicker();
    const normUrl = (raw) => {
      if (!raw) return "";
      try { const u = new URL(raw, location.href); u.hash = ""; return u.href; } catch (_) { return ""; }
    };
    const originPath = (raw) => {
      try { const u = new URL(raw, location.href); return u.origin + u.pathname; } catch (_) { return ""; }
    };
    const originOf = (raw) => {
      try { return new URL(raw, location.href).origin; } catch (_) { return ""; }
    };
    const hostOf = (raw) => {
      try { return new URL(raw, location.href).hostname; } catch (_) { return raw || ""; }
    };
    const visibleRect = (el) => {
      if (!el) return null;
      const r = el.getBoundingClientRect();
      if (r.width >= 120 && r.height >= 70) return r;
      const parent = el.closest("[data-video-url], [data-hls], [data-mpd], .flowplayer, .plyr, .video-js");
      if (parent) {
        const pr = parent.getBoundingClientRect();
        if (pr.width >= 120 && pr.height >= 70) return pr;
      }
      return null;
    };

    const usedItemIds = new Set();
    const targets = [];

    const iframes = Array.from(document.querySelectorAll("iframe")).filter((f) => {
      const r = f.getBoundingClientRect();
      return r.width >= 160 && r.height >= 95 && f.src && /^https?:/i.test(f.src);
    });
    const subItems = items.filter((it) => !it.isMainFrame);
    for (const frame of iframes) {
      const fUrl = normUrl(frame.src);
      const fOp = originPath(fUrl);
      const fOrig = originOf(fUrl);
      let match = subItems.find((it) => !usedItemIds.has(it.id) && normUrl(it.referrer) === fUrl);
      if (!match && fOp) match = subItems.find((it) => !usedItemIds.has(it.id) && originPath(it.referrer) === fOp);
      if (!match && fOrig) match = subItems.find((it) => !usedItemIds.has(it.id) && originOf(it.referrer) === fOrig);
      if (match) {
        usedItemIds.add(match.id);
        targets.push({ el: frame, id: match.id, frameUrl: "", badge: "★ " + match.badge, primary: true });
      } else {
        const host = hostOf(fUrl);
        if (!/doubleclick|googlesyndication|adservice|crwdcntrl|mayzaent|exoclick|juicyads|trafficjunky|popads|adserver|banner/i.test(host)) {
          targets.push({ el: frame, id: "", frameUrl: fUrl, badge: "↗ 플레이어 열기 · " + host, primary: false });
        }
      }
    }

    const mainItems = items.filter((it) => it.isMainFrame && !usedItemIds.has(it.id));
    const videoEls = [];
    for (const v of Array.from(document.querySelectorAll("video"))) {
      const r = visibleRect(v);
      if (!r) continue;
      const boxEl = (v.getBoundingClientRect().width >= 120 && v.getBoundingClientRect().height >= 70)
        ? v : (v.closest("[data-video-url], [data-hls], [data-mpd], .flowplayer, .plyr, .video-js") || v);
      videoEls.push({ video: v, boxEl, area: r.width * r.height });
    }
    videoEls.sort((a, b) => b.area - a.area);

    for (let idx = 0; idx < videoEls.length; idx++) {
      const entry = videoEls[idx];
      const v = entry.video;
      const vSrc = normUrl(v.currentSrc || v.getAttribute("src") || "");
      const dataContainer = v.closest("[data-video-url], [data-hls], [data-mpd]");
      const dataUrl = dataContainer ? normUrl(dataContainer.dataset.videoUrl || dataContainer.dataset.hls || dataContainer.dataset.mpd || "") : "";
      const vDur = (typeof v.duration === "number" && isFinite(v.duration) && v.duration > 0) ? v.duration : 0;

      let match = vSrc ? mainItems.find((it) => !usedItemIds.has(it.id) && normUrl(it.url) === vSrc) : null;
      if (!match && dataUrl) match = mainItems.find((it) => !usedItemIds.has(it.id) && normUrl(it.url) === dataUrl);
      if (!match && vDur > 0) {
        let bestDiff = 18;
        for (const it of mainItems) {
          if (usedItemIds.has(it.id) || !(it.duration > 0)) continue;
          const diff = Math.abs(it.duration - vDur);
          if (diff < bestDiff) { bestDiff = diff; match = it; }
        }
      }
      if (!match && (idx === 0 || (v.currentSrc || "").startsWith("blob:"))) {
        match = mainItems.find((it) => !usedItemIds.has(it.id) && it.primary);
      }
      if (!match && idx === 0) {
        match = mainItems.find((it) => !usedItemIds.has(it.id));
      }
      if (match) {
        usedItemIds.add(match.id);
        targets.push({ el: entry.boxEl, id: match.id, frameUrl: "", badge: "★ " + match.badge, primary: !!match.primary });
      }
    }

    if (targets.length === 0 && mainItems.length > 0) {
      for (const el of Array.from(document.querySelectorAll("[data-video-url], [data-hls], [data-mpd]"))) {
        const r = el.getBoundingClientRect();
        if (r.width < 120 || r.height < 70) continue;
        const u = normUrl(el.dataset.videoUrl || el.dataset.hls || el.dataset.mpd || "");
        const match = mainItems.find((it) => !usedItemIds.has(it.id) && normUrl(it.url) === u)
          || mainItems.find((it) => !usedItemIds.has(it.id));
        if (match) {
          usedItemIds.add(match.id);
          targets.push({ el, id: match.id, frameUrl: "", badge: "★ " + match.badge, primary: true });
        }
      }
    }

    if (targets.length === 0) return 0;

    if (autoScroll) {
      const focusTarget = targets.find((t) => t.id) || targets[0];
      if (focusTarget && focusTarget.el) {
        const fr = focusTarget.el.getBoundingClientRect();
        if (fr.bottom < 40 || fr.top > window.innerHeight - 40) {
          try { focusTarget.el.scrollIntoView({ behavior: "smooth", block: "center" }); } catch (_) {}
        }
      }
    }

    const root = document.createElement("div");
    root.id = ROOT_ID;
    root.style.cssText = "position:fixed;inset:0;z-index:2147483647;pointer-events:none;";
    const boxes = targets.map((t) => {
      const box = document.createElement("div");
      const accent = t.id ? "#10b981" : "#38bdf8";
      const fill = t.id ? "rgba(16,185,129,0.18)" : "rgba(56,189,248,0.16)";
      box.style.cssText = `position:fixed;box-sizing:border-box;pointer-events:auto;border:3px solid ${accent};background:${fill};border-radius:10px;box-shadow:0 0 0 2px rgba(0,0,0,0.45),0 6px 20px rgba(0,0,0,0.35);cursor:pointer;display:flex;flex-direction:column;justify-content:space-between;padding:8px;overflow:hidden;`;
      const pill = document.createElement("div");
      pill.textContent = t.badge;
      pill.style.cssText = `align-self:flex-start;background:${accent};color:#06130e;font:700 13px/1.3 system-ui,sans-serif;padding:5px 10px;border-radius:999px;box-shadow:0 2px 8px rgba(0,0,0,0.4);max-width:100%;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;`;
      const hint = document.createElement("div");
      hint.textContent = t.id ? "클릭하여 화질 선택 및 추출" : "클릭하여 플레이어 프레임 열기";
      hint.style.cssText = "align-self:center;background:rgba(12,14,18,0.84);color:#f8fafc;font:600 12px/1.3 system-ui,sans-serif;padding:5px 12px;border-radius:999px;margin-bottom:4px;";
      box.appendChild(pill);
      box.appendChild(hint);
      box.addEventListener("click", (ev) => {
        ev.preventDefault();
        ev.stopPropagation();
        if (ev.stopImmediatePropagation) ev.stopImmediatePropagation();
        hidePicker();
        chrome.runtime.sendMessage({ command: "picked", id: t.id, frameUrl: t.frameUrl }).catch(() => {});
      }, true);
      root.appendChild(box);
      return { target: t, box };
    });
    document.documentElement.appendChild(root);

    const sync = () => {
      for (const item of boxes) {
        const r = item.target.el.getBoundingClientRect();
        if (r.width < 40 || r.height < 40 || r.bottom < 0 || r.top > window.innerHeight) {
          item.box.style.display = "none";
        } else {
          item.box.style.display = "flex";
          const left = Math.max(0, r.left);
          const top = Math.max(0, r.top);
          item.box.style.left = left + "px";
          item.box.style.top = top + "px";
          item.box.style.width = Math.min(window.innerWidth - left, r.width) + "px";
          item.box.style.height = Math.min(window.innerHeight - top, r.height) + "px";
        }
      }
    };
    sync();
    let raf = 0;
    const scheduleSync = () => {
      if (raf) return;
      raf = requestAnimationFrame(() => { raf = 0; sync(); });
    };
    window.addEventListener("scroll", scheduleSync, true);
    window.addEventListener("resize", scheduleSync, true);
    const timer = setInterval(sync, 450);
    pickerCleanup = () => {
      window.removeEventListener("scroll", scheduleSync, true);
      window.removeEventListener("resize", scheduleSync, true);
      clearInterval(timer);
      if (raf) cancelAnimationFrame(raf);
      const node = document.getElementById(ROOT_ID);
      if (node) node.remove();
    };
    return targets.length;
  }

  chrome.runtime.onMessage.addListener((message, _sender, reply) => {
    if (message?.command === "setGuard") {
      window.postMessage({ __wvdlGuard: Boolean(message.enabled) }, "*");
      reply({ ok: true });
      return false;
    }
    if (message?.command === "seekKey") {
      window.postMessage({ __wvdlSeek: { time: Number(message.time) || 0 } }, "*");
      reply({ ok: true });
      return false;
    }
    if (message?.command === "restoreSeek") {
      window.postMessage({ __wvdlSeek: { restore: true } }, "*");
      reply({ ok: true });
      return false;
    }
    if (!isTop) return false;
    if (message?.command === "showPicker") {
      const count = showPicker(message.items || [], Boolean(message.autoScroll));
      reply({ ok: true, count });
      return false;
    }
    if (message?.command === "hidePicker") {
      hidePicker();
      reply({ ok: true });
      return false;
    }
    return false;
  });
})();
