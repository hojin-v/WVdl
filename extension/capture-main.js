(() => {
  if (window.__wvdlCap) return;
  window.__wvdlCap = 1;
  let guardEnabled = false;

  const origOpen = typeof window.open === "function" ? window.open.bind(window) : null;
  const origAlert = typeof window.alert === "function" ? window.alert.bind(window) : null;
  const origConfirm = typeof window.confirm === "function" ? window.confirm.bind(window) : null;

  let savedSeek = null;
  const findMainVideo = () => {
    const vids = Array.from(document.querySelectorAll("video"));
    if (!vids.length) return null;
    vids.sort((a, b) => ((b.duration || 0) - (a.duration || 0)) || ((b.videoHeight || 0) - (a.videoHeight || 0)));
    return vids[0];
  };

  window.addEventListener("message", (ev) => {
    if (ev.source !== window || !ev.data) return;
    if (typeof ev.data.__wvdlGuard === "boolean") {
      guardEnabled = ev.data.__wvdlGuard;
    } else if (ev.data.__wvdlSeek) {
      const v = findMainVideo();
      if (!v) return;
      const cmd = ev.data.__wvdlSeek;
      if (cmd.restore) {
        if (savedSeek) {
          const st = savedSeek;
          savedSeek = null;
          try { v.currentTime = st.time; } catch (_) {}
          try { v.muted = st.muted; } catch (_) {}
          if (st.paused) { try { v.pause(); } catch (_) {} }
        }
      } else if (typeof cmd.time === "number" && isFinite(cmd.time) && cmd.time >= 0) {
        if (!savedSeek) {
          savedSeek = { time: v.currentTime || 0, paused: v.paused, muted: v.muted };
          v.muted = true;
        }
        v.currentTime = cmd.time;
        if (v.paused) {
          const p = v.play();
          if (p && typeof p.catch === "function") p.catch(() => {});
        }
      }
    }
  });

  try {
    window.open = function () {
      if (guardEnabled) return null;
      return origOpen ? origOpen.apply(window, arguments) : null;
    };
    window.alert = function () {
      if (guardEnabled) return undefined;
      return origAlert ? origAlert.apply(window, arguments) : undefined;
    };
    window.confirm = function () {
      if (guardEnabled) return false;
      return origConfirm ? origConfirm.apply(window, arguments) : false;
    };
  } catch (_) {}

  const post = (payload) => {
    try {
      window.postMessage({ __wvdl: 1, payload }, "*");
    } catch (_) {}
  };

  const resolveUrl = (raw) => {
    if (!raw) return "";
    try { return new URL(String(raw), location.href).href; } catch (_) { return ""; }
  };

  const toBytes = (input) => {
    if (!input) return null;
    if (input instanceof Uint8Array) return input;
    if (input instanceof ArrayBuffer) return new Uint8Array(input);
    if (ArrayBuffer.isView(input)) return new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
    return null;
  };

  const toB64 = (input) => {
    const bytes = toBytes(input);
    if (!bytes) return "";
    let s = "";
    for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
    return btoa(s);
  };

  const toHex = (input) => {
    const bytes = toBytes(input);
    if (!bytes) return "";
    let s = "";
    for (let i = 0; i < bytes.length; i++) s += bytes[i].toString(16).padStart(2, "0");
    return s;
  };

  const isMainFrame = (() => {
    try { return window === window.top; } catch (_) { return false; }
  })();

  const seenKeys = new Set();
  const reportKey = (url, keyData, ivData, source) => {
    const bytes = toBytes(keyData);
    if (!bytes || bytes.length !== 16) return;
    const key = toB64(bytes);
    const iv = ivData ? toHex(ivData) : "";
    const sig = url ? (source + "|" + url + "|" + key) : (source + "||" + iv + "|" + key);
    if (seenKeys.has(sig)) return;
    if (seenKeys.size > 240) seenKeys.clear();
    seenKeys.add(sig);
    post({ type: "key", url: url || "", key, iv, source });
  };

  const reportPlaylist = (url, contentType, text) => {
    if (!url || !/^https?:/i.test(url) || typeof text !== "string" || !text.length || text.length > 4_000_000) return;
    const head = text.trimStart();
    if (head.startsWith("#EXTM3U")) {
      post({
        type: "playlist",
        url,
        referrer: location.href,
        isMainFrame,
        kind: "HLS",
        contentType: contentType || "application/vnd.apple.mpegurl",
        body: text,
      });
    } else if (head.includes("<MPD") && (/dash\+xml/i.test(contentType || "") || /\.mpd(?:[?#]|$)/i.test(url))) {
      post({
        type: "playlist",
        url,
        referrer: location.href,
        isMainFrame,
        kind: "DASH",
        contentType: contentType || "application/dash+xml",
        body: text,
      });
    }
  };

  const seenVideoMeta = new Set();
  const reportVideoElement = (v) => {
    try {
      if (!v || v.tagName !== "VIDEO") return;
      const w = v.videoWidth || 0;
      const h = v.videoHeight || 0;
      const d = (typeof v.duration === "number" && isFinite(v.duration) && v.duration > 0) ? v.duration : 0;
      if (w <= 0 && h <= 0 && d <= 0) return;
      const src = v.currentSrc || v.getAttribute("src") || "";
      const sig = w + "x" + h + "|" + Math.round(d) + "|" + src;
      if (seenVideoMeta.has(sig)) return;
      if (seenVideoMeta.size > 60) seenVideoMeta.clear();
      seenVideoMeta.add(sig);
      post({ type: "videoInfo", frameUrl: location.href, isMainFrame, width: w, height: h, duration: d, src });
    } catch (_) {}
  };

  try {
    const onMediaEvent = (e) => { if (e && e.target && e.target.tagName === "VIDEO") reportVideoElement(e.target); };
    document.addEventListener("loadedmetadata", onMediaEvent, true);
    document.addEventListener("durationchange", onMediaEvent, true);
    document.addEventListener("resize", onMediaEvent, true);
  } catch (_) {}

  try {
    const XP = XMLHttpRequest.prototype;
    const origXhrOpen = XP.open;
    const origXhrSend = XP.send;
    XP.open = function (method, url) {
      try {
        const resolved = resolveUrl(url);
        if (/^https?:/i.test(resolved)) {
          this.__wvdlUrl = resolved;
        } else if (!this.__wvdlUrl) {
          this.__wvdlUrl = resolved;
        }
      } catch (_) {}
      return origXhrOpen.apply(this, arguments);
    };
    XP.send = function () {
      if (!this.__wvdlHooked) {
        this.__wvdlHooked = 1;
        this.addEventListener("load", () => {
          try {
            if (this.status < 200 || this.status >= 300) return;
            const url = (this.responseURL && /^https?:/i.test(this.responseURL))
              ? this.responseURL : (this.__wvdlUrl || "");
            if (!url || !/^https?:/i.test(url)) return;
            const ct = this.getResponseHeader("content-type") || "";
            if (this.responseType === "" || this.responseType === "text") {
              reportPlaylist(url, ct, this.responseText);
            } else if (this.responseType === "arraybuffer" && this.response instanceof ArrayBuffer) {
              if (this.response.byteLength === 16 && !/^image\//i.test(ct)) {
                reportKey(url, this.response, null, "xhr");
              } else if (this.response.byteLength > 6 && this.response.byteLength <= 4_000_000
                && (/mpegurl|dash\+xml/i.test(ct) || /\.(m3u8|m3u|mpd)(?:[?#]|$)/i.test(url))) {
                reportPlaylist(url, ct, new TextDecoder().decode(this.response));
              }
            }
          } catch (_) {}
        });
      }
      return origXhrSend.apply(this, arguments);
    };
  } catch (_) {}

  try {
    if (typeof window.fetch === "function") {
      const origFetch = window.fetch;
      window.fetch = function (input, init) {
        let reqUrl = "";
        try {
          reqUrl = resolveUrl(typeof input === "string" ? input : (input && input.url) || "");
        } catch (_) {}
        const promise = origFetch.apply(this, arguments);
        if (promise && typeof promise.then === "function") {
          promise.then((res) => {
            try {
              if (!res || !res.ok) return;
              const url = (res.url && /^https?:/i.test(res.url)) ? res.url : reqUrl;
              if (!url || !/^https?:/i.test(url)) return;
              const ct = (res.headers && res.headers.get("content-type")) || "";
              const maybePlaylist = /mpegurl|dash\+xml/i.test(ct) || /\.(m3u8|m3u|mpd)(?:[?#]|$)/i.test(url);
              const maybeKey = (/octet-stream/i.test(ct) || /(?:^|[/_-])(?:key|__k)(?:[/_.-]|\d|$)/i.test(url))
                && !/\.(ts|m4s|mp4|jpg|jpeg|gif|png|webp)(?:[?#]|$)/i.test(url);
              if (maybePlaylist) {
                res.clone().text().then((t) => reportPlaylist(url, ct, t)).catch(() => {});
              } else if (maybeKey) {
                res.clone().arrayBuffer().then((b) => {
                  if (b && b.byteLength === 16) reportKey(url, b, null, "fetch");
                }).catch(() => {});
              }
            } catch (_) {}
          }).catch(() => {});
        }
        return promise;
      };
    }
  } catch (_) {}

  try {
    if (typeof Worker === "function" && Worker.prototype && typeof Worker.prototype.postMessage === "function") {
      const origPost = Worker.prototype.postMessage;
      Worker.prototype.postMessage = function (msg) {
        try {
          const dd = msg && (msg.decryptdata || (msg.data && msg.data.decryptdata));
          if (dd && dd.key) {
            reportKey(dd.uri ? resolveUrl(dd.uri) : "", dd.key, dd.iv || null, "worker");
          }
        } catch (_) {}
        return origPost.apply(this, arguments);
      };
    }
  } catch (_) {}

  try {
    if (window.SubtleCrypto && SubtleCrypto.prototype && typeof SubtleCrypto.prototype.importKey === "function") {
      const origImport = SubtleCrypto.prototype.importKey;
      SubtleCrypto.prototype.importKey = function (format, keyData, algorithm) {
        try {
          const alg = typeof algorithm === "string" ? algorithm : (algorithm && algorithm.name) || "";
          if (format === "raw" && /^aes-cbc$/i.test(alg)) {
            reportKey("", keyData, null, "subtle");
          }
        } catch (_) {}
        return origImport.apply(this, arguments);
      };
    }
  } catch (_) {}
})();
