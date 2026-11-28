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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MediaTransport implements AutoCloseable {
    private static final String TAG = "RabbYTBrowser";
    private static final Pattern HLS_URI = Pattern.compile("(\\b(?:[A-Z0-9-]*URI)=\")([^\"]+)(\")");
    private static final Pattern HLS_IV = Pattern.compile("\\bIV=([^,\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HLS_BANDWIDTH = Pattern.compile("\\bBANDWIDTH=(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DASH_URI = Pattern.compile(
            "(<BaseURL(?:\\s[^>]*)?>)([^<]+)(</BaseURL>)|"
                    + "(\\b(?:media|initialization|sourceURL|href)=[\"'])([^\"']+)([\"'])");
    private static final int ENCODING_FLAGS = Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING;
    private static final int MAX_ATTEMPTS = 3;
    private static final int PREFETCH_THREADS = 10;
    private static final int PREFETCH_AHEAD = 12;
    private static final int MAX_PREFETCH_BYTES = 16 * 1024 * 1024;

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

    private final ServerSocket server;
    private final String secret = UUID.randomUUID().toString();
    private final ExecutorService workers = Executors.newFixedThreadPool(6);
    private final ExecutorService prefetcher = Executors.newFixedThreadPool(PREFETCH_THREADS);
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, byte[]> inlineKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Uri, CompletableFuture<Prefetched>> prefetchCache = new ConcurrentHashMap<>();
    private final Set<Uri> expectedKeyUris = ConcurrentHashMap.newKeySet();
    private final AtomicInteger keyCounter = new AtomicInteger();
    private final String userAgent;
    private final String referrer;
    private final String selectedVariant;
    private final MediaCapture.Snapshot capture;
    private volatile List<Uri> segmentOrder = List.of();
    private volatile Map<Uri, Integer> segmentIndex = Map.of();
    private volatile double playlistDurationSec;
    private volatile int totalSegments;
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

    private String localKeyUrl(byte[] keyBytes) {
        String id = "k" + keyCounter.incrementAndGet();
        inlineKeys.put(id, keyBytes);
        return "http://127.0.0.1:" + server.getLocalPort() + "/" + secret + "/__key__/" + id;
    }

    String failure() { return failure; }
    double playlistDurationSec() { return playlistDurationSec; }
    int totalSegments() { return totalSegments; }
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
            client.setSoTimeout(30_000);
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
        String[] parts = path.split("/", 4);
        if (parts.length != 4 || !parts[1].equals(secret)) { return null; }
        try {
            String host = new String(Base64.decode(parts[2], ENCODING_FLAGS), StandardCharsets.UTF_8);
            return MediaSource.httpUri(host + "/" + parts[3]);
        } catch (IllegalArgumentException badEncoding) {
            return null;
        }
    }

    private void schedulePrefetch(int fromIndex) {
        if (closed) { return; }
        List<Uri> order = segmentOrder;
        Map<Uri, Integer> indexMap = segmentIndex;
        if (order.isEmpty()) { return; }
        for (Uri cached : prefetchCache.keySet()) {
            Integer pos = indexMap.get(cached);
            if (pos != null && pos < fromIndex - 1) {
                CompletableFuture<Prefetched> old = prefetchCache.remove(cached);
                if (old != null) { old.cancel(true); }
            }
        }
        int end = Math.min(order.size(), fromIndex + PREFETCH_AHEAD);
        for (int i = Math.max(0, fromIndex); i < end && !closed; i++) {
            Uri seg = order.get(i);
            prefetchCache.computeIfAbsent(seg, uri -> {
                if (closed) { return CompletableFuture.completedFuture(null); }
                try {
                    return CompletableFuture.supplyAsync(() -> fetchBuffered(uri), prefetcher);
                } catch (RuntimeException rejected) {
                    return CompletableFuture.completedFuture(null);
                }
            });
        }
    }

    private HttpURLConnection openUpstream(Uri upstream, String method, String range) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(upstream.toString()).openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(25_000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod(method);
        connection.setRequestProperty("Accept-Encoding", "identity");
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

    private Prefetched fetchBuffered(Uri upstream) {
        for (int attempt = 0; attempt < MAX_ATTEMPTS && !closed; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(attempt == 1 ? 350L : 900L); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return null; }
            }
            HttpURLConnection connection = null;
            try {
                connection = openUpstream(upstream, "GET", "");
                int code = connection.getResponseCode();
                if (code >= 300 && code < 400 && connection.getHeaderField("Location") != null) {
                    Uri destination = resolve(upstream, connection.getHeaderField("Location"));
                    return destination == null ? null : new Prefetched(302, "", null, destination);
                }
                if (isRetryableStatus(code)) { continue; }
                if (code >= 400) { return new Prefetched(code, "", null, null); }
                long expected = connection.getContentLengthLong();
                if (expected > MAX_PREFETCH_BYTES) { return null; }
                String mime = cleanHeader(connection.getContentType());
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
                if (expected >= 0 && data.size() != expected) { continue; }
                return new Prefetched(code, mime, data.toByteArray(), null);
            } catch (IOException ignored) {
                // Retry transient network or mid-segment drops.
            } finally {
                if (connection != null) { connection.disconnect(); }
            }
        }
        return null;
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
            Integer pos = segmentIndex.get(upstream);
            if (pos != null) {
                schedulePrefetch(pos + 1);
                CompletableFuture<Prefetched> future = prefetchCache.remove(upstream);
                if (future != null) {
                    Prefetched prefetched = null;
                    try {
                        prefetched = future.get();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (ExecutionException | RuntimeException ignored) {
                        // Fall through to direct fetch.
                    }
                    if (prefetched != null) {
                        if (prefetched.redirect != null) {
                            headers(output, 302, "Location: " + localUrl(prefetched.redirect) + "\r\nContent-Length: 0\r\n");
                            output.flush();
                            return;
                        }
                        if (prefetched.code >= 400) {
                            failure = "미디어 서버 응답 · HTTP " + prefetched.code;
                            if (BuildConfig.DEBUG) { Log.i(TAG, "media response " + upstream.getHost() + " HTTP " + prefetched.code); }
                            status(output, prefetched.code);
                            return;
                        }
                        if (prefetched.body != null) {
                            headers(output, prefetched.code, "Content-Type: " + prefetched.contentType
                                    + "\r\nContent-Length: " + prefetched.body.length + "\r\n");
                            output.write(prefetched.body);
                            output.flush();
                            completedSegments.incrementAndGet();
                            return;
                        }
                    }
                }
            }
        }

        IOException lastError = null;
        int lastCode = 0;
        for (int attempt = 0; attempt < MAX_ATTEMPTS && !closed; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(attempt == 1 ? 350L : 900L); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
            }
            HttpURLConnection connection = openUpstream(upstream, method, range);
            try {
                int code;
                try {
                    code = connection.getResponseCode();
                } catch (IOException error) {
                    lastError = error;
                    continue;
                }

                if (code >= 300 && code < 400 && connection.getHeaderField("Location") != null) {
                    Uri destination = resolve(upstream, connection.getHeaderField("Location"));
                    if (destination == null) { status(output, 502); return; }
                    headers(output, 302, "Location: " + localUrl(destination) + "\r\nContent-Length: 0\r\n");
                    output.flush();
                    return;
                }
                if (isRetryableStatus(code) && attempt + 1 < MAX_ATTEMPTS) {
                    lastCode = code;
                    continue;
                }
                if (code >= 400) {
                    failure = "미디어 서버 응답 · HTTP " + code;
                    if (BuildConfig.DEBUG) { Log.i(TAG, "media response " + upstream.getHost() + " HTTP " + code); }
                    status(output, code);
                    return;
                }

                String mime = cleanHeader(connection.getContentType());
                String type = MediaSource.kind(upstream, mime);
                if ("HEAD".equals(method)) {
                    long length = connection.getContentLengthLong();
                    headers(output, code, "Content-Type: " + mime + "\r\n"
                            + (length < 0 ? "" : "Content-Length: " + length + "\r\n"));
                    output.flush();
                    return;
                }
                try (InputStream body = connection.getInputStream()) {
                    if ("HLS".equals(type) || "DASH".equals(type)) {
                        byte[] data = playlist(body, upstream, type);
                        if (data == null) { status(output, 422); return; }
                        headers(output, 200, "Content-Type: " + mime + "\r\nContent-Length: " + data.length + "\r\n");
                        output.write(data);
                    } else if (expectedKeyUris.contains(upstream)) {
                        byte[] keyBuf = new byte[32];
                        int total = 0;
                        int r;
                        while (total < keyBuf.length && (r = body.read(keyBuf, total, keyBuf.length - total)) != -1) {
                            total += r;
                        }
                        if (total != 16 || body.read() != -1) {
                            failure = "스트림의 구간 암호화 키를 확보하지 못했습니다. 영상을 구간별로 재생한 뒤 다시 시도해 주세요.";
                            status(output, 422);
                            return;
                        }
                        headers(output, 200, "Content-Type: application/octet-stream\r\nContent-Length: 16\r\n");
                        output.write(keyBuf, 0, 16);
                    } else {
                        long length = connection.getContentLengthLong();
                        boolean isSegment = segmentIndex.containsKey(upstream);
                        if (!isSegment && length > 0 && expectedBytes < 0 && range.isEmpty()) {
                            expectedBytes = length;
                        }
                        String contentRange = cleanHeader(connection.getHeaderField("Content-Range"));
                        headers(output, code, "Content-Type: " + mime + "\r\n"
                                + (length < 0 ? "" : "Content-Length: " + length + "\r\n")
                                + (contentRange.isEmpty() ? "" : "Content-Range: " + contentRange + "\r\n"));
                        byte[] buffer = new byte[128 * 1024];
                        for (int read; (read = body.read(buffer)) != -1;) {
                            output.write(buffer, 0, read);
                            if (!isSegment) { transferredBytes.addAndGet(read); }
                        }
                        if (isSegment) { completedSegments.incrementAndGet(); }
                    }
                }
                output.flush();
                return;
            } finally {
                connection.disconnect();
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
        return code == 429 || code == 500 || code == 502 || code == 503 || code == 504;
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
                    updated.append(rewriteReferences(line, HLS_URI, upstream, false, true));
                } else if (!line.trim().isEmpty()) {
                    Uri resolved = resolve(upstream, line.trim());
                    if (segments != null && resolved != null) { segments.add(resolved); }
                    updated.append(resolved == null ? line : localUrl(resolved));
                } else {
                    updated.append(line);
                }
                updated.append('\n');
            }
            if (segments != null && !segments.isEmpty()) {
                double parsedDuration = MediaCatalog.parseMediaDuration(original);
                if (parsedDuration > 0) { playlistDurationSec = parsedDuration; }
                totalSegments = segments.size();
                Map<Uri, Integer> indexMap = new HashMap<>(segments.size() * 2);
                for (int i = 0; i < segments.size(); i++) {
                    indexMap.putIfAbsent(segments.get(i), i);
                }
                segmentOrder = segments;
                segmentIndex = indexMap;
                schedulePrefetch(0);
            }
            return updated.toString().getBytes(StandardCharsets.UTF_8);
        }
        if (original.contains("<!DOCTYPE") || original.contains("<ContentProtection")) {
            failure = "보호되었거나 지원하지 않는 재생 목록입니다.";
            return null;
        }
        return rewriteReferences(original, DASH_URI, upstream, true, false).getBytes(StandardCharsets.UTF_8);
    }

    private static String[] narrowMasterPlaylist(String[] lines, Uri upstream, String preferredVariant) {
        if (preferredVariant != null && !preferredVariant.isEmpty()) {
            List<String> out = new ArrayList<>();
            boolean matched = false;
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    int next = i + 1;
                    while (next < lines.length && lines[next].trim().isEmpty()) { next++; }
                    if (next < lines.length && !lines[next].startsWith("#")) {
                        Uri resolved = resolve(upstream, lines[next].trim());
                        if (resolved != null && preferredVariant.equals(resolved.toString())) {
                            out.add(line);
                            out.add(lines[next]);
                            matched = true;
                        }
                        i = next;
                        continue;
                    }
                }
                out.add(line);
            }
            if (matched) { return out.toArray(new String[0]); }
        }
        return selectBestVariantIfSimpleMaster(lines);
    }

    private static String[] selectBestVariantIfSimpleMaster(String[] lines) {
        boolean hasMediaTag = false;
        List<String> headers = new ArrayList<>();
        String bestInf = null;
        String bestUri = null;
        long bestBandwidth = -1;
        int variantCount = 0;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("#EXT-X-MEDIA:")) {
                hasMediaTag = true;
                break;
            }
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                int next = i + 1;
                while (next < lines.length && lines[next].trim().isEmpty()) { next++; }
                if (next < lines.length && !lines[next].startsWith("#")) {
                    variantCount++;
                    Matcher bw = HLS_BANDWIDTH.matcher(line);
                    long bandwidth = bw.find() ? parseLong(bw.group(1)) : 0;
                    if (bandwidth >= bestBandwidth) {
                        bestBandwidth = bandwidth;
                        bestInf = line;
                        bestUri = lines[next];
                    }
                    i = next;
                }
            } else if (variantCount == 0 && !line.trim().isEmpty()) {
                headers.add(line);
            }
        }

        if (hasMediaTag || variantCount < 2 || bestInf == null || bestUri == null) {
            return lines;
        }
        List<String> narrowed = new ArrayList<>(headers.size() + 2);
        narrowed.addAll(headers);
        narrowed.add(bestInf);
        narrowed.add(bestUri);
        return narrowed.toArray(new String[0]);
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
        prefetcher.shutdownNow();
        try { server.close(); } catch (IOException ignored) { }
        for (Socket client : clients) {
            try { client.close(); } catch (IOException ignored) { }
        }
        workers.shutdownNow();
    }
}
