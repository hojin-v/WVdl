import {
  applyVideoMetaToCatalog,
  bestHeight,
  effectiveQualities,
  isLikelyAdItem,
  mediaType,
  mediaUrl,
  normalizeIv,
  originAndPath,
  overlayBadge,
  parseHlsKeySchedule,
  sortCatalog,
  upsertPlaylistItem,
} from "./media.mjs";

const HOST = "com.wvdl.host";
const FILTER = { urls: ["http://*/*", "https://*/*"] };
const MAX_PLAYLISTS = 40;
const MAX_KEYS = 200;

const tabs = new Map();
const downloadQueue = [];
let nextJobId = 1;
let activeJob = null;
let activePort = null;
const requestReferrers = new Map();
const redirects = new Map();
const session = chrome.storage.session;
const keyFor = (id) => `tab:${id}`;

chrome.sidePanel.setPanelBehavior({ openPanelOnActionClick: true }).catch(console.error);

function emptyState(page = "") {
  return {
    page,
    items: [],
    playlists: new Map(),
    keys: {
      by_uri: {},
      by_iv: {},
      by_path: {},
      fallback: "",
      multipleFallback: false,
      directPaths: new Set(),
      clientPaths: new Set(),
    },
    videoMetas: [],
    protected: false,
    guardEnabled: false,
    pickMode: false,
    selectedId: "",
    nextSeq: 1,
  };
}

function getState(id, page = "") {
  let st = tabs.get(id);
  if (!st) {
    st = emptyState(page);
    tabs.set(id, st);
  }
  return st;
}

function syncSession(id) {
  const st = tabs.get(id);
  if (!st) {
    session.remove(keyFor(id)).catch(() => {});
    return;
  }
  const sorted = sortCatalog(st.items);
  session.set({
    [keyFor(id)]: {
      page: st.page,
      protected: st.protected,
      guardEnabled: st.guardEnabled,
      pickMode: st.pickMode,
      selectedId: st.selectedId,
      items: sorted.map((it) => ({
        id: it.id,
        url: it.url,
        type: it.type,
        referrer: it.referrer || "",
        isMainFrame: Boolean(it.isMainFrame),
        observed: Boolean(it.observed),
        failure: it.failure || 0,
        durationSec: it.durationSec || 0,
        videoWidth: it.videoWidth || 0,
        videoHeight: it.videoHeight || 0,
        bestHeight: bestHeight(it),
        likelyAd: isLikelyAdItem(it),
        badge: overlayBadge(it),
        qualities: effectiveQualities(it),
      })),
    },
  }).catch(() => {});
}

function toOverlayItems(st) {
  return sortCatalog(st.items)
    .filter((it) => !isLikelyAdItem(it))
    .map((it) => ({
      id: it.id,
      url: it.url,
      host: mediaUrl(it.url)?.hostname || "",
      kind: it.type,
      referrer: it.referrer || "",
      isMainFrame: Boolean(it.isMainFrame),
      duration: it.durationSec || 0,
      height: bestHeight(it),
      qualityCount: Math.max(1, (it.qualities || []).length),
      badge: overlayBadge(it),
      primary: it.type === "HLS" || it.type === "DASH",
    }));
}

function sameSite(a, b) {
  const ua = mediaUrl(a);
  const ub = mediaUrl(b);
  if (!ua || !ub) return true;
  return ua.hostname.toLowerCase().replace(/^www\./, "") === ub.hostname.toLowerCase().replace(/^www\./, "");
}

function recordCandidate(st, { url, type, referrer = "", isMainFrame = true, observed = false, failure = 0 }) {
  const owner = st.items.find((it) => (it.qualities?.length || 0) > 0 && (it.memberUrls || []).includes(url));
  if (owner) {
    owner.observed ||= observed;
    if (referrer && !owner.referrer) owner.referrer = referrer;
    return;
  }
  const existing = st.items.find((it) => it.url === url);
  if (existing) {
    if (!existing.observed && observed) existing.observed = true;
    if (observed) existing.failure = failure;
    if (referrer && !existing.referrer) existing.referrer = referrer;
    return;
  }
  if (st.items.length >= 60) {
    const adIdx = st.items.findIndex((it) => isLikelyAdItem(it));
    const nonStreamIdx = st.items.findIndex((it) => it.type !== "HLS" && it.type !== "DASH");
    const evictIdx = adIdx >= 0 ? adIdx : (nonStreamIdx >= 0 ? nonStreamIdx : st.items.length - 1);
    st.items.splice(evictIdx, 1);
  }
  const created = {
    id: `m${st.nextSeq++}`,
    url,
    type,
    referrer,
    isMainFrame,
    observed,
    failure,
    durationSec: 0,
    videoWidth: 0,
    videoHeight: 0,
    qualities: [],
    memberUrls: [url],
  };
  st.items.push(created);
  for (const meta of st.videoMetas) applyVideoMetaToCatalog([created], meta);
}

function recordKey(st, { url = "", key = "", iv = "", source = "" }) {
  if (!key) return;
  try {
    if (atob(key).length !== 16) return;
  } catch {
    return;
  }
  const putBounded = (obj, k, v) => {
    const keys = Object.keys(obj);
    if (!Object.hasOwn(obj, k) && keys.length >= MAX_KEYS) delete obj[keys[0]];
    obj[k] = v;
  };
  const parsed = mediaUrl(url);
  if (parsed) {
    const path = originAndPath(parsed.href);
    putBounded(st.keys.by_uri, parsed.href, key);
    putBounded(st.keys.by_path, path, key);
    if (source === "xhr" || source === "fetch") st.keys.directPaths.add(path);
    else if (source === "worker" || source === "subtle") st.keys.clientPaths.add(path);
  }
  const normIv = normalizeIv(iv);
  if (normIv) putBounded(st.keys.by_iv, normIv, key);
  if (source === "worker" || source === "subtle") {
    if (!st.keys.fallback) st.keys.fallback = key;
    else if (st.keys.fallback !== key) st.keys.multipleFallback = true;
  }
}

chrome.tabs.onRemoved.addListener((id) => {
  tabs.delete(id);
  session.remove(keyFor(id)).catch(() => {});
});

chrome.tabs.onUpdated.addListener((id, change) => {
  if (!change.url) return;
  const prev = tabs.get(id);
  if (prev && prev.page === change.url) return;
  const guardEnabled = prev ? prev.guardEnabled : false;
  const fresh = emptyState(change.url);
  fresh.guardEnabled = guardEnabled;
  tabs.set(id, fresh);
  syncSession(id);
  if (guardEnabled) {
    chrome.tabs.sendMessage(id, { command: "setGuard", enabled: true }).catch(() => {});
  }
});

chrome.webRequest.onSendHeaders.addListener((details) => {
  if (details.tabId < 0 || details.method !== "GET") return;
  const headers = details.requestHeaders || [];
  const referrer = headers.find((h) => h.name.toLowerCase() === "referer")?.value;
  if (!referrer) return;
  if (requestReferrers.size >= 4000) requestReferrers.delete(requestReferrers.keys().next().value);
  requestReferrers.set(details.requestId, referrer);
}, FILTER, ["requestHeaders", "extraHeaders"]);

function releaseRequest(details) {
  requestReferrers.delete(details.requestId);
  redirects.delete(details.requestId);
}
chrome.webRequest.onCompleted.addListener(releaseRequest, FILTER);
chrome.webRequest.onErrorOccurred.addListener(releaseRequest, FILTER);

chrome.webRequest.onBeforeRedirect.addListener((details) => {
  if (details.tabId < 0) return;
  const url = mediaUrl(details.url);
  const type = url && mediaType(url);
  if (!type || redirects.has(details.requestId)) return;
  if (redirects.size >= 1000) redirects.delete(redirects.keys().next().value);
  redirects.set(details.requestId, { url: url.href, type });
}, FILTER);

chrome.webRequest.onHeadersReceived.addListener((details) => {
  if (details.tabId < 0 || details.method !== "GET") return;
  const responseOk = [200, 206, 304].includes(details.statusCode);
  const failure = [401, 403, 404, 410, 429, 451].includes(details.statusCode) ? details.statusCode : 0;
  if (!responseOk && !failure) return;
  const redirect = redirects.get(details.requestId);
  const url = mediaUrl(details.url);
  const contentType = details.responseHeaders?.find((h) => h.name.toLowerCase() === "content-type")?.value;
  const type = url && mediaType(url, responseOk ? contentType : "", responseOk ? details.type : "");
  const candidate = failure && redirect ? redirect : type && { url: url.href, type };
  if (!candidate) return;
  const referrer = requestReferrers.get(details.requestId) || "";
  const st = getState(details.tabId);
  recordCandidate(st, {
    url: candidate.url,
    type: candidate.type,
    referrer,
    isMainFrame: details.frameId === 0 || sameSite(referrer, st.page),
    observed: true,
    failure,
  });
  syncSession(details.tabId);
}, FILTER, ["responseHeaders"]);

function readPlayerSources() {
  const sources = [];
  const videos = [];
  const players = Array.from(document.querySelectorAll("video, audio")).slice(0, 50);
  for (const player of players) {
    sources.push(player.currentSrc, player.getAttribute("src"));
    for (const child of player.querySelectorAll("source[src]")) sources.push(child.getAttribute("src"));
    if (player.tagName === "VIDEO" && (player.videoHeight > 0 || (isFinite(player.duration) && player.duration > 0))) {
      videos.push({
        frameUrl: location.href,
        isMainFrame: (() => { try { return window === window.top; } catch { return false; } })(),
        width: player.videoWidth || 0,
        height: player.videoHeight || 0,
        duration: isFinite(player.duration) ? player.duration : 0,
        src: player.currentSrc || player.getAttribute("src") || "",
      });
    }
  }
  const elements = document.querySelectorAll("[data-video-url], [data-hls], [data-mpd]");
  for (const element of Array.from(elements).slice(0, 50)) {
    sources.push(element.dataset.videoUrl, element.dataset.hls, element.dataset.mpd);
  }
  return {
    page: location.href,
    base: document.baseURI,
    isMainFrame: (() => { try { return window === window.top; } catch { return false; } })(),
    sources: sources.filter(Boolean),
    videos,
    protected: players.some((player) => player.mediaKeys),
  };
}

async function scan(id) {
  const tab = await chrome.tabs.get(id);
  const st = getState(id, tab.url || "");
  if (tab.url && !st.page) st.page = tab.url;
  const results = await chrome.scripting.executeScript({ target: { tabId: id, allFrames: true }, func: readPlayerSources })
    .catch(() => chrome.scripting.executeScript({ target: { tabId: id }, func: readPlayerSources }).catch(() => []));
  for (const { result } of results) {
    if (!result) continue;
    st.protected ||= Boolean(result.protected);
    for (const v of result.videos || []) {
      st.videoMetas.push(v);
      if (st.videoMetas.length > 30) st.videoMetas.shift();
      applyVideoMetaToCatalog(st.items, v);
    }
    for (const src of result.sources || []) {
      const url = mediaUrl(src, result.base);
      const type = url && mediaType(url);
      if (type) {
        recordCandidate(st, {
          url: url.href,
          type,
          referrer: result.page,
          isMainFrame: result.isMainFrame,
          observed: false,
          failure: 0,
        });
      }
    }
  }
  syncSession(id);
  return st.items.length;
}

function syncQueueSession() {
  session.set({
    queue: downloadQueue.map((j) => ({
      id: j.id,
      title: j.title,
      qualityLabel: j.qualityLabel,
      state: j.state,
      percent: j.percent,
      processedSec: j.processedSec,
      totalSec: j.totalSec,
      etaSec: j.etaSec,
      filename: j.filename || "",
      error: j.error || "",
    })),
  }).catch(() => {});
}

function notifyResult(job) {
  if (!chrome.notifications?.create) return;
  const ok = job.state === "done";
  chrome.notifications.create(`wvdl-${job.id}`, {
    type: "basic",
    iconUrl: chrome.runtime.getURL("icons/icon128.png"),
    title: `${ok ? "저장 완료" : "저장 실패"} · ${job.qualityLabel ? "[" + job.qualityLabel + "] " : ""}${job.title}`,
    message: ok ? `다운로드/WVdl/${job.filename}` : (job.error || "저장에 실패했습니다."),
  });
}

function pumpQueue() {
  if (activeJob) return;
  const next = downloadQueue.find((j) => j.state === "queued");
  if (!next) {
    syncQueueSession();
    return;
  }
  activeJob = next;
  next.state = "running";
  syncQueueSession();

  let settled = false;
  const port = chrome.runtime.connectNative(HOST);
  activePort = port;

  const finalize = (state, filename = "", error = "") => {
    if (settled) return;
    settled = true;
    next.state = state;
    if (state === "done") {
      next.percent = 100;
      next.etaSec = 0;
      next.filename = filename;
    } else {
      next.error = error;
    }
    if (activeJob === next) {
      activeJob = null;
      activePort = null;
    }
    try { port.disconnect(); } catch {}
    if (state === "done" || state === "failed") notifyResult(next);
    syncQueueSession();
    pumpQueue();
  };

  port.onMessage.addListener((msg) => {
    if (!msg) return;
    if (msg.type === "progress") {
      next.percent = typeof msg.percent === "number" ? msg.percent : -1;
      next.processedSec = Number(msg.processed_sec) || 0;
      if (Number(msg.total_sec) > 0) next.totalSec = Number(msg.total_sec);
      next.etaSec = typeof msg.eta_sec === "number" ? msg.eta_sec : -1;
      syncQueueSession();
      return;
    }
    if (msg.ok) {
      finalize("done", msg.filename || "", "");
    } else if (msg.canceled) {
      finalize("canceled", "", "저장을 취소했습니다.");
    } else {
      finalize("failed", "", msg.error || "저장에 실패했습니다.");
    }
  });

  port.onDisconnect.addListener(() => {
    if (settled) return;
    if (next.cancelRequested) {
      finalize("canceled", "", "저장을 취소했습니다.");
      return;
    }
    const detail = chrome.runtime.lastError?.message || "";
    const unavailable = /not found|forbidden|failed to start|specified native messaging host/i.test(detail);
    finalize("failed", "", unavailable
      ? "저장 도우미(browser_host.py)가 등록되지 않았습니다. README의 설치 명령으로 연결해 주세요."
      : "저장 도우미 연결이 중간에 종료되었습니다.");
  });

  port.postMessage(next.payload);
}

async function harvestRotatingKeys(tabId, st, targetUrl, selectedVariant) {
  const playlistHref = (selectedVariant && st.playlists.has(selectedVariant)) ? selectedVariant : targetUrl.href;
  const entry = st.playlists.get(playlistHref);
  if (!entry || entry.kind !== "HLS") return;
  const schedule = parseHlsKeySchedule(playlistHref, entry.body);
  if (schedule.length <= 1) return;

  const hasCapturedKey = (kp) => Object.hasOwn(st.keys.by_uri, kp.uri)
    || (Boolean(kp.iv) && Object.hasOwn(st.keys.by_iv, kp.iv));
  const isDirectOnly = () => {
    let direct = false;
    let client = false;
    for (const kp of schedule) {
      const path = originAndPath(kp.uri);
      if (st.keys.directPaths?.has(path)) direct = true;
      if (st.keys.clientPaths?.has(path)) client = true;
    }
    return direct && !client;
  };

  if (isDirectOnly()) return;
  const missing = schedule.filter((kp) => !hasCapturedKey(kp));
  if (!missing.length) return;

  const opts = Number.isInteger(entry.frameId) ? { frameId: entry.frameId } : {};
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  try {
    for (const kp of missing) {
      if (hasCapturedKey(kp)) continue;
      if (isDirectOnly()) break;
      const span = Number(kp.spanSec) || 0;
      const nudge1 = span > 2 ? Math.min(3, span * 0.25) : 1.5;
      const nudge2 = span > 4 ? Math.min(7, span * 0.5) : 3.0;
      await chrome.tabs.sendMessage(tabId, { command: "seekKey", time: kp.seekSec }, opts).catch(() => {});
      for (let tick = 0; tick < 65; tick++) {
        await sleep(200);
        if (hasCapturedKey(kp) || isDirectOnly()) break;
        if (tick === 15) {
          await chrome.tabs.sendMessage(tabId, { command: "seekKey", time: kp.seekSec + nudge1 }, opts).catch(() => {});
        } else if (tick === 34) {
          await chrome.tabs.sendMessage(tabId, { command: "seekKey", time: kp.seekSec + nudge2 }, opts).catch(() => {});
        }
      }
    }
  } finally {
    await chrome.tabs.sendMessage(tabId, { command: "restoreSeek" }, opts).catch(() => {});
  }
}

async function enqueueDownload(id, option) {
  const st = getState(id);
  if (st.protected) throw new Error("이 페이지에서 복사 방지 재생이 감지되었습니다.");
  const targetUrl = mediaUrl(option?.url);
  if (!targetUrl) throw new Error("저장할 미디어 주소가 올바르지 않습니다.");
  await harvestRotatingKeys(id, st, targetUrl, option?.selectedVariant || "");
  const tab = await chrome.tabs.get(id);
  const stores = await chrome.cookies.getAllCookieStores();
  const storeId = stores.find((store) => store.tabIds.includes(id))?.id;
  const cookies = storeId ? await chrome.cookies.getAll({ url: targetUrl.href, storeId }) : [];

  const capturedPlaylists = {};
  for (const [k, v] of st.playlists.entries()) {
    capturedPlaylists[k] = { body: v.body, content_type: v.content_type, kind: v.kind };
  }
  const capturedKeys = {
    by_uri: { ...st.keys.by_uri },
    by_iv: { ...st.keys.by_iv },
    by_path: { ...st.keys.by_path },
    fallback: st.keys.multipleFallback ? "" : st.keys.fallback,
  };

  const finished = downloadQueue.filter((j) => j.state !== "queued" && j.state !== "running");
  while (finished.length > 20) {
    const oldest = finished.shift();
    const idx = downloadQueue.indexOf(oldest);
    if (idx >= 0) downloadQueue.splice(idx, 1);
  }

  const rawTitle = (tab.title || "").replace(/\s+/g, " ").trim();
  const cleanTitle = rawTitle ? (rawTitle.length > 36 ? rawTitle.slice(0, 36) + "…" : rawTitle) : targetUrl.hostname;
  const qualityLabel = option.height > 0 ? `${option.height}p` : (option.kind || "미디어");
  const durationSec = Number(option.durationSec) || 0;

  const job = {
    id: nextJobId++,
    title: cleanTitle,
    qualityLabel,
    state: "queued",
    percent: -1,
    processedSec: 0,
    totalSec: durationSec > 0 ? Math.round(durationSec) : 0,
    etaSec: -1,
    filename: "",
    error: "",
    cancelRequested: false,
    payload: {
      url: targetUrl.href,
      kind: option.kind || mediaType(targetUrl) || "",
      referrer: option.referrer || st.page || tab.url || "",
      selected_variant: option.selectedVariant || "",
      duration_sec: durationSec,
      title: tab.title || "",
      user_agent: navigator.userAgent,
      cookies,
      captured_playlists: capturedPlaylists,
      captured_keys: capturedKeys,
    },
  };
  downloadQueue.push(job);
  syncQueueSession();
  pumpQueue();
  return { jobId: job.id, queued: Boolean(activeJob && activeJob.id !== job.id) };
}

function cancelJob(jobId) {
  const job = downloadQueue.find((j) => j.id === jobId);
  if (!job) return;
  if (job.state === "queued") {
    job.state = "canceled";
    job.error = "저장을 취소했습니다.";
    syncQueueSession();
  } else if (job.state === "running" && activeJob === job) {
    job.cancelRequested = true;
    try { activePort?.disconnect(); } catch {}
    job.state = "canceled";
    job.error = "저장을 취소했습니다.";
    activeJob = null;
    activePort = null;
    syncQueueSession();
    pumpQueue();
  }
}

function cancelAllJobs() {
  for (const j of downloadQueue) {
    if (j.state === "queued") {
      j.state = "canceled";
      j.error = "저장을 취소했습니다.";
    }
  }
  if (activeJob) {
    const cur = activeJob;
    cur.cancelRequested = true;
    try { activePort?.disconnect(); } catch {}
    cur.state = "canceled";
    cur.error = "저장을 취소했습니다.";
    activeJob = null;
    activePort = null;
  }
  syncQueueSession();
}

function clearFinishedJobs() {
  for (let i = downloadQueue.length - 1; i >= 0; i--) {
    const st = downloadQueue[i].state;
    if (st !== "queued" && st !== "running") downloadQueue.splice(i, 1);
  }
  syncQueueSession();
}

async function handlePanel(message) {
  const { command, id } = message;
  if (command === "cancelJob") {
    cancelJob(message.jobId);
    return { ok: true };
  }
  if (command === "cancelAll") {
    cancelAllJobs();
    return { ok: true };
  }
  if (command === "clearFinished") {
    clearFinishedJobs();
    return { ok: true };
  }
  if (!Number.isInteger(id)) throw new Error("영상 페이지를 연 탭에서 실행해 주세요.");
  if (command === "scan" || command === "init") {
    return scan(id);
  }
  if (command === "showPicker") {
    await scan(id);
    const st = getState(id);
    st.pickMode = true;
    syncSession(id);
    const reply = await chrome.tabs.sendMessage(id, {
      command: "showPicker",
      items: toOverlayItems(st),
      autoScroll: true,
    }, { frameId: 0 }).catch(() => ({ ok: false, count: 0 }));
    if (!reply?.ok || !reply.count) {
      st.pickMode = false;
      syncSession(id);
      return { count: 0 };
    }
    return { count: reply.count };
  }
  if (command === "hidePicker") {
    const st = getState(id);
    st.pickMode = false;
    syncSession(id);
    await chrome.tabs.sendMessage(id, { command: "hidePicker" }, { frameId: 0 }).catch(() => {});
    return { ok: true };
  }
  if (command === "setGuard") {
    const st = getState(id);
    st.guardEnabled = Boolean(message.enabled);
    syncSession(id);
    await chrome.tabs.sendMessage(id, { command: "setGuard", enabled: st.guardEnabled }).catch(() => {});
    return { enabled: st.guardEnabled };
  }
  if (command === "selectItem") {
    const st = getState(id);
    st.selectedId = message.mediaId || "";
    syncSession(id);
    return { ok: true };
  }
  if (command === "save") {
    return enqueueDownload(id, message.option);
  }
  throw new Error("지원하지 않는 요청입니다.");
}

chrome.runtime.onMessage.addListener((message, sender, reply) => {
  if (sender.url === chrome.runtime.getURL("panel.html")) {
    handlePanel(message).then((value) => reply({ ok: true, value }), (err) => reply({ ok: false, error: err.message }));
    return true;
  }

  const tabId = sender.tab?.id;
  if (!Number.isInteger(tabId)) return false;

  if (message?.command === "capture" && message.payload) {
    const st = getState(tabId, sender.tab?.url || "");
    if (!st.page && sender.tab?.url) st.page = sender.tab.url;
    const p = message.payload;
    if (p.type === "playlist") {
      const parsed = mediaUrl(p.url);
      if (parsed && p.body && p.body.length <= 4_000_000) {
        if (!st.playlists.has(parsed.href) && st.playlists.size >= MAX_PLAYLISTS) {
          st.playlists.delete(st.playlists.keys().next().value);
        }
        st.playlists.set(parsed.href, {
          body: p.body,
          content_type: p.contentType || "",
          kind: p.kind || "HLS",
          frameId: Number.isInteger(sender.frameId) ? sender.frameId : undefined,
        });
        const res = upsertPlaylistItem(st.items, {
          url: parsed.href,
          kind: p.kind || "HLS",
          referrer: p.referrer || st.page,
          isMainFrame: p.isMainFrame !== false,
          body: p.body,
          nextId: () => `m${st.nextSeq++}`,
        });
        st.items = res.items;
        for (const meta of st.videoMetas) applyVideoMetaToCatalog(st.items, meta);
        syncSession(tabId);
        if (st.pickMode) {
          chrome.tabs.sendMessage(tabId, { command: "showPicker", items: toOverlayItems(st), autoScroll: false }, { frameId: 0 }).catch(() => {});
        }
      }
    } else if (p.type === "key") {
      recordKey(st, p);
    } else if (p.type === "videoInfo") {
      const meta = {
        frameUrl: p.frameUrl || "",
        isMainFrame: p.isMainFrame !== false,
        width: Number(p.width) || 0,
        height: Number(p.height) || 0,
        duration: Number(p.duration) || 0,
        src: p.src || "",
      };
      st.videoMetas = st.videoMetas.filter((v) => !(v.frameUrl === meta.frameUrl && v.src === meta.src));
      st.videoMetas.push(meta);
      if (st.videoMetas.length > 30) st.videoMetas.shift();
      applyVideoMetaToCatalog(st.items, meta);
      syncSession(tabId);
      if (st.pickMode) {
        chrome.tabs.sendMessage(tabId, { command: "showPicker", items: toOverlayItems(st), autoScroll: false }, { frameId: 0 }).catch(() => {});
      }
    }
    reply({ ok: true });
    return false;
  }

  if (message?.command === "picked") {
    const st = getState(tabId);
    st.pickMode = false;
    if (message.id) {
      st.selectedId = message.id;
      syncSession(tabId);
    } else if (message.frameUrl) {
      const target = mediaUrl(message.frameUrl);
      syncSession(tabId);
      if (target) chrome.tabs.update(tabId, { url: target.href }).catch(() => {});
    }
    reply({ ok: true });
    return false;
  }

  return false;
});
