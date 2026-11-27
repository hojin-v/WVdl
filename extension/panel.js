import { formatBitrate, formatBytes, formatDuration, shortPath } from "./media.mjs";

const tabLabel = document.querySelector("#tab");
const pickBtn = document.querySelector("#pick");
const scanBtn = document.querySelector("#scan");
const guardToggle = document.querySelector("#guard");
const message = document.querySelector("#message");
const results = document.querySelector("#results");

let tab = null;
let data = null;
let status = "";
let saving = false;
let expandedId = "";
let revision = 0;

function qualityTitle(q, isBest, single) {
  const res = q.height > 0 ? `${q.height}p${q.width > 0 ? ` (${q.width}×${q.height})` : ""}` : q.kind;
  if (isBest) return `${single ? "★ 최고 사양 (원본)" : "★ 최고 화질"} · ${res}`;
  return res;
}

function qualityDetails(q, single) {
  const parts = [];
  if (q.fps >= 45) parts.push(`${Math.round(q.fps)}fps`);
  if (q.bandwidth > 0) parts.push(formatBitrate(q.bandwidth));
  if (q.durationSec > 0 && q.bandwidth > 0) {
    const est = (q.bandwidth / 8) * q.durationSec;
    if (est >= 1024 * 1024) parts.push(`약 ${formatBytes(est)}`);
  } else if (single && q.durationSec > 0) {
    parts.push(formatDuration(q.durationSec));
  }
  return parts.join(" · ");
}

function render() {
  const isHttp = Boolean(tab && /^https?:\/\//.test(tab.url || ""));
  tabLabel.textContent = tab?.title || "";
  guardToggle.checked = Boolean(data?.guardEnabled);
  guardToggle.disabled = !isHttp;
  scanBtn.disabled = !isHttp || saving;

  const items = data?.items || [];
  const primaryCount = items.filter((it) => !it.likelyAd).length;
  const displayCount = primaryCount > 0 ? primaryCount : items.length;

  pickBtn.disabled = !isHttp || saving;
  pickBtn.classList.remove("ready", "active");
  if (data?.pickMode) {
    pickBtn.textContent = "선택 종료";
    pickBtn.classList.add("active");
  } else if (displayCount > 0) {
    pickBtn.textContent = `화면에서 선택 · ${displayCount}개`;
    pickBtn.classList.add("ready");
  } else {
    pickBtn.textContent = "화면에서 선택";
  }

  if (data?.selectedId) expandedId = data.selectedId;
  if (!expandedId && items.length === 1) expandedId = items[0].id;

  message.textContent = status || (data?.protected
    ? "이 페이지에서 복사 방지 재생이 감지되었습니다."
    : data?.pickMode
      ? "웹페이지에서 하이라이트된 영상을 클릭해 화질을 선택하세요."
      : items.length
        ? "화면에서 선택하거나 아래 카드에서 원하는 화질을 골라 저장하세요."
        : "페이지에서 영상을 재생하면 자동으로 감지됩니다.");

  results.replaceChildren();
  for (const item of items) {
    const card = document.createElement("article");
    const isExpanded = expandedId === item.id;
    card.className = `card${isExpanded ? " selected" : ""}${item.likelyAd ? " ad" : ""}`;

    const head = document.createElement("div");
    head.className = "card-head";
    head.addEventListener("click", () => {
      expandedId = expandedId === item.id ? "" : item.id;
      send("selectItem", { mediaId: expandedId }).catch(() => {});
      render();
    });

    const left = document.createElement("div");
    const title = document.createElement("div");
    title.className = "card-title";
    const host = (() => { try { return new URL(item.url).hostname; } catch { return ""; } })();
    title.textContent = `${item.likelyAd ? "" : "★ "}${item.type} · ${host}`;

    const meta = document.createElement("div");
    meta.className = "card-meta";
    const metaParts = [];
    if (item.durationSec > 0) metaParts.push(formatDuration(item.durationSec));
    if (item.qualities.length >= 2) {
      metaParts.push(`${item.bestHeight > 0 ? "최대 " + item.bestHeight + "p" : "다중 화질"} (${item.qualities.length}개)`);
    } else if (item.bestHeight > 0) {
      metaParts.push(`${item.bestHeight}p`);
    }
    const tail = shortPath(item.url);
    if (tail) metaParts.push(tail);
    meta.textContent = metaParts.join(" · ");
    left.append(title, meta);

    const pill = document.createElement("span");
    pill.className = "pill";
    pill.textContent = item.qualities.length >= 2 ? `${item.qualities.length}개 화질` : (item.bestHeight > 0 ? `${item.bestHeight}p` : item.type);

    head.append(left, pill);
    card.append(head);

    if (isExpanded) {
      const qBox = document.createElement("div");
      qBox.className = "qualities";
      const single = item.qualities.length === 1;
      item.qualities.forEach((q, idx) => {
        const row = document.createElement("div");
        row.className = "q-row";
        const info = document.createElement("div");
        info.className = "q-info";
        const qt = document.createElement("div");
        qt.className = `q-title${idx === 0 ? " best" : ""}`;
        qt.textContent = qualityTitle(q, idx === 0, single);
        const qs = document.createElement("div");
        qs.className = "q-sub";
        qs.textContent = qualityDetails(q, single) || (q.kind || "원본");
        info.append(qt, qs);

        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "q-save";
        btn.textContent = "저장";
        btn.disabled = saving || Boolean(data?.protected);
        btn.addEventListener("click", () => saveOption(q));

        row.append(info, btn);
        qBox.append(row);
      });
      card.append(qBox);
    }

    results.append(card);
  }
}

async function send(command, extra = {}) {
  const id = tab?.id;
  if (!Number.isInteger(id)) throw new Error("활성 탭을 찾을 수 없습니다.");
  const reply = await chrome.runtime.sendMessage({ command, id, ...extra });
  if (!reply?.ok) throw new Error(reply?.error || "요청을 완료하지 못했습니다.");
  return reply.value;
}

async function saveOption(option) {
  saving = true;
  const label = option.height > 0 ? `${option.height}p` : (option.kind || "미디어");
  status = `[${label}] 저장 중입니다…`;
  render();
  try {
    const filename = await send("save", { option });
    status = `[${label}] 저장 완료 · ${filename}`;
  } catch (err) {
    status = err.message;
  } finally {
    saving = false;
    await refresh();
  }
}

async function refresh() {
  const req = ++revision;
  const [active] = await chrome.tabs.query({ active: true, currentWindow: true });
  const key = `tab:${active?.id}`;
  const stored = await chrome.storage.session.get(key);
  if (req !== revision) return;
  if (tab?.id !== active?.id) {
    status = "";
    expandedId = "";
  }
  tab = active || null;
  data = stored[key] || null;
  render();
}

pickBtn.addEventListener("click", async () => {
  status = "";
  try {
    if (data?.pickMode) {
      await send("hidePicker");
    } else {
      const res = await send("showPicker");
      if (!res?.count) {
        status = "화면에서 하이라이트할 영상을 찾지 못했습니다. 영상을 재생한 뒤 다시 눌러 주세요.";
      }
    }
  } catch (err) {
    status = err.message;
  }
  await refresh();
});

scanBtn.addEventListener("click", async () => {
  status = "";
  try {
    await send("scan");
  } catch (err) {
    status = err.message;
  }
  await refresh();
});

guardToggle.addEventListener("change", async () => {
  try {
    await send("setGuard", { enabled: guardToggle.checked });
    status = guardToggle.checked ? "이 탭의 새 창 광고 팝업을 차단합니다." : "팝업 차단을 해제했습니다.";
  } catch (err) {
    status = err.message;
  }
  await refresh();
});

chrome.storage.onChanged.addListener((_, area) => {
  if (area === "session") refresh();
});
chrome.tabs.onActivated.addListener(() => {
  refresh().then(() => { if (tab?.id && /^https?:\/\//.test(tab.url || "")) send("scan").catch(() => {}); });
});
chrome.tabs.onUpdated.addListener((id, change) => {
  if (id === tab?.id && (change.url || change.title)) refresh();
});

refresh().then(() => {
  if (tab?.id && /^https?:\/\//.test(tab.url || "")) send("scan").catch(() => {});
});
