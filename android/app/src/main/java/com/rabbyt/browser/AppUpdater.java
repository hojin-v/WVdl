package com.rabbyt.browser;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import androidx.core.content.FileProvider;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

final class AppUpdater {
    private static final String TAG = "RabbYTBrowser";
    private static final String PREFS = "wvdl_updater";
    private static final String KEY_DISMISSED = "dismissed_version_code";
    private static final int MAX_REDIRECTS = 6;
    private static final long MAX_APK_BYTES = 200L * 1024L * 1024L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static final class ReleaseInfo {
        final int versionCode;
        final String versionName;
        final String commit;
        final String sha256;
        final String apkUrl;
        final String notes;

        ReleaseInfo(int versionCode, String versionName, String commit, String sha256, String apkUrl, String notes) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.commit = commit;
            this.sha256 = sha256;
            this.apkUrl = apkUrl;
            this.notes = notes;
        }
    }

    interface CheckCallback {
        void onResult(ReleaseInfo update);
    }

    interface DownloadCallback {
        void onProgress(int percent, long downloadedBytes, long totalBytes);
        void onFinished(File apkFile, String error, boolean canceled);
    }

    static final class DownloadTask {
        private volatile boolean canceled;
        private volatile HttpURLConnection activeConn;

        void cancel() {
            canceled = true;
            HttpURLConnection conn = activeConn;
            if (conn != null) {
                try { conn.disconnect(); } catch (RuntimeException ignored) { }
            }
        }

        void start(Context context, ReleaseInfo info, DownloadCallback callback) {
            Context appCtx = context.getApplicationContext();
            Thread worker = new Thread(() -> runDownload(appCtx, info, callback), "wvdl-update-dl");
            worker.setDaemon(true);
            worker.start();
        }

        private void runDownload(Context context, ReleaseInfo info, DownloadCallback callback) {
            File dir = new File(context.getCacheDir(), "updates");
            if (!dir.exists() && !dir.mkdirs()) {
                postFinish(callback, null, "업데이트 저장 폴더를 만들지 못했습니다.", false);
                return;
            }
            File part = new File(dir, "WVdl-update.apk.part");
            File target = new File(dir, "WVdl-update.apk");
            if (part.exists()) { part.delete(); }
            if (target.exists()) { target.delete(); }

            HttpURLConnection conn = null;
            try {
                conn = openHttpsWithRedirects(info.apkUrl, 15_000, 30_000);
                activeConn = conn;
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    postFinish(callback, null, "업데이트 서버 응답 오류 · HTTP " + code, false);
                    return;
                }
                long total = conn.getContentLengthLong();
                if (total > MAX_APK_BYTES) {
                    postFinish(callback, null, "업데이트 파일 크기가 비정상적입니다.", false);
                    return;
                }
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                long downloaded = 0L;
                long lastEmit = 0L;
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[64 * 1024];
                    for (int read; (read = in.read(buf)) != -1;) {
                        if (canceled) {
                            part.delete();
                            postFinish(callback, null, "업데이트를 취소했습니다.", true);
                            return;
                        }
                        downloaded += read;
                        if (downloaded > MAX_APK_BYTES) {
                            part.delete();
                            postFinish(callback, null, "업데이트 파일 크기가 허용 한도를 초과했습니다.", false);
                            return;
                        }
                        out.write(buf, 0, read);
                        sha.update(buf, 0, read);
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastEmit >= 150L) {
                            lastEmit = now;
                            int pct = total > 0 ? (int) Math.min(99L, (downloaded * 100L) / total) : -1;
                            long dlSnap = downloaded;
                            MAIN.post(() -> callback.onProgress(pct, dlSnap, total));
                        }
                    }
                    out.flush();
                }
                if (canceled) {
                    part.delete();
                    postFinish(callback, null, "업데이트를 취소했습니다.", true);
                    return;
                }
                if (downloaded <= 0 || (total > 0 && downloaded != total)) {
                    part.delete();
                    postFinish(callback, null, "업데이트 파일이 완전히 내려받아지지 않았습니다.", false);
                    return;
                }
                if (!info.sha256.isEmpty()) {
                    String actual = toHex(sha.digest());
                    if (!actual.equalsIgnoreCase(info.sha256)) {
                        part.delete();
                        postFinish(callback, null, "업데이트 파일 무결성 검증(SHA-256)에 실패했습니다.", false);
                        return;
                    }
                }
                if (!part.renameTo(target)) {
                    part.delete();
                    postFinish(callback, null, "업데이트 파일을 준비하지 못했습니다.", false);
                    return;
                }
                long finalSize = downloaded;
                MAIN.post(() -> callback.onProgress(100, finalSize, finalSize));
                postFinish(callback, target, null, false);
            } catch (IOException | NoSuchAlgorithmException | RuntimeException err) {
                part.delete();
                if (BuildConfig.DEBUG) { Log.i(TAG, "update download failed " + err.getClass().getSimpleName()); }
                postFinish(callback, null, canceled ? "업데이트를 취소했습니다." : "업데이트 파일을 내려받지 못했습니다.", canceled);
            } finally {
                activeConn = null;
                if (conn != null) { conn.disconnect(); }
            }
        }

        private static void postFinish(DownloadCallback callback, File file, String error, boolean canceled) {
            MAIN.post(() -> callback.onFinished(file, error, canceled));
        }
    }

    static void cleanupCache(Context context) {
        File dir = new File(context.getCacheDir(), "updates");
        File[] files = dir.listFiles();
        if (files == null) { return; }
        for (File file : files) {
            if (file.isFile()) { file.delete(); }
        }
    }

    static boolean isDismissed(Context context, int versionCode) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getInt(KEY_DISMISSED, -1) == versionCode;
    }

    static void markDismissed(Context context, int versionCode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_DISMISSED, versionCode)
                .apply();
    }

    static void check(Context context, CheckCallback callback) {
        Thread worker = new Thread(() -> {
            ReleaseInfo found = fetchLatest();
            MAIN.post(() -> callback.onResult(found));
        }, "wvdl-update-check");
        worker.setDaemon(true);
        worker.start();
    }

    private static ReleaseInfo fetchLatest() {
        HttpURLConnection conn = null;
        try {
            conn = openHttpsWithRedirects(BuildConfig.UPDATE_URL, 8_000, 10_000);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) { return null; }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int read; (read = in.read(buf)) != -1;) {
                    if (out.size() + read > 64 * 1024) { return null; }
                    out.write(buf, 0, read);
                }
            }
            JSONObject obj = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            int versionCode = obj.optInt("versionCode", 0);
            String versionName = obj.optString("versionName", "").trim();
            String commit = obj.optString("commit", "").trim();
            String sha256 = obj.optString("sha256", "").trim();
            String apkUrl = obj.optString("apkUrl", "").trim();
            String notes = obj.optString("notes", "").trim();

            if (versionCode <= BuildConfig.VERSION_CODE) { return null; }
            if (!isAllowedUpdateUrl(apkUrl)) { return null; }
            if (versionName.isEmpty()) { versionName = "0.1." + versionCode; }
            return new ReleaseInfo(versionCode, versionName, commit, sha256, apkUrl, notes);
        } catch (IOException | JSONException | RuntimeException err) {
            if (BuildConfig.DEBUG) { Log.i(TAG, "update check skipped " + err.getClass().getSimpleName()); }
            return null;
        } finally {
            if (conn != null) { conn.disconnect(); }
        }
    }

    static boolean isAllowedUpdateUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) { return false; }
        Uri uri = Uri.parse(rawUrl);
        if (!"https".equalsIgnoreCase(uri.getScheme())) { return false; }
        String host = uri.getHost();
        if (host == null) { return false; }
        String lower = host.toLowerCase(Locale.ROOT);
        return lower.equals("github.com")
                || lower.endsWith(".github.com")
                || lower.equals("githubusercontent.com")
                || lower.endsWith(".githubusercontent.com");
    }

    private static HttpURLConnection openHttpsWithRedirects(String startUrl, int connectMs, int readMs) throws IOException {
        String current = startUrl;
        for (int hops = 0; hops < MAX_REDIRECTS; hops++) {
            if (!isAllowedUpdateUrl(current)) {
                throw new IOException("Disallowed update host");
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("User-Agent", "WVdl/" + BuildConfig.VERSION_NAME);
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) { throw new IOException("Empty redirect"); }
                current = URI.create(current).resolve(loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    static boolean canInstallPackages(Context context) {
        return context.getPackageManager().canRequestPackageInstalls();
    }

    static Intent unknownSourcesIntent(Context context) {
        return new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.getPackageName()));
    }

    static void installApk(Context context, File apkFile) {
        Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", apkFile);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return sb.toString();
    }
}
