package com.rabbyt.browser;

import android.net.Uri;
import java.util.Locale;
import java.util.regex.Pattern;

final class MediaSource {
    private final Uri uri;
    private final String kind;
    private final String referrer;
    private final boolean observed;
    private final String selectedVariant;

    MediaSource(Uri uri, String kind, String referrer, boolean observed) {
        this(uri, kind, referrer, observed, "");
    }

    MediaSource(Uri uri, String kind, String referrer, boolean observed, String selectedVariant) {
        this.uri = uri;
        this.kind = kind;
        this.referrer = referrer == null ? "" : referrer;
        this.observed = observed;
        this.selectedVariant = selectedVariant == null ? "" : selectedVariant;
    }

    Uri uri() { return uri; }
    String kind() { return kind; }
    String referrer() { return referrer; }
    boolean observed() { return observed; }
    String selectedVariant() { return selectedVariant; }

    private static final Pattern SPLIT_FILE = Pattern.compile(
            "(?:^|[/_-])(?:init|segment|chunk|frag)(?:[/_.-]|[0-9]|$)", Pattern.CASE_INSENSITIVE);

    static Uri httpUri(String text) {
        if (text == null || text.length() > 16384 || text.chars().anyMatch(c -> c <= 32 || c == 127)) {
            return null;
        }
        Uri uri = Uri.parse(text);
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getHost().isEmpty() || uri.getEncodedUserInfo() != null) {
            return null;
        }
        return uri.buildUpon().fragment(null).build();
    }

    static String kind(Uri uri, String contentType) {
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        String extension = path.substring(path.lastIndexOf('.') + 1);
        String mime = contentType == null ? "" : contentType.split(";", 2)[0].toLowerCase(Locale.ROOT);
        if (mime.startsWith("text/html") || mime.startsWith("image/") || mime.equals("application/xhtml+xml")) {
            return "";
        }
        if (extension.equals("m3u8") || extension.equals("m3u") || mime.endsWith("mpegurl")) { return "HLS"; }
        if (extension.equals("mpd") || mime.equals("application/dash+xml")) { return "DASH"; }
        if (mime.equals("video/mp2t") || SPLIT_FILE.matcher(path).find()) { return ""; }
        return switch (extension) {
            case "ts", "m4s", "cmfa", "cmfv", "gif", "png", "jpg", "jpeg", "webp", "svg", "ico" -> "";
            case "mp4", "m4v", "m4a", "mov", "webm", "ogv", "ogg", "mkv", "mp3", "aac", "flac", "wav" ->
                    extension.toUpperCase(Locale.ROOT);
            default -> mime.startsWith("video/") || mime.startsWith("audio/") ? "미디어" : "";
        };
    }

    static String referrer(String raw, Uri target) {
        Uri source = httpUri(raw);
        if (source == null || ("https".equals(source.getScheme()) && "http".equals(target.getScheme()))) { return ""; }
        Uri.Builder origin = new Uri.Builder().scheme(source.getScheme()).encodedAuthority(source.getEncodedAuthority());
        if (source.getScheme().equals(target.getScheme()) && source.getEncodedAuthority().equals(target.getEncodedAuthority())) {
            return origin.encodedPath(source.getEncodedPath()).encodedQuery(source.getEncodedQuery()).build().toString();
        }
        return origin.path("/").build().toString();
    }
}
