package com.rabbyt.browser;

import android.net.Uri;
import android.util.Base64;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class MediaCapture {
    static final String BRIDGE_NAME = "rabbytBridge";
    private static final String TAG = "RabbYTBrowser";
    private static final int MAX_PLAYLISTS = 40;
    private static final int MAX_KEYS = 80;

    static final String DOCUMENT_START_SCRIPT = """
            (() => {
                if (window.__rbCap) return;
                window.__rbCap = 1;
                try {
                    window.open = function() { return null; };
                } catch (_) {}
                const post = (payload) => {
                    try {
                        if (window.rabbytBridge && typeof window.rabbytBridge.postMessage === 'function') {
                            window.rabbytBridge.postMessage(JSON.stringify(payload));
                        }
                    } catch (_) {}
                };
                const resolveUrl = (raw) => {
                    if (!raw) return '';
                    try { return new URL(String(raw), location.href).href; } catch (_) { return ''; }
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
                    if (!bytes) return '';
                    let s = '';
                    for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
                    return btoa(s);
                };
                const toHex = (input) => {
                    const bytes = toBytes(input);
                    if (!bytes) return '';
                    let s = '';
                    for (let i = 0; i < bytes.length; i++) s += bytes[i].toString(16).padStart(2, '0');
                    return s;
                };
                const seenKeys = new Set();
                const reportKey = (url, keyData, ivData, source) => {
                    const bytes = toBytes(keyData);
                    if (!bytes || bytes.length !== 16) return;
                    const key = toB64(bytes);
                    const iv = ivData ? toHex(ivData) : '';
                    const sig = source + '|' + (url || '') + '|' + iv + '|' + key;
                    if (seenKeys.has(sig)) return;
                    if (seenKeys.size > 120) seenKeys.clear();
                    seenKeys.add(sig);
                    post({ type: 'key', url: url || '', key, iv, source });
                };
                const isMainFrame = (() => {
                    try { return window === window.top; } catch (_) { return false; }
                })();
                const reportPlaylist = (url, contentType, text) => {
                    if (!url || !/^https?:/i.test(url) || typeof text !== 'string' || !text.length || text.length > 4000000) return;
                    const head = text.trimStart();
                    if (head.startsWith('#EXTM3U')) {
                        post({
                            type: 'playlist',
                            url,
                            referrer: location.href,
                            isMainFrame,
                            kind: 'HLS',
                            contentType: contentType || 'application/vnd.apple.mpegurl',
                            body: text,
                        });
                    } else if (head.includes('<MPD') && (/dash\\+xml/i.test(contentType || '') || /\\.mpd(?:[?#]|$)/i.test(url))) {
                        post({
                            type: 'playlist',
                            url,
                            referrer: location.href,
                            isMainFrame,
                            kind: 'DASH',
                            contentType: contentType || 'application/dash+xml',
                            body: text,
                        });
                    }
                };
                const seenVideoMeta = new Set();
                const reportVideoElement = (v) => {
                    try {
                        if (!v || v.tagName !== 'VIDEO') return;
                        const w = v.videoWidth || 0;
                        const h = v.videoHeight || 0;
                        const d = (typeof v.duration === 'number' && isFinite(v.duration) && v.duration > 0) ? v.duration : 0;
                        if (w <= 0 && h <= 0 && d <= 0) return;
                        const src = v.currentSrc || v.getAttribute('src') || '';
                        const sig = w + 'x' + h + '|' + Math.round(d) + '|' + src;
                        if (seenVideoMeta.has(sig)) return;
                        if (seenVideoMeta.size > 60) seenVideoMeta.clear();
                        seenVideoMeta.add(sig);
                        post({ type: 'videoInfo', frameUrl: location.href, isMainFrame, width: w, height: h, duration: d, src });
                    } catch (_) {}
                };
                try {
                    const onMediaEvent = (e) => { if (e && e.target && e.target.tagName === 'VIDEO') reportVideoElement(e.target); };
                    document.addEventListener('loadedmetadata', onMediaEvent, true);
                    document.addEventListener('durationchange', onMediaEvent, true);
                    document.addEventListener('resize', onMediaEvent, true);
                } catch (_) {}

                try {
                    const XP = XMLHttpRequest.prototype;
                    const origOpen = XP.open;
                    const origSend = XP.send;
                    XP.open = function(method, url) {
                        try {
                            const resolved = resolveUrl(url);
                            if (/^https?:/i.test(resolved)) {
                                this.__rbUrl = resolved;
                            } else if (!this.__rbUrl) {
                                this.__rbUrl = resolved;
                            }
                        } catch (_) {}
                        return origOpen.apply(this, arguments);
                    };
                    XP.send = function() {
                        if (!this.__rbHooked) {
                            this.__rbHooked = 1;
                            this.addEventListener('load', () => {
                                try {
                                    if (this.status < 200 || this.status >= 300) return;
                                    const url = (this.responseURL && /^https?:/i.test(this.responseURL))
                                            ? this.responseURL : (this.__rbUrl || '');
                                    if (!url || !/^https?:/i.test(url)) return;
                                    const ct = this.getResponseHeader('content-type') || '';
                                    if (this.responseType === '' || this.responseType === 'text') {
                                        reportPlaylist(url, ct, this.responseText);
                                    } else if (this.responseType === 'arraybuffer' && this.response instanceof ArrayBuffer) {
                                        if (this.response.byteLength === 16 && !/^image\\//i.test(ct)) {
                                            reportKey(url, this.response, null, 'xhr');
                                        } else if (this.response.byteLength > 6 && this.response.byteLength <= 4000000
                                                && (/mpegurl|dash\\+xml/i.test(ct) || /\\.(m3u8|m3u|mpd)(?:[?#]|$)/i.test(url))) {
                                            reportPlaylist(url, ct, new TextDecoder().decode(this.response));
                                        }
                                    }
                                } catch (_) {}
                            });
                        }
                        return origSend.apply(this, arguments);
                    };
                } catch (_) {}

                try {
                    if (typeof window.fetch === 'function') {
                        const origFetch = window.fetch;
                        window.fetch = function(input, init) {
                            let reqUrl = '';
                            try {
                                reqUrl = resolveUrl(typeof input === 'string' ? input : (input && input.url) || '');
                            } catch (_) {}
                            const promise = origFetch.apply(this, arguments);
                            if (promise && typeof promise.then === 'function') {
                                promise.then((res) => {
                                    try {
                                        if (!res || !res.ok) return;
                                        const url = (res.url && /^https?:/i.test(res.url)) ? res.url : reqUrl;
                                        if (!url || !/^https?:/i.test(url)) return;
                                        const ct = (res.headers && res.headers.get('content-type')) || '';
                                        const maybePlaylist = /mpegurl|dash\\+xml/i.test(ct) || /\\.(m3u8|m3u|mpd)(?:[?#]|$)/i.test(url);
                                        const maybeKey = (/octet-stream/i.test(ct) || /(?:^|[/_-])(?:key|__k)(?:[/_.-]|\\d|$)/i.test(url))
                                                && !/\\.(ts|m4s|mp4|jpg|jpeg|gif|png|webp)(?:[?#]|$)/i.test(url);
                                        if (maybePlaylist) {
                                            res.clone().text().then((t) => reportPlaylist(url, ct, t)).catch(() => {});
                                        } else if (maybeKey) {
                                            res.clone().arrayBuffer().then((b) => {
                                                if (b && b.byteLength === 16) reportKey(url, b, null, 'fetch');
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
                    if (typeof Worker === 'function' && Worker.prototype && typeof Worker.prototype.postMessage === 'function') {
                        const origPost = Worker.prototype.postMessage;
                        Worker.prototype.postMessage = function(msg) {
                            try {
                                const dd = msg && (msg.decryptdata || (msg.data && msg.data.decryptdata));
                                if (dd && dd.key) {
                                    reportKey(dd.uri ? resolveUrl(dd.uri) : '', dd.key, dd.iv || null, 'worker');
                                }
                            } catch (_) {}
                            return origPost.apply(this, arguments);
                        };
                    }
                } catch (_) {}

                try {
                    if (window.SubtleCrypto && SubtleCrypto.prototype && typeof SubtleCrypto.prototype.importKey === 'function') {
                        const origImport = SubtleCrypto.prototype.importKey;
                        SubtleCrypto.prototype.importKey = function(format, keyData, algorithm) {
                            try {
                                const alg = typeof algorithm === 'string' ? algorithm : (algorithm && algorithm.name) || '';
                                if (format === 'raw' && /^aes-cbc$/i.test(alg)) {
                                    reportKey('', keyData, null, 'subtle');
                                }
                            } catch (_) {}
                            return origImport.apply(this, arguments);
                        };
                    }
                } catch (_) {}
            })();
            """;

    static final class Playlist {
        private final String body;
        private final String contentType;
        private final String kind;

        Playlist(String body, String contentType, String kind) {
            this.body = body;
            this.contentType = contentType;
            this.kind = kind;
        }

        String body() { return body; }
        String contentType() { return contentType; }
        String kind() { return kind; }
    }

    interface Listener {
        void onPlaylistCaptured(String url, String kind, String contentType, String referrer, boolean isMainFrame, String body);
        void onVideoInfo(String frameUrl, boolean isMainFrame, int width, int height, double durationSec, String src);
        void onOverlayPick(String mediaId, String frameUrl);
    }

    static final class Snapshot {
        private final Map<String, Playlist> playlists;
        private final Map<String, byte[]> keysByUri;
        private final Map<String, byte[]> keysByIv;
        private final Map<String, byte[]> keysByPath;
        private final byte[] fallbackKey;

        Snapshot(Map<String, Playlist> playlists, Map<String, byte[]> keysByUri,
                 Map<String, byte[]> keysByIv, Map<String, byte[]> keysByPath, byte[] fallbackKey) {
            this.playlists = playlists;
            this.keysByUri = keysByUri;
            this.keysByIv = keysByIv;
            this.keysByPath = keysByPath;
            this.fallbackKey = fallbackKey;
        }

        Playlist findPlaylist(Uri uri) {
            return uri == null ? null : playlists.get(uri.toString());
        }

        byte[] findKey(Uri keyUri, String ivHex) {
            if (keyUri != null) {
                byte[] exact = keysByUri.get(keyUri.toString());
                if (exact != null) { return exact; }
            }
            String normalizedIv = normalizeIv(ivHex);
            if (!normalizedIv.isEmpty()) {
                byte[] byIv = keysByIv.get(normalizedIv);
                if (byIv != null) { return byIv; }
            }
            if (keyUri != null) {
                String pathKey = originAndPath(keyUri);
                byte[] byPath = keysByPath.get(pathKey);
                if (byPath != null) { return byPath; }
            }
            return fallbackKey;
        }
    }

    private final Map<String, Playlist> playlists = new LinkedHashMap<>();
    private final Map<String, byte[]> keysByUri = new LinkedHashMap<>();
    private final Map<String, byte[]> keysByIv = new LinkedHashMap<>();
    private final Map<String, byte[]> keysByPath = new LinkedHashMap<>();
    private byte[] fallbackKey;
    private boolean multipleFallbackKeys;

    synchronized void clear() {
        playlists.clear();
        keysByUri.clear();
        keysByIv.clear();
        keysByPath.clear();
        fallbackKey = null;
        multipleFallbackKeys = false;
    }

    void handleMessage(String rawJson, Listener listener) {
        if (rawJson == null || rawJson.isEmpty()) { return; }
        try {
            JSONObject data = new JSONObject(rawJson);
            String type = data.optString("type");
            if ("playlist".equals(type)) {
                Uri uri = MediaSource.httpUri(data.optString("url"));
                String body = data.optString("body");
                String kind = data.optString("kind");
                String contentType = data.optString("contentType");
                String referrer = data.optString("referrer");
                if (uri == null || body.isEmpty() || body.length() > 4_000_000) { return; }
                synchronized (this) {
                    if (!playlists.containsKey(uri.toString()) && playlists.size() >= MAX_PLAYLISTS) {
                        playlists.remove(playlists.keySet().iterator().next());
                    }
                    playlists.put(uri.toString(), new Playlist(body, contentType, kind));
                }
                if (BuildConfig.DEBUG) {
                    Log.i(TAG, "captured playlist " + uri.getHost() + " " + kind + " bytes=" + body.length());
                }
                if (listener != null) {
                    String mime = "DASH".equals(kind) ? "application/dash+xml" : "application/vnd.apple.mpegurl";
                    listener.onPlaylistCaptured(uri.toString(), kind, mime, referrer, data.optBoolean("isMainFrame", true), body);
                }
            } else if ("videoInfo".equals(type)) {
                if (listener != null) {
                    listener.onVideoInfo(
                            data.optString("frameUrl"),
                            data.optBoolean("isMainFrame", true),
                            data.optInt("width", 0),
                            data.optInt("height", 0),
                            data.optDouble("duration", 0),
                            data.optString("src"));
                }
            } else if ("picked".equals(type)) {
                if (listener != null) {
                    listener.onOverlayPick(data.optString("id"), data.optString("frameUrl"));
                }
            } else if ("key".equals(type)) {
                String keyB64 = data.optString("key");
                if (keyB64.isEmpty()) { return; }
                byte[] bytes;
                try {
                    bytes = Base64.decode(keyB64, Base64.DEFAULT);
                } catch (IllegalArgumentException bad) {
                    return;
                }
                if (bytes.length != 16) { return; }
                Uri uri = MediaSource.httpUri(data.optString("url"));
                String iv = normalizeIv(data.optString("iv"));
                String source = data.optString("source");
                synchronized (this) {
                    if (uri != null) {
                        putBounded(keysByUri, uri.toString(), bytes, MAX_KEYS);
                        putBounded(keysByPath, originAndPath(uri), bytes, MAX_KEYS);
                    }
                    if (!iv.isEmpty()) {
                        putBounded(keysByIv, iv, bytes, MAX_KEYS);
                    }
                    if ("worker".equals(source) || "subtle".equals(source)) {
                        if (fallbackKey == null) {
                            fallbackKey = bytes;
                        } else if (!java.util.Arrays.equals(fallbackKey, bytes)) {
                            multipleFallbackKeys = true;
                        }
                    }
                }
                if (BuildConfig.DEBUG) {
                    Log.i(TAG, "captured key source=" + source + " host=" + (uri == null ? "-" : uri.getHost())
                            + " iv=" + (iv.isEmpty() ? "-" : iv.substring(0, Math.min(8, iv.length()))));
                }
            }
        } catch (JSONException ignored) {
            // Ignore malformed messages from untrusted page scripts.
        }
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(
                new HashMap<>(playlists),
                new HashMap<>(keysByUri),
                new HashMap<>(keysByIv),
                new HashMap<>(keysByPath),
                multipleFallbackKeys ? null : fallbackKey
        );
    }

    private static <V> void putBounded(Map<String, V> map, String key, V value, int limit) {
        if (!map.containsKey(key) && map.size() >= limit) {
            map.remove(map.keySet().iterator().next());
        }
        map.put(key, value);
    }

    static String normalizeIv(String raw) {
        if (raw == null) { return ""; }
        String cleaned = raw.trim().toLowerCase(Locale.ROOT);
        if (cleaned.startsWith("0x")) { cleaned = cleaned.substring(2); }
        if (cleaned.isEmpty() || cleaned.length() > 32 || !cleaned.matches("[0-9a-f]+")) { return ""; }
        return "0".repeat(32 - cleaned.length()) + cleaned;
    }

    private static String originAndPath(Uri uri) {
        String path = uri.getEncodedPath();
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://"
                + uri.getEncodedAuthority().toLowerCase(Locale.ROOT)
                + (path == null || path.isEmpty() ? "/" : path);
    }
}
