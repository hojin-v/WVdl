package com.rabbyt.browser;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class BrowserActivity extends Activity {
    private static final String TAG = "RabbYTBrowser";
    private static final int REQ_NOTIFICATIONS = 101;
    private static final String SCAN = """
            (() => {
                const sources = [];
                const videos = [];
                let protectedMedia = false;
                const add = (raw, mime) => {
                    if (!raw || sources.length >= 160) return;
                    try { sources.push([new URL(raw, document.baseURI).href, mime || ""]); }
                    catch (_) {}
                };
                const scan = (doc, depth) => {
                    if (!doc || depth > 3) return;
                    for (const player of Array.from(doc.querySelectorAll('video, audio')).slice(0, 40)) {
                        protectedMedia ||= !!player.mediaKeys;
                        add(player.currentSrc, player.getAttribute('type') || '');
                        add(player.getAttribute('src'), player.getAttribute('type') || '');
                        for (const source of player.querySelectorAll('source[src]')) {
                            add(source.src, source.type);
                        }
                        if (player.tagName === 'VIDEO' && (player.videoHeight > 0 || (isFinite(player.duration) && player.duration > 0))) {
                            videos.push([
                                doc.location ? doc.location.href : location.href,
                                player.videoWidth || 0,
                                player.videoHeight || 0,
                                isFinite(player.duration) ? player.duration : 0,
                                player.currentSrc || player.getAttribute('src') || ''
                            ]);
                        }
                    }
                    for (const item of Array.from(doc.querySelectorAll('[data-video-url], [data-hls], [data-mpd]')).slice(0, 40)) {
                        add(item.dataset.videoUrl);
                        add(item.dataset.hls, 'application/vnd.apple.mpegurl');
                        add(item.dataset.mpd, 'application/dash+xml');
                    }
                    for (const frame of Array.from(doc.querySelectorAll('iframe')).slice(0, 20)) {
                        try { scan(frame.contentDocument, depth + 1); } catch (_) {}
                    }
                };
                scan(document, 0);
                for (const entry of performance.getEntriesByType('resource').slice(-90)) {
                    add(entry.name, entry.contentType);
                }
                const frames = Array.from(document.querySelectorAll('iframe[src]')).filter(frame => {
                    const box = frame.getBoundingClientRect();
                    return box.width >= 180 && box.height >= 100;
                }).slice(0, 30).map(frame => frame.src);
                return { page: location.href, protectedMedia, sources, frames, videos };
            })()
            """;

    private static final String PICKER_RENDER_FN = """
            ((items, autoScroll) => {
                const ROOT_ID = '__rb_picker_root';
                if (window.__rbPickerCleanup) {
                    try { window.__rbPickerCleanup(); } catch (_) {}
                    window.__rbPickerCleanup = null;
                }
                const old = document.getElementById(ROOT_ID);
                if (old) old.remove();

                const normUrl = (raw) => {
                    if (!raw) return '';
                    try { const u = new URL(raw, location.href); u.hash = ''; return u.href; } catch (_) { return ''; }
                };
                const originPath = (raw) => {
                    try { const u = new URL(raw, location.href); return u.origin + u.pathname; } catch (_) { return ''; }
                };
                const originOf = (raw) => {
                    try { return new URL(raw, location.href).origin; } catch (_) { return ''; }
                };
                const hostOf = (raw) => {
                    try { return new URL(raw, location.href).hostname; } catch (_) { return raw || ''; }
                };
                const visibleRect = (el) => {
                    if (!el) return null;
                    const r = el.getBoundingClientRect();
                    if (r.width >= 120 && r.height >= 70) return r;
                    const parent = el.closest('[data-video-url], [data-hls], [data-mpd], .flowplayer, .plyr, .video-js');
                    if (parent) {
                        const pr = parent.getBoundingClientRect();
                        if (pr.width >= 120 && pr.height >= 70) return pr;
                    }
                    return null;
                };

                const usedItemIds = new Set();
                const targets = [];

                // 1. Match cross-origin or embedded player iframes
                const iframes = Array.from(document.querySelectorAll('iframe')).filter((f) => {
                    const r = f.getBoundingClientRect();
                    return r.width >= 160 && r.height >= 95 && f.src && /^https?:/i.test(f.src);
                });
                const subItems = items.filter((it) => !it.isMainFrame);
                for (const frame of iframes) {
                    const fUrl = normUrl(frame.src);
                    const fOp = originPath(fUrl);
                    const fOrig = originOf(fUrl);
                    let match = subItems.find((it) => !usedItemIds.has(it.id) && normUrl(it.referrer) === fUrl);
                    if (!match && fOp) match = subItems.find((it) => !usedItemIds.has(it.id) && originPath(it.referrer) === fOp);
                    if (!match && fOrig) match = subItems.find((it) => !usedItemIds.has(it.id) && originOf(it.referrer) === fOrig);
                    if (match) {
                        usedItemIds.add(match.id);
                        targets.push({ el: frame, id: match.id, frameUrl: '', badge: '★ ' + match.badge, primary: true });
                    } else {
                        const host = hostOf(fUrl);
                        if (!/doubleclick|googlesyndication|adservice|crwdcntrl|mayzaent|exoclick|juicyads|trafficjunky|popads|adserver|banner/i.test(host)) {
                            targets.push({ el: frame, id: '', frameUrl: fUrl, badge: '↗ 플레이어 열기 · ' + host, primary: false });
                        }
                    }
                }

                // 2. Match visible <video> elements in the main frame
                const mainItems = items.filter((it) => it.isMainFrame && !usedItemIds.has(it.id));
                const videoEls = [];
                for (const v of Array.from(document.querySelectorAll('video'))) {
                    const r = visibleRect(v);
                    if (!r) continue;
                    const boxEl = (v.getBoundingClientRect().width >= 120 && v.getBoundingClientRect().height >= 70)
                            ? v : (v.closest('[data-video-url], [data-hls], [data-mpd], .flowplayer, .plyr, .video-js') || v);
                    videoEls.push({ video: v, boxEl, area: r.width * r.height });
                }
                videoEls.sort((a, b) => b.area - a.area);

                for (let idx = 0; idx < videoEls.length; idx++) {
                    const entry = videoEls[idx];
                    const v = entry.video;
                    const vSrc = normUrl(v.currentSrc || v.getAttribute('src') || '');
                    const dataContainer = v.closest('[data-video-url], [data-hls], [data-mpd]');
                    const dataUrl = dataContainer ? normUrl(dataContainer.dataset.videoUrl || dataContainer.dataset.hls || dataContainer.dataset.mpd || '') : '';
                    const vDur = (typeof v.duration === 'number' && isFinite(v.duration) && v.duration > 0) ? v.duration : 0;

                    let match = vSrc ? mainItems.find((it) => !usedItemIds.has(it.id) && normUrl(it.url) === vSrc) : null;
                    if (!match && dataUrl) match = mainItems.find((it) => !usedItemIds.has(it.id) && normUrl(it.url) === dataUrl);
                    if (!match && vDur > 0) {
                        let bestDiff = 18;
                        for (const it of mainItems) {
                            if (usedItemIds.has(it.id) || !(it.duration > 0)) continue;
                            const diff = Math.abs(it.duration - vDur);
                            if (diff < bestDiff) { bestDiff = diff; match = it; }
                        }
                    }
                    if (!match && (idx === 0 || (v.currentSrc || '').startsWith('blob:'))) {
                        match = mainItems.find((it) => !usedItemIds.has(it.id) && it.primary);
                    }
                    if (!match && idx === 0) {
                        match = mainItems.find((it) => !usedItemIds.has(it.id));
                    }
                    if (match) {
                        usedItemIds.add(match.id);
                        targets.push({ el: entry.boxEl, id: match.id, frameUrl: '', badge: '★ ' + match.badge, primary: !!match.primary });
                    }
                }

                // 3. Fallback: [data-video-url] container if no <video> was visible yet
                if (targets.length === 0 && mainItems.length > 0) {
                    for (const el of Array.from(document.querySelectorAll('[data-video-url], [data-hls], [data-mpd]'))) {
                        const r = el.getBoundingClientRect();
                        if (r.width < 120 || r.height < 70) continue;
                        const u = normUrl(el.dataset.videoUrl || el.dataset.hls || el.dataset.mpd || '');
                        const match = mainItems.find((it) => !usedItemIds.has(it.id) && normUrl(it.url) === u) || mainItems.find((it) => !usedItemIds.has(it.id));
                        if (match) {
                            usedItemIds.add(match.id);
                            targets.push({ el, id: match.id, frameUrl: '', badge: '★ ' + match.badge, primary: true });
                        }
                    }
                }

                if (targets.length === 0) return 0;

                if (autoScroll) {
                    const focusTarget = targets.find((t) => t.id) || targets[0];
                    if (focusTarget && focusTarget.el) {
                        const fr = focusTarget.el.getBoundingClientRect();
                        if (fr.bottom < 40 || fr.top > window.innerHeight - 40) {
                            try { focusTarget.el.scrollIntoView({ behavior: 'smooth', block: 'center' }); } catch (_) {}
                        }
                    }
                }

                const root = document.createElement('div');
                root.id = ROOT_ID;
                root.style.cssText = 'position:fixed;inset:0;z-index:2147483647;pointer-events:none;';
                const boxes = targets.map((t) => {
                    const box = document.createElement('div');
                    const accent = t.id ? '#10b981' : '#38bdf8';
                    const fill = t.id ? 'rgba(16,185,129,0.18)' : 'rgba(56,189,248,0.16)';
                    box.style.cssText = 'position:fixed;box-sizing:border-box;pointer-events:auto;border:3px solid ' + accent
                            + ';background:' + fill + ';border-radius:10px;box-shadow:0 0 0 2px rgba(0,0,0,0.45),0 6px 20px rgba(0,0,0,0.35);cursor:pointer;display:flex;flex-direction:column;justify-content:space-between;padding:8px;overflow:hidden;';
                    const pill = document.createElement('div');
                    pill.textContent = t.badge;
                    pill.style.cssText = 'align-self:flex-start;background:' + accent
                            + ';color:#06130e;font:700 13px/1.3 -apple-system,sans-serif;padding:5px 10px;border-radius:999px;box-shadow:0 2px 8px rgba(0,0,0,0.4);max-width:100%;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;';
                    const hint = document.createElement('div');
                    hint.textContent = t.id ? '탭하여 화질 선택 및 추출' : '탭하여 플레이어 프레임 열기';
                    hint.style.cssText = 'align-self:center;background:rgba(12,14,18,0.82);color:#f8fafc;font:600 12px/1.3 -apple-system,sans-serif;padding:5px 12px;border-radius:999px;margin-bottom:4px;';
                    box.appendChild(pill);
                    box.appendChild(hint);
                    const onSelect = (ev) => {
                        ev.preventDefault();
                        ev.stopPropagation();
                        if (ev.stopImmediatePropagation) ev.stopImmediatePropagation();
                        box.style.background = 'rgba(16,185,129,0.42)';
                        try {
                            if (window.rabbytBridge && typeof window.rabbytBridge.postMessage === 'function') {
                                window.rabbytBridge.postMessage(JSON.stringify({ type: 'picked', id: t.id, frameUrl: t.frameUrl }));
                            }
                        } catch (_) {}
                    };
                    box.addEventListener('click', onSelect, true);
                    root.appendChild(box);
                    return { target: t, box };
                });
                document.documentElement.appendChild(root);

                const sync = () => {
                    for (const item of boxes) {
                        const r = item.target.el.getBoundingClientRect();
                        if (r.width < 40 || r.height < 40 || r.bottom < 0 || r.top > window.innerHeight) {
                            item.box.style.display = 'none';
                        } else {
                            item.box.style.display = 'flex';
                            item.box.style.left = Math.max(0, r.left) + 'px';
                            item.box.style.top = Math.max(0, r.top) + 'px';
                            item.box.style.width = Math.min(window.innerWidth - Math.max(0, r.left), r.width) + 'px';
                            item.box.style.height = Math.min(window.innerHeight - Math.max(0, r.top), r.height) + 'px';
                        }
                    }
                };
                sync();
                let raf = 0;
                const scheduleSync = () => {
                    if (raf) return;
                    raf = requestAnimationFrame(() => { raf = 0; sync(); });
                };
                window.addEventListener('scroll', scheduleSync, true);
                window.addEventListener('resize', scheduleSync, true);
                const timer = setInterval(sync, 450);
                window.__rbPickerCleanup = () => {
                    window.removeEventListener('scroll', scheduleSync, true);
                    window.removeEventListener('resize', scheduleSync, true);
                    clearInterval(timer);
                    if (raf) cancelAnimationFrame(raf);
                    const node = document.getElementById(ROOT_ID);
                    if (node) node.remove();
                };
                return targets.length;
            })
            """;

    private static final String PICKER_HIDE_JS = """
            (() => {
                if (window.__rbPickerCleanup) {
                    try { window.__rbPickerCleanup(); } catch (_) {}
                    window.__rbPickerCleanup = null;
                }
                const node = document.getElementById('__rb_picker_root');
                if (node) node.remove();
            })()
            """;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final MediaCatalog catalog = new MediaCatalog();
    private final MediaCapture capture = new MediaCapture();
    private WebView page;
    private EditText address;
    private ProgressBar progressBar;
    private TextView status;
    private Button pickButton;
    private Button queueButton;
    private Button cancelButton;
    private LinearLayout updateBanner;
    private TextView updateBannerText;
    private AlertDialog queueDialog;
    private LinearLayout queueListContainer;
    private AlertDialog updateDialog;
    private AppUpdater.ReleaseInfo availableUpdate;
    private AppUpdater.DownloadTask activeUpdateDownload;
    private File pendingInstallApk;
    private final List<Uri> frames = new ArrayList<>();
    private List<DownloadService.Job> downloadJobs = List.of();
    private volatile String currentPage = "";
    private volatile int pageGeneration;
    private volatile boolean allowInitialRedirect;
    private boolean protectedMedia;
    private boolean scanning;
    private boolean pickMode;
    private OnBackInvokedCallback backCallback;

    private final DownloadService.Listener queueListener = jobs -> {
        if (isDestroyed()) { return; }
        downloadJobs = jobs;
        updateDownloadUi();
    };

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            scan();
            handler.postDelayed(this, 1600);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);
        AppUpdater.cleanupCache(this);
        build();
        if (saved != null) { page.restoreState(saved); }
        openIntent(getIntent());
        checkForAppUpdate();
    }

    @Override protected void onResume() {
        super.onResume();
        if (pendingInstallApk != null && pendingInstallApk.isFile() && AppUpdater.canInstallPackages(this)) {
            File ready = pendingInstallApk;
            pendingInstallApk = null;
            AppUpdater.installApk(this, ready);
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openIntent(intent);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        page.saveState(out);
    }

    @Override protected void onStart() {
        super.onStart();
        DownloadService.addListener(queueListener);
        handler.post(poll);
    }

    @Override protected void onStop() {
        handler.removeCallbacks(poll);
        DownloadService.removeListener(queueListener);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (activeUpdateDownload != null) {
            activeUpdateDownload.cancel();
            activeUpdateDownload = null;
        }
        if (updateDialog != null) {
            try { updateDialog.dismiss(); } catch (RuntimeException ignored) { }
            updateDialog = null;
        }
        if (queueDialog != null) {
            try { queueDialog.dismiss(); } catch (RuntimeException ignored) { }
            queueDialog = null;
            queueListContainer = null;
        }
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        }
        handler.removeCallbacksAndMessages(null);
        page.destroy();
        super.onDestroy();
    }

    private void build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(18, 19, 22));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setBackgroundColor(Color.rgb(24, 26, 31));
        toolbar.setPadding(dp(10), dp(6), dp(10), dp(6));

        address = new EditText(this);
        address.setId(View.generateViewId());
        address.setSingleLine(true);
        address.setTextSize(14);
        address.setTextColor(Color.rgb(241, 245, 249));
        address.setHintTextColor(Color.rgb(148, 163, 184));
        address.setHint("영상 페이지 주소");
        address.setBackground(pillDrawable(Color.rgb(36, 40, 48), Color.rgb(51, 58, 70), dp(10)));
        address.setPadding(dp(12), dp(8), dp(12), dp(8));
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_GO && (event == null || event.getKeyCode() != KeyEvent.KEYCODE_ENTER)) { return false; }
            if (event == null || event.getAction() == KeyEvent.ACTION_UP) { open(address.getText().toString().trim()); }
            return true;
        });
        LinearLayout.LayoutParams addrLp = new LinearLayout.LayoutParams(0, dp(42), 1);
        addrLp.rightMargin = dp(8);
        toolbar.addView(address, addrLp);

        Button goButton = styledButton("열기", Color.rgb(45, 51, 61), Color.rgb(241, 245, 249),
                () -> open(address.getText().toString().trim()));
        toolbar.addView(goButton, new LinearLayout.LayoutParams(-2, dp(42)));
        root.addView(toolbar);

        updateBanner = new LinearLayout(this);
        updateBanner.setOrientation(LinearLayout.HORIZONTAL);
        updateBanner.setGravity(Gravity.CENTER_VERTICAL);
        updateBanner.setBackgroundColor(Color.rgb(15, 39, 34));
        updateBanner.setPadding(dp(12), dp(6), dp(10), dp(6));
        updateBanner.setVisibility(View.GONE);

        updateBannerText = new TextView(this);
        updateBannerText.setTextSize(13);
        updateBannerText.setTypeface(null, Typeface.BOLD);
        updateBannerText.setTextColor(Color.rgb(167, 243, 208));
        updateBannerText.setSingleLine(true);
        updateBannerText.setEllipsize(TextUtils.TruncateAt.END);
        updateBanner.addView(updateBannerText, new LinearLayout.LayoutParams(0, -2, 1));

        Button updateNowBtn = styledButton("업데이트", Color.rgb(16, 185, 129), Color.rgb(6, 19, 14), () -> {
            if (availableUpdate != null) { showUpdateDialog(availableUpdate); }
        });
        updateNowBtn.setTextSize(12);
        updateNowBtn.setTypeface(null, Typeface.BOLD);
        updateNowBtn.setPadding(dp(12), 0, dp(12), 0);
        LinearLayout.LayoutParams uBtnLp = new LinearLayout.LayoutParams(-2, dp(30));
        uBtnLp.leftMargin = dp(8);
        updateBanner.addView(updateNowBtn, uBtnLp);

        Button dismissBannerBtn = styledButton("✕", Color.TRANSPARENT, Color.rgb(148, 163, 184), () -> {
            updateBanner.setVisibility(View.GONE);
            if (availableUpdate != null) { AppUpdater.markDismissed(this, availableUpdate.versionCode); }
        });
        dismissBannerBtn.setTextSize(13);
        dismissBannerBtn.setPadding(dp(8), 0, dp(6), 0);
        LinearLayout.LayoutParams xBtnLp = new LinearLayout.LayoutParams(-2, dp(30));
        xBtnLp.leftMargin = dp(4);
        updateBanner.addView(dismissBannerBtn, xBtnLp);

        root.addView(updateBanner, new LinearLayout.LayoutParams(-1, -2));

        page = new WebView(this);
        page.setBackgroundColor(Color.rgb(18, 19, 22));
        page.getSettings().setJavaScriptEnabled(true);
        page.getSettings().setDomStorageEnabled(true);
        page.getSettings().setSupportMultipleWindows(true);
        page.getSettings().setJavaScriptCanOpenWindowsAutomatically(false);
        page.setWebChromeClient(new SafeChromeClient());
        page.getSettings().setAllowFileAccess(false);
        page.getSettings().setAllowContentAccess(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(page, true);
        page.setWebViewClient(new PageClient());
        page.setDownloadListener((url, userAgent, disposition, mime, length) ->
                remember(url, mime, currentPage, true, true, false));
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(page, MediaCapture.BRIDGE_NAME, Set.of("*"),
                    (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
                        int generation = pageGeneration;
                        capture.handleMessage(message.getData(), replyProxy, new MediaCapture.Listener() {
                            @Override
                            public void onPlaylistCaptured(String url, String kind, String contentType,
                                                           String referrer, boolean mainFrame, String body) {
                                if (generation != pageGeneration || isDestroyed()) { return; }
                                Uri uri = MediaSource.httpUri(url);
                                if (uri == null) { return; }
                                String resolvedRef = (referrer == null || referrer.isEmpty()) ? currentPage : referrer;
                                MediaCatalog.MediaItem item = catalog.recordPlaylist(uri, kind, resolvedRef, mainFrame, body);
                                if (item != null) {
                                    updateActionButtons();
                                    if (pickMode) { renderOverlay(false); }
                                    if (BuildConfig.DEBUG) {
                                        Log.i(TAG, "catalog playlist " + uri.getHost() + " " + kind
                                                + " qualities=" + item.qualities.size()
                                                + " dur=" + Math.round(item.durationSec));
                                    }
                                }
                            }

                            @Override
                            public void onVideoInfo(String frameUrl, boolean mainFrame, int width, int height,
                                                    double durationSec, String src) {
                                if (generation != pageGeneration || isDestroyed()) { return; }
                                catalog.recordVideoMeta(frameUrl, mainFrame, width, height, durationSec, src);
                                if (pickMode) { renderOverlay(false); }
                            }

                            @Override
                            public void onOverlayPick(String mediaId, String frameUrl) {
                                if (generation != pageGeneration || isDestroyed()) { return; }
                                handleOverlayPick(mediaId, frameUrl);
                            }
                        });
                    });
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(page, MediaCapture.DOCUMENT_START_SCRIPT, Set.of("*"));
        }
        root.addView(page, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setBackgroundColor(Color.rgb(24, 26, 31));
        footer.setPadding(dp(10), dp(8), dp(10), dp(8));

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgressTintList(ColorStateList.valueOf(Color.rgb(16, 185, 129)));
        progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.rgb(45, 51, 61)));
        progressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(-1, dp(4));
        pbLp.bottomMargin = dp(6);
        footer.addView(progressBar, pbLp);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        status = new TextView(this);
        status.setId(View.generateViewId());
        status.setTextSize(13);
        status.setTextColor(Color.rgb(203, 213, 225));
        status.setMaxLines(2);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setPadding(dp(4), 0, dp(4), dp(6));
        status.setText("주소를 입력해 페이지를 여세요.");
        status.setOnClickListener(v -> { if (!downloadJobs.isEmpty()) { showQueueDialog(); } });
        statusRow.addView(status, new LinearLayout.LayoutParams(0, -2, 1));

        cancelButton = styledButton("취소", Color.rgb(185, 28, 28), Color.WHITE, this::cancelActiveJob);
        cancelButton.setTextSize(12);
        cancelButton.setPadding(dp(10), 0, dp(10), 0);
        cancelButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(-2, dp(30));
        cancelLp.leftMargin = dp(6);
        cancelLp.bottomMargin = dp(6);
        statusRow.addView(cancelButton, cancelLp);
        footer.addView(statusRow, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);

        pickButton = styledButton("화면에서 선택", Color.rgb(45, 51, 61), Color.rgb(241, 245, 249), this::togglePickMode);
        pickButton.setTypeface(null, Typeface.BOLD);
        actions.addView(pickButton, new LinearLayout.LayoutParams(0, dp(44), 1));

        queueButton = styledButton("대기열", Color.rgb(30, 58, 138), Color.rgb(224, 242, 254), this::showQueueDialog);
        queueButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams queueLp = new LinearLayout.LayoutParams(-2, dp(44));
        queueLp.leftMargin = dp(8);
        actions.addView(queueButton, queueLp);

        footer.addView(actions);
        root.addView(footer);
        setContentView(root);
        updateActionButtons();
        updateDownloadUi();
    }

    private Button styledButton(String text, int bgColor, int textColor, Runnable click) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(14);
        button.setTextColor(textColor);
        button.setBackground(pillDrawable(bgColor, Color.TRANSPARENT, dp(10)));
        button.setPadding(dp(14), 0, dp(14), 0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setOnClickListener(view -> click.run());
        return button;
    }

    private GradientDrawable pillDrawable(int fill, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(radius);
        if (stroke != Color.TRANSPARENT) { drawable.setStroke(dp(1), stroke); }
        return drawable;
    }

    private void updateActionButtons() {
        int primary = catalog.primaryCount();
        if (pickMode) {
            pickButton.setText("선택 종료");
            pickButton.setBackground(pillDrawable(Color.rgb(225, 29, 72), Color.TRANSPARENT, dp(10)));
            pickButton.setTextColor(Color.WHITE);
        } else if (primary > 0) {
            pickButton.setText("화면에서 선택 · " + primary + "개");
            pickButton.setBackground(pillDrawable(Color.rgb(16, 185, 129), Color.TRANSPARENT, dp(10)));
            pickButton.setTextColor(Color.rgb(6, 19, 14));
        } else if (!frames.isEmpty()) {
            pickButton.setText("화면에서 플레이어 선택");
            pickButton.setBackground(pillDrawable(Color.rgb(14, 165, 233), Color.TRANSPARENT, dp(10)));
            pickButton.setTextColor(Color.rgb(6, 16, 28));
        } else {
            pickButton.setText("화면에서 선택");
            pickButton.setBackground(pillDrawable(Color.rgb(45, 51, 61), Color.TRANSPARENT, dp(10)));
            pickButton.setTextColor(Color.rgb(203, 213, 225));
        }
    }

    private void togglePickMode() {
        if (protectedMedia) {
            new AlertDialog.Builder(this).setMessage("이 페이지에서 복사 방지 재생이 감지됐습니다.")
                    .setPositiveButton("닫기", null).show();
            return;
        }
        if (pickMode) {
            setPickMode(false);
            return;
        }
        scan();
        setPickMode(true);
    }

    private void setPickMode(boolean enabled) {
        pickMode = enabled;
        updateActionButtons();
        if (enabled) {
            if (!hasActiveDownload()) { status.setText("화면에서 하이라이트된 영상을 탭해 화질을 선택하세요."); }
            renderOverlay(true);
        } else {
            page.evaluateJavascript(PICKER_HIDE_JS, null);
            if (!hasActiveDownload() && !currentPage.isEmpty()) {
                status.setText("화면에서 선택을 눌러 추출할 영상을 고르세요.");
            }
        }
    }

    private void renderOverlay(boolean autoScroll) {
        if (!pickMode || isDestroyed()) { return; }
        String itemsJson = catalog.toOverlayJson().toString();
        String js = PICKER_RENDER_FN + "(" + itemsJson + ", " + autoScroll + ")";
        page.evaluateJavascript(js, result -> {
            if (!pickMode || isDestroyed()) { return; }
            int count = 0;
            try { count = Integer.parseInt(result == null ? "0" : result.trim()); }
            catch (NumberFormatException ignored) { }
            if (count == 0 && autoScroll) {
                setPickMode(false);
                new AlertDialog.Builder(this)
                        .setMessage("화면에서 아직 미디어를 찾지 못했습니다. 영상이 보이는 위치로 스크롤하거나 재생한 뒤 다시 눌러 주세요.")
                        .setPositiveButton("닫기", null).show();
            }
        });
    }

    private void handleOverlayPick(String mediaId, String frameUrl) {
        setPickMode(false);
        if (mediaId != null && !mediaId.isEmpty()) {
            MediaCatalog.MediaItem item = catalog.findById(mediaId);
            if (item != null) {
                showQualityPicker(item);
                return;
            }
        }
        if (frameUrl != null && !frameUrl.isEmpty()) {
            Uri target = MediaSource.httpUri(frameUrl);
            if (target != null) { openFrame(target); }
        }
    }

    private void openFrame(Uri target) {
        allowInitialRedirect = true;
        String referer = MediaSource.referrer(currentPage, target);
        if (referer.isEmpty()) { page.loadUrl(target.toString()); }
        else { page.loadUrl(target.toString(), java.util.Map.of("Referer", referer)); }
    }

    private void showQualityPicker(MediaCatalog.MediaItem item) {
        List<MediaCatalog.QualityOption> qualities = item.effectiveQualities();
        boolean single = qualities.size() == 1;
        String[] labels = new String[qualities.size()];
        for (int i = 0; i < qualities.size(); i++) {
            labels[i] = qualities.get(i).displayLabel(i == 0, single);
        }
        String title = (single ? "추출 사양" : "화질 선택")
                + (item.durationSec > 0 ? " · " + MediaCatalog.formatDuration(item.durationSec) : " · " + item.primaryUri.getHost());
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(labels, (dialog, index) -> {
                    MediaCatalog.QualityOption chosen = qualities.get(index);
                    enqueueDownload(chosen.toMediaSource(item.observed), chosen.shortResolution(),
                            chosen.durationSec > 0 ? chosen.durationSec : item.durationSec);
                })
                .setNegativeButton("취소", null)
                .show();
    }

    private void openIntent(Intent intent) {
        if (BuildConfig.DEBUG && Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getDataString() != null) {
            open(intent.getDataString());
        }
    }

    private static String normalizeAddressInput(String raw) {
        if (raw == null) { return ""; }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) { return ""; }
        if (trimmed.startsWith("//")) { return "https:" + trimmed; }
        if (trimmed.contains("://")) { return trimmed; }
        if (trimmed.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:(?!/|[0-9]+(?:/|$|\\?|#)).*")) {
            return trimmed;
        }
        return "https://" + trimmed;
    }

    private void open(String raw) {
        Uri target = MediaSource.httpUri(normalizeAddressInput(raw));
        if (target == null) {
            status.setText("올바른 웹 주소를 입력해 주세요.");
            return;
        }
        setPickMode(false);
        allowInitialRedirect = true;
        address.setText(target.toString());
        address.clearFocus();
        ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(address.getWindowToken(), 0);
        page.loadUrl(target.toString());
    }

    @SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        if (pickMode) { setPickMode(false); return; }
        if (page.canGoBack()) { page.goBack(); return; }
        super.onBackPressed();
    }

    private void updateBackHandler() {
        if (Build.VERSION.SDK_INT < 33) { return; }
        if ((page.canGoBack() || pickMode) && backCallback == null) {
            backCallback = () -> {
                if (pickMode) { setPickMode(false); }
                else if (page.canGoBack()) { page.goBack(); }
            };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        } else if (!page.canGoBack() && !pickMode && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallback = null;
        }
    }

    private void scan() {
        if (currentPage.isEmpty() || scanning || isDestroyed()) { return; }
        scanning = true;
        int generation = pageGeneration;
        page.evaluateJavascript(SCAN, result -> {
            scanning = false;
            if (generation != pageGeneration || isDestroyed() || result == null || result.equals("null")) { return; }
            try {
                JSONObject data = new JSONObject(result);
                protectedMedia |= data.optBoolean("protectedMedia");
                frames.clear();
                JSONArray embedded = data.getJSONArray("frames");
                for (int index = 0; index < embedded.length(); index++) {
                    Uri frame = MediaSource.httpUri(embedded.getString(index));
                    if (frame != null && !frames.contains(frame)) { frames.add(frame); }
                }
                JSONArray videos = data.optJSONArray("videos");
                if (videos != null) {
                    for (int index = 0; index < videos.length(); index++) {
                        JSONArray v = videos.getJSONArray(index);
                        catalog.recordVideoMeta(v.optString(0), true, v.optInt(1), v.optInt(2), v.optDouble(3), v.optString(4));
                    }
                }
                JSONArray sources = data.getJSONArray("sources");
                for (int index = 0; index < sources.length(); index++) {
                    JSONArray item = sources.getJSONArray(index);
                    remember(item.getString(0), item.getString(1), data.optString("page"), true, false, false);
                }
                updateActionButtons();
            } catch (JSONException ignored) {
                // A navigation can replace the document while the scan is running.
            }
        });
    }

    private void remember(String raw, String mime, String referrer, boolean isMainFrame, boolean observed, boolean preferReferrer) {
        Uri uri = MediaSource.httpUri(raw);
        if (uri == null) { return; }
        String kind = MediaSource.kind(uri, mime);
        if (kind.isEmpty()) { return; }
        boolean existed = catalog.count() > 0 && catalog.sortedItems().stream().anyMatch(it -> it.memberUris.contains(uri));
        MediaCatalog.MediaItem item = catalog.recordCandidate(uri, kind, referrer, isMainFrame, observed, preferReferrer);
        if (item == null) { return; }
        updateActionButtons();
        if (!existed && BuildConfig.DEBUG) {
            Log.i(TAG, "candidate " + uri.getHost() + " " + kind + " " + MediaCatalog.shortPath(uri));
        }
    }

    private boolean hasActiveDownload() {
        for (DownloadService.Job job : downloadJobs) {
            if (job.state == DownloadService.JobState.RUNNING || job.state == DownloadService.JobState.QUEUED) {
                return true;
            }
        }
        return false;
    }

    private DownloadService.Job activeDownload() {
        for (DownloadService.Job job : downloadJobs) {
            if (job.state == DownloadService.JobState.RUNNING) { return job; }
        }
        return null;
    }

    private void cancelActiveJob() {
        DownloadService.Job running = activeDownload();
        if (running != null) { DownloadService.cancelJob(this, running.id); }
    }

    private void updateDownloadUi() {
        DownloadService.Job running = null;
        int queued = 0;
        DownloadService.Job lastFinished = null;
        for (DownloadService.Job job : downloadJobs) {
            if (job.state == DownloadService.JobState.RUNNING) {
                running = job;
            } else if (job.state == DownloadService.JobState.QUEUED) {
                queued++;
            } else {
                lastFinished = job;
            }
        }

        int activeAndQueued = (running != null ? 1 : 0) + queued;
        if (downloadJobs.isEmpty()) {
            queueButton.setVisibility(View.GONE);
        } else {
            queueButton.setVisibility(View.VISIBLE);
            if (activeAndQueued > 0) {
                queueButton.setText("대기열 " + activeAndQueued);
                queueButton.setBackground(pillDrawable(Color.rgb(14, 116, 144), Color.TRANSPARENT, dp(10)));
                queueButton.setTextColor(Color.WHITE);
            } else {
                queueButton.setText("기록 " + downloadJobs.size());
                queueButton.setBackground(pillDrawable(Color.rgb(45, 51, 61), Color.TRANSPARENT, dp(10)));
                queueButton.setTextColor(Color.rgb(226, 232, 240));
            }
        }

        if (running != null) {
            progressBar.setVisibility(View.VISIBLE);
            if (running.percent >= 0) {
                progressBar.setIndeterminate(false);
                progressBar.setProgress(running.percent);
            } else {
                progressBar.setIndeterminate(true);
            }
            cancelButton.setVisibility(View.VISIBLE);
            String prefix = running.qualityLabel.isEmpty() ? "" : "[" + running.qualityLabel + "] ";
            String queueNote = queued > 0 ? " · 대기 " + queued : "";
            status.setText(prefix + running.progressSummary() + queueNote);
        } else {
            progressBar.setVisibility(View.GONE);
            cancelButton.setVisibility(View.GONE);
            if (lastFinished != null && (lastFinished.state == DownloadService.JobState.DONE
                    || lastFinished.state == DownloadService.JobState.FAILED
                    || lastFinished.state == DownloadService.JobState.CANCELED)) {
                status.setText(lastFinished.progressSummary());
            }
        }

        if (queueDialog != null && queueDialog.isShowing() && queueListContainer != null) {
            renderQueueDialogRows(downloadJobs);
        }
    }

    private void showQueueDialog() {
        List<DownloadService.Job> jobs = DownloadService.snapshotJobs();
        if (jobs.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("추출 대기열")
                    .setMessage("등록된 추출 작업이 없습니다.")
                    .setPositiveButton("닫기", null)
                    .show();
            return;
        }
        if (queueDialog != null && queueDialog.isShowing()) {
            renderQueueDialogRows(jobs);
            return;
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(18, 19, 22));
        scroll.setFillViewport(true);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(12), dp(12), dp(12), dp(6));
        scroll.addView(container, new ScrollView.LayoutParams(-1, -2));

        queueListContainer = container;
        boolean anyActive = hasActiveIn(jobs);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("추출 대기열")
                .setView(scroll)
                .setPositiveButton("닫기", null);
        if (anyActive) {
            builder.setNeutralButton("전체 취소", (dialog, which) -> DownloadService.cancelAll(this));
        } else {
            builder.setNeutralButton("기록 비우기", (dialog, which) -> DownloadService.clearFinished());
        }
        queueDialog = builder.create();
        queueDialog.setOnDismissListener(d -> {
            queueDialog = null;
            queueListContainer = null;
        });
        renderQueueDialogRows(jobs);
        queueDialog.show();
    }

    private static boolean hasActiveIn(List<DownloadService.Job> jobs) {
        for (DownloadService.Job j : jobs) {
            if (j.state == DownloadService.JobState.RUNNING || j.state == DownloadService.JobState.QUEUED) {
                return true;
            }
        }
        return false;
    }

    private void renderQueueDialogRows(List<DownloadService.Job> jobs) {
        if (queueListContainer == null) { return; }
        queueListContainer.removeAllViews();

        List<DownloadService.Job> ordered = new ArrayList<>();
        for (DownloadService.Job j : jobs) { if (j.state == DownloadService.JobState.RUNNING) { ordered.add(j); } }
        for (DownloadService.Job j : jobs) { if (j.state == DownloadService.JobState.QUEUED) { ordered.add(j); } }
        for (int i = jobs.size() - 1; i >= 0; i--) {
            DownloadService.Job j = jobs.get(i);
            if (j.state != DownloadService.JobState.RUNNING && j.state != DownloadService.JobState.QUEUED) {
                ordered.add(j);
            }
        }

        if (ordered.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("등록된 추출 작업이 없습니다.");
            empty.setTextColor(Color.rgb(148, 163, 184));
            empty.setTextSize(13);
            empty.setPadding(dp(8), dp(16), dp(8), dp(16));
            empty.setGravity(Gravity.CENTER);
            queueListContainer.addView(empty);
            return;
        }

        int waitOrder = 0;
        for (DownloadService.Job job : ordered) {
            int cardBg;
            int borderColor;
            int badgeBg;
            int badgeFg;
            String badgeText;
            String detailText;
            int detailColor = Color.rgb(148, 163, 184);
            boolean cancelable = false;

            switch (job.state) {
                case RUNNING -> {
                    cardBg = Color.rgb(20, 32, 36);
                    borderColor = Color.rgb(16, 185, 129);
                    badgeBg = Color.rgb(16, 185, 129);
                    badgeFg = Color.rgb(6, 19, 14);
                    badgeText = "진행 중";
                    detailText = job.progressSummary();
                    detailColor = Color.rgb(167, 243, 208);
                    cancelable = true;
                }
                case QUEUED -> {
                    waitOrder++;
                    cardBg = Color.rgb(24, 30, 42);
                    borderColor = Color.rgb(56, 189, 248);
                    badgeBg = Color.rgb(14, 116, 144);
                    badgeFg = Color.WHITE;
                    badgeText = "대기 #" + waitOrder;
                    detailText = "앞선 추출이 끝나면 자동으로 시작됩니다.";
                    cancelable = true;
                }
                case DONE -> {
                    cardBg = Color.rgb(24, 30, 34);
                    borderColor = Color.rgb(34, 84, 61);
                    badgeBg = Color.rgb(22, 101, 52);
                    badgeFg = Color.rgb(220, 252, 231);
                    badgeText = "완료";
                    detailText = job.filename == null ? "다운로드/WVdl" : "다운로드/WVdl/" + job.filename;
                }
                case FAILED -> {
                    cardBg = Color.rgb(38, 22, 26);
                    borderColor = Color.rgb(159, 18, 57);
                    badgeBg = Color.rgb(159, 18, 57);
                    badgeFg = Color.WHITE;
                    badgeText = "실패";
                    detailText = job.error == null ? "저장에 실패했습니다." : job.error;
                    detailColor = Color.rgb(253, 164, 175);
                }
                default -> {
                    cardBg = Color.rgb(28, 30, 36);
                    borderColor = Color.rgb(63, 70, 82);
                    badgeBg = Color.rgb(71, 85, 105);
                    badgeFg = Color.rgb(226, 232, 240);
                    badgeText = "취소됨";
                    detailText = "사용자가 취소했습니다.";
                }
            }

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackground(pillDrawable(cardBg, borderColor, dp(12)));
            card.setPadding(dp(12), dp(10), dp(10), dp(10));
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
            cardLp.bottomMargin = dp(10);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);

            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView badge = new TextView(this);
            badge.setText(badgeText);
            badge.setTextSize(11);
            badge.setTypeface(null, Typeface.BOLD);
            badge.setTextColor(badgeFg);
            badge.setBackground(pillDrawable(badgeBg, Color.TRANSPARENT, dp(999)));
            badge.setPadding(dp(8), dp(2), dp(8), dp(2));
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(-2, -2);
            badgeLp.rightMargin = dp(8);
            topRow.addView(badge, badgeLp);

            TextView titleView = new TextView(this);
            titleView.setText(job.displayTitle());
            titleView.setTextSize(13.5f);
            titleView.setTypeface(null, Typeface.BOLD);
            titleView.setTextColor(Color.rgb(241, 245, 249));
            titleView.setMaxLines(2);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            topRow.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));

            info.addView(topRow, new LinearLayout.LayoutParams(-1, -2));

            if (job.state == DownloadService.JobState.RUNNING) {
                ProgressBar rowProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                rowProgress.setMax(100);
                rowProgress.setProgressTintList(ColorStateList.valueOf(Color.rgb(16, 185, 129)));
                rowProgress.setProgressBackgroundTintList(ColorStateList.valueOf(Color.rgb(45, 55, 65)));
                if (job.percent >= 0) {
                    rowProgress.setIndeterminate(false);
                    rowProgress.setProgress(job.percent);
                } else {
                    rowProgress.setIndeterminate(true);
                }
                LinearLayout.LayoutParams rpbLp = new LinearLayout.LayoutParams(-1, dp(4));
                rpbLp.topMargin = dp(6);
                info.addView(rowProgress, rpbLp);
            }

            TextView detailView = new TextView(this);
            detailView.setText(detailText);
            detailView.setTextSize(12);
            detailView.setTextColor(detailColor);
            detailView.setMaxLines(2);
            detailView.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(-1, -2);
            detailLp.topMargin = dp(5);
            info.addView(detailView, detailLp);

            card.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

            if (cancelable) {
                int btnBg = job.state == DownloadService.JobState.RUNNING
                        ? Color.rgb(185, 28, 28) : Color.rgb(127, 29, 29);
                int jobId = job.id;
                Button rowCancel = styledButton("취소", btnBg, Color.WHITE,
                        () -> DownloadService.cancelJob(this, jobId));
                rowCancel.setTextSize(12);
                rowCancel.setTypeface(null, Typeface.BOLD);
                rowCancel.setPadding(dp(12), 0, dp(12), 0);
                LinearLayout.LayoutParams rcLp = new LinearLayout.LayoutParams(-2, dp(34));
                rcLp.leftMargin = dp(10);
                card.addView(rowCancel, rcLp);
            }

            queueListContainer.addView(card, cardLp);
        }
    }

    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        }
    }

    private void enqueueDownload(MediaSource source, String qualityLabel, double durationSec) {
        if (protectedMedia) { return; }
        setPickMode(false);
        ensureNotificationPermission();
        List<MediaCapture.KeyPoint> missing = capture.missingRotatingKeys(source.uri(), source.selectedVariant());
        if (!missing.isEmpty()) {
            JavaScriptReplyProxy proxy = capture.findReplyProxy(source.uri(), source.selectedVariant(), source.referrer());
            if (proxy != null) {
                prepareKeysAndEnqueue(source, qualityLabel, durationSec, missing, proxy, pageGeneration);
                return;
            }
        }
        enqueueDownloadNow(source, qualityLabel, durationSec);
    }

    private void prepareKeysAndEnqueue(MediaSource source, String qualityLabel, double durationSec,
                                       List<MediaCapture.KeyPoint> missing, JavaScriptReplyProxy proxy, int generation) {
        final int totalMissing = missing.size();
        final int[] index = {0};
        final int[] stepTicks = {0};
        final boolean[] seekSent = {false};

        Runnable step = new Runnable() {
            @Override public void run() {
                if (isDestroyed() || generation != pageGeneration) {
                    try { proxy.postMessage("{\"type\":\"restoreSeek\"}"); } catch (RuntimeException ignored) { }
                    return;
                }
                while (index[0] < totalMissing && capture.hasExactKey(missing.get(index[0]))) {
                    index[0]++;
                    stepTicks[0] = 0;
                    seekSent[0] = false;
                }
                if (index[0] >= totalMissing || capture.isDirectOnlyKeys(missing)) {
                    try { proxy.postMessage("{\"type\":\"restoreSeek\"}"); } catch (RuntimeException ignored) { }
                    enqueueDownloadNow(source, qualityLabel, durationSec);
                    return;
                }
                MediaCapture.KeyPoint kp = missing.get(index[0]);
                if (!seekSent[0]) {
                    seekSent[0] = true;
                    stepTicks[0] = 0;
                    if (!hasActiveDownload()) {
                        status.setText("구간 암호화 키 준비 중… (" + (index[0] + 1) + "/" + totalMissing + ")");
                    }
                    try {
                        proxy.postMessage(String.format(Locale.ROOT, "{\"type\":\"seekKey\",\"time\":%.2f}", kp.seekSec));
                    } catch (RuntimeException failed) {
                        enqueueDownloadNow(source, qualityLabel, durationSec);
                        return;
                    }
                    handler.postDelayed(this, 200L);
                    return;
                }
                stepTicks[0]++;
                double nudge1 = kp.spanSec > 2.0 ? Math.min(3.0, kp.spanSec * 0.25) : 1.5;
                double nudge2 = kp.spanSec > 4.0 ? Math.min(7.0, kp.spanSec * 0.5) : 3.0;
                if (stepTicks[0] == 15) {
                    try {
                        proxy.postMessage(String.format(Locale.ROOT, "{\"type\":\"seekKey\",\"time\":%.2f}", kp.seekSec + nudge1));
                    } catch (RuntimeException ignored) { }
                } else if (stepTicks[0] == 34) {
                    try {
                        proxy.postMessage(String.format(Locale.ROOT, "{\"type\":\"seekKey\",\"time\":%.2f}", kp.seekSec + nudge2));
                    } catch (RuntimeException ignored) { }
                }
                if (stepTicks[0] >= 65) {
                    index[0]++;
                    stepTicks[0] = 0;
                    seekSent[0] = false;
                    handler.post(this);
                    return;
                }
                handler.postDelayed(this, 200L);
            }
        };
        handler.post(step);
    }

    private void enqueueDownloadNow(MediaSource source, String qualityLabel, double durationSec) {
        boolean wasRunning = hasActiveDownload();
        DownloadService.Job job = DownloadService.enqueue(
                this,
                page.getTitle(),
                qualityLabel,
                source,
                page.getSettings().getUserAgentString(),
                capture.snapshot(),
                durationSec);
        if (wasRunning) {
            status.setText("대기열에 추가됨 · " + job.displayTitle());
        }
    }

    private void checkForAppUpdate() {
        AppUpdater.check(this, info -> {
            if (info == null || isDestroyed() || isFinishing()) { return; }
            availableUpdate = info;
            updateBannerText.setText("새 버전 v" + info.versionName + " 업데이트 가능");
            updateBanner.setVisibility(View.VISIBLE);
            if (!AppUpdater.isDismissed(this, info.versionCode)) {
                showUpdateDialog(info);
            }
        });
    }

    private void showUpdateDialog(AppUpdater.ReleaseInfo info) {
        if (isDestroyed() || isFinishing()) { return; }
        if (updateDialog != null && updateDialog.isShowing()) { return; }
        StringBuilder message = new StringBuilder();
        message.append("현재 버전: v").append(BuildConfig.VERSION_NAME).append('\n');
        message.append("최신 버전: v").append(info.versionName);
        if (!info.commit.isEmpty()) {
            message.append(" (").append(info.commit).append(')');
        }
        if (!info.notes.isEmpty()) {
            message.append("\n\n변경 내용:\n").append(info.notes);
        }
        updateDialog = new AlertDialog.Builder(this)
                .setTitle("새 업데이트 알림")
                .setMessage(message.toString())
                .setPositiveButton("지금 업데이트", (d, w) -> startAppUpdateDownload(info))
                .setNegativeButton("나중에", (d, w) -> AppUpdater.markDismissed(this, info.versionCode))
                .create();
        updateDialog.setOnDismissListener(d -> updateDialog = null);
        updateDialog.show();
    }

    private void startAppUpdateDownload(AppUpdater.ReleaseInfo info) {
        if (activeUpdateDownload != null) { return; }
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(16), dp(20), dp(10));

        TextView label = new TextView(this);
        label.setText("v" + info.versionName + " 다운로드 준비 중…");
        label.setTextSize(14);
        body.addView(label);

        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(true);
        bar.setProgressTintList(ColorStateList.valueOf(Color.rgb(16, 185, 129)));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, dp(6));
        barLp.topMargin = dp(12);
        body.addView(bar, barLp);

        AppUpdater.DownloadTask task = new AppUpdater.DownloadTask();
        activeUpdateDownload = task;

        AlertDialog progressDialog = new AlertDialog.Builder(this)
                .setTitle("업데이트 다운로드")
                .setView(body)
                .setCancelable(false)
                .setNegativeButton("취소", (d, w) -> task.cancel())
                .create();
        updateDialog = progressDialog;
        progressDialog.setOnDismissListener(d -> {
            if (updateDialog == progressDialog) { updateDialog = null; }
        });
        progressDialog.show();

        task.start(this, info, new AppUpdater.DownloadCallback() {
            @Override public void onProgress(int percent, long downloadedBytes, long totalBytes) {
                if (isDestroyed() || !progressDialog.isShowing()) { return; }
                if (percent >= 0) {
                    bar.setIndeterminate(false);
                    bar.setProgress(percent);
                    label.setText(String.format(Locale.ROOT, "다운로드 중… %d%% (%.1f / %.1f MB)",
                            percent, downloadedBytes / (1024.0 * 1024.0), totalBytes / (1024.0 * 1024.0)));
                } else {
                    bar.setIndeterminate(true);
                    label.setText(String.format(Locale.ROOT, "다운로드 중… %.1f MB",
                            downloadedBytes / (1024.0 * 1024.0)));
                }
            }

            @Override public void onFinished(File apkFile, String error, boolean canceled) {
                if (activeUpdateDownload == task) { activeUpdateDownload = null; }
                if (progressDialog.isShowing()) {
                    try { progressDialog.dismiss(); } catch (RuntimeException ignored) { }
                }
                if (isDestroyed() || isFinishing() || canceled) { return; }
                if (apkFile == null || error != null) {
                    new AlertDialog.Builder(BrowserActivity.this)
                            .setTitle("업데이트 실패")
                            .setMessage(error == null ? "업데이트 파일을 내려받지 못했습니다." : error)
                            .setPositiveButton("닫기", null)
                            .show();
                    return;
                }
                triggerApkInstall(apkFile);
            }
        });
    }

    private void triggerApkInstall(File apkFile) {
        if (AppUpdater.canInstallPackages(this)) {
            updateBanner.setVisibility(View.GONE);
            AppUpdater.installApk(this, apkFile);
            return;
        }
        pendingInstallApk = apkFile;
        new AlertDialog.Builder(this)
                .setTitle("설치 권한 필요")
                .setMessage("앱을 바로 업데이트하려면 '이 출처 허용'을 켜 주세요. 설정 후 돌아오면 설치 화면이 자동으로 열립니다.")
                .setPositiveButton("설정으로 이동", (d, w) -> startActivity(AppUpdater.unknownSourcesIntent(this)))
                .setNegativeButton("취소", (d, w) -> pendingInstallApk = null)
                .show();
    }

    private static boolean sameSite(Uri first, Uri second) {
        String a = first.getHost().toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
        String b = second.getHost().toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
        return a.equals(b);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class SafeChromeClient extends WebChromeClient {
        @Override public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, android.os.Message resultMsg) {
            if (BuildConfig.DEBUG) { Log.i(TAG, "blocked popup window"); }
            if (!hasActiveDownload()) { status.setText("새 창 광고 팝업을 차단했습니다."); }
            return false;
        }

        @Override public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
            result.cancel();
            return true;
        }

        @Override public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
            result.cancel();
            return true;
        }

        @Override public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
            result.cancel();
            return true;
        }

        @Override public boolean onJsBeforeUnload(WebView view, String url, String message, JsResult result) {
            result.confirm();
            return true;
        }
    }

    private final class PageClient extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri raw = request.getUrl();
            String scheme = raw == null || raw.getScheme() == null ? "" : raw.getScheme().toLowerCase(Locale.ROOT);
            boolean isHttp = "http".equals(scheme) || "https".equals(scheme);
            if (!isHttp) {
                if (!request.isForMainFrame() && ("about".equals(scheme) || "blob".equals(scheme))) { return false; }
                if (BuildConfig.DEBUG) { Log.i(TAG, "blocked non-http scheme=" + scheme); }
                if (!hasActiveDownload()) { status.setText("외부 앱 이동을 차단했습니다."); }
                return true;
            }
            if (!request.isForMainFrame()) { return false; }
            Uri target = MediaSource.httpUri(raw.toString());
            if (target == null) { return true; }
            Uri previous = MediaSource.httpUri(currentPage);
            if (previous == null || sameSite(previous, target)) { return false; }
            if (allowInitialRedirect && request.isRedirect()) { return false; }
            if (BuildConfig.DEBUG) { Log.i(TAG, "blocked cross-site nav " + target.getHost() + " redirect=" + request.isRedirect()); }
            if (!hasActiveDownload()) { status.setText("외부 이동 차단 · " + target.getHost()); }
            return true;
        }

        @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
            pageGeneration++;
            currentPage = url;
            pickMode = false;
            catalog.clear();
            capture.clear();
            frames.clear();
            protectedMedia = false;
            updateActionButtons();
            if (!hasActiveDownload()) { status.setText("페이지 여는 중…"); }
        }

        @Override public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
            updateBackHandler();
        }

        @Override public void onPageFinished(WebView view, String url) {
            if (!currentPage.equals(url)) { return; }
            allowInitialRedirect = false;
            if (MediaSource.httpUri(url) != null) {
                address.setText(url);
                if (!hasActiveDownload() && "페이지 여는 중…".contentEquals(status.getText())) {
                    status.setText("화면에서 선택을 눌러 추출할 영상을 고르세요.");
                }
            }
            scan();
        }

        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if ("GET".equals(request.getMethod())) {
                String url = request.getUrl().toString();
                if (!MediaSource.kind(request.getUrl(), null).isEmpty()) {
                    int generation = pageGeneration;
                    String referrer = request.getRequestHeaders().entrySet().stream()
                            .filter(item -> "referer".equalsIgnoreCase(item.getKey())).map(java.util.Map.Entry::getValue)
                            .findFirst().orElse(currentPage);
                    boolean mainFrame = sameSiteOrEmpty(referrer, currentPage);
                    handler.post(() -> {
                        if (generation == pageGeneration && !isDestroyed()) {
                            remember(url, null, referrer, mainFrame, true, false);
                        }
                    });
                }
            }
            return null;
        }

        private boolean sameSiteOrEmpty(String referrer, String pageUrl) {
            Uri r = MediaSource.httpUri(referrer);
            Uri p = MediaSource.httpUri(pageUrl);
            return r == null || p == null || sameSite(r, p);
        }

        @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame() && !hasActiveDownload()) {
                status.setText("페이지 연결 실패 · " + error.getDescription());
                if (BuildConfig.DEBUG) { Log.i(TAG, "page failed " + request.getUrl().getHost() + " " + error.getDescription()); }
            }
        }

        @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse error) {
            if (request.isForMainFrame() && !hasActiveDownload()) {
                status.setText("페이지 서버 응답 · HTTP " + error.getStatusCode());
            }
            if (BuildConfig.DEBUG && (request.isForMainFrame() || !MediaSource.kind(request.getUrl(), null).isEmpty())) {
                Log.i(TAG, "response " + request.getUrl().getHost() + " HTTP " + error.getStatusCode());
            }
        }
    }
}
