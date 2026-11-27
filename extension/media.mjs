const FILE_TYPES = {
  mp4: "MP4", m4v: "MP4", m4a: "M4A", webm: "WebM", mov: "MOV",
  ogv: "Ogg", ogg: "Ogg", mkv: "Matroska", mp3: "MP3", aac: "AAC", flac: "FLAC", wav: "WAV",
};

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
  if (["ts", "m4s", "cmfv", "cmfa"].includes(extension) || mime === "video/mp2t") return null;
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
