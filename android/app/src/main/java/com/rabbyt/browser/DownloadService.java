package com.rabbyt.browser;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DownloadService extends Service {
    private static final String TAG = "RabbYTBrowser";
    private static final String CHANNEL_PROGRESS = "wvdl_progress";
    private static final String CHANNEL_RESULT = "wvdl_result";
    private static final int NOTIF_PROGRESS_ID = 1001;
    private static final int NOTIF_RESULT_BASE = 2000;

    static final String ACTION_PUMP = "com.rabbyt.browser.action.PUMP";
    static final String ACTION_CANCEL_CURRENT = "com.rabbyt.browser.action.CANCEL_CURRENT";
    static final String ACTION_CANCEL_ALL = "com.rabbyt.browser.action.CANCEL_ALL";

    enum JobState { QUEUED, RUNNING, DONE, FAILED, CANCELED }

    static final class Job {
        final int id;
        final String title;
        final String qualityLabel;
        final MediaSource source;
        final String userAgent;
        final MediaCapture.Snapshot capture;
        final double knownDurationSec;

        volatile JobState state = JobState.QUEUED;
        volatile int percent = -1;
        volatile long processedSec;
        volatile long totalSec;
        volatile long etaSec = -1;
        volatile String filename;
        volatile String error;

        Job(int id, String title, String qualityLabel, MediaSource source,
            String userAgent, MediaCapture.Snapshot capture, double knownDurationSec) {
            this.id = id;
            this.title = title;
            this.qualityLabel = qualityLabel;
            this.source = source;
            this.userAgent = userAgent;
            this.capture = capture;
            this.knownDurationSec = knownDurationSec;
            this.totalSec = knownDurationSec > 0 ? Math.round(knownDurationSec) : 0;
        }

        String displayTitle() {
            String prefix = qualityLabel == null || qualityLabel.isEmpty() ? "" : "[" + qualityLabel + "] ";
            return prefix + title;
        }

        String progressSummary() {
            if (state == JobState.QUEUED) { return "대기 중"; }
            if (state == JobState.DONE) { return filename == null ? "저장 완료" : "저장 완료 · " + filename; }
            if (state == JobState.FAILED) { return error == null ? "저장 실패" : error; }
            if (state == JobState.CANCELED) { return "취소됨"; }
            if (percent >= 0) {
                StringBuilder sb = new StringBuilder();
                sb.append(percent).append("%");
                if (etaSec > 0) {
                    sb.append(" · ").append(formatEta(etaSec));
                } else {
                    sb.append(" · 남은 시간 계산 중");
                }
                if (totalSec > 0) {
                    sb.append(" · ").append(MediaCatalog.formatDuration(processedSec))
                            .append(" / ").append(MediaCatalog.formatDuration(totalSec));
                }
                return sb.toString();
            }
            if (processedSec > 0) {
                return "저장 중 · " + MediaCatalog.formatDuration(processedSec) + " 분량";
            }
            return "미디어 서버에 연결 중…";
        }
    }

    interface Listener {
        void onQueueChanged(List<Job> jobs);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final Object LOCK = new Object();
    private static final List<Job> JOBS = new ArrayList<>();
    private static final Set<Listener> LISTENERS = new CopyOnWriteArraySet<>();
    private static int nextJobId = 1;
    private static Job activeJob;
    private static MediaSaver activeSaver;
    private static volatile DownloadService runningService;

    private NotificationManager notifications;
    private long lastNotifMs;
    private boolean foregroundStarted;

    static Job enqueue(Context context, String rawTitle, String qualityLabel, MediaSource source,
                       String userAgent, MediaCapture.Snapshot capture, double durationSec) {
        String cleanTitle = cleanTitle(rawTitle, source.uri().getHost());
        Job job;
        synchronized (LOCK) {
            pruneOldFinishedLocked();
            job = new Job(nextJobId++, cleanTitle, qualityLabel == null ? "" : qualityLabel,
                    source, userAgent, capture, durationSec);
            JOBS.add(job);
        }
        notifyListeners();
        startServiceAction(context.getApplicationContext(), ACTION_PUMP);
        return job;
    }

    static void cancelJob(Context context, int jobId) {
        MediaSaver saverToCancel = null;
        boolean changed = false;
        synchronized (LOCK) {
            for (Job job : JOBS) {
                if (job.id != jobId) { continue; }
                if (job.state == JobState.QUEUED) {
                    job.state = JobState.CANCELED;
                    job.error = "저장을 취소했습니다.";
                    changed = true;
                } else if (job.state == JobState.RUNNING && activeJob == job) {
                    saverToCancel = activeSaver;
                }
                break;
            }
        }
        if (saverToCancel != null) { saverToCancel.cancel(); }
        if (changed) {
            notifyListeners();
            DownloadService svc = runningService;
            if (svc != null) { svc.refreshNotification(true); }
        }
        if (context != null && runningService != null) {
            startServiceAction(context.getApplicationContext(), ACTION_PUMP);
        }
    }

    static void cancelAll(Context context) {
        MediaSaver saverToCancel = null;
        synchronized (LOCK) {
            for (Job job : JOBS) {
                if (job.state == JobState.QUEUED) {
                    job.state = JobState.CANCELED;
                    job.error = "저장을 취소했습니다.";
                }
            }
            if (activeJob != null && activeJob.state == JobState.RUNNING) {
                saverToCancel = activeSaver;
            }
        }
        if (saverToCancel != null) { saverToCancel.cancel(); }
        notifyListeners();
        DownloadService svc = runningService;
        if (svc != null) { svc.refreshNotification(true); }
    }

    static void clearFinished() {
        synchronized (LOCK) {
            JOBS.removeIf(job -> job.state == JobState.DONE || job.state == JobState.FAILED || job.state == JobState.CANCELED);
        }
        notifyListeners();
    }

    static List<Job> snapshotJobs() {
        synchronized (LOCK) {
            return new ArrayList<>(JOBS);
        }
    }

    static void addListener(Listener listener) {
        LISTENERS.add(listener);
        List<Job> snap = snapshotJobs();
        MAIN.post(() -> listener.onQueueChanged(snap));
    }

    static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }

    static String formatEta(long seconds) {
        if (seconds < 60) { return "약 " + seconds + "초 남음"; }
        long mins = seconds / 60;
        long secs = seconds % 60;
        if (mins < 60) {
            return secs == 0 ? "약 " + mins + "분 남음" : "약 " + mins + "분 " + secs + "초 남음";
        }
        long hours = mins / 60;
        long remMins = mins % 60;
        return remMins == 0 ? "약 " + hours + "시간 남음" : "약 " + hours + "시간 " + remMins + "분 남음";
    }

    private static String cleanTitle(String raw, String fallbackHost) {
        String text = raw == null ? "" : raw.replaceAll("\\s+", " ").trim();
        if (text.isEmpty() || text.startsWith("http://") || text.startsWith("https://")) {
            return fallbackHost == null ? "영상" : fallbackHost;
        }
        return text.length() > 36 ? text.substring(0, 36) + "…" : text;
    }

    private static void pruneOldFinishedLocked() {
        int finished = 0;
        for (Job j : JOBS) {
            if (j.state != JobState.QUEUED && j.state != JobState.RUNNING) { finished++; }
        }
        while (finished > 20) {
            boolean removed = false;
            for (int i = 0; i < JOBS.size(); i++) {
                JobState st = JOBS.get(i).state;
                if (st != JobState.QUEUED && st != JobState.RUNNING) {
                    JOBS.remove(i);
                    finished--;
                    removed = true;
                    break;
                }
            }
            if (!removed) { break; }
        }
    }

    private static void notifyListeners() {
        List<Job> snap = snapshotJobs();
        MAIN.post(() -> {
            for (Listener listener : LISTENERS) {
                listener.onQueueChanged(snap);
            }
        });
    }

    private static void startServiceAction(Context appContext, String action) {
        Intent intent = new Intent(appContext, DownloadService.class).setAction(action);
        try {
            appContext.startForegroundService(intent);
        } catch (RuntimeException failure) {
            if (BuildConfig.DEBUG) { Log.i(TAG, "startForegroundService failed " + failure.getMessage()); }
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        runningService = this;
        notifications = getSystemService(NotificationManager.class);
        ensureChannels();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_PUMP : intent.getAction();
        if (!foregroundStarted) {
            startForegroundWithType(buildProgressNotification());
            foregroundStarted = true;
        }
        if (ACTION_CANCEL_CURRENT.equals(action)) {
            Job current;
            synchronized (LOCK) { current = activeJob; }
            if (current != null) { cancelJob(this, current.id); }
        } else if (ACTION_CANCEL_ALL.equals(action)) {
            cancelAll(this);
        }
        pumpQueue();
        return START_NOT_STICKY;
    }

    @Override public void onTimeout(int startId, int fgsType) {
        cancelAll(this);
        stopSelf(startId);
    }

    @Override public void onDestroy() {
        if (runningService == this) { runningService = null; }
        foregroundStarted = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    private void startForegroundWithType(Notification notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_PROGRESS_ID, notification);
        }
    }

    private void pumpQueue() {
        Job next = null;
        synchronized (LOCK) {
            if (activeJob != null) {
                refreshNotification(true);
                return;
            }
            for (Job job : JOBS) {
                if (job.state == JobState.QUEUED) {
                    job.state = JobState.RUNNING;
                    activeJob = job;
                    next = job;
                    break;
                }
            }
        }
        if (next == null) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            foregroundStarted = false;
            stopSelf();
            return;
        }

        final Job running = next;
        MediaSaver saver = new MediaSaver(this, WORKER, new MediaSaver.Listener() {
            @Override public void onProgress(int percent, long processedSec, long totalSec, long etaSec) {
                running.percent = percent;
                running.processedSec = processedSec;
                if (totalSec > 0) { running.totalSec = totalSec; }
                running.etaSec = etaSec;
                notifyListeners();
                refreshNotification(false);
            }

            @Override public void onFinished(String filename, String error, boolean canceled) {
                synchronized (LOCK) {
                    if (canceled) {
                        running.state = JobState.CANCELED;
                        running.error = error == null ? "저장을 취소했습니다." : error;
                    } else if (error == null) {
                        running.state = JobState.DONE;
                        running.percent = 100;
                        running.etaSec = 0;
                        running.filename = filename;
                    } else {
                        running.state = JobState.FAILED;
                        running.error = error;
                    }
                    if (activeJob == running) {
                        activeJob = null;
                        activeSaver = null;
                    }
                }
                if (BuildConfig.DEBUG) {
                    Log.i(TAG, error == null ? "saved " + filename : "save failed " + error);
                }
                if (!canceled) { postResultNotification(running); }
                notifyListeners();
                MAIN.post(DownloadService.this::pumpQueue);
            }
        });
        synchronized (LOCK) {
            activeSaver = saver;
        }
        notifyListeners();
        refreshNotification(true);
        saver.save(running.source, running.userAgent, running.capture, running.knownDurationSec);
    }

    private void refreshNotification(boolean force) {
        if (notifications == null || !foregroundStarted) { return; }
        long now = SystemClock.elapsedRealtime();
        if (!force && now - lastNotifMs < 900L) { return; }
        lastNotifMs = now;
        MAIN.post(() -> {
            if (!foregroundStarted || notifications == null) { return; }
            notifications.notify(NOTIF_PROGRESS_ID, buildProgressNotification());
        });
    }

    private Notification buildProgressNotification() {
        Job current;
        int queuedCount = 0;
        synchronized (LOCK) {
            current = activeJob;
            for (Job j : JOBS) {
                if (j.state == JobState.QUEUED) { queuedCount++; }
            }
        }

        Intent openIntent = new Intent(this, BrowserActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPending = PendingIntent.getActivity(this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_PROGRESS)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPending);

        if (current == null) {
            builder.setContentTitle("WVdl")
                    .setContentText("추출 대기열 준비 중…")
                    .setProgress(100, 0, true);
        } else {
            String title = current.displayTitle() + (queuedCount > 0 ? " (+" + queuedCount + " 대기)" : "");
            builder.setContentTitle(title)
                    .setContentText(current.progressSummary())
                    .setProgress(100, Math.max(0, current.percent), current.percent < 0);

            PendingIntent cancelCurrent = PendingIntent.getService(this, 1,
                    new Intent(this, DownloadService.class).setAction(ACTION_CANCEL_CURRENT),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(new Notification.Action.Builder(null, "현재 취소", cancelCurrent).build());

            if (queuedCount > 0) {
                PendingIntent cancelAll = PendingIntent.getService(this, 2,
                        new Intent(this, DownloadService.class).setAction(ACTION_CANCEL_ALL),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                builder.addAction(new Notification.Action.Builder(null, "전체 취소", cancelAll).build());
            }
        }
        return builder.build();
    }

    private void postResultNotification(Job job) {
        if (notifications == null) { return; }
        Intent openIntent = new Intent(this, BrowserActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPending = PendingIntent.getActivity(this, job.id, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        boolean ok = job.state == JobState.DONE;
        Notification notif = new Notification.Builder(this, CHANNEL_RESULT)
                .setSmallIcon(ok ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_notify_error)
                .setContentTitle((ok ? "저장 완료 · " : "저장 실패 · ") + job.displayTitle())
                .setContentText(ok ? "다운로드/WVdl/" + job.filename : job.error)
                .setAutoCancel(true)
                .setContentIntent(openPending)
                .build();
        notifications.notify(NOTIF_RESULT_BASE + (job.id % 500), notif);
    }

    private void ensureChannels() {
        if (notifications == null) { return; }
        NotificationChannel progress = new NotificationChannel(
                CHANNEL_PROGRESS, "추출 진행 상황", NotificationManager.IMPORTANCE_LOW);
        progress.setDescription("백그라운드 영상 추출 진행률과 남은 시간을 표시합니다.");
        progress.setShowBadge(false);
        notifications.createNotificationChannel(progress);

        NotificationChannel result = new NotificationChannel(
                CHANNEL_RESULT, "추출 완료 알림", NotificationManager.IMPORTANCE_DEFAULT);
        result.setDescription("영상 추출 완료 또는 실패 결과를 알려줍니다.");
        notifications.createNotificationChannel(result);
    }
}
