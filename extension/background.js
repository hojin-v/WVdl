import { mediaType, mediaUrl, mergeCandidate } from "./media.mjs";

const HOST = "com.rabbyt.browser";
const FILTER = { urls: ["http://*/*", "https://*/*"] };
const queues = new Map();
const activeJobs = new Set();
const watchedTabs = new Set();
const requestReferrers = new Map();
const redirects = new Map();
const session = chrome.storage.session;
const keyFor = id => `tab:${id}`;

const restore = session.get(null).then(data => {
  for (const [key, value] of Object.entries(data)) {
    if (key.startsWith("tab:") && value.enabled) watchedTabs.add(Number(key.slice(4)));
  }
});
chrome.sidePanel.setPanelBehavior({ openPanelOnActionClick: true }).catch(console.error);

function tabTask(id, task) {
  const key = keyFor(id);
  const next = (queues.get(id) || restore).catch(() => {}).then(async () => {
    const data = (await session.get(key))[key];
    return task(data, key);
  });
  queues.set(id, next);
  const release = () => { if (queues.get(id) === next) queues.delete(id); };
  next.then(release, release);
  return next;
}

chrome.tabs.onRemoved.addListener(id => {
  tabTask(id, async (_, key) => {
    watchedTabs.delete(id);
    await session.remove(key);
  }).catch(console.error);
});

chrome.tabs.onUpdated.addListener((id, change) => {
  if (!change.url) return;
  tabTask(id, async (data, key) => {
    if (!data?.enabled || data.page === change.url) return;
    await session.set({ [key]: { ...data, page: change.url, items: [], protected: false } });
  }).catch(console.error);
});

chrome.webRequest.onSendHeaders.addListener(details => {
  if (details.tabId < 0 || details.method !== "GET") return;
  restore.then(() => {
    if (!watchedTabs.has(details.tabId)) return;
    const headers = details.requestHeaders || [];
    const referrer = headers.find(header => header.name.toLowerCase() === "referer")?.value;
    if (!referrer) return;
    if (requestReferrers.size >= 4000) requestReferrers.delete(requestReferrers.keys().next().value);
    requestReferrers.set(details.requestId, referrer);
  }).catch(console.error);
}, FILTER, ["requestHeaders", "extraHeaders"]);

function releaseRequest(details) {
  requestReferrers.delete(details.requestId);
  redirects.delete(details.requestId);
}
chrome.webRequest.onCompleted.addListener(releaseRequest, FILTER);
chrome.webRequest.onErrorOccurred.addListener(releaseRequest, FILTER);
chrome.webRequest.onBeforeRedirect.addListener(details => {
  if (!watchedTabs.has(details.tabId)) return;
  const url = mediaUrl(details.url);
  const type = url && mediaType(url);
  if (!type || redirects.has(details.requestId)) return;
  if (redirects.size >= 1000) redirects.delete(redirects.keys().next().value);
  redirects.set(details.requestId, { url: url.href, type });
}, FILTER);

chrome.webRequest.onHeadersReceived.addListener(details => {
  const referrer = requestReferrers.get(details.requestId);
  const responseOk = [200, 206, 304].includes(details.statusCode);
  const failure = [401, 403, 404, 410, 429, 451].includes(details.statusCode) ? details.statusCode : 0;
  if (details.tabId < 0 || details.method !== "GET" || (!responseOk && !failure)) return;
  const redirect = redirects.get(details.requestId);
  const url = mediaUrl(details.url);
  const contentType = details.responseHeaders?.find(header => header.name.toLowerCase() === "content-type")?.value;
  const type = url && mediaType(url, responseOk ? contentType : "", responseOk ? details.type : "");
  const candidate = failure && redirect ? redirect : type && { url: url.href, type };
  if (!candidate) return;
  restore.then(() => {
    if (!watchedTabs.has(details.tabId)) return;
    return tabTask(details.tabId, async (data, key) => {
      if (!data?.enabled) return;
      const items = mergeCandidate(data.items, { ...candidate, observed: true, referrer, failure });
      await session.set({ [key]: { ...data, items } });
    });
  }).catch(console.error);
}, FILTER, ["responseHeaders"]);

function readPlayerSources() {
  const sources = [];
  const players = Array.from(document.querySelectorAll("video, audio")).slice(0, 50);
  for (const player of players) {
    sources.push(player.currentSrc, player.getAttribute("src"));
    for (const child of player.querySelectorAll("source[src]")) sources.push(child.getAttribute("src"));
  }
  const elements = document.querySelectorAll("[data-video-url], [data-hls], [data-mpd]");
  for (const element of Array.from(elements).slice(0, 50)) {
    sources.push(element.dataset.videoUrl, element.dataset.hls, element.dataset.mpd);
  }
  return {
    page: location.href, base: document.baseURI, sources: sources.filter(Boolean),
    protected: players.some(player => player.mediaKeys),
  };
}

async function scan(id) {
  const data = await tabTask(id, value => value);
  if (!data?.enabled) return;
  const results = await chrome.scripting.executeScript({ target: { tabId: id, allFrames: true }, func: readPlayerSources })
    .catch(() => chrome.scripting.executeScript({ target: { tabId: id }, func: readPlayerSources }));
  await tabTask(id, async (current, key) => {
    if (!current?.enabled || current.page !== data.page) return;
    let items = current.items;
    let protectedMedia = current.protected;
    for (const { result } of results) {
      if (!result) continue;
      protectedMedia ||= result.protected;
      for (const src of result.sources) {
        const url = mediaUrl(src, result.base);
        const type = url && mediaType(url);
        if (type) items = mergeCandidate(items, { url: url.href, type, observed: false, referrer: result.page, failure: 0 });
      }
    }
    await session.set({ [key]: { ...current, items, protected: protectedMedia } });
  });
}

function saveWithHost(message) {
  return new Promise((resolve, reject) => {
    const port = chrome.runtime.connectNative(HOST);
    port.onMessage.addListener(result => {
      resolve(result);
      port.disconnect();
    });
    port.onDisconnect.addListener(() => {
      const detail = chrome.runtime.lastError?.message || "";
      const unavailable = /not found|forbidden|failed to start/i.test(detail);
      reject(new Error(unavailable
        ? "저장 도우미에 연결하지 못했습니다. README의 설치 명령과 확장 프로그램 ID를 확인해 주세요."
        : "저장 도우미가 중간에 종료되었습니다."));
    });
    port.postMessage(message);
  });
}

async function download(id, url) {
  if (activeJobs.has(id)) throw new Error("이 탭에서 이미 파일을 저장하고 있습니다.");
  activeJobs.add(id);
  try {
    const data = await tabTask(id, value => value);
    const candidate = data?.items.find(item => item.url === url);
    if (!data?.enabled || !candidate) throw new Error("재생 주소를 다시 감지해 주세요.");
    if (data.protected) throw new Error("이 페이지에서 DRM 재생이 확인되었습니다.");
    const tab = await chrome.tabs.get(id);
    const stores = await chrome.cookies.getAllCookieStores();
    const storeId = stores.find(store => store.tabIds.includes(id))?.id;
    const cookies = storeId ? await chrome.cookies.getAll({ url: candidate.url, storeId }) : [];
    const result = await saveWithHost({
      url: candidate.url,
      referrer: candidate.referrer || data.page,
      title: tab.title || "",
      user_agent: navigator.userAgent,
      cookies,
    });
    if (!result.ok) throw new Error(result.error);
    return result.filename;
  } finally {
    activeJobs.delete(id);
  }
}

async function handle({ command, id, url }) {
  if (!Number.isInteger(id)) throw new Error("영상 페이지를 연 탭에서 실행해 주세요.");
  if (command === "start") {
    const tab = await chrome.tabs.get(id);
    if (!mediaUrl(tab.url)) throw new Error("HTTP 또는 HTTPS 영상 페이지를 열어 주세요.");
    await tabTask(id, async (_, key) => {
      await session.set({ [key]: { enabled: true, page: tab.url, items: [], protected: false } });
      watchedTabs.add(id);
    });
  }
  if (command === "stop") return tabTask(id, async (_, key) => {
    watchedTabs.delete(id);
    await session.remove(key);
  });
  if (command === "save") return download(id, url);
  if (command === "start" || command === "scan") return scan(id);
  throw new Error("지원하지 않는 요청입니다.");
}

chrome.runtime.onMessage.addListener((message, sender, reply) => {
  if (sender.url !== chrome.runtime.getURL("panel.html")) return;
  handle(message).then(value => reply({ ok: true, value }), error => reply({ ok: false, error: error.message }));
  return true;
});
