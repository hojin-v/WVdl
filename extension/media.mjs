const FILE_TYPES = {
  mp4: "MP4", m4v: "MP4", m4a: "M4A", webm: "WebM", mov: "MOV",
  ogv: "Ogg", ogg: "Ogg", mkv: "Matroska", mp3: "MP3", aac: "AAC", flac: "FLAC", wav: "WAV",
};

const AD_CHUNK_RE = /(?:(?:^|\/)_?[0-9]+_[A-Za-z0-9_-]+_[0-9]{10}\.mp4|-noaudio\/|\/fh_heatmap_preview|300x250|300x100)/i;

export function mediaUrl(raw, base) {
  try {
    const url = new URL(raw, base);
    if (!["http:", "https:"].includes(url.protocol) || url.username || url.password) return null;
    url.hash = "";
    return url;
  } catch {
    return null;
  }
}

export function mediaType(url, contentType = "", resourceType = "") {
  const mime = contentType.split(";")[0].trim().toLowerCase();
  const extension = url.pathname.split(".").pop().toLowerCase();
  if (mime === "text/html" || mime === "application/xhtml+xml" || mime.startsWith("image/")) return null;
  if (extension === "m3u8" || extension === "m3u" || /mpegurl$/.test(mime)) return "HLS";
  if (extension === "mpd" || mime === "application/dash+xml") return "DASH";
  if (["ts", "m4s", "cmfv", "cmfa", "gif", "png", "jpg", "jpeg", "webp", "svg", "ico"].includes(extension) || mime === "video/mp2t") return null;
  if (["xmlhttprequest", "other"].includes(resourceType) && ["mp4", "m4a"].includes(extension)
      && /(?:^|[/_-])(?:init|segment|chunk|frag)(?:[/_.-]|\d|$)/i.test(url.pathname)) return null;
  if (Object.hasOwn(FILE_TYPES, extension)) return FILE_TYPES[extension];
  if (/^(video|audio)\//.test(mime)) return mime.split("/")[1].toUpperCase();
  if (resourceType === "media" && ["", "application/octet-stream"].includes(mime)) return "미디어";
  return null;
}

export function mergeCandidate(items, candidate, limit = 60) {
  const previous = items.find(item => item.url === candidate.url);
  if (previous?.observed && !candidate.observed) return items;
  const updated = { ...previous, ...candidate, referrer: candidate.referrer || previous?.referrer || "" };
  return [updated, ...items.filter(item => item.url !== candidate.url)].slice(0, limit);
}

export function normalizeIv(raw) {
  if (!raw) return "";
  let cleaned = String(raw).trim().toLowerCase();
  if (cleaned.startsWith("0x")) cleaned = cleaned.slice(2);
  if (!cleaned || cleaned.length > 32 || !/^[0-9a-f]+$/.test(cleaned)) return "";
  return cleaned.padStart(32, "0");
}

export function originAndPath(rawUrl) {
  const u = mediaUrl(rawUrl);
  if (!u) return "";
  return `${u.origin.toLowerCase()}${u.pathname || "/"}`;
}

export function isLikelyAdItem(item) {
  if (!item?.url) return false;
  if (AD_CHUNK_RE.test(item.url)) return true;
  const isStream = item.type === "HLS" || item.type === "DASH";
  if (!isStream && item.durationSec > 0 && item.durationSec < 15) return true;
  return false;
}

export function parseMasterVariants(masterHref, body, referrer = "") {
  if (!body || !body.includes("#EXT-X-STREAM-INF:")) return [];
  const lines = body.split(/\r?\n/);
  const hasSeparateAudio = lines.some(l => l.startsWith("#EXT-X-MEDIA:") && /TYPE=AUDIO/i.test(l));
  const seen = new Set();
  const result = [];
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (!line.startsWith("#EXT-X-STREAM-INF:")) continue;
    let next = i + 1;
    while (next < lines.length && !lines[next].trim()) next++;
    if (next >= lines.length || lines[next].trim().startsWith("#")) continue;
    const variantUrl = mediaUrl(lines[next].trim(), masterHref);
    i = next;
    if (!variantUrl || seen.has(variantUrl.href)) continue;
    seen.add(variantUrl.href);

    const res = line.match(/\bRESOLUTION=(\d+)x(\d+)/i);
    const width = res ? Number(res[1]) : 0;
    const height = res ? Number(res[2]) : 0;
    const avgBw = line.match(/\bAVERAGE-BANDWIDTH=(\d+)/i);
    const bw = line.match(/\bBANDWIDTH=(\d+)/i);
    const bandwidth = avgBw ? Number(avgBw[1]) : (bw ? Number(bw[1]) : 0);
    const fpsMatch = line.match(/\bFRAME-RATE=([0-9.]+)/i);
    const fps = fpsMatch ? Number(fpsMatch[1]) : 0;

    result.push({
      url: hasSeparateAudio ? masterHref : variantUrl.href,
      kind: "HLS",
      referrer,
      selectedVariant: hasSeparateAudio ? variantUrl.href : "",
      variantUri: variantUrl.href,
      width,
      height,
      bandwidth,
      fps,
      durationSec: 0,
    });
  }
  result.sort((a, b) => (b.height - a.height) || (b.bandwidth - a.bandwidth));
  return result;
}

export function parseMasterMediaUris(masterHref, body) {
  if (!masterHref || !body || !body.includes("#EXT-X-MEDIA:")) return [];
  const out = new Set();
  for (const rawLine of body.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line.startsWith("#EXT-X-MEDIA:")) continue;
    const m = line.match(/\bURI="([^"]+)"/);
    if (!m) continue;
    const resolved = mediaUrl(m[1].trim(), masterHref);
    if (resolved) out.add(resolved.href);
  }
  return [...out];
}

export function parseMediaDuration(body) {
  if (!body) return 0;
  let total = 0;
  for (const line of body.split(/\r?\n/)) {
    const m = line.trim().match(/^#EXTINF:([0-9.]+)/i);
    if (m) total += Number(m[1]) || 0;
  }
  return total;
}

export function parseHlsKeySchedule(playlistHref, body) {
  if (!playlistHref || !body || !body.includes("#EXT-X-KEY:")) return [];
  const entries = [];
  const seen = new Map();
  let elapsed = 0;
  let pendingUri = "";
  let pendingIv = "";
  for (const rawLine of body.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (line.startsWith("#EXT-X-KEY:")) {
      if (/METHOD=NONE/i.test(line)) {
        pendingUri = "";
        pendingIv = "";
        continue;
      }
      const m = line.match(/\bURI="([^"]+)"/);
      if (m) {
        const resolved = mediaUrl(m[1].trim(), playlistHref);
        if (resolved) {
          pendingUri = resolved.href;
          const ivm = line.match(/\bIV=([^,\s]+)/i);
          pendingIv = ivm ? normalizeIv(ivm[1]) : "";
        }
      }
    } else if (line.startsWith("#EXTINF:")) {
      const dm = line.match(/^#EXTINF:([0-9.]+)/i);
      const dur = dm ? (Number(dm[1]) || 0) : 0;
      if (pendingUri) {
        if (!seen.has(pendingUri)) {
          const item = { uri: pendingUri, seekSec: elapsed + Math.min(0.5, dur * 0.25), startSec: elapsed, spanSec: 0, iv: pendingIv };
          seen.set(pendingUri, item);
          entries.push(item);
        }
        pendingUri = "";
        pendingIv = "";
      }
      elapsed += dur;
    }
  }
  for (let i = 0; i < entries.length; i++) {
    const nextStart = i + 1 < entries.length ? entries[i + 1].startSec : elapsed;
    entries[i].spanSec = Math.max(0, nextStart - entries[i].startSec);
  }
  return entries.map(({ uri, seekSec, spanSec, iv }) => ({ uri, seekSec, spanSec, iv }));
}

export function formatDuration(seconds) {
  const total = Math.max(0, Math.round(seconds || 0));
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  if (h > 0) return `${h}:${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
  return `${m}:${String(s).padStart(2, "0")}`;
}

export function formatBitrate(bps) {
  if (bps >= 1_000_000) return `${(bps / 1_000_000).toFixed(1)} Mbps`;
  return `${Math.round(bps / 1000)} Kbps`;
}

export function formatBytes(bytes) {
  if (bytes >= 1024 * 1024 * 1024) return `${(bytes / (1024 ** 3)).toFixed(1)} GB`;
  return `${Math.round(bytes / (1024 * 1024))} MB`;
}

export function shortPath(rawUrl) {
  const u = mediaUrl(rawUrl);
  if (!u) return "";
  const parts = u.pathname.split("/").filter(Boolean);
  if (!parts.length) return "";
  const tail = parts.length >= 2 ? `${parts[parts.length - 2]}/${parts[parts.length - 1]}` : parts[parts.length - 1];
  return tail.length > 36 ? tail.slice(-36) : tail;
}

export function bestHeight(item) {
  let maxH = item.videoHeight || 0;
  for (const q of item.qualities || []) {
    if (q.height > maxH) maxH = q.height;
  }
  return maxH;
}

export function overlayBadge(item) {
  const parts = [];
  if (item.durationSec > 0) parts.push(formatDuration(item.durationSec));
  const maxH = bestHeight(item);
  const qLen = (item.qualities || []).length;
  if (qLen >= 2) {
    parts.push(`${maxH > 0 ? "최대 " + maxH + "p" : "다중 화질"} (${qLen}개)`);
  } else if (maxH > 0) {
    parts.push(`${maxH}p`);
  } else {
    parts.push(item.type || "미디어");
  }
  return "추출 · " + parts.join(" · ");
}

export function effectiveQualities(item) {
  if (item.qualities && item.qualities.length) {
    return item.qualities.map(q => ({
      ...q,
      durationSec: q.durationSec > 0 ? q.durationSec : (item.durationSec || 0),
    }));
  }
  return [{
    url: item.url,
    kind: item.type,
    referrer: item.referrer || "",
    selectedVariant: "",
    width: item.videoWidth || 0,
    height: item.videoHeight || 0,
    bandwidth: 0,
    fps: 0,
    durationSec: item.durationSec || 0,
  }];
}

export function sortCatalog(items) {
  return [...items].sort((a, b) => {
    const ad = Number(isLikelyAdItem(a)) - Number(isLikelyAdItem(b));
    if (ad) return ad;
    const aStream = a.type === "HLS" || a.type === "DASH";
    const bStream = b.type === "HLS" || b.type === "DASH";
    if (aStream !== bStream) return Number(bStream) - Number(aStream);
    const aMulti = (a.qualities?.length || 0) >= 2;
    const bMulti = (b.qualities?.length || 0) >= 2;
    if (aMulti !== bMulti) return Number(bMulti) - Number(aMulti);
    if ((b.durationSec || 0) !== (a.durationSec || 0)) return (b.durationSec || 0) - (a.durationSec || 0);
    return Number(Boolean(b.observed)) - Number(Boolean(a.observed));
  });
}

export function upsertPlaylistItem(items, { url, kind, referrer = "", isMainFrame = true, body = "", nextId }) {
  const variants = kind === "HLS" ? parseMasterVariants(url, body, referrer) : [];
  const duration = (kind === "HLS" && variants.length === 0) ? parseMediaDuration(body) : 0;

  if (variants.length === 0) {
    const owner = items.find(it => (it.memberUrls || []).includes(url) && (it.qualities?.length || 0) > 0);
    if (owner) {
      if (duration > 0 && !(owner.durationSec > 0)) {
        owner.durationSec = duration;
        owner.qualities = owner.qualities.map(q => ({ ...q, durationSec: duration }));
      }
      if (referrer && !owner.referrer) owner.referrer = referrer;
      owner.observed = true;
      return { items, item: owner };
    }
  }

  let absorbedDuration = duration;
  let absorbedW = 0;
  let absorbedH = 0;
  let filtered = items;
  const mediaUris = (kind === "HLS" && variants.length > 0) ? parseMasterMediaUris(url, body) : [];
  if (variants.length > 0) {
    const childSet = new Set([
      ...variants.flatMap(v => [v.url, v.variantUri, v.selectedVariant].filter(Boolean)),
      ...mediaUris,
    ]);
    filtered = items.filter(existing => {
      if (existing.url !== url && childSet.has(existing.url)) {
        if ((existing.durationSec || 0) > absorbedDuration) absorbedDuration = existing.durationSec;
        if ((existing.videoHeight || 0) > absorbedH) {
          absorbedW = existing.videoWidth || 0;
          absorbedH = existing.videoHeight || 0;
        }
        return false;
      }
      return true;
    });
  }

  let target = filtered.find(it => it.url === url);
  if (!target) {
    target = {
      id: nextId(),
      url,
      type: kind,
      referrer,
      isMainFrame,
      observed: true,
      failure: 0,
      durationSec: absorbedDuration,
      videoWidth: absorbedW,
      videoHeight: absorbedH,
      qualities: [],
      memberUrls: [url],
    };
    filtered = [target, ...filtered];
  } else {
    target.observed = true;
    target.type = kind;
    target.isMainFrame = isMainFrame;
    if (referrer) target.referrer = referrer;
    if (absorbedDuration > 0) target.durationSec = absorbedDuration;
    if (absorbedH > (target.videoHeight || 0)) {
      target.videoWidth = absorbedW;
      target.videoHeight = absorbedH;
    }
  }

  if (variants.length > 0) {
    target.qualities = variants.map(v => ({ ...v, durationSec: target.durationSec || 0 }));
    const members = new Set(target.memberUrls || [url]);
    for (const v of variants) {
      if (v.url) members.add(v.url);
      if (v.variantUri) members.add(v.variantUri);
      if (v.selectedVariant) members.add(v.selectedVariant);
    }
    for (const mu of mediaUris) members.add(mu);
    target.memberUrls = [...members];
  }

  return { items: filtered.slice(0, 60), item: target };
}

export function applyVideoMetaToCatalog(items, meta) {
  for (const item of items) {
    const sameSrc = meta.src && meta.src === item.url;
    const sameFrame = meta.frameUrl && meta.frameUrl === item.referrer;
    const isStream = item.type === "HLS" || item.type === "DASH";
    if (!sameSrc && !(sameFrame && isStream)) continue;
    if (!sameSrc && item.durationSec > 0 && meta.duration > 0 && Math.abs(item.durationSec - meta.duration) > 15) continue;
    if (meta.height > (item.videoHeight || 0) && meta.width > 0) {
      item.videoWidth = meta.width;
      item.videoHeight = meta.height;
    }
    if (meta.duration > 0 && !(item.durationSec > 0)) {
      item.durationSec = meta.duration;
      if (item.qualities?.length) {
        item.qualities = item.qualities.map(q => ({ ...q, durationSec: meta.duration }));
      }
    }
  }
}
