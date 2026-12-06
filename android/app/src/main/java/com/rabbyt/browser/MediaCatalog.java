package com.rabbyt.browser;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MediaCatalog {
    private static final int MAX_ITEMS = 60;
    private static final Pattern HLS_RESOLUTION = Pattern.compile("\\bRESOLUTION=(\\d+)x(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HLS_AVG_BW = Pattern.compile("\\bAVERAGE-BANDWIDTH=(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HLS_BW = Pattern.compile("\\bBANDWIDTH=(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HLS_FPS = Pattern.compile("\\bFRAME-RATE=([0-9.]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HLS_EXTINF = Pattern.compile("^#EXTINF:([0-9.]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HLS_MEDIA_URI = Pattern.compile("\\bURI=\"([^\"]+)\"");
    private static final Pattern AD_CHUNK_MP4 = Pattern.compile(
            "(?:(?:^|/)_?[0-9]+_[A-Za-z0-9_-]+_[0-9]{10}\\.mp4|-noaudio/|/fh_heatmap_preview|300x250|300x100)",
            Pattern.CASE_INSENSITIVE);

    static final class QualityOption {
        final Uri uri;
        final String kind;
        final String referrer;
        final String selectedVariant;
        final int width;
        final int height;
        final long bandwidth;
        final double fps;
        double durationSec;

        QualityOption(Uri uri, String kind, String referrer, String selectedVariant,
                      int width, int height, long bandwidth, double fps, double durationSec) {
            this.uri = uri;
            this.kind = kind;
            this.referrer = referrer == null ? "" : referrer;
            this.selectedVariant = selectedVariant == null ? "" : selectedVariant;
            this.width = width;
            this.height = height;
            this.bandwidth = bandwidth;
            this.fps = fps;
            this.durationSec = durationSec;
        }

        MediaSource toMediaSource(boolean observed) {
            return new MediaSource(uri, kind, referrer, observed, selectedVariant);
        }

        String shortResolution() {
            if (height > 0) { return height + "p"; }
            if (bandwidth > 0) { return formatBitrate(bandwidth); }
            return kind;
        }

        String displayLabel(boolean isBest, boolean singleOption) {
            StringBuilder sb = new StringBuilder();
            if (isBest) {
                sb.append(singleOption ? "★ 최고 사양 (원본)" : "★ 최고 화질");
                if (height > 0) {
                    sb.append(" · ").append(height).append("p");
                    if (width > 0) { sb.append(" (").append(width).append("×").append(height).append(")"); }
                } else {
                    sb.append(" · ").append(kind);
                }
            } else if (height > 0) {
                sb.append(height).append("p");
                if (width > 0) { sb.append(" (").append(width).append("×").append(height).append(")"); }
            } else {
                sb.append(kind);
            }
            List<String> details = new ArrayList<>();
            if (fps >= 45) { details.add(Math.round(fps) + "fps"); }
            if (bandwidth > 0) { details.add(formatBitrate(bandwidth)); }
            if (durationSec > 0 && bandwidth > 0) {
                long estBytes = (long) ((bandwidth / 8.0) * durationSec);
                if (estBytes >= 1024 * 1024) { details.add("약 " + formatBytes(estBytes)); }
            } else if (singleOption && durationSec > 0) {
                details.add(formatDuration(durationSec));
            }
            if (!details.isEmpty()) {
                sb.append("\n   ").append(String.join(" · ", details));
            }
            return sb.toString();
        }
    }

    static final class MediaItem {
        final String id;
        final Uri primaryUri;
        final String kind;
        String referrer;
        boolean isMainFrame;
        boolean observed;
        double durationSec;
        int videoWidth;
        int videoHeight;
        final List<QualityOption> qualities = new ArrayList<>();
        final Set<Uri> memberUris = new HashSet<>();

        MediaItem(String id, Uri primaryUri, String kind, String referrer, boolean isMainFrame, boolean observed) {
            this.id = id;
            this.primaryUri = primaryUri;
            this.kind = kind;
            this.referrer = referrer == null ? "" : referrer;
            this.isMainFrame = isMainFrame;
            this.observed = observed;
            this.memberUris.add(primaryUri);
        }

        boolean isLikelyAd() {
            String full = primaryUri.toString();
            if (AD_CHUNK_MP4.matcher(full).find()) { return true; }
            if (!"HLS".equals(kind) && !"DASH".equals(kind) && durationSec > 0 && durationSec < 15) { return true; }
            return false;
        }

        boolean isStream() {
            return "HLS".equals(kind) || "DASH".equals(kind);
        }

        int bestHeight() {
            int best = videoHeight;
            for (QualityOption q : qualities) {
                if (q.height > best) { best = q.height; }
            }
            return best;
        }

        List<QualityOption> effectiveQualities() {
            if (!qualities.isEmpty()) {
                for (QualityOption q : qualities) {
                    if (q.durationSec <= 0 && durationSec > 0) { q.durationSec = durationSec; }
                }
                return qualities;
            }
            return List.of(new QualityOption(primaryUri, kind, referrer, "", videoWidth, videoHeight, 0, 0, durationSec));
        }

        String overlayBadge() {
            List<String> parts = new ArrayList<>();
            if (durationSec > 0) { parts.add(formatDuration(durationSec)); }
            int maxH = bestHeight();
            if (qualities.size() >= 2) {
                parts.add((maxH > 0 ? "최대 " + maxH + "p" : "다중 화질") + " (" + qualities.size() + "개)");
            } else if (maxH > 0) {
                parts.add(maxH + "p");
            } else {
                parts.add(kind);
            }
            return "추출 · " + String.join(" · ", parts);
        }

        String listLabel() {
            StringBuilder sb = new StringBuilder();
            if (isStream() && !isLikelyAd()) { sb.append("★ "); }
            sb.append(kind).append(" · ").append(primaryUri.getHost());
            int maxH = bestHeight();
            if (qualities.size() >= 2) {
                sb.append(" · 최대 ").append(maxH > 0 ? maxH + "p" : "").append(" (").append(qualities.size()).append("개 화질)");
            } else if (maxH > 0) {
                sb.append(" · ").append(maxH).append("p");
            }
            if (durationSec > 0) { sb.append(" · ").append(formatDuration(durationSec)); }
            String tail = shortPath(primaryUri);
            if (!tail.isEmpty()) { sb.append("\n   ").append(tail); }
            return sb.toString();
        }
    }

    private final LinkedHashMap<Uri, MediaItem> items = new LinkedHashMap<>();
    private final List<VideoMeta> frameVideos = new ArrayList<>();
    private int nextId = 1;

    private static final class VideoMeta {
        final String frameUrl;
        final boolean isMainFrame;
        final int width;
        final int height;
        final double durationSec;
        final String src;

        VideoMeta(String frameUrl, boolean isMainFrame, int width, int height, double durationSec, String src) {
            this.frameUrl = frameUrl;
            this.isMainFrame = isMainFrame;
            this.width = width;
            this.height = height;
            this.durationSec = durationSec;
            this.src = src;
        }
    }

    void clear() {
        items.clear();
        frameVideos.clear();
        nextId = 1;
    }

    int count() {
        return items.size();
    }

    int primaryCount() {
        int c = 0;
        for (MediaItem item : items.values()) {
            if (!item.isLikelyAd()) { c++; }
        }
        return c > 0 ? c : items.size();
    }

    MediaItem findById(String id) {
        if (id == null) { return null; }
        for (MediaItem item : items.values()) {
            if (id.equals(item.id)) { return item; }
        }
        return null;
    }

    List<MediaItem> sortedItems() {
        List<MediaItem> list = new ArrayList<>(items.values());
        list.sort((a, b) -> {
            int ad = Boolean.compare(a.isLikelyAd(), b.isLikelyAd());
            if (ad != 0) { return ad; }
            int stream = Boolean.compare(b.isStream(), a.isStream());
            if (stream != 0) { return stream; }
            int multi = Boolean.compare(b.qualities.size() >= 2, a.qualities.size() >= 2);
            if (multi != 0) { return multi; }
            int dur = Double.compare(b.durationSec, a.durationSec);
            if (dur != 0) { return dur; }
            return Boolean.compare(b.observed, a.observed);
        });
        return list;
    }

    MediaItem recordPlaylist(Uri uri, String kind, String referrer, boolean isMainFrame, String body) {
        if (uri == null || kind == null || kind.isEmpty()) { return null; }
        List<QualityOption> parsedVariants = "HLS".equals(kind) ? parseMasterVariants(uri, body, referrer) : List.of();
        double parsedDuration = ("HLS".equals(kind) && parsedVariants.isEmpty()) ? parseMediaDuration(body) : 0;

        // If this is a child variant of an already-known master playlist, enrich the master instead of duplicating.
        if (parsedVariants.isEmpty()) {
            MediaItem parent = findOwnerMaster(uri);
            if (parent != null) {
                if (parsedDuration > 0 && parent.durationSec <= 0) {
                    parent.durationSec = parsedDuration;
                    for (QualityOption q : parent.qualities) { q.durationSec = parsedDuration; }
                }
                if (referrer != null && !referrer.isEmpty() && parent.referrer.isEmpty()) {
                    parent.referrer = referrer;
                }
                parent.observed = true;
                applyKnownVideoMeta(parent);
                return parent;
            }
        }

        // If this is a master playlist, absorb any previously seen child variant or media track items.
        double absorbedDuration = parsedDuration;
        int absorbedW = 0;
        int absorbedH = 0;
        List<Uri> mediaTrackUris = ("HLS".equals(kind) && !parsedVariants.isEmpty())
                ? parseMasterMediaUris(uri, body) : List.of();
        if (!parsedVariants.isEmpty()) {
            Set<Uri> childUris = new HashSet<>(mediaTrackUris);
            for (QualityOption q : parsedVariants) {
                childUris.add(q.uri);
                if (!q.selectedVariant.isEmpty()) {
                    Uri sv = MediaSource.httpUri(q.selectedVariant);
                    if (sv != null) { childUris.add(sv); }
                }
            }
            List<Uri> toRemove = new ArrayList<>();
            for (MediaItem existing : items.values()) {
                if (!existing.primaryUri.equals(uri) && childUris.contains(existing.primaryUri)) {
                    if (existing.durationSec > absorbedDuration) { absorbedDuration = existing.durationSec; }
                    if (existing.videoHeight > absorbedH) {
                        absorbedW = existing.videoWidth;
                        absorbedH = existing.videoHeight;
                    }
                    toRemove.add(existing.primaryUri);
                }
            }
            for (Uri rem : toRemove) { items.remove(rem); }
        }

        MediaItem item = items.get(uri);
        if (item == null) {
            if (items.size() >= MAX_ITEMS) { evictOne(); }
            item = new MediaItem("m" + (nextId++), uri, kind, referrer, isMainFrame, true);
            items.put(uri, item);
        } else {
            item.observed = true;
            if (referrer != null && !referrer.isEmpty()) { item.referrer = referrer; }
            item.isMainFrame = isMainFrame;
        }
        if (absorbedDuration > 0) { item.durationSec = absorbedDuration; }
        if (absorbedH > item.videoHeight) {
            item.videoWidth = absorbedW;
            item.videoHeight = absorbedH;
        }
        if (!parsedVariants.isEmpty()) {
            item.qualities.clear();
            for (QualityOption q : parsedVariants) {
                if (item.durationSec > 0) { q.durationSec = item.durationSec; }
                item.qualities.add(q);
                item.memberUris.add(q.uri);
                if (!q.selectedVariant.isEmpty()) {
                    Uri sv = MediaSource.httpUri(q.selectedVariant);
                    if (sv != null) { item.memberUris.add(sv); }
                }
            }
            item.memberUris.addAll(mediaTrackUris);
        }
        applyKnownVideoMeta(item);
        return item;
    }

    MediaItem recordCandidate(Uri uri, String kind, String referrer, boolean isMainFrame, boolean observed, boolean preferReferrer) {
        if (uri == null || kind == null || kind.isEmpty()) { return null; }
        MediaItem owner = findOwnerMaster(uri);
        if (owner != null) {
            owner.observed |= observed;
            if (preferReferrer && referrer != null && !referrer.isEmpty()) { owner.referrer = referrer; }
            return owner;
        }
        MediaItem existing = items.get(uri);
        if (existing != null) {
            if (!existing.observed && observed) { existing.observed = true; }
            if ((preferReferrer || existing.referrer.isEmpty()) && referrer != null && !referrer.isEmpty()) {
                existing.referrer = referrer;
            }
            return existing;
        }
        if (items.size() >= MAX_ITEMS) { evictOne(); }
        MediaItem created = new MediaItem("m" + (nextId++), uri, kind, referrer, isMainFrame, observed);
        items.put(uri, created);
        applyKnownVideoMeta(created);
        return created;
    }

    void recordVideoMeta(String frameUrl, boolean isMainFrame, int width, int height, double durationSec, String src) {
        if (width <= 0 && height <= 0 && durationSec <= 0) { return; }
        VideoMeta meta = new VideoMeta(frameUrl == null ? "" : frameUrl, isMainFrame, width, height, durationSec, src == null ? "" : src);
        frameVideos.removeIf(v -> v.frameUrl.equals(meta.frameUrl) && v.src.equals(meta.src));
        if (frameVideos.size() >= 30) { frameVideos.remove(0); }
        frameVideos.add(meta);
        for (MediaItem item : items.values()) {
            applyVideoMetaToItem(item, meta);
        }
    }

    private void applyKnownVideoMeta(MediaItem item) {
        for (VideoMeta meta : frameVideos) {
            applyVideoMetaToItem(item, meta);
        }
    }

    private static void applyVideoMetaToItem(MediaItem item, VideoMeta meta) {
        boolean sameSrc = !meta.src.isEmpty() && meta.src.equals(item.primaryUri.toString());
        boolean sameFrame = !meta.frameUrl.isEmpty() && meta.frameUrl.equals(item.referrer);
        if (!sameSrc && !(sameFrame && item.isStream())) { return; }
        // If both have durations and they differ wildly (>15s), they are different videos in the same frame (e.g. main vs ad).
        if (!sameSrc && item.durationSec > 0 && meta.durationSec > 0 && Math.abs(item.durationSec - meta.durationSec) > 15.0) {
            return;
        }
        if (meta.height > item.videoHeight && meta.width > 0) {
            item.videoWidth = meta.width;
            item.videoHeight = meta.height;
        }
        if (meta.durationSec > 0 && item.durationSec <= 0) {
            item.durationSec = meta.durationSec;
            for (QualityOption q : item.qualities) { q.durationSec = meta.durationSec; }
        }
    }

    private MediaItem findOwnerMaster(Uri uri) {
        for (MediaItem item : items.values()) {
            if (!item.qualities.isEmpty() && item.memberUris.contains(uri)) {
                return item;
            }
        }
        return null;
    }

    private void evictOne() {
        Uri victim = null;
        for (MediaItem item : items.values()) {
            if (item.isLikelyAd()) { victim = item.primaryUri; break; }
        }
        if (victim == null) {
            for (MediaItem item : items.values()) {
                if (!item.isStream()) { victim = item.primaryUri; break; }
            }
        }
        if (victim == null) { victim = items.keySet().iterator().next(); }
        items.remove(victim);
    }

    JSONArray toOverlayJson() {
        JSONArray array = new JSONArray();
        for (MediaItem item : sortedItems()) {
            if (item.isLikelyAd()) { continue; }
            try {
                JSONObject obj = new JSONObject();
                obj.put("id", item.id);
                obj.put("url", item.primaryUri.toString());
                obj.put("host", item.primaryUri.getHost());
                obj.put("kind", item.kind);
                obj.put("referrer", item.referrer);
                obj.put("isMainFrame", item.isMainFrame);
                obj.put("duration", item.durationSec);
                obj.put("height", item.bestHeight());
                obj.put("qualityCount", Math.max(1, item.qualities.size()));
                obj.put("badge", item.overlayBadge());
                obj.put("primary", item.isStream());
                array.put(obj);
            } catch (JSONException ignored) { }
        }
        return array;
    }

    static List<QualityOption> parseMasterVariants(Uri masterUri, String body, String referrer) {
        if (body == null || !body.contains("#EXT-X-STREAM-INF:")) { return List.of(); }
        String[] lines = body.split("\\R");
        boolean hasSeparateAudio = false;
        for (String line : lines) {
            if (line.startsWith("#EXT-X-MEDIA:") && line.toUpperCase(Locale.ROOT).contains("TYPE=AUDIO")) {
                hasSeparateAudio = true;
                break;
            }
        }
        List<QualityOption> result = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF:")) { continue; }
            int next = i + 1;
            while (next < lines.length && lines[next].trim().isEmpty()) { next++; }
            if (next >= lines.length || lines[next].trim().startsWith("#")) { continue; }
            Uri variantUri = resolve(masterUri, lines[next].trim());
            i = next;
            if (variantUri == null) { continue; }

            int width = 0, height = 0;
            Matcher res = HLS_RESOLUTION.matcher(line);
            if (res.find()) {
                width = parseInt(res.group(1));
                height = parseInt(res.group(2));
            }
            long avgBw = 0;
            Matcher ab = HLS_AVG_BW.matcher(line);
            if (ab.find()) { avgBw = parseLong(ab.group(1)); }
            long bw = 0;
            Matcher b = HLS_BW.matcher(line);
            if (b.find()) { bw = parseLong(b.group(1)); }
            long effectiveBw = avgBw > 0 ? avgBw : bw;
            double fps = 0;
            Matcher f = HLS_FPS.matcher(line);
            if (f.find()) { fps = parseDouble(f.group(1)); }

            String dedupeKey = variantUri.toString();
            if (!seenKeys.add(dedupeKey)) { continue; }

            if (hasSeparateAudio) {
                result.add(new QualityOption(masterUri, "HLS", referrer, variantUri.toString(), width, height, effectiveBw, fps, 0));
            } else {
                result.add(new QualityOption(variantUri, "HLS", referrer, "", width, height, effectiveBw, fps, 0));
            }
        }
        result.sort(Comparator.comparingInt((QualityOption q) -> q.height).reversed()
                .thenComparing(Comparator.comparingLong((QualityOption q) -> q.bandwidth).reversed()));
        return result;
    }

    static List<Uri> parseMasterMediaUris(Uri masterUri, String body) {
        if (masterUri == null || body == null || !body.contains("#EXT-X-MEDIA:")) { return List.of(); }
        Set<Uri> out = new HashSet<>();
        for (String rawLine : body.split("\\R")) {
            String line = rawLine.trim();
            if (!line.startsWith("#EXT-X-MEDIA:")) { continue; }
            Matcher m = HLS_MEDIA_URI.matcher(line);
            if (!m.find()) { continue; }
            Uri resolved = resolve(masterUri, m.group(1).trim());
            if (resolved != null) { out.add(resolved); }
        }
        return new ArrayList<>(out);
    }

    static double parseMediaDuration(String body) {
        if (body == null || body.isEmpty()) { return 0; }
        double total = 0;
        for (String line : body.split("\\R")) {
            Matcher m = HLS_EXTINF.matcher(line.trim());
            if (m.find()) {
                total += parseDouble(m.group(1));
            }
        }
        return total;
    }

    static String formatDuration(double seconds) {
        long total = Math.max(0, Math.round(seconds));
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        if (h > 0) { return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s); }
        return String.format(Locale.ROOT, "%d:%02d", m, s);
    }

    static String formatBitrate(long bps) {
        if (bps >= 1_000_000) { return String.format(Locale.ROOT, "%.1f Mbps", bps / 1_000_000.0); }
        return Math.round(bps / 1000.0) + " Kbps";
    }

    static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        return Math.round(bytes / (1024.0 * 1024.0)) + " MB";
    }

    static String shortPath(Uri uri) {
        List<String> segments = uri.getPathSegments();
        if (segments == null || segments.isEmpty()) { return ""; }
        int size = segments.size();
        String tail = size >= 2 ? segments.get(size - 2) + "/" + segments.get(size - 1) : segments.get(size - 1);
        return tail.length() > 36 ? tail.substring(tail.length() - 36) : tail;
    }

    private static Uri resolve(Uri base, String text) {
        try { return MediaSource.httpUri(URI.create(base.toString()).resolve(text).toString()); }
        catch (IllegalArgumentException ignored) { return null; }
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { return 0; }
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (NumberFormatException ignored) { return 0; }
    }

    private static double parseDouble(String s) {
        try { return Double.parseDouble(s); } catch (NumberFormatException ignored) { return 0; }
    }
}
