const tabLabel = document.querySelector("#tab");
const start = document.querySelector("#start");
const scan = document.querySelector("#scan");
const stop = document.querySelector("#stop");
const message = document.querySelector("#message");
const list = document.querySelector("#results");
const ORIGINS = ["http://*/*", "https://*/*"];

let tab;
let data;
let status = "";
let saving = false;
let revision = 0;

function render() {
  tabLabel.textContent = tab?.title || "";
  start.hidden = Boolean(data?.enabled);
  start.disabled = !tab || !/^https?:\/\//.test(tab.url || "");
  scan.hidden = stop.hidden = !data?.enabled;
  message.textContent = status || (data?.protected ? "이 페이지에서 DRM 재생이 확인되었습니다."
    : data?.enabled ? data.items.length ? "저장할 미디어를 선택하세요."
      : "페이지에서 영상을 재생한 뒤 주소가 나타나는지 확인하세요."
      : "현재 탭에서 감지를 시작하세요.");
  list.replaceChildren();
  for (const item of data?.items || []) {
    const row = document.createElement("li");
    const info = document.createElement("div");
    info.textContent = item.type;
    const host = document.createElement("span");
    const url = new URL(item.url);
    const filename = url.pathname.split("/").pop();
    const sourceStatus = item.failure ? `HTTP ${item.failure}` : item.observed ? "응답 확인" : "플레이어에 선언됨";
    host.textContent = `${url.hostname}${filename ? " · " + filename.slice(0, 70) : ""} · ${sourceStatus}`;
    info.append(host);
    const save = document.createElement("button");
    save.type = "button";
    save.textContent = "저장";
    save.disabled = saving || data.protected;
    save.addEventListener("click", () => run("save", item.url));
    row.append(info, save);
    list.append(row);
  }
}

async function refresh() {
  const request = ++revision;
  const [active] = await chrome.tabs.query({ active: true, currentWindow: true });
  const key = `tab:${active?.id}`;
  const items = await chrome.storage.session.get(key);
  if (request !== revision) return;
  if (tab?.id !== active?.id) status = "";
  tab = active;
  data = items[key];
  render();
}

async function run(command, url) {
  const id = tab?.id;
  if (command === "save") {
    saving = true;
    status = "파일을 저장하고 있습니다…";
    render();
  } else {
    status = "";
  }
  try {
    const reply = await chrome.runtime.sendMessage({ command, id, url });
    if (!reply?.ok) throw new Error(reply?.error || "요청을 완료하지 못했습니다.");
    if (command === "save" && tab?.id === id) status = `저장 완료 · ${reply.value}`;
  } catch (error) {
    if (tab?.id === id) status = error.message;
  } finally {
    if (command === "save") saving = false;
    await refresh();
  }
}

start.addEventListener("click", async () => {
  if (await chrome.permissions.request({ origins: ORIGINS })) await run("start");
  else {
    status = "재생 응답을 감지하려면 웹사이트 접근 권한이 필요합니다.";
    render();
  }
});
scan.addEventListener("click", () => run("scan"));
stop.addEventListener("click", () => run("stop"));
chrome.storage.onChanged.addListener((_, area) => { if (area === "session") refresh(); });
chrome.tabs.onActivated.addListener(refresh);
chrome.tabs.onUpdated.addListener((id, change) => {
  if (id === tab?.id && (change.url || change.title)) refresh();
});
refresh();
