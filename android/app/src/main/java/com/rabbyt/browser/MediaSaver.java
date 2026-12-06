package com.rabbyt.browser;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegKitConfig;
import com.arthenica.ffmpegkit.FFmpegSession;
import com.arthenica.ffmpegkit.FFprobeKit;
import com.arthenica.ffmpegkit.LogRedirectionStrategy;
import com.arthenica.ffmpegkit.MediaInformation;
import com.arthenica.ffmpegkit.ReturnCode;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;

final class MediaSaver {
    interface Listener {
        void onProgress(int percent, long processedSec, long totalSec, long etaSec);
        void onFinished(String filename, String error, boolean canceled);
    }

    private final Context context;
    private final Executor worker;
    private final Listener listener;
    private volatile long sessionId = -1;
    private volatile MediaTransport activeTransport;
    private volatile boolean canceled;

    MediaSaver(Context context, Executor worker, Listener listener) {
        this.context = context.getApplicationContext();
        this.worker = worker;
        this.listener = listener;
    }

    void save(MediaSource source, String userAgent, MediaCapture.Snapshot capture, double knownDurationSec) {
        worker.execute(() -> {
            if (canceled) {
                listener.onFinished(null, "저장을 취소했습니다.", true);
                return;
            }
            File file = null;
            MediaTransport transport = null;
            try {
                file = File.createTempFile("rb-media-", ".mkv", context.getCacheDir());
                File input = file;
                transport = new MediaTransport(userAgent, source.referrer(), source.selectedVariant(), capture);
                activeTransport = transport;
                MediaTransport relay = transport;
                FFmpegKitConfig.setLogRedirectionStrategy(LogRedirectionStrategy.NEVER_PRINT_LOGS);
                List<String> args = arguments(relay.localUrl(source.uri()), source.kind(), input);
                final long[] startMs = {0L};
                final long[] lastEmitMs = {0L};
                final double[] smoothedEta = {-1.0};
                FFmpegSession session = FFmpegKit.executeWithArgumentsAsync(args.toArray(new String[0]), result ->
                        worker.execute(() -> {
                            activeTransport = null;
                            try (relay) { finish(source, input, result, relay.failure()); }
                        }), null,
                        stats -> {
                            if (canceled) { return; }
                            long now = SystemClock.elapsedRealtime();
                            if (startMs[0] == 0L) { startMs[0] = now; }
                            if (now - lastEmitMs[0] < 650L) { return; }
                            lastEmitMs[0] = now;

                            double processedSec = Math.max(0.0, stats.getTime() / 1000.0);
                            double totalSec = relay.playlistDurationSec() > 0 ? relay.playlistDurationSec() : knownDurationSec;

                            double fraction = -1.0;
                            if (totalSec > 0) {
                                fraction = Math.max(0.0, Math.min(0.99, processedSec / totalSec));
                            } else if (relay.totalSegments() > 0) {
                                fraction = Math.max(0.0, Math.min(0.99, (double) relay.completedSegments() / relay.totalSegments()));
                            } else if (relay.expectedBytes() > 0) {
                                fraction = Math.max(0.0, Math.min(0.99, (double) relay.transferredBytes() / relay.expectedBytes()));
                            }

                            int percent = fraction >= 0 ? (int) Math.round(fraction * 100.0) : -1;
                            long etaSec = -1L;
                            double elapsedSec = (now - startMs[0]) / 1000.0;
                            if (fraction >= 0.015 && elapsedSec >= 2.0) {
                                double rawEta = elapsedSec * (1.0 - fraction) / fraction;
                                smoothedEta[0] = smoothedEta[0] < 0 ? rawEta : (smoothedEta[0] * 0.7 + rawEta * 0.3);
                                etaSec = Math.max(1L, Math.round(smoothedEta[0]));
                            }
                            listener.onProgress(percent, Math.round(processedSec), totalSec > 0 ? Math.round(totalSec) : 0L, etaSec);
                        });
                sessionId = session.getSessionId();
                if (canceled) {
                    FFmpegKit.cancel(sessionId);
                    relay.close();
                }
            } catch (IOException | RuntimeException | LinkageError failure) {
                activeTransport = null;
                if (transport != null) { transport.close(); }
                if (file != null) { file.delete(); }
                if (BuildConfig.DEBUG) { Log.i("RabbYTBrowser", "start failed " + failure.getClass().getSimpleName()); }
                listener.onFinished(null, canceled ? "저장을 취소했습니다." : "미디어 다운로드를 시작하지 못했습니다.", canceled);
            }
        });
    }

    void cancel() {
        canceled = true;
        long current = sessionId;
        if (current >= 0) { FFmpegKit.cancel(current); }
        MediaTransport relay = activeTransport;
        if (relay != null) { relay.close(); }
    }

    private void finish(MediaSource source, File file, FFmpegSession result, String transportFailure) {
        try {
            if (canceled || ReturnCode.isCancel(result.getReturnCode())) {
                listener.onFinished(null, "저장을 취소했습니다.", true);
                return;
            }
            if (!ReturnCode.isSuccess(result.getReturnCode())) {
                if (BuildConfig.DEBUG) {
                    String out = result.getOutput();
                    if (out != null && out.length() > 600) { out = out.substring(out.length() - 600); }
                    Log.i("RabbYTBrowser", "ffmpeg failed rc=" + result.getReturnCode() + " out=" + out);
                }
                listener.onFinished(null, transportFailure.isEmpty() ? downloadError(result.getOutput()) : transportFailure, false);
                return;
            }
            MediaInformation info = FFprobeKit.getMediaInformation(file.getAbsolutePath()).getMediaInformation();
            boolean hasVideo = info != null && info.getStreams().stream().anyMatch(stream -> "video".equals(stream.getType()));
            boolean hasAudio = info != null && info.getStreams().stream().anyMatch(stream -> "audio".equals(stream.getType()));
            if ((!hasVideo && !hasAudio) || file.length() == 0) {
                listener.onFinished(null, "재생할 수 있는 영상이나 음원 데이터를 찾지 못했습니다.", false);
                return;
            }
            if (BuildConfig.DEBUG) {
                Log.i("RabbYTBrowser", "validated " + source.uri().getHost() + " duration=" + info.getDuration()
                        + " bytes=" + file.length() + " video=" + hasVideo + " audio=" + hasAudio);
            }
            String basename = source.uri().getHost() + "-"
                    + new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date());
            String filename = basename + (hasVideo ? ".mkv" : ".mka");
            publish(file, filename, hasVideo ? "video/x-matroska" : "audio/x-matroska");
            listener.onFinished(filename, null, false);
        } catch (IOException | RuntimeException | LinkageError failure) {
            listener.onFinished(null, canceled ? "저장을 취소했습니다." : "파일을 확인하거나 다운로드 폴더에 저장하지 못했습니다.", canceled);
        } finally {
            file.delete();
        }
    }

    private void publish(File file, String filename, String mime) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues row = new ContentValues();
        row.put(MediaStore.Downloads.DISPLAY_NAME, filename);
        row.put(MediaStore.Downloads.MIME_TYPE, mime);
        row.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/WVdl");
        row.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri destination = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, row);
        if (destination == null) { throw new IOException("MediaStore insert"); }

        boolean published = false;
        try {
            try (OutputStream output = resolver.openOutputStream(destination, "w")) {
                if (output == null) { throw new IOException("MediaStore output"); }
                try (var input = Files.newInputStream(file.toPath())) {
                    byte[] buffer = new byte[128 * 1024];
                    for (int length; (length = input.read(buffer)) != -1;) {
                        if (canceled) { throw new IOException("Canceled"); }
                        output.write(buffer, 0, length);
                    }
                }
            }
            if (canceled) { throw new IOException("Canceled"); }
            row.clear();
            row.put(MediaStore.Downloads.IS_PENDING, 0);
            if (resolver.update(destination, row, null, null) != 1) { throw new IOException("MediaStore publish"); }
            published = true;
        } finally {
            if (!published) { resolver.delete(destination, null, null); }
        }
    }

    private static List<String> arguments(String address, String kind, File output) {
        List<String> args = new ArrayList<>();
        args.addAll(List.of("-nostdin", "-hide_banner", "-y", "-xerror", "-loglevel", "warning",
                "-protocol_whitelist", "http,tcp,crypto", "-rw_timeout", "90000000"));
        if ("HLS".equals(kind)) {
            args.addAll(List.of("-allowed_extensions", "ALL"));
        }
        args.addAll(List.of("-i", address, "-map", "0:v:0?", "-map", "0:a:0?",
                "-c", "copy", "-map_metadata", "-1", "-f", "matroska", output.getAbsolutePath()));
        return args;
    }

    private static String downloadError(String output) {
        String lines = output == null ? "" : output.toLowerCase(Locale.ROOT);
        for (int status : new int[]{401, 403, 404, 410, 429, 451, 502, 503}) {
            if (lines.contains("http error " + status) || lines.contains("server returned " + status)) {
                return "미디어 서버 응답 · HTTP " + status;
            }
        }
        if (lines.contains("sample-aes") || lines.contains("drm")) { return "보호된 스트림입니다."; }
        if (lines.contains("timed out") || lines.contains("connection reset") || lines.contains("tls")) {
            return "미디어 서버 연결이 끊겼습니다.";
        }
        return "미디어 스트림을 받아 완성된 파일을 만들지 못했습니다.";
    }
}
