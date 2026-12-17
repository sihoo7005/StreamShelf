package com.example.cafepocket;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.Html;
import android.webkit.CookieManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** Saves article HTML and images to the existing offline library. */
final class CafeArticleWriter {
    interface Listener {
        void onProgress(int done, int total);
        void onSaved(int missing);
        void onFailed(File file, String error);
    }
    private static final int DEFAULT_IMAGE_THREADS = 20;
    private static final long ARTICLE_IMAGE_LIMIT = 512L * 1024 * 1024;
    private static final Pattern IMG_TAG = Pattern.compile("(?is)<img\\b[^>]*>");
    private static final Pattern IMG_SRC_ATTR = Pattern.compile("(?is)(?:^|\\s)(src|data-src|data-lazy-src)\\s*=\\s*(['\\\"])(.*?)\\2");
    private static final Pattern IMG_URL_ATTRS = Pattern.compile("(?is)\\s+(?:src|srcset|data-src|data-lazy-src|loading|decoding)\\s*=\\s*(['\\\"]).*?\\1");
    private static final Pattern UNSAFE_BLOCKS = Pattern.compile("(?is)<(script|iframe|video|audio|form)\\b[^>]*>.*?</\\1\\s*>");
    private static final Pattern UNSAFE_VOID = Pattern.compile("(?is)<(source|input|button|link|meta)\\b[^>]*>");
    private static final Pattern INLINE_HANDLERS = Pattern.compile("(?is)\\s+on[a-z]+\\s*=\\s*(['\\\"]).*?\\1");
    private static final Pattern SRCSET_ATTRS = Pattern.compile("(?is)\\s+(srcset|data-src)\\s*=\\s*(['\\\"]).*?\\2");
    private static final String PAGE_HEAD = "<!doctype html><html lang='ko'><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><style>@font-face{font-family:NanumSquareNeo;src:url(file:///android_asset/fonts/NanumSquareNeo-Regular.woff2) format('woff2');font-weight:400;font-display:swap}body{font:16px/1.7 sans-serif;margin:16px;overflow-wrap:anywhere}img{max-width:100%;height:auto}.se-component,.se-component-content,.se-section,.se-module{max-width:100%;box-sizing:border-box}.se-text-paragraph{margin:0;min-height:1em}.se-text-paragraph-align-center{text-align:center}.se-text-paragraph-align-right{text-align:right}.se-text-paragraph-align-left{text-align:left}.se-image .se-component-content-fit{width:100%}.se-section-image{text-align:center}.se-section-align-left{text-align:left}.se-section-align-center{text-align:center}.se-section-align-right{text-align:right}.se-module-image{display:inline-block;max-width:100%;vertical-align:top}.se-imageStrip-container,.se-imageGroup-item{display:flex;flex-wrap:nowrap;width:100%;align-items:flex-start}.se-imageStrip-container>.se-module-image,.se-imageGroup-item>.se-module-image{flex:1 1 auto;min-width:0;max-width:100%;box-sizing:border-box}.se-imageStrip-container>.se-module-image img,.se-imageGroup-item>.se-module-image img{width:100%;height:auto}.se-module-image-link{display:inline-block;max-width:100%;vertical-align:top}.se-image-resource{display:block;max-width:100%;height:auto}.se-ff-nanumsquareneo{font-family:NanumSquareNeo,sans-serif}.se-fs-fs11{font-size:11px}.se-fs-fs13{font-size:13px}.se-fs-fs15{font-size:15px}.se-fs-fs16{font-size:16px}.se-fs-fs19{font-size:19px}.se-fs-fs24{font-size:24px}.se-fs-fs28{font-size:28px}.se-fs-fs30{font-size:30px}.se-fs-fs34{font-size:34px}.se-fs-fs38{font-size:38px}</style><h1>";
    private final Context context;
    private final SharedPreferences settings;
    private final BooleanSupplier networkAllowed;
    private final Listener listener;

    CafeArticleWriter(Context context, BooleanSupplier networkAllowed, Listener listener) {
        this.context = context.getApplicationContext();
        this.settings = context.getSharedPreferences("cafe_pocket_settings", Context.MODE_PRIVATE);
        this.networkAllowed = networkAllowed;
        this.listener = listener;
    }

    void writeArticleHtml(String title, String url, String contentHtml) {
        File file = null;
        try {
            String id = Storage.newId(); file = Storage.articleFile(context, id);
            URL base = new URL(url);

            // 1) <img> 태그를 한 번만 훑어서 위치와 다운로드할 주소를 모은다.
            List<int[]> spans = new ArrayList<>();                                   // 태그 위치 [start, end)
            List<String> resolvedPerTag = new ArrayList<>();                         // 태그별 절대 주소 (없으면 null)
            LinkedHashMap<String, Integer> indexByAddress = new LinkedHashMap<>();   // 같은 주소는 한 번만 받는다
            Map<String, String> fallbackByAddress = new java.util.HashMap<>();
            boolean highQuality = settings.getBoolean("highQualityImages", false);
            Pattern anchorTags = Pattern.compile("(?is)<a\\b[^>]*>|</a\\s*>");
            Pattern linkData = Pattern.compile("(?is)\\bdata-linkdata\\s*=\\s*(['\\\"])(.*?)\\1");
            Matcher anchors = anchorTags.matcher(contentHtml);
            boolean anchorAvailable = anchors.find();
            String originalImage = null;
            Matcher tags = IMG_TAG.matcher(contentHtml);
            while (tags.find()) {
                while (anchorAvailable && anchors.start() < tags.start()) {
                    String anchor = anchors.group();
                    originalImage = null;
                    if (!anchor.regionMatches(true, 0, "</a", 0, 3)) {
                        Matcher data = linkData.matcher(anchor);
                        if (data.find()) {
                            try {
                                String json = Html.fromHtml(data.group(2), Html.FROM_HTML_MODE_LEGACY).toString();
                                originalImage = new JSONObject(json).optString("src", null);
                            } catch (Exception ignored) { }
                        }
                    }
                    anchorAvailable = anchors.find();
                }
                String tag = tags.group();
                String found = null;
                Matcher attrs = IMG_SRC_ATTR.matcher(tag);
                while (attrs.find()) {
                    String candidate = attrs.group(3);
                    // 엔티티(&amp; 등)가 없으면 비싼 Html.fromHtml 을 건너뛴다.
                    if (candidate.indexOf('&') >= 0) candidate = Html.fromHtml(candidate, Html.FROM_HTML_MODE_LEGACY).toString();
                    if (!candidate.isEmpty() && !candidate.startsWith("data:") && (found == null || !"src".equalsIgnoreCase(attrs.group(1)))) found = candidate;
                }
                String resolved = null;
                if (found != null && !found.isEmpty()) {
                    try { resolved = new URL(base, found).toString(); } catch (Exception ignored) { }
                }
                String preferred = resolved;
                if (highQuality && originalImage != null && !originalImage.isEmpty()) {
                    try {
                        URL original = new URL(base, originalImage);
                        if ("https".equalsIgnoreCase(original.getProtocol())) preferred = original.toString();
                    } catch (Exception ignored) { }
                }
                if (preferred != null) {
                    if (!indexByAddress.containsKey(preferred)) indexByAddress.put(preferred, indexByAddress.size());
                    if (resolved != null && !resolved.equals(preferred)) fallbackByAddress.putIfAbsent(preferred, resolved);
                }
                spans.add(new int[]{tags.start(), tags.end()});
                resolvedPerTag.add(preferred);
            }

            // 2) 사진을 여러 장 동시에 받는다. (예전에는 한 장씩 순서대로 받았다)
            final int total = indexByAddress.size();
            final String[] names = new String[total];
            listener.onProgress(0, total);
            if (total > 0) {
                final AtomicLong bytesSaved = new AtomicLong();
                final AtomicInteger done = new AtomicInteger();
                int requested = settings.getInt("imageThreads", DEFAULT_IMAGE_THREADS);
                int threads = Math.max(1, Math.min(50, requested));
                ExecutorService pool = Executors.newFixedThreadPool(Math.min(threads, total));
                try {
                    List<Future<?>> jobs = new ArrayList<>();
                    for (Map.Entry<String, Integer> item : indexByAddress.entrySet()) {
                        final String address = item.getKey();
                        final int index = item.getValue();
                        jobs.add(pool.submit(() -> {
                            names[index] = downloadImage(address, id, index, bytesSaved);
                            String fallback = fallbackByAddress.get(address);
                            if (names[index] == null && fallback != null)
                                names[index] = downloadImage(fallback, id, index, bytesSaved);
                            listener.onProgress(done.incrementAndGet(), total);
                        }));
                    }
                    for (Future<?> job : jobs) job.get();   // get() 이 끝난 뒤에는 names[] 값이 안전하게 보인다.
                } finally { pool.shutdownNow(); }
            }

            // 3) 원래 HTML 사이사이에 결과를 끼워 넣는다.
            StringBuilder body = new StringBuilder(contentHtml.length() + 256);
            int last = 0, missing = 0;
            for (int i = 0; i < spans.size(); i++) {
                int[] span = spans.get(i);
                body.append(contentHtml, last, span[0]);
                String resolved = resolvedPerTag.get(i);
                String name = resolved == null ? null : names[indexByAddress.get(resolved)];
                if (name == null) {
                    body.append("<span>[사진을 저장하지 못했습니다]</span>");
                    missing++;
                } else {
                    String clean = IMG_URL_ATTRS.matcher(contentHtml.substring(span[0], span[1])).replaceAll("");
                    // clean 은 항상 "<img" 로 시작한다.
                    body.append("<img loading='lazy' decoding='async' src='").append(id).append("_images/").append(name).append("'")
                            .append(clean, 4, clean.length());
                }
                last = span[1];
            }
            body.append(contentHtml, last, contentHtml.length());

            String safeHtml = UNSAFE_BLOCKS.matcher(body).replaceAll("");
            safeHtml = UNSAFE_VOID.matcher(safeHtml).replaceAll("");
            safeHtml = INLINE_HANDLERS.matcher(safeHtml).replaceAll("");
            safeHtml = SRCSET_ATTRS.matcher(safeHtml).replaceAll("");
            if (!hasContent(safeHtml)) throw new IOException("저장할 글자를 찾지 못했습니다.");

            String page = PAGE_HEAD + Html.escapeHtml(title) + "</h1><main>" + safeHtml + "</main></html>";
            try (FileOutputStream output = new FileOutputStream(file)) { output.write(page.getBytes(StandardCharsets.UTF_8)); }
            if (!networkAllowed.getAsBoolean()) throw new IOException("저장이 중단되었습니다.");
            finishArticleSaved(id, title, url, file, missing);
        } catch (Exception ex) { listener.onFailed(file, ex.getMessage() == null ? "저장하지 못했습니다." : ex.getMessage()); }
    }

    /** 태그 밖에 글자가 있거나 <img> 가 하나라도 있으면 true. (전체 문자열을 복사하는 replaceAll 대신 한 번만 훑는다) */
    private static boolean hasContent(String html) {
        boolean inTag = false;
        for (int i = 0; i < html.length(); i++) {
            char c = html.charAt(i);
            if (c == '<') {
                if (html.regionMatches(true, i, "<img", 0, 4)) return true;
                inTag = true;
            } else if (c == '>') {
                inTag = false;
            } else if (!inTag && !Character.isWhitespace(c)) {
                return true;
            }
        }
        return false;
    }

    private void finishArticleSaved(String id, String title, String url, File file, int missing) throws Exception {
        Storage.add(context, new Storage.Entry(id, title, url, System.currentTimeMillis()));
        listener.onSaved(missing);
    }

    private String downloadImage(String address, String id, int index, AtomicLong bytesSaved) {
        HttpURLConnection connection = null;
        File output = null;
        long imageBytes = 0;
        boolean finished = false;
        try {
            if (index >= 500 || !networkAllowed.getAsBoolean()) return null;
            URL url = new URL(address);
            if (!"https".equalsIgnoreCase(url.getProtocol())) return null;
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(10000); connection.setReadTimeout(10000);
            String cookie = CookieManager.getInstance().getCookie(address);
            if (cookie != null) connection.setRequestProperty("Cookie", cookie);
            connection.setRequestProperty("Referer", "https://m.cafe.naver.com/");
            if (connection.getResponseCode() != 200) return null;
            String type = connection.getContentType();
            if (type == null || !type.startsWith("image/")) return null;
            String mime = type.toLowerCase(java.util.Locale.ROOT);
            String extension = mime.startsWith("image/png") ? "png"
                    : mime.startsWith("image/webp") ? "webp"
                    : mime.startsWith("image/gif") ? "gif"
                    : mime.startsWith("image/jpeg") ? "jpg" : null;
            if (extension == null) return null;
            long size = connection.getContentLengthLong();
            if (size >= 0 && bytesSaved.get() + size > ARTICLE_IMAGE_LIMIT) return null;
            String name = index + "." + extension;
            output = Storage.imageFile(context, id, name);
            try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(output)) {
                byte[] buffer = new byte[16384]; int n;
                while ((n = in.read(buffer)) != -1) {
                    if (!networkAllowed.getAsBoolean()) throw new IOException("Wi-Fi disconnected");
                    imageBytes += n;
                    // 여러 사진이 동시에 받으므로 합계는 AtomicLong 으로 센다.
                    if (bytesSaved.addAndGet(n) > ARTICLE_IMAGE_LIMIT) throw new IOException("Article image limit");
                    out.write(buffer, 0, n);
                }
            }
            finished = true;
            return name;
        } catch (Exception ex) {
            if (output != null) output.delete();
            bytesSaved.addAndGet(-imageBytes);   // 실패한 사진이 센 만큼 합계에서 되돌린다.
            return null;
        } finally {
            // 끝까지 정상적으로 읽었다면 disconnect() 하지 않아야 연결(TLS 포함)이 재사용된다.
            if (connection != null && !finished) connection.disconnect();
        }
    }

}
