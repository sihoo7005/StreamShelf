package com.example.cafepocket;

import dev.streamshelf.app.R;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.Html;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.InputStream;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.content.Context;
import android.webkit.CookieManager;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final String HOME_URL = "https://m.cafe.naver.com/";
    private WebView web;
    private EditText input;
    private CheckBox wifiOnly;
    private Button saveButton;
    private ProgressBar progress;
    private boolean saving;
    private boolean browsing;
    private volatile boolean directFetchUsed;
    private boolean waitingForNotificationPermission;
    private static final int NOTIFICATION_PERMISSION_REQUEST = 9;
    private SharedPreferences settings;
    private JSONArray saveQueue = new JSONArray();
    private String activeQueueId;
    private String queueProgress = "";

    // ---- 성능 관련 상수/캐시 ------------------------------------------------------
    private static final int[] IMAGE_THREAD_CHOICES = {4, 8, 12, 20, 50};
    private static final int DEFAULT_IMAGE_THREADS = 20;
    /** Wi-Fi 상태를 이 시간(ms) 안에는 다시 묻지 않는다. */
    private static final long NETWORK_RECHECK_MS = 1000;
    private volatile long lastNetworkCheck;
    private volatile boolean lastNetworkOk = true;
    private long lastProgressAt;
    private int lastProgressDone;

    // 정규식은 매번 compile 하지 않고 한 번만 만든다.
    private static final Pattern SHARED_URL = Pattern.compile("https?://[^\\s<>]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern CAFE_IDS_PATH = Pattern.compile("/cafes/(\\d+)/articles/(\\d+)");
    private static final Pattern CAFE_NAMED_PATH = Pattern.compile("/cafes/([A-Za-z0-9_]+)/articles/([0-9]+)");
    private static final Pattern CAFE_SHORT_PATH = Pattern.compile("^/([A-Za-z0-9_]+)/([0-9]+)/?$");


    @SuppressLint("SetJavaScriptEnabled")
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.cafe_activity_main);
        dev.streamshelf.app.UiInsets.INSTANCE.install(this, findViewById(android.R.id.content), true, () -> false);
        findViewById(R.id.cafe_returnToShelf).setOnClickListener(view -> returnToShelf());
        findViewById(R.id.exploreYoutube).setOnClickListener(view -> openSite("https://m.youtube.com/"));
        findViewById(R.id.exploreChzzk).setOnClickListener(view -> openSite("https://chzzk.naver.com/"));
        findViewById(R.id.exploreCime).setOnClickListener(view -> openSite("https://ci.me/"));
        findViewById(R.id.exploreCafe).setOnClickListener(view -> openSite(HOME_URL));
        input = findViewById(R.id.cafe_urlInput);
        wifiOnly = findViewById(R.id.cafe_wifiOnly);
        saveButton = findViewById(R.id.cafe_saveButton);
        progress = findViewById(R.id.cafe_progress);
        web = findViewById(R.id.cafe_browser);
        settings = getSharedPreferences("cafe_pocket_settings", MODE_PRIVATE);

        wifiOnly.setChecked(settings.getBoolean("wifiOnly", true));
        wifiOnly.setOnCheckedChangeListener((button, checked) ->
                settings.edit().putBoolean("wifiOnly", checked).apply());

        WebSettings webSettings = web.getSettings();
        webSettings.setJavaScriptEnabled(true);
        webSettings.setDomStorageEnabled(true);
        webSettings.setLoadsImagesAutomatically(true);
        webSettings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        webSettings.setAllowFileAccess(false);
        webSettings.setAllowContentAccess(false);
        webSettings.setCacheMode(WebSettings.LOAD_DEFAULT);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        // Service-worker fetches can bypass WebViewClient; guard them as well.
        ServiceWorkerController.getInstance().setServiceWorkerClient(new ServiceWorkerClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                if (!networkAllowed()) {
                    return new WebResourceResponse("text/plain", "UTF-8",
                            new ByteArrayInputStream(new byte[0]));
                }
                return null;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView view, int newProgress) {
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress < 100 ? View.VISIBLE : View.GONE);
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if ("cafepocket-save".equalsIgnoreCase(url.getScheme())) {
                    if (request.isForMainFrame() && "queue".equals(url.getHost())) {
                        String articleUrl = url.getQueryParameter("url");
                        if (isCafePage(view.getUrl()) && isArticleUrl(articleUrl)) enqueueArticle("", articleUrl, false);
                        else if (isVideoPage(view.getUrl()) && isVideoPage(articleUrl)) openVideoDownload(articleUrl);
                        else toast("저장할 글 주소를 확인하지 못했습니다.");
                    }
                    return true;
                }
                if (!isWebUrl(url)) {
                    if (request.hasGesture()) {
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW, url));
                        } catch (Exception ignored) {
                            toast("열 수 없는 링크입니다.");
                        }
                    }
                    return true;
                }
                if (wifiOnly.isChecked() && !onWifi()) {
                    toast("와이파이 전용 모드입니다. 저장글은 보관함에서 볼 수 있습니다.");
                    return true;
                }
                return false;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                // Block all network subresources as well as main pages when Wi-Fi disappears.
                if (!networkAllowed()) {
                    return new WebResourceResponse("text/plain", "UTF-8",
                            new ByteArrayInputStream(new byte[0]));
                }
                return null;
            }

            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (isWebUrl(Uri.parse(url))) findViewById(R.id.cafe_openCafeButton).setVisibility(View.GONE);
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (isWebUrl(Uri.parse(url)) && !input.hasFocus()) input.setText(url);
                if (isCafePage(url)) installListSaveButtons(view);
                else if (isVideoPage(url)) installVideoSaveButtons(view);
            }
        });

        findViewById(R.id.cafe_openCafeButton).setOnClickListener(view -> {
            if (wifiOnly.isChecked() && !onWifi()) {
                toast("와이파이에 연결한 뒤 카페를 열어 주세요.");
                return;
            }
            web.loadUrl(HOME_URL);
        });
        findViewById(R.id.cafe_linkModeButton).setOnClickListener(view -> setBrowseMode(false));
        findViewById(R.id.cafe_browseModeButton).setOnClickListener(view -> setBrowseMode(true));
        findViewById(R.id.cafe_settingsButton).setOnClickListener(view -> showSettings());
        findViewById(R.id.cafe_clearUrlButton).setOnClickListener(view -> input.setText(""));
        findViewById(R.id.exploreGoButton).setOnClickListener(view -> openInput());
        input.setOnEditorActionListener((view, action, event) -> { openInput(); return true; });
        findViewById(R.id.cafe_libraryButton).setOnClickListener(view ->
                startActivity(new Intent(this, LibraryActivity.class)));
        findViewById(R.id.cafe_backButton).setOnClickListener(view -> {
            if (web.canGoBack()) web.goBack();
        });
        saveButton.setOnClickListener(view -> startSaveFlow());
        findViewById(R.id.cafe_queueButton).setOnClickListener(view -> showQueue());
        updateQueueButton();

        if (state != null) {
            web.restoreState(state);
            setBrowseMode(state.getBoolean("browsing", false));
        } else {
            setBrowseMode(true);
            if (networkAllowed()) web.loadUrl(HOME_URL);
            else showWelcome();
            handleSharedUrl(getIntent());
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleSharedUrl(intent);
    }

    private void setBrowseMode(boolean browse) {
        browsing = browse;
        findViewById(R.id.cafe_urlRow).setVisibility(View.GONE);
        findViewById(R.id.cafe_linkHelp).setVisibility(browse ? View.GONE : View.VISIBLE);
        web.setVisibility(browse ? View.VISIBLE : View.GONE);
        findViewById(R.id.cafe_backButton).setVisibility(browse ? View.VISIBLE : View.GONE);
        findViewById(R.id.cafe_openCafeButton).setVisibility(browse && !isWebUrl(Uri.parse(web.getUrl() == null ? "" : web.getUrl())) ? View.VISIBLE : View.GONE);
        Button link = findViewById(R.id.cafe_linkModeButton);
        Button cafe = findViewById(R.id.cafe_browseModeButton);
        link.setBackgroundResource(browse ? R.drawable.cafe_bg_outline : R.drawable.cafe_bg_button);
        cafe.setBackgroundResource(browse ? R.drawable.cafe_bg_button : R.drawable.cafe_bg_outline);
        link.setTextColor(browse ? 0xFF12655F : 0xFFFFFFFF);
        cafe.setTextColor(browse ? 0xFFFFFFFF : 0xFF12655F);
    }

    private void openSite(String url) {
        if (!networkAllowed()) { toast("와이파이에 연결한 뒤 다시 시도해 주세요."); return; }
        setBrowseMode(true);
        web.loadUrl(url);
    }

    private void showSettings() {
        boolean highQuality = settings.getBoolean("highQualityImages", false);
        String[] choices = {"동시 사진 다운로드 수", "사진 화질: " + (highQuality ? "고화질" : "일반")};
        new AlertDialog.Builder(this).setTitle("설정").setItems(choices, (dialog, which) -> {
            if (which == 0) showDownloadThreads(); else showImageQuality();
        }).setNegativeButton("닫기", null).show();
    }

    private void showDownloadThreads() {
        int current = settings.getInt("imageThreads", DEFAULT_IMAGE_THREADS);
        String[] labels = new String[IMAGE_THREAD_CHOICES.length];
        int selected = 0;
        for (int i = 0; i < IMAGE_THREAD_CHOICES.length; i++) {
            labels[i] = IMAGE_THREAD_CHOICES[i] + "개";
            if (IMAGE_THREAD_CHOICES[i] == current) selected = i;
        }
        new AlertDialog.Builder(this).setTitle("동시 사진 다운로드 수")
                .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                    settings.edit().putInt("imageThreads", IMAGE_THREAD_CHOICES[which]).apply();
                    dialog.dismiss();
                    toast("동시 다운로드 " + IMAGE_THREAD_CHOICES[which] + "개");
                }).setNegativeButton("닫기", null).show();
    }

    private void showImageQuality() {
        boolean current = settings.getBoolean("highQualityImages", false);
        new AlertDialog.Builder(this).setTitle("사진 화질")
                .setSingleChoiceItems(new String[]{"일반", "고화질"}, current ? 1 : 0, (dialog, which) -> {
                    settings.edit().putBoolean("highQualityImages", which == 1).apply();
                    dialog.dismiss();
                    toast(which == 1 ? "고화질 사진을 우선 저장합니다." : "일반 사진으로 저장합니다.");
                }).setNegativeButton("닫기", null).show();
    }

    private void handleSharedUrl(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        if (!"text/plain".equals(intent.getType())) return;
        String text = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (text == null) return;
        Matcher m = SHARED_URL.matcher(text);
        while (m.find()) {
            String value = m.group().replaceAll("[),.\\]〉]+$", "");
            if (isAllowedEntryUrl(value)) {
                input.setText(value);
                setBrowseMode(false);
                toast("공유한 주소를 받았습니다. 저장 버튼을 눌러 주세요.");
                return;
            }
        }
        toast("네이버 카페 링크를 찾지 못했습니다.");
    }

    private void openInput() {
        String url = input.getText().toString().trim();
        if (url.isEmpty()) url = HOME_URL;
        if (!url.contains("://")) url = "https://" + url;
        if (!isWebUrl(Uri.parse(url))) {
            toast("올바른 사이트 주소를 입력해 주세요.");
            return;
        }
        if (wifiOnly.isChecked() && !onWifi()) {
            new AlertDialog.Builder(this).setTitle("와이파이가 연결되지 않았습니다")
                    .setMessage("데이터 사용을 막기 위해 페이지를 불러오지 않았습니다. 저장된 글은 '내 저장글'에서 읽을 수 있습니다.")
                    .setPositiveButton("확인", null).show();
            return;
        }
        ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE))
                .hideSoftInputFromWindow(input.getWindowToken(), 0);
        input.clearFocus();
        setBrowseMode(true);
        web.loadUrl(url);
    }

    private boolean onWifi() {
        ConnectivityManager manager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (manager == null) return false;
        Network active = manager.getActiveNetwork();
        if (active == null) return false;
        NetworkCapabilities caps = manager.getNetworkCapabilities(active);
        return caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
    }

    /**
     * "Wi-Fi 전용" 설정을 지키는지 확인한다. onWifi() 는 시스템 서비스를 부르는 비싼 호출이라
     * 다운로드 루프/WebView 요청마다 부르면 느려진다. 결과를 1초간 재사용한다.
     */
    private synchronized boolean networkAllowed() {
        if (!settings.getBoolean("wifiOnly", true)) return true;
        long now = SystemClock.elapsedRealtime();
        if (lastNetworkCheck != 0 && now - lastNetworkCheck < NETWORK_RECHECK_MS) return lastNetworkOk;
        boolean ok = onWifi();
        lastNetworkOk = ok;
        lastNetworkCheck = now;
        return ok;
    }

    private static boolean isWebUrl(Uri uri) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) return false;
        return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()));
    }

    private static boolean isCafePage(String url) {
        if (TextUtils.isEmpty(url)) return false;
        Uri uri = Uri.parse(url);
        if (!isWebUrl(uri)) return false;
        String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        return host.equals("cafe.naver.com") || host.endsWith(".cafe.naver.com");
    }

    private static boolean isAllowedEntryUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        Uri uri = Uri.parse(url);
        if (!isWebUrl(uri)) return false;
        String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        return host.equals("cafe.naver.com") || host.endsWith(".cafe.naver.com")
                || host.equals("naver.me");
    }

    private static boolean isArticleUrl(String value) {
        if (!isCafePage(value)) return false;
        Uri uri = Uri.parse(value);
        if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
        String path = uri.getPath();
        if (path == null) return false;
        if (CAFE_IDS_PATH.matcher(path).find() || CAFE_NAMED_PATH.matcher(path).find()
                || CAFE_SHORT_PATH.matcher(path).matches()) return true;
        return path.endsWith("/ArticleRead.nhn")
                && (uri.getQueryParameter("articleid") != null || uri.getQueryParameter("articleId") != null);
    }

    private static boolean isVideoPage(String value) {
        if (value == null) return false;
        Uri uri = Uri.parse(value);
        if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
        dev.streamshelf.app.PlatformRouter.Site site = dev.streamshelf.app.PlatformRouter.INSTANCE.recognize(value);
        return site == dev.streamshelf.app.PlatformRouter.Site.YOUTUBE ||
                site == dev.streamshelf.app.PlatformRouter.Site.CHZZK ||
                site == dev.streamshelf.app.PlatformRouter.Site.CIME;
    }

    private void installVideoSaveButtons(WebView view) {
        dev.streamshelf.app.PlatformRouter.Site site = dev.streamshelf.app.PlatformRouter.INSTANCE.recognize(view.getUrl());
        String asset = site == dev.streamshelf.app.PlatformRouter.Site.YOUTUBE ? "youtube_save_menu.js"
                : site == dev.streamshelf.app.PlatformRouter.Site.CHZZK ? "chzzk_save_menu.js" : "cime_save_menu.js";
        try (InputStream stream = getAssets().open(asset);
             java.io.ByteArrayOutputStream script = new java.io.ByteArrayOutputStream()) {
            byte[] bytes = new byte[4096];
            int count;
            while ((count = stream.read(bytes)) != -1) script.write(bytes, 0, count);
            view.evaluateJavascript(script.toString("UTF-8"), null);
        } catch (IOException ignored) { }
    }

    private void installListSaveButtons(WebView view) {
        // The site is a dynamic single-page app, so list rows can appear after loading.
        String js = "(function(){if(window.__cafePocketListObserver)return;"
                + "function isArticle(u){if(u.protocol!=='https:'||!(u.hostname==='cafe.naver.com'||u.hostname.endsWith('.cafe.naver.com')))return false;"
                + "return /\\/cafes\\/[A-Za-z0-9_]+\\/articles\\/[0-9]+(?:\\/|$)/.test(u.pathname)"
                + "||/^\\/[A-Za-z0-9_]+\\/[0-9]+\\/?$/.test(u.pathname)"
                + "||(/\\/ArticleRead\\.nhn$/i.test(u.pathname)&&(u.searchParams.has('articleid')||u.searchParams.has('articleId'))); }"
                + "var timer;function schedule(){clearTimeout(timer);timer=setTimeout(scan,150);}"
                + "function scan(){if(isArticle(new URL(location.href)))return;"
                + "document.querySelectorAll('a[href]').forEach(function(a){if(a.dataset.cafePocketButton)return;"
                + "var u;try{u=new URL(a.href,location.href);}catch(e){return;}if(!isArticle(u)||!a.textContent.trim())return;"
                + "var row=a.closest('li,[class*=article],[class*=Article]');if(!row)return;"
                + "a.dataset.cafePocketButton='1';var b=document.createElement('button');b.type='button';b.textContent='저장';"
                + "b.setAttribute('aria-label','이 글을 대기열에 저장');"
                + "b.style.cssText='display:inline-block;margin:4px 6px;padding:5px 9px;border:1px solid #117e79;border-radius:6px;background:#fff;color:#12655f;font-size:12px;position:relative;z-index:2;';"
                + "b.addEventListener('click',function(e){e.preventDefault();e.stopPropagation();location.href='cafepocket-save://queue?url='+encodeURIComponent(u.href);});"
                + "a.insertAdjacentElement('afterend',b);});}"
                + "window.__cafePocketListObserver=new MutationObserver(schedule);window.__cafePocketListObserver.observe(document.documentElement,{childList:true,subtree:true});"
                + "window.addEventListener('popstate',schedule);schedule();})()";
        view.evaluateJavascript(js, null);
    }

    private void startSaveFlow() {
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            waitingForNotificationPermission = true;
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION_REQUEST);
            return;
        }
        askToSave();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != NOTIFICATION_PERMISSION_REQUEST || !waitingForNotificationPermission) return;
        waitingForNotificationPermission = false;
        boolean granted = grantResults.length > 0 && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
        if (!granted) toast("알림을 허용하면 저장 진행률을 볼 수 있습니다. 저장은 계속할 수 있습니다.");
        askToSave();
    }

    private void askToSave() {
        String typedUrl = input.getText().toString().trim();
        String targetUrl = browsing ? web.getUrl() : typedUrl;
        if (targetUrl == null || !isWebUrl(Uri.parse(targetUrl))) {
            toast("먼저 저장할 페이지를 열어 주세요.");
            return;
        }
        if (!isAllowedEntryUrl(targetUrl)) {
            openVideoDownload(targetUrl);
            return;
        }
        final String saveUrl = targetUrl;
        new AlertDialog.Builder(this)
                .setTitle("오프라인 저장")
                .setMessage("글 주소를 다운로드 대기열에 추가합니다. 로그인 쿠키로 글과 사진을 가져옵니다.")
                .setNegativeButton("취소", null)
                .setPositiveButton("저장", (dialog, which) -> {
                    enqueueArticle("", saveUrl, false);
                }).show();
    }

    private void saveArticle(String title, String url, boolean pageLoaded) {
        if (saving) return;
        saving = true;
        saveButton.setText("대기열에 추가");
        updateQueueButton();
        Intent keepAlive = new Intent(this, SaveKeepAliveService.class);
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(keepAlive); else startService(keepAlive);
        directFetchUsed = false;
        if (pageLoaded) {
            SaveKeepAliveService.updateStatus(this, "열려 있는 페이지에서 내용을 읽는 중", 0, 0);
            extractArticleFromWebView(title, url);
            return;
        }
        String userAgent = web.getSettings().getUserAgentString();
        SaveKeepAliveService.updateStatus(this, "로그인 쿠키로 글 데이터를 요청 중", 0, 0);
        new Thread(() -> {
            try {
                String[] article = new CafeArticleFetcher(this, this::onWifi, this::networkAllowed).fetchArticleHtml(url, userAgent);
                String savedTitle = title.isEmpty() ? article[1] : title;
                if (savedTitle == null || savedTitle.trim().isEmpty()) savedTitle = "카페 글";
                directFetchUsed = true;
                SaveKeepAliveService.updateStatus(this, "쿠키 요청 성공 · 본문과 사진 저장 중", 0, 0);
                writeArticleHtml(savedTitle, url, article[0]);
            } catch (IOException ex) {
                finishSaving(null, ex.getMessage());
            }
        }).start();
    }

    private void extractArticleFromWebView(String title, String url) {
        String script = "(function(){var root=document.querySelector('.se-main-container, .article_viewer, #postContent, .ContentRenderer, article');"
                + "if(!root)return null;var clone=root.cloneNode(true);"
                + "var source=root.querySelectorAll('img'), target=clone.querySelectorAll('img');"
                + "for(var i=0;i<source.length;i++){var u=source[i].currentSrc||source[i].src;if(u)target[i].setAttribute('src',u);}"
                + "return clone.outerHTML;})()";
        web.evaluateJavascript(script, result -> {
            try {
                Object decoded = new JSONArray("[" + result + "]").get(0);
                if (!(decoded instanceof String) || ((String) decoded).trim().isEmpty()) {
                    finishSaving(null, "글 본문을 찾지 못했습니다. 페이지를 완전히 연 뒤 다시 시도해 주세요."); return;
                }
                new Thread(() -> writeArticleHtml(title, url, (String) decoded)).start();
            } catch (Exception ex) { finishSaving(null, "글 내용을 읽지 못했습니다."); }
        });
    }

    private void writeArticleHtml(String title, String url, String contentHtml) {
        new CafeArticleWriter(this, this::networkAllowed, new CafeArticleWriter.Listener() {
            @Override public void onProgress(int done, int total) { publishSaveProgress(done, total); }
            @Override public void onSaved(int missing) {
                runOnUiThread(() -> finishQueueItem(missing == 0 ? "완료" : "완료 · 사진 " + missing + "개 누락", false));
            }
            @Override public void onFailed(File file, String error) { finishSaving(file, error); }
        }).writeArticleHtml(title, url, contentHtml);
    }

    private synchronized void publishSaveProgress(int done, int total) {
        if (done == 0) { lastProgressDone = 0; lastProgressAt = 0; }
        else if (done <= lastProgressDone) return;
        lastProgressDone = done;
        // 사진마다 알림/버튼을 갱신하면 낭비이므로 0.4초에 한 번만 갱신한다. (처음과 마지막은 항상 갱신)
        long now = SystemClock.elapsedRealtime();
        if (done != 0 && done < total && now - lastProgressAt < 400) return;
        lastProgressAt = now;
        SaveKeepAliveService.updateNotification(this, done, total);
        runOnUiThread(() -> {
            queueProgress = total > 0 ? "사진 " + done + "/" + total : "글 저장 중";
            updateQueueButton();
        });
    }

    private void finishSaving(File failedFile, String error) {
        runOnUiThread(() -> {
            if (failedFile != null) failedFile.delete();
            finishQueueItem(error == null ? "완료" : error, error != null);
        });
    }

    private void restoreQueue() {
        try {
            saveQueue = new JSONArray(settings.getString("saveQueue", "[]"));
            for (int i = 0; i < saveQueue.length(); i++) {
                JSONObject item = saveQueue.optJSONObject(i);
                if (item != null && "진행 중".equals(item.optString("state"))) item.put("state", "대기");
            }
            persistQueue();
        } catch (Exception ex) { saveQueue = new JSONArray(); }
    }

    private boolean persistQueue() {
        return settings.edit().putString("saveQueue", saveQueue.toString()).commit();
    }

    private void enqueueArticle(String title, String url, boolean pageLoaded) {
        try {
            dev.streamshelf.app.DownloadQueue.INSTANCE.add(this, url, 0, 0, java.util.Collections.emptyList(), 0);
            updateQueueButton();
            toast("다운로드 대기열에 추가했습니다.");
            if (!dev.streamshelf.app.DownloadWorkGate.INSTANCE.isBusy()) {
                Intent service = new Intent(this, dev.streamshelf.app.DownloadService.class);
                service.setAction(dev.streamshelf.app.DownloadService.ACTION_QUEUE_WAKE);
                try { androidx.core.content.ContextCompat.startForegroundService(this, service); }
                catch (Exception ex) { toast("대기열에 저장했습니다. 다운로드 화면에서 다시 시작해 주세요."); }
            }
        } catch (Exception ex) { toast("대기열에 추가하지 못했습니다."); }
    }

    private void processQueue(boolean useCurrentPage) {
        if (saving) return;
        for (int i = 0; i < saveQueue.length(); i++) {
            JSONObject item = saveQueue.optJSONObject(i);
            if (item == null || !"대기".equals(item.optString("state"))) continue;
            try {
                item.put("state", "진행 중");
                if (!persistQueue()) { item.put("state", "대기"); toast("대기열을 저장하지 못했습니다."); return; }
                activeQueueId = item.optString("id");
                String url = item.optString("url");
                boolean loaded = useCurrentPage && url.equals(web.getUrl()) && web.getProgress() == 100;
                saveArticle(item.optString("title", ""), url, loaded);
            } catch (Exception ex) { toast("대기열을 시작하지 못했습니다."); }
            return;
        }
        updateQueueButton();
    }

    private void finishQueueItem(String result, boolean failed) {
        for (int i = 0; i < saveQueue.length(); i++) {
            JSONObject item = saveQueue.optJSONObject(i);
            if (item == null || !item.optString("id").equals(activeQueueId)) continue;
            try { item.put("state", failed ? "실패" : result); if (failed) item.put("error", result); }
            catch (Exception ignored) { }
            break;
        }
        if (!persistQueue()) toast("대기열 상태를 저장하지 못했습니다.");
        stopService(new Intent(this, SaveKeepAliveService.class));
        activeQueueId = null; queueProgress = ""; saving = false;
        saveButton.setText("오프라인 저장");
        updateQueueButton();
        processQueue(false);
    }

    private void updateQueueButton() {
        int waiting = 0;
        for (dev.streamshelf.app.DownloadQueue.Item item : dev.streamshelf.app.DownloadQueue.INSTANCE.list(this))
            if ("waiting".equals(item.getStatus()) || "running".equals(item.getStatus())) waiting++;
        Button button = findViewById(R.id.cafe_queueButton);
        if (button != null) button.setText("대기열 · " + waiting);
    }

    private void showQueue() {
        Intent shelf = new Intent(this, dev.streamshelf.app.MainActivity.class);
        shelf.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        shelf.putExtra("open_download_queue", true);
        startActivity(shelf);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private void showWelcome() {
        String html = "<!DOCTYPE html><html lang='ko'><meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<body style='font-family:sans-serif;text-align:center;color:#304844;padding:32px 20px;line-height:1.7'>"
                + "<h2>읽고 싶은 글을 저장하세요</h2><p>카페에서 글을 열고<br>오프라인 저장을 누르세요.</p></body></html>";
        web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        web.saveState(out);
        out.putBoolean("browsing", browsing);
        super.onSaveInstanceState(out);
    }

    @Override public void onBackPressed() {
        if (browsing && web.canGoBack()) web.goBack();
        else returnToShelf();
    }

    private void openVideoDownload(String url) {
        Intent shelf = new Intent(this, dev.streamshelf.app.MainActivity.class);
        shelf.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        shelf.putExtra("explore_video_url", url);
        startActivity(shelf);
    }

    private void returnToShelf() {
        Intent shelf = new Intent(this, dev.streamshelf.app.MainActivity.class);
        shelf.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        startActivity(shelf);
    }

    @Override protected void onDestroy() {
        ServiceWorkerController.getInstance().setServiceWorkerClient(null);
        web.destroy();
        super.onDestroy();
    }
}
