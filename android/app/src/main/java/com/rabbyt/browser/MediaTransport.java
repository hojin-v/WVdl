package com.rabbyt.browser;

import android.net.Uri;
import android.util.Base64;
import android.util.Log;
import android.webkit.CookieManager;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MediaTransport implements AutoCloseable {
    private static final String TAG = "RabbYTBrowser";
    private static final Pattern HLS_URI = Pattern.compile("(\\b(?:[A-Z0-9-]*URI)=\")([^\"]+)(\")");
    private static final Pattern HLS_IV = Pattern.compile("\\bIV=([^,\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HLS_BANDWIDTH = Pattern.compile("\\bBANDWIDTH=(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HLS_ATTR = Pattern.compile("\\b([A-Z0-9-]+)=(\"[^\"]*\"|[^,\\s]+)");
    private static final Pattern CONTENT_RANGE_START = Pattern.compile("bytes\\s+(\\d+)-", Pattern.CASE_INSENSITIVE);
    private static final Pattern RANGE_START = Pattern.compile("bytes=(\\d+)-");
    private static final Pattern DASH_URI = Pattern.compile(
            "(<BaseURL(?:\\s[^>]*)?>)([^<]+)(</BaseURL>)|"
                    + "(\\b(?:media|initialization|sourceURL|href)=[\"'])([^\"']+)([\"'])");
    private static final int ENCODING_FLAGS = Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING;
    private static final int MAX_ATTEMPTS = 5;
    private static final int[] ATTEMPT_READ_TIMEOUTS_MS = {12_000, 15_000, 20_000, 25_000, 25_000};
    private static final long[] ATTEMPT_BACKOFF_MS = {250L, 600L, 1_200L, 2_000L};
    private static final long HEDGE_WAIT_MS = 12_000L;
    private static final int PREFETCH_THREADS = 14;
    private static final int PREFETCH_AHEAD = 28;
    private static final int MIN_PREFETCH_AHEAD = 6;
    private static final int MAX_PREFETCH_BYTES = 16 * 1024 * 1024;
    private static final long MAX_PREFETCH_CACHE_BYTES = 36L * 1024 * 1024;
    private static final Set<String> STANDARD_HLS_EXTS = Set.of(
            "ts", "m2ts", "mp4", "m4s", "m4a", "m4v", "aac", "ac3", "ec3", "mp3", "fmp4", "cmfv", "cmfa");

    static {
        try {
            System.setProperty("http.keepAlive", "true");
            System.setProperty("http.maxConnections", "24");
        } catch (SecurityException ignored) { }
    }

    private static final class Prefetched {
        final int code;
        final String contentType;
        final byte[] body;
        final Uri redirect;

        Prefetched(int code, String contentType, byte[] body, Uri redirect) {
            this.code = code;
            this.contentType = contentType;
            this.body = body;
            this.redirect = redirect;
        }
    }

    private static final class SegmentLoc {
        final int playlistId;
        final int index;

        SegmentLoc(int playlistId, int index) {
            this.playlistId = playlistId;
            this.index = index;
        }
    }

    private final ServerSocket server;
    private final String secret = UUID.randomUUID().toString();
    private final ExecutorService workers = Executors.newFixedThreadPool(8);
    private final ExecutorService prefetcher = Executors.newFixedThreadPool(PREFETCH_THREADS);
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, byte[]> inlineKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Uri> segmentAliases = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Uri, CompletableFuture<Prefetched>> prefetchCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Uri, Integer> prefetchSizes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, List<Uri>> playlistSegments = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, AtomicInteger> playlistCursors = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Uri, SegmentLoc> segmentLookup = new ConcurrentHashMap<>();
    private final Set<Uri> expectedKeyUris = ConcurrentHashMap.newKeySet();
    private final AtomicInteger keyCounter = new AtomicInteger();
    private final AtomicInteger segCounter = new AtomicInteger();
    private final AtomicInteger playlistCounter = new AtomicInteger();
    private final AtomicLong cachedBytes = new AtomicLong();
    private final String userAgent;
    private final String referrer;
    private final String selectedVariant;
    private final MediaCapture.Snapshot capture;
    private volatile double playlistDurationSec;
    private final AtomicInteger totalSegments = new AtomicInteger();
    private final AtomicInteger completedSegments = new AtomicInteger();
    private volatile long expectedBytes = -1;
    private final AtomicLong transferredBytes = new AtomicLong();
    private volatile boolean closed;
    private volatile String failure = "";

    MediaTransport(String userAgent, String referrer, String selectedVariant, MediaCapture.Snapshot capture) throws IOException {
        this.userAgent = userAgent;
        this.referrer = referrer;
        this.selectedVariant = selectedVariant == null ? "" : selectedVariant;
        this.capture = capture;
        server = new ServerSocket(0, 16, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
        Thread acceptor = new Thread(this::accept, "rabbyt-media-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    String localUrl(Uri target) {
        String origin = target.getScheme() + "://" + target.getEncodedAuthority();
        String encoded = Base64.encodeToString(origin.getBytes(StandardCharsets.UTF_8), ENCODING_FLAGS);
        String path = target.getEncodedPath();
        String query = target.getEncodedQuery();
        return "http://127.0.0.1:" + server.getLocalPort() + "/" + secret + "/" + encoded
                + (path == null || path.isEmpty() ? "/" : path) + (query == null ? "" : "?" + query);
    }

    private String localSegmentUrl(Uri target) {
        String path = target.getPath();
        String ext = "";
        if (path != null) {
            int slash = path.lastIndexOf('/');
            String tail = slash >= 0 ? path.substring(slash + 1) : path;
            int dot = tail.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < tail.length()) {
                ext = tail.substring(dot + 1).toLowerCase(Locale.ROOT);
            }
        }
        if (STANDARD_HLS_EXTS.contains(ext)) {
            return localUrl(target);
        }
        String sid = "s" + segCounter.incrementAndGet() + ".ts";
        segmentAliases.put(sid, target);
        return "http://127.0.0.1:" + server.getLocalPort() + "/" + secret + "/__seg__/" + sid;
    }

    private String localKeyUrl(byte[] keyBytes) {
        String id = "k" + keyCounter.incrementAndGet();
        inlineKeys.put(id, keyBytes);
        return "http://127.0.0.1:" + server.getLocalPort() + "/" + secret + "/__key__/" + id;
    }

    String failure() { return failure; }
    double playlistDurationSec() { return playlistDurationSec; }
    int totalSegments() { return totalSegments.get(); }
    int completedSegments() { return completedSegments.get(); }
    long expectedBytes() { return expectedBytes; }
    long transferredBytes() { return transferredBytes.get(); }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                clients.add(client);
                if (server.isClosed()) {
                    clients.remove(client);
                    client.close();
                    return;
                }
                workers.execute(() -> serve(client));
            } catch (IOException | RuntimeException stopped) {
                if (!server.isClosed()) { failure = "저장 연결을 열지 못했습니다."; }
                return;
            }
        }
    }

    private void serve(Socket client) {
        try (client) {
            client.setSoTimeout(95_000);
            InputStream input = new BufferedInputStream(client.getInputStream());
            OutputStream output = new BufferedOutputStream(client.getOutputStream());
            String[] request = line(input).split(" ", 3);
            if (request.length != 3 || !(request[0].equals("GET") || request[0].equals("HEAD"))) {
                status(output, 400);
                return;
            }
            String range = "";
            String header;
            for (int count = 0; count < 60 && !(header = line(input)).isEmpty(); count++) {
                if (header.regionMatches(true, 0, "Range:", 0, 6)) { range = header.substring(6).trim(); }
            }
            byte[] keyBytes = inlineKey(request[1]);
            if (keyBytes != null) {
                headers(output, 200, "Content-Type: application/octet-stream\r\nContent-Length: " + keyBytes.length + "\r\n");
                if ("GET".equals(request[0])) { output.write(keyBytes); }
                output.flush();
                return;
            }
            Uri upstream = upstreamUri(request[1]);
            if (upstream == null) {
                status(output, 404);
                return;
            }
            relay(output, upstream, request[0], range);
        } catch (IOException ignored) {
            // FFmpeg can close a seek or a canceled request before the relay finishes.
        } finally {
            clients.remove(client);
        }
    }

    private byte[] inlineKey(String path) {
        String prefix = "/" + secret + "/__key__/";
        if (!path.startsWith(prefix)) { return null; }
        return inlineKeys.get(path.substring(prefix.length()));
    }

    private Uri upstreamUri(String path) {
        String segPrefix = "/" + secret + "/__seg__/";
        if (path.startsWith(segPrefix)) {
            String sid = path.substring(segPrefix.length());
            int q = sid.indexOf('?');
            if (q >= 0) { sid = sid.substring(0, q); }
            return segmentAliases.get(sid);
        }
        String[] parts = path.split("/", 4);
        if (parts.length != 4 || !parts[1].equals(secret)) { return null; }
        try {
            String host = new String(Base64.decode(parts[2], ENCODING_FLAGS), StandardCharsets.UTF_8);
            return MediaSource.httpUri(host + "/" + parts[3]);
        } catch (IllegalArgumentException badEncoding) {
            return null;
        }
    }

    private void releaseCachedSize(Uri uri) {
        Integer sz = prefetchSizes.remove(uri);
        if (sz != null && sz > 0) {
            cachedBytes.addAndGet(-sz);
        }
    }

    private void schedulePrefetch(int playlistId, int fromIndex) {
        if (closed) { return; }
        List<Uri> order = playlistSegments.get(playlistId);
        AtomicInteger cursorRef = playlistCursors.get(playlistId);
        if (order == null || order.isEmpty() || cursorRef == null) { return; }
        int cursor = cursorRef.accumulateAndGet(fromIndex, Math::max);
        for (Uri cached : prefetchCache.keySet()) {
            SegmentLoc loc = segmentLookup.get(cached);
            if (loc != null && loc.playlistId == playlistId && loc.index < cursor - 1) {
                CompletableFuture<Prefetched> old = prefetchCache.remove(cached);
                releaseCachedSize(cached);
                if (old != null) { old.cancel(true); }
            }
        }
        int end = Math.min(order.size(), cursor + PREFETCH_AHEAD);
        int minEnd = Math.min(order.size(), cursor + MIN_PREFETCH_AHEAD);
        for (int i = Math.max(0, cursor); i < end && !closed; i++) {
            if (i >= minEnd && cachedBytes.get() >= MAX_PREFETCH_CACHE_BYTES) {
                break;
            }
            Uri seg = order.get(i);
            prefetchCache.computeIfAbsent(seg, uri -> {
                if (closed) { return CompletableFuture.completedFuture(null); }
                try {
                    return CompletableFuture.supplyAsync(() -> fetchBufferedCached(playlistId, uri), prefetcher);
                } catch (RuntimeException rejected) {
                    return CompletableFuture.completedFuture(null);
                }
            });
        }
    }

    private Prefetched fetchBufferedCached(int playlistId, Uri upstream) {
        Prefetched result = fetchBuffered(upstream, false);
        if (result != null && result.body != null && !closed && prefetchCache.containsKey(upstream)) {
            int size = result.body.length;
            Integer prev = prefetchSizes.put(upstream, size);
            cachedBytes.addAndGet(size - (prev == null ? 0 : prev));
        }
        if (!closed && playlistId > 0) {
            AtomicInteger cursorRef = playlistCursors.get(playlistId);
            if (cursorRef != null) {
                schedulePrefetch(playlistId, cursorRef.get());
            }
        }
        return result;
    }

    private HttpURLConnection openUpstream(Uri upstream, String method, String range, int readTimeoutMs, boolean forceClose) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(upstream.toString()).openConnection();
        connection.setConnectTimeout(12_000);
        connection.setReadTimeout(readTimeoutMs);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod(method);
        connection.setRequestProperty("Accept-Encoding", "identity");
        connection.setRequestProperty("Connection", forceClose ? "close" : "keep-alive");
        connection.setRequestProperty("User-Agent", userAgent);
        String referer = MediaSource.referrer(referrer, upstream);
        if (!referer.isEmpty()) {
            connection.setRequestProperty("Referer", referer);
            Uri origin = MediaSource.httpUri(referrer);
            if (origin != null && !origin.getEncodedAuthority().equalsIgnoreCase(upstream.getEncodedAuthority())) {
                connection.setRequestProperty("Origin", origin.getScheme() + "://" + origin.getEncodedAuthority());
            }
        }
        String cookie = CookieManager.getInstance().getCookie(upstream.toString());
        if (cookie != null && !cookie.isEmpty()) { connection.setRequestProperty("Cookie", cookie); }
        String kind = MediaSource.kind(upstream, null);
        if (!kind.equals("HLS") && !kind.equals("DASH") && range.matches("bytes=[0-9]+-[0-9]*")) {
            connection.setRequestProperty("Range", range);
        }
        return connection;
    }

    private static void drainQuietly(HttpURLConnection connection) {
        if (connection == null) { return; }
        try {
            InputStream stream = connection.getErrorStream();
            if (stream == null) {
                try { stream = connection.getInputStream(); } catch (IOException ignored) { }
            }
            if (stream != null) {
                try (InputStream s = stream) {
                    byte[] skip = new byte[4096];
                    int total = 0;
                    while (total < 65536) {
                        int r = s.read(skip);
                        if (r == -1) { break; }
                        total += r;
                    }
                    if (total >= 65536) { connection.disconnect(); }
                }
            }
        } catch (IOException ignored) {
            connection.disconnect();
        }
    }

    private static long retryDelayMs(int attempt, String retryAfter) {
        long base = ATTEMPT_BACKOFF_MS[Math.min(Math.max(0, attempt - 1), ATTEMPT_BACKOFF_MS.length - 1)];
        if (retryAfter != null && !retryAfter.isEmpty()) {
            try {
                long raMs = Math.round(Double.parseDouble(retryAfter.trim()) * 1000.0);
                if (raMs > 0) { return Math.min(8_000L, Math.max(base, raMs)); }
            } catch (NumberFormatException ignored) { }
        }
        return base + ThreadLocalRandom.current().nextLong(200L);
    }

    private Prefetched fetchBuffered(Uri upstream, boolean forceFresh) {
        for (int attempt = 0; attempt < MAX_ATTEMPTS && !closed; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(retryDelayMs(attempt, null)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return null; }
            }
            int readTimeout = ATTEMPT_READ_TIMEOUTS_MS[Math.min(attempt, ATTEMPT_READ_TIMEOUTS_MS.length - 1)];
            HttpURLConnection connection = null;
            boolean keepSocket = false;
            try {
                connection = openUpstream(upstream, "GET", "", readTimeout, forceFresh || attempt > 0);
                int code = connection.getResponseCode();
                if (code >= 300 && code < 400 && connection.getHeaderField("Location") != null) {
                    Uri destination = resolve(upstream, connection.getHeaderField("Location"));
                    drainQuietly(connection);
                    keepSocket = true;
                    return destination == null ? null : new Prefetched(302, "", null, destination);
                }
                if (isRetryableStatus(code)) {
                    String retryAfter = code == 429 ? connection.getHeaderField("Retry-After") : null;
                    drainQuietly(connection);
                    keepSocket = true;
                    if (attempt + 1 < MAX_ATTEMPTS) {
                        if (retryAfter != null) {
                            try { Thread.sleep(retryDelayMs(attempt + 1, retryAfter)); }
                            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return null; }
                        }
                        continue;
                    }
                    return new Prefetched(code, "", null, null);
                }
                if (code >= 400) {
                    drainQuietly(connection);
                    keepSocket = true;
                    return new Prefetched(code, "", null, null);
                }
                long expected = connection.getContentLengthLong();
                if (expected > MAX_PREFETCH_BYTES) {
                    return null;
                }
                String mime = cleanHeader(connection.getContentType());
                if (mime.isEmpty()) { mime = "application/octet-stream"; }
                int initialSize = expected > 0 ? (int) Math.min(expected, MAX_PREFETCH_BYTES) : 64 * 1024;
                ByteArrayOutputStream data = new ByteArrayOutputStream(initialSize);
                try (InputStream body = connection.getInputStream()) {
                    byte[] buffer = new byte[64 * 1024];
                    for (int read; (read = body.read(buffer)) != -1;) {
                        if (closed) { return null; }
                        if (data.size() + read > MAX_PREFETCH_BYTES) { return null; }
                        data.write(buffer, 0, read);
                    }
                }
                if (expected >= 0 && data.size() != expected) {
                    continue;
                }
                keepSocket = true;
                return new Prefetched(code, mime, data.toByteArray(), null);
            } catch (IOException ignored) {
                // Retry transient network or mid-segment drops on a fresh socket.
            } finally {
                if (connection != null && !keepSocket) {
                    connection.disconnect();
                }
            }
        }
        return null;
    }

    private Prefetched awaitPrefetched(Uri upstream, CompletableFuture<Prefetched> future) throws InterruptedException {
        try {
            return future.get(HEDGE_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException slow) {
            if (closed) { return null; }
            CompletableFuture<Prefetched> hedge;
            try {
                hedge = CompletableFuture.supplyAsync(() -> fetchBuffered(upstream, true), prefetcher);
            } catch (RuntimeException rejected) {
                try { return future.get(70_000L, TimeUnit.MILLISECONDS); }
                catch (ExecutionException | TimeoutException | RuntimeException ignored) { return null; }
            }
            try {
                Object first = CompletableFuture.anyOf(future, hedge).get(70_000L, TimeUnit.MILLISECONDS);
                if (first instanceof Prefetched p) {
                    future.cancel(true);
                    hedge.cancel(true);
                    return p;
                }
                CompletableFuture<Prefetched> other = future.isDone() ? hedge : future;
                Prefetched second = other.get(20_000L, TimeUnit.MILLISECONDS);
                return second;
            } catch (ExecutionException | TimeoutException | RuntimeException ignored) {
                future.cancel(true);
                hedge.cancel(true);
                return null;
            }
        } catch (ExecutionException | RuntimeException ignored) {
            return null;
        }
    }

    private boolean servePrefetched(OutputStream output, Uri upstream, Prefetched prefetched, boolean countSegment) throws IOException {
        if (prefetched.redirect != null) {
            headers(output, 302, "Location: " + localUrl(prefetched.redirect) + "\r\nContent-Length: 0\r\n");
            output.flush();
            return true;
        }
        if (prefetched.code >= 400) {
            failure = "미디어 서버 응답 · HTTP " + prefetched.code;
            if (BuildConfig.DEBUG) { Log.i(TAG, "media response " + upstream.getHost() + " HTTP " + prefetched.code); }
            status(output, prefetched.code);
            return true;
        }
        if (prefetched.body != null) {
            String mime = (prefetched.contentType == null || prefetched.contentType.isEmpty())
                    ? "application/octet-stream" : prefetched.contentType;
            headers(output, prefetched.code, "Content-Type: " + mime
                    + "\r\nContent-Length: " + prefetched.body.length + "\r\n");
            output.write(prefetched.body);
            output.flush();
            if (countSegment) { completedSegments.incrementAndGet(); }
            return true;
        }
        return false;
    }

    private void relay(OutputStream output, Uri upstream, String method, String range) throws IOException {
        MediaCapture.Playlist captured = capture == null ? null : capture.findPlaylist(upstream);
        if (captured != null) {
            byte[] data = rewritePlaylist(captured.body(), upstream, captured.kind());
            if (data == null) { status(output, 422); return; }
            String mime = cleanHeader(captured.contentType());
            if (mime.isEmpty()) {
                mime = "DASH".equals(captured.kind()) ? "application/dash+xml" : "application/vnd.apple.mpegurl";
            }
            headers(output, 200, "Content-Type: " + mime + "\r\nContent-Length: " + data.length + "\r\n");
            if ("GET".equals(method)) { output.write(data); }
            output.flush();
            return;
        }

        if ("GET".equals(method) && (range.isEmpty() || "bytes=0-".equals(range))) {
            SegmentLoc loc = segmentLookup.get(upstream);
            if (loc != null) {
                CompletableFuture<Prefetched> future = prefetchCache.remove(upstream);
                releaseCachedSize(upstream);
                schedulePrefetch(loc.playlistId, loc.index + 1);
                if (future != null) {
                    Prefetched prefetched;
                    try {
                        prefetched = awaitPrefetched(upstream, future);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (prefetched != null && servePrefetched(output, upstream, prefetched, true)) {
                        return;
                    }
                }
                // Always buffer & verify HLS segments before writing headers to FFmpeg
                Prefetched buffered = fetchBuffered(upstream, true);
                if (buffered != null && servePrefetched(output, upstream, buffered, true)) {
                    return;
                }
                if (!closed) {
                    failure = "미디어 서버 연결 실패 · " + upstream.getHost();
                    status(output, 502);
                }
                return;
            } else {
                CompletableFuture<Prefetched> future = prefetchCache.remove(upstream);
                releaseCachedSize(upstream);
                if (future != null) {
                    Prefetched prefetched;
                    try {
                        prefetched = awaitPrefetched(upstream, future);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (prefetched != null && servePrefetched(output, upstream, prefetched, false)) {
                        return;
                    }
                }
            }
        }

        IOException lastError = null;
        int lastCode = 0;
        for (int attempt = 0; attempt < MAX_ATTEMPTS && !closed; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(retryDelayMs(attempt, null)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
            }
            int readTimeout = ATTEMPT_READ_TIMEOUTS_MS[Math.min(attempt, ATTEMPT_READ_TIMEOUTS_MS.length - 1)];
            HttpURLConnection connection = null;
            boolean keepSocket = false;
            try {
                connection = openUpstream(upstream, method, range, readTimeout, attempt > 0);
                int code = connection.getResponseCode();

                if (code >= 300 && code < 400 && connection.getHeaderField("Location") != null) {
                    Uri destination = resolve(upstream, connection.getHeaderField("Location"));
                    drainQuietly(connection);
                    keepSocket = true;
                    if (destination == null) { status(output, 502); return; }
                    headers(output, 302, "Location: " + localUrl(destination) + "\r\nContent-Length: 0\r\n");
                    output.flush();
                    return;
                }
                if (isRetryableStatus(code) && attempt + 1 < MAX_ATTEMPTS) {
                    String retryAfter = code == 429 ? connection.getHeaderField("Retry-After") : null;
                    lastCode = code;
                    drainQuietly(connection);
                    keepSocket = true;
                    if (retryAfter != null) {
                        try { Thread.sleep(retryDelayMs(attempt + 1, retryAfter)); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                    }
                    continue;
                }
                if (code >= 400) {
                    drainQuietly(connection);
                    keepSocket = true;
                    failure = "미디어 서버 응답 · HTTP " + code;
                    if (BuildConfig.DEBUG) { Log.i(TAG, "media response " + upstream.getHost() + " HTTP " + code); }
                    status(output, code);
                    return;
                }

                String mime = cleanHeader(connection.getContentType());
                if (mime.isEmpty()) { mime = "application/octet-stream"; }
                String type = MediaSource.kind(upstream, mime);
                if ("HEAD".equals(method)) {
                    long length = connection.getContentLengthLong();
                    drainQuietly(connection);
                    keepSocket = true;
                    headers(output, code, "Content-Type: " + mime + "\r\n"
                            + (length < 0 ? "" : "Content-Length: " + length + "\r\n"));
                    output.flush();
                    return;
                }
                if ("HLS".equals(type) || "DASH".equals(type)) {
                    byte[] data;
                    try (InputStream body = connection.getInputStream()) {
                        data = playlist(body, upstream, type);
                    }
                    keepSocket = true;
                    if (data == null) { status(output, 422); return; }
                    headers(output, 200, "Content-Type: " + mime + "\r\nContent-Length: " + data.length + "\r\n");
                    output.write(data);
                    output.flush();
                    return;
                }
                if (expectedKeyUris.contains(upstream)) {
                    byte[] keyBuf = new byte[32];
                    int total = 0;
                    int extraByte;
                    try (InputStream body = connection.getInputStream()) {
                        int r;
                        while (total < keyBuf.length && (r = body.read(keyBuf, total, keyBuf.length - total)) != -1) {
                            total += r;
                        }
                        extraByte = body.read();
                    }
                    keepSocket = (extraByte == -1);
                    if (total != 16 || extraByte != -1) {
                        failure = "스트림의 구간 암호화 키를 확보하지 못했습니다. 영상을 구간별로 재생한 뒤 다시 시도해 주세요.";
                        status(output, 422);
                        return;
                    }
                    headers(output, 200, "Content-Type: application/octet-stream\r\nContent-Length: 16\r\n");
                    output.write(keyBuf, 0, 16);
                    output.flush();
                    return;
                }

                long length = connection.getContentLengthLong();
                String contentRange = cleanHeader(connection.getHeaderField("Content-Range"));
                if (length >= 0 && length <= MAX_PREFETCH_BYTES) {
                    ByteArrayOutputStream bufOut = new ByteArrayOutputStream((int) Math.max(4096, length));
                    try (InputStream body = connection.getInputStream()) {
                        byte[] buf = new byte[64 * 1024];
                        for (int read; (read = body.read(buf)) != -1;) {
                            if (closed) { return; }
                            bufOut.write(buf, 0, read);
                        }
                    }
                    if (bufOut.size() != length) {
                        lastError = new IOException("Incomplete body");
                        continue;
                    }
                    keepSocket = true;
                    if (length > 0 && expectedBytes < 0 && range.isEmpty()) {
                        expectedBytes = length;
                    }
                    byte[] bytes = bufOut.toByteArray();
                    headers(output, code, "Content-Type: " + mime + "\r\n"
                            + "Content-Length: " + bytes.length + "\r\n"
                            + (contentRange.isEmpty() ? "" : "Content-Range: " + contentRange + "\r\n"));
                    output.write(bytes);
                    output.flush();
                    transferredBytes.addAndGet(bytes.length);
                    return;
                }

                // Large streamed file (e.g. progressive MP4): send headers once and resume via Range on drop
                if (length > 0 && expectedBytes < 0 && range.isEmpty()) {
                    expectedBytes = length;
                }
                String acceptRanges = cleanHeader(connection.getHeaderField("Accept-Ranges")).toLowerCase(Locale.ROOT);
                boolean canResume = length > 0 && ("bytes".equals(acceptRanges) || code == 206);
                long baseOffset = 0;
                Matcher crm = CONTENT_RANGE_START.matcher(contentRange);
                if (crm.find()) {
                    baseOffset = parseLong(crm.group(1));
                } else {
                    Matcher rm = RANGE_START.matcher(range);
                    if (rm.find()) { baseOffset = parseLong(rm.group(1)); }
                }
                headers(output, code, "Content-Type: " + mime + "\r\n"
                        + (length < 0 ? "" : "Content-Length: " + length + "\r\n")
                        + (contentRange.isEmpty() ? "" : "Content-Range: " + contentRange + "\r\n"));

                long bytesSent = 0;
                int resumes = 0;
                HttpURLConnection activeConn = connection;
                connection = null;
                byte[] buffer = new byte[128 * 1024];
                while (!closed) {
                    boolean activeHealthy = false;
                    try (InputStream body = activeConn.getInputStream()) {
                        for (int read; (read = body.read(buffer)) != -1;) {
                            if (closed) { break; }
                            output.write(buffer, 0, read);
                            bytesSent += read;
                            transferredBytes.addAndGet(read);
                        }
                        if (closed || length < 0 || bytesSent >= length) {
                            activeHealthy = !closed;
                            output.flush();
                            return;
                        }
                    } catch (IOException streamDrop) {
                        // Upstream read failed or local client closed
                    } finally {
                        if (!activeHealthy) { activeConn.disconnect(); }
                    }
                    if (!canResume || resumes >= 4 || closed) {
                        output.flush();
                        return;
                    }
                    resumes++;
                    try { Thread.sleep(retryDelayMs(resumes, null)); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                    String resumeRange = "bytes=" + (baseOffset + bytesSent) + "-" + (baseOffset + length - 1);
                    try {
                        activeConn = openUpstream(upstream, "GET", resumeRange, 25_000, true);
                        if (activeConn.getResponseCode() != 206) {
                            activeConn.disconnect();
                            return;
                        }
                    } catch (IOException resumeFail) {
                        if (activeConn != null) { activeConn.disconnect(); }
                        return;
                    }
                }
                return;
            } catch (IOException error) {
                lastError = error;
            } finally {
                if (connection != null && !keepSocket) {
                    connection.disconnect();
                }
            }
        }

        if (lastError != null) {
            failure = "미디어 서버 연결 실패 · " + upstream.getHost() + " · " + lastError.getClass().getSimpleName();
            if (BuildConfig.DEBUG) { Log.i(TAG, failure); }
            status(output, 502);
        } else {
            failure = "미디어 서버 응답 · HTTP " + lastCode;
            if (BuildConfig.DEBUG) { Log.i(TAG, "media response " + upstream.getHost() + " HTTP " + lastCode); }
            status(output, lastCode == 0 ? 502 : lastCode);
        }
    }

    private static boolean isRetryableStatus(int code) {
        return code == 408 || code == 429
                || code == 500 || code == 502 || code == 503 || code == 504
                || (code >= 520 && code <= 526);
    }

    private byte[] playlist(InputStream input, Uri upstream, String kind) throws IOException {
        var data = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        for (int read; (read = input.read(buffer)) != -1;) {
            if (data.size() + read > 4_000_000) {
                failure = "재생 목록이 처리할 수 있는 크기를 초과했습니다.";
                return null;
            }
            data.write(buffer, 0, read);
        }
        return rewritePlaylist(new String(data.toByteArray(), StandardCharsets.UTF_8), upstream, kind);
    }

    private byte[] rewritePlaylist(String original, Uri upstream, String kind) {
        if ("HLS".equals(kind)) {
            if (!original.trim().startsWith("#EXTM3U")) {
                failure = "미디어 서버가 HLS 재생 목록을 보내지 않았습니다.";
                return null;
            }
            String[] lines = narrowMasterPlaylist(original.split("\\R"), upstream, selectedVariant);
            boolean isMaster = false;
            java.util.Set<String> distinctKeyUris = new java.util.HashSet<>();
            for (String l : lines) {
                if (l.startsWith("#EXT-X-STREAM-INF:")) { isMaster = true; }
                else if (l.startsWith("#EXT-X-KEY:") && !l.toUpperCase(Locale.ROOT).contains("METHOD=NONE")) {
                    Matcher km = HLS_URI.matcher(l);
                    if (km.find()) {
                        Uri ku = resolve(upstream, km.group(2).trim());
                        if (ku != null) { distinctKeyUris.add(ku.toString()); }
                    }
                }
            }
            boolean allowKeyFallback = distinctKeyUris.size() <= 1;
            List<Uri> segments = isMaster ? null : new ArrayList<>();
            List<Uri> mapUris = isMaster ? null : new ArrayList<>();
            StringBuilder updated = new StringBuilder(original.length());
            for (String line : lines) {
                if (line.startsWith("#EXT-X-KEY:")) {
                    String key = line.toUpperCase(Locale.ROOT);
                    if (key.contains("METHOD=SAMPLE-AES") || (key.contains("KEYFORMAT=") && !key.contains("KEYFORMAT=\"IDENTITY\""))) {
                        failure = "보호된 스트림입니다.";
                        return null;
                    }
                    updated.append(rewriteHlsKey(line, upstream, allowKeyFallback));
                } else if (line.startsWith("#")) {
                    if (mapUris != null && line.startsWith("#EXT-X-MAP:")) {
                        Matcher mm = HLS_URI.matcher(line);
                        if (mm.find()) {
                            Uri mu = resolve(upstream, mm.group(2).trim());
                            if (mu != null) { mapUris.add(mu); }
                        }
                    }
                    updated.append(rewriteReferences(line, HLS_URI, upstream, false, true));
                } else if (!line.trim().isEmpty()) {
                    Uri resolved = resolve(upstream, line.trim());
                    if (segments != null && resolved != null) {
                        segments.add(resolved);
                        updated.append(localSegmentUrl(resolved));
                    } else {
                        updated.append(resolved == null ? line : localUrl(resolved));
                    }
                } else {
                    updated.append(line);
                }
                updated.append('\n');
            }
            if (mapUris != null) {
                for (Uri mu : mapUris) {
                    prefetchCache.computeIfAbsent(mu, uri -> {
                        if (closed) { return CompletableFuture.completedFuture(null); }
                        try {
                            return CompletableFuture.supplyAsync(() -> fetchBufferedCached(0, uri), prefetcher);
                        } catch (RuntimeException rejected) {
                            return CompletableFuture.completedFuture(null);
                        }
                    });
                }
            }
            if (segments != null && !segments.isEmpty()) {
                double parsedDuration = MediaCatalog.parseMediaDuration(original);
                if (parsedDuration > playlistDurationSec) { playlistDurationSec = parsedDuration; }
                int pid = playlistCounter.incrementAndGet();
                playlistSegments.put(pid, segments);
                playlistCursors.put(pid, new AtomicInteger(0));
                totalSegments.addAndGet(segments.size());
                for (int i = 0; i < segments.size(); i++) {
                    segmentLookup.putIfAbsent(segments.get(i), new SegmentLoc(pid, i));
                }
                schedulePrefetch(pid, 0);
            }
            return updated.toString().getBytes(StandardCharsets.UTF_8);
        }
        if (original.contains("<!DOCTYPE") || original.contains("<ContentProtection")) {
            failure = "보호되었거나 지원하지 않는 재생 목록입니다.";
            return null;
        }
        return rewriteReferences(original, DASH_URI, upstream, true, false).getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseHlsAttrs(String line) {
        Map<String, String> attrs = new HashMap<>();
        int colon = line.indexOf(':');
        if (colon < 0) { return attrs; }
        Matcher m = HLS_ATTR.matcher(line.substring(colon + 1));
        while (m.find()) {
            String val = m.group(2);
            if (val.length() >= 2 && val.startsWith("\"") && val.endsWith("\"")) {
                val = val.substring(1, val.length() - 1);
            }
            attrs.put(m.group(1).toUpperCase(Locale.ROOT), val);
        }
        return attrs;
    }

    private static String[] narrowMasterPlaylist(String[] lines, Uri upstream, String preferredVariant) {
        int chosenIdx = -1;
        String chosenInf = null;
        String chosenUri = null;
        int bestIdx = -1;
        String bestInf = null;
        String bestUri = null;
        long bestBandwidth = -1;
        int variantCount = 0;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                int next = i + 1;
                while (next < lines.length && lines[next].trim().isEmpty()) { next++; }
                if (next < lines.length && !lines[next].startsWith("#")) {
                    variantCount++;
                    Uri resolved = resolve(upstream, lines[next].trim());
                    if (preferredVariant != null && !preferredVariant.isEmpty()
                            && resolved != null && preferredVariant.equals(resolved.toString())) {
                        chosenIdx = i;
                        chosenInf = line;
                        chosenUri = lines[next];
                    }
                    Matcher bw = HLS_BANDWIDTH.matcher(line);
                    long bandwidth = bw.find() ? parseLong(bw.group(1)) : 0;
                    if (bandwidth >= bestBandwidth) {
                        bestBandwidth = bandwidth;
                        bestIdx = i;
                        bestInf = line;
                        bestUri = lines[next];
                    }
                    i = next;
                }
            }
        }

        if (variantCount == 0) { return lines; }
        if (chosenIdx < 0) {
            if (variantCount < 2 || bestInf == null || bestUri == null) { return lines; }
            chosenIdx = bestIdx;
            chosenInf = bestInf;
            chosenUri = bestUri;
        }

        Map<String, String> chosenAttrs = parseHlsAttrs(chosenInf);
        String wantAudio = chosenAttrs.getOrDefault("AUDIO", "");
        String wantVideo = chosenAttrs.getOrDefault("VIDEO", "");
        String wantSubs = chosenAttrs.getOrDefault("SUBTITLES", "");

        List<String> out = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                int next = i + 1;
                while (next < lines.length && lines[next].trim().isEmpty()) { next++; }
                if (next < lines.length && !lines[next].startsWith("#")) {
                    if (i == chosenIdx) {
                        out.add(chosenInf);
                        out.add(chosenUri);
                    }
                    i = next;
                    continue;
                }
            } else if (line.startsWith("#EXT-X-MEDIA:")) {
                Map<String, String> ma = parseHlsAttrs(line);
                String mtype = ma.getOrDefault("TYPE", "").toUpperCase(Locale.ROOT);
                String gid = ma.getOrDefault("GROUP-ID", "");
                if ("AUDIO".equals(mtype) && !wantAudio.isEmpty() && !wantAudio.equals(gid)) { continue; }
                if ("VIDEO".equals(mtype) && !wantVideo.isEmpty() && !wantVideo.equals(gid)) { continue; }
                if ("SUBTITLES".equals(mtype) && !wantSubs.isEmpty() && !wantSubs.equals(gid)) { continue; }
                out.add(line);
                continue;
            }
            out.add(line);
        }
        return out.toArray(new String[0]);
    }

    private static long parseLong(String value) {
        try { return Long.parseLong(value); } catch (NumberFormatException ignored) { return 0; }
    }

    private String rewriteHlsKey(String line, Uri upstream, boolean allowFallback) {
        Matcher ivMatch = HLS_IV.matcher(line);
        String iv = ivMatch.find() ? ivMatch.group(1) : "";
        Matcher match = HLS_URI.matcher(line);
        StringBuffer updated = new StringBuffer();
        while (match.find()) {
            String raw = match.group(2).trim();
            Uri target = resolve(upstream, raw);
            byte[] capturedKey = capture == null ? null : capture.findKey(target, iv, allowFallback);
            String replacement;
            if (capturedKey != null && capturedKey.length == 16) {
                replacement = localKeyUrl(capturedKey);
                if (BuildConfig.DEBUG) { Log.i(TAG, "using captured key for " + (target == null ? raw : target.getHost())); }
            } else {
                if (target != null) { expectedKeyUris.add(target); }
                replacement = target == null ? raw : localUrl(target);
            }
            match.appendReplacement(updated, Matcher.quoteReplacement(match.group(1) + replacement + match.group(3)));
        }
        return match.appendTail(updated).toString();
    }

    private String rewriteReferences(String text, Pattern pattern, Uri upstream, boolean xml, boolean resolveRelative) {
        Matcher match = pattern.matcher(text);
        StringBuffer updated = new StringBuffer();
        while (match.find()) {
            int index = match.group(1) == null ? 4 : 1;
            String raw = match.group(index + 1);
            String uri = rewrite(xml ? raw.replace("&amp;", "&") : raw, upstream, resolveRelative);
            if (xml && !uri.equals(raw)) { uri = uri.replace("&", "&amp;"); }
            match.appendReplacement(updated, Matcher.quoteReplacement(match.group(index) + uri + match.group(index + 2)));
        }
        return match.appendTail(updated).toString();
    }

    private String rewrite(String text, Uri upstream, boolean resolveRelative) {
        String value = text.trim();
        if (value.isEmpty()) { return text; }
        boolean absoluteOrRoot = value.startsWith("/") || value.regionMatches(true, 0, "http:", 0, 5)
                || value.regionMatches(true, 0, "https:", 0, 6);
        if (!resolveRelative && !absoluteOrRoot) { return text; }
        Uri target = resolve(upstream, value);
        return target == null ? text : localUrl(target);
    }

    private static Uri resolve(Uri base, String text) {
        try {
            return MediaSource.httpUri(URI.create(base.toString()).resolve(text).toString());
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String line(InputStream input) throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (int c; (c = input.read()) != -1 && c != '\n';) {
            if (c != '\r') { bytes.write(c); }
            if (bytes.size() > 24_000) { throw new IOException("Invalid request"); }
        }
        return new String(bytes.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static String cleanHeader(String value) {
        return value == null ? "" : value.replace("\r", "").replace("\n", "");
    }

    private static void status(OutputStream output, int code) throws IOException {
        headers(output, code, "Content-Length: 0\r\n");
        output.flush();
    }

    private static void headers(OutputStream output, int code, String headers) throws IOException {
        output.write(("HTTP/1.1 " + code + " Response\r\n" + headers + "Connection: close\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
    }

    @Override public void close() {
        closed = true;
        for (CompletableFuture<Prefetched> future : prefetchCache.values()) {
            future.cancel(true);
        }
        prefetchCache.clear();
        prefetchSizes.clear();
        cachedBytes.set(0);
        prefetcher.shutdownNow();
        try { server.close(); } catch (IOException ignored) { }
        for (Socket client : clients) {
            try { client.close(); } catch (IOException ignored) { }
        }
        workers.shutdownNow();
    }
}
