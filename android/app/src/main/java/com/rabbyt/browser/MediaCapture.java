package com.rabbyt.browser;

import android.net.Uri;
import android.util.Base64;
import android.util.Log;

import androidx.webkit.JavaScriptReplyProxy;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MediaCapture {
    static final String BRIDGE_NAME = "rabbytBridge";
    private static final String TAG = "RabbYTBrowser";
    private static final int MAX_PLAYLISTS = 40;
    private static final int MAX_KEYS = 200;
    private static final Pattern KEY_URI_PATTERN = Pattern.compile("\\bURI=\"([^\"]+)\"");
    private static final Pattern KEY_IV_PATTERN = Pattern.compile("\\bIV=([^,\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXTINF_PATTERN = Pattern.compile("^#EXTINF:([0-9.]+)", Pattern.CASE_INSENSITIVE);
    private static final Set<String> VOLATILE_KEY_PARAMS = Set.of(
            "t", "e", "tok", "exp", "token", "expires", "sig", "signature", "ts", "expires_at");

    static final class KeyPoint {
        final String uri;
        final double seekSec;
        final double spanSec;
        final String iv;

        KeyPoint(String uri, double seekSec, double spanSec, String iv) {
            this.uri = uri;
            this.seekSec = seekSec;
            this.spanSec = spanSec;
            this.iv = iv == null ? "" : iv;
        }
    }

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
                    const sig = url ? (source + '|' + url + '|' + key) : (source + '||' + iv + '|' + key);
                    if (seenKeys.has(sig)) return;
                    if (seenKeys.size > 240) seenKeys.clear();
                    seenKeys.add(sig);
                    post({ type: 'key', url: url || '', key, iv, source });
                };
                try {
                    if (window.rabbytBridge && typeof window.rabbytBridge.addEventListener === 'function') {
                        let savedSeek = null;
                        const findVideo = () => {
                            const vids = Array.from(document.querySelectorAll('video'));
                            if (!vids.length) return null;
                            vids.sort((a, b) => ((b.duration || 0) - (a.duration || 0)) || ((b.videoHeight || 0) - (a.videoHeight || 0)));
                            return vids[0];
                        };
                        window.rabbytBridge.addEventListener('message', (ev) => {
                            try {
                                const cmd = JSON.parse(ev.data);
                                const v = findVideo();
                                if (!v) return;
                                if (cmd.type === 'seekKey') {
                                    if (!savedSeek) {
                                        savedSeek = { time: v.currentTime || 0, paused: v.paused, muted: v.muted };
                                        v.muted = true;
                                    }
                                    const target = Number(cmd.time);
                                    if (isFinite(target) && target >= 0) {
                                        v.currentTime = target;
                                        if (v.paused) {
                                            const p = v.play();
                                            if (p && typeof p.catch === 'function') p.catch(() => {});
                                        }
                                    }
                                } else if (cmd.type === 'restoreSeek') {
                                    if (savedSeek) {
                                        const st = savedSeek;
                                        savedSeek = null;
                                        try { v.currentTime = st.time; } catch (_) {}
                                        try { v.muted = st.muted; } catch (_) {}
                                        if (st.paused) { try { v.pause(); } catch (_) {} }
                                    }
                                }
                            } catch (_) {}
                        });
                    }
                } catch (_) {}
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
        private final Map<String, byte[]> keysByCanonical;
        private final Map<String, byte[]> keysByIv;
        private final Map<String, byte[]> keysByPath;
        private final byte[] fallbackKey;

        Snapshot(Map<String, Playlist> playlists, Map<String, byte[]> keysByUri,
                 Map<String, byte[]> keysByIv, Map<String, byte[]> keysByPath, byte[] fallbackKey) {
            this.playlists = playlists;
            this.keysByUri = keysByUri;
            this.keysByCanonical = new HashMap<>();
            for (Map.Entry<String, byte[]> e : keysByUri.entrySet()) {
                Uri parsed = MediaSource.httpUri(e.getKey());
                String canon = canonicalKeyUri(parsed);
                if (!canon.isEmpty()) { this.keysByCanonical.put(canon, e.getValue()); }
            }
            this.keysByIv = keysByIv;
            this.keysByPath = keysByPath;
            this.fallbackKey = fallbackKey;
        }

        Playlist findPlaylist(Uri uri) {
            return uri == null ? null : playlists.get(uri.toString());
        }

        byte[] findKey(Uri keyUri, String ivHex, boolean allowFallback) {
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
                String canon = canonicalKeyUri(keyUri);
                if (!canon.isEmpty()) {
                    byte[] byCanon = keysByCanonical.get(canon);
                    if (byCanon != null) { return byCanon; }
                }
            }
            if (!allowFallback) { return null; }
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
    private final Set<String> directHttpKeyPaths = new HashSet<>();
    private final Set<String> clientDecryptedKeyPaths = new HashSet<>();
    private final Map<String, JavaScriptReplyProxy> playlistProxies = new HashMap<>();
    private final Map<String, JavaScriptReplyProxy> frameProxies = new HashMap<>();
    private JavaScriptReplyProxy lastKeyProxy;
    private byte[] fallbackKey;
    private boolean multipleFallbackKeys;

    synchronized void clear() {
        playlists.clear();
        keysByUri.clear();
        keysByIv.clear();
        keysByPath.clear();
        directHttpKeyPaths.clear();
        clientDecryptedKeyPaths.clear();
        playlistProxies.clear();
        frameProxies.clear();
        lastKeyProxy = null;
        fallbackKey = null;
        multipleFallbackKeys = false;
    }

    void handleMessage(String rawJson, JavaScriptReplyProxy replyProxy, Listener listener) {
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
                    if (replyProxy != null) {
                        playlistProxies.put(uri.toString(), replyProxy);
                        if (referrer != null && !referrer.isEmpty()) {
                            frameProxies.put(referrer, replyProxy);
                        }
                    }
                }
                if (BuildConfig.DEBUG) {
                    Log.i(TAG, "captured playlist " + uri.getHost() + " " + kind + " bytes=" + body.length());
                }
                if (listener != null) {
                    String mime = "DASH".equals(kind) ? "application/dash+xml" : "application/vnd.apple.mpegurl";
                    listener.onPlaylistCaptured(uri.toString(), kind, mime, referrer, data.optBoolean("isMainFrame", true), body);
                }
            } else if ("videoInfo".equals(type)) {
                String frameUrl = data.optString("frameUrl");
                if (replyProxy != null && !frameUrl.isEmpty()) {
                    synchronized (this) { frameProxies.put(frameUrl, replyProxy); }
                }
                if (listener != null) {
                    listener.onVideoInfo(
                            frameUrl,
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
                        String path = originAndPath(uri);
                        putBounded(keysByUri, uri.toString(), bytes, MAX_KEYS);
                        putBounded(keysByPath, path, bytes, MAX_KEYS);
                        if ("xhr".equals(source) || "fetch".equals(source)) {
                            directHttpKeyPaths.add(path);
                        } else if ("worker".equals(source) || "subtle".equals(source)) {
                            clientDecryptedKeyPaths.add(path);
                        }
                    }
                    if (!iv.isEmpty()) {
                        putBounded(keysByIv, iv, bytes, MAX_KEYS);
                    }
                    if ("worker".equals(source) || "subtle".equals(source)) {
                        if (replyProxy != null) { lastKeyProxy = replyProxy; }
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

    synchronized boolean hasExactKey(KeyPoint kp) {
        if (kp == null) { return false; }
        if (kp.uri != null && keysByUri.containsKey(kp.uri)) { return true; }
        return kp.iv != null && !kp.iv.isEmpty() && keysByIv.containsKey(kp.iv);
    }

    synchronized boolean isDirectOnlyKeys(List<KeyPoint> schedule) {
        boolean anyDirect = false;
        boolean anyClient = false;
        for (KeyPoint kp : schedule) {
            Uri ku = MediaSource.httpUri(kp.uri);
            if (ku != null) {
                String path = originAndPath(ku);
                if (directHttpKeyPaths.contains(path)) { anyDirect = true; }
                if (clientDecryptedKeyPaths.contains(path)) { anyClient = true; }
            }
        }
        return anyDirect && !anyClient;
    }

    synchronized List<KeyPoint> missingRotatingKeys(Uri targetUri, String selectedVariant) {
        Uri playlistUri = (selectedVariant != null && !selectedVariant.isEmpty())
                ? MediaSource.httpUri(selectedVariant) : targetUri;
        if (playlistUri == null) { playlistUri = targetUri; }
        Playlist captured = playlistUri == null ? null : playlists.get(playlistUri.toString());
        if (captured == null && targetUri != null) {
            playlistUri = targetUri;
            captured = playlists.get(targetUri.toString());
        }
        if (captured == null || !"HLS".equals(captured.kind())) { return List.of(); }

        List<KeyPoint> schedule = extractHlsKeySchedule(playlistUri, captured.body());
        if (schedule.size() <= 1) { return List.of(); }
        if (isDirectOnlyKeys(schedule)) { return List.of(); }

        List<KeyPoint> missing = new ArrayList<>();
        for (KeyPoint kp : schedule) {
            if (!hasExactKey(kp)) {
                missing.add(kp);
            }
        }
        return missing;
    }

    synchronized JavaScriptReplyProxy findReplyProxy(Uri playlistUri, String selectedVariant, String referrer) {
        if (selectedVariant != null && !selectedVariant.isEmpty()) {
            JavaScriptReplyProxy p = playlistProxies.get(selectedVariant);
            if (p != null) { return p; }
        }
        if (playlistUri != null) {
            JavaScriptReplyProxy p = playlistProxies.get(playlistUri.toString());
            if (p != null) { return p; }
        }
        if (referrer != null && !referrer.isEmpty()) {
            JavaScriptReplyProxy p = frameProxies.get(referrer);
            if (p != null) { return p; }
        }
        return lastKeyProxy;
    }

    static List<KeyPoint> extractHlsKeySchedule(Uri playlistUri, String body) {
        if (playlistUri == null || body == null || !body.contains("#EXT-X-KEY:")) { return List.of(); }
        List<String> uris = new ArrayList<>();
        List<Double> starts = new ArrayList<>();
        List<Double> seeks = new ArrayList<>();
        List<String> ivs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        double elapsed = 0.0;
        String pendingUri = null;
        String pendingIv = "";
        for (String rawLine : body.split("\\R")) {
            String line = rawLine.trim();
            if (line.startsWith("#EXT-X-KEY:")) {
                String upper = line.toUpperCase(Locale.ROOT);
                if (upper.contains("METHOD=NONE")) {
                    pendingUri = null;
                    pendingIv = "";
                    continue;
                }
                Matcher m = KEY_URI_PATTERN.matcher(line);
                if (m.find()) {
                    try {
                        Uri resolved = MediaSource.httpUri(URI.create(playlistUri.toString()).resolve(m.group(1).trim()).toString());
                        if (resolved != null) {
                            pendingUri = resolved.toString();
                            Matcher ivm = KEY_IV_PATTERN.matcher(line);
                            pendingIv = ivm.find() ? normalizeIv(ivm.group(1)) : "";
                        }
                    } catch (IllegalArgumentException ignored) { }
                }
            } else if (line.startsWith("#EXTINF:")) {
                Matcher dm = EXTINF_PATTERN.matcher(line);
                double dur = 0.0;
                if (dm.find()) {
                    try { dur = Double.parseDouble(dm.group(1)); } catch (NumberFormatException ignored) { }
                }
                if (pendingUri != null) {
                    if (seen.add(pendingUri)) {
                        uris.add(pendingUri);
                        starts.add(elapsed);
                        seeks.add(elapsed + Math.min(0.5, dur * 0.25));
                        ivs.add(pendingIv);
                    }
                    pendingUri = null;
                    pendingIv = "";
                }
                elapsed += dur;
            }
        }
        List<KeyPoint> out = new ArrayList<>(uris.size());
        for (int i = 0; i < uris.size(); i++) {
            double nextStart = (i + 1 < starts.size()) ? starts.get(i + 1) : elapsed;
            double span = Math.max(0.0, nextStart - starts.get(i));
            out.add(new KeyPoint(uris.get(i), seeks.get(i), span, ivs.get(i)));
        }
        return out;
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

    private static String canonicalKeyUri(Uri uri) {
        if (uri == null || uri.getEncodedQuery() == null || uri.getEncodedQuery().isEmpty()) { return ""; }
        List<String> kept = new ArrayList<>();
        for (String pair : uri.getEncodedQuery().split("&")) {
            if (pair.isEmpty()) { continue; }
            int eq = pair.indexOf('=');
            String name = (eq >= 0 ? pair.substring(0, eq) : pair).toLowerCase(Locale.ROOT);
            if (!VOLATILE_KEY_PARAMS.contains(name)) { kept.add(pair); }
        }
        if (kept.isEmpty()) { return ""; }
        kept.sort(String::compareTo);
        return originAndPath(uri) + "?" + String.join("&", kept);
    }
}
