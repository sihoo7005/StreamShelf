package com.example.cafepocket;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Base64;
import android.webkit.CookieManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Fetches an article using the app's existing Naver login cookies. */
final class CafeArticleFetcher {
    private static final Pattern CAFE_IDS_PATH = Pattern.compile("/cafes/(\\d+)/articles/(\\d+)");
    private static final Pattern CAFE_NAMED_PATH = Pattern.compile("/cafes/([A-Za-z0-9_]+)/articles/([0-9]+)");
    private static final Pattern CAFE_SHORT_PATH = Pattern.compile("^/([A-Za-z0-9_]+)/([0-9]+)/?$");
    private static final Pattern CAFE_ID_IN_HOME = Pattern.compile("(?:g_sClubId|clubId|clubid)[^0-9]{0,20}([0-9]{4,12})");
    private final SharedPreferences settings;
    private final BooleanSupplier onWifi;
    private final BooleanSupplier networkAllowed;

    CafeArticleFetcher(Context context, BooleanSupplier onWifi, BooleanSupplier networkAllowed) {
        this.settings = context.getSharedPreferences("cafe_pocket_settings", Context.MODE_PRIVATE);
        this.onWifi = onWifi;
        this.networkAllowed = networkAllowed;
    }

    private static boolean isAllowedEntryUrl(String value) {
        Uri uri = Uri.parse(value);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) return false;
        host = host.toLowerCase(Locale.ROOT);
        return host.equals("cafe.naver.com") || host.endsWith(".cafe.naver.com") || host.equals("naver.me");
    }

    String[] fetchArticleHtml(String articleUrl, String userAgent) throws IOException {
        if (settings.getBoolean("wifiOnly", true) && !onWifi.getAsBoolean()) throw new IOException("와이파이에 연결한 뒤 다시 시도해 주세요.");
        articleUrl = resolveCafeUrl(articleUrl, userAgent);
        Uri uri = Uri.parse(articleUrl);
        String path = uri.getPath() == null ? "" : uri.getPath();
        Matcher ids = CAFE_IDS_PATH.matcher(path);
        String cafeId = null, articleId = null, cafeName = null;
        if (ids.find()) { cafeId = ids.group(1); articleId = ids.group(2); }
        if (cafeId == null) {
            cafeId = uri.getQueryParameter("clubid");
            if (cafeId == null) cafeId = uri.getQueryParameter("clubId");
            articleId = uri.getQueryParameter("articleid");
            if (articleId == null) articleId = uri.getQueryParameter("articleId");
        }
        if (cafeId == null || !cafeId.matches("\\d+")) {
            Matcher namedPath = CAFE_NAMED_PATH.matcher(path);
            Matcher shortPath = CAFE_SHORT_PATH.matcher(path);
            if (namedPath.find()) { cafeName = namedPath.group(1); articleId = namedPath.group(2); }
            else if (shortPath.find()) { cafeName = shortPath.group(1); articleId = shortPath.group(2); }
            String token = uri.getQueryParameter("art");
            if (token != null && articleId != null) {
                try {
                    String[] sections = token.split("\\.");
                    if (sections.length >= 3) {
                        String decoded = new String(Base64.decode(sections[2], Base64.URL_SAFE | Base64.NO_WRAP), StandardCharsets.UTF_8);
                        JSONObject info = new JSONObject(decoded);
                        String tokenArticle = info.optString("articleId", "");
                        String tokenCafe = info.optString("cafeId", "");
                        if (articleId.equals(tokenArticle) && tokenCafe.matches("[0-9]+")) cafeId = tokenCafe;
                    }
                } catch (Exception ignored) { }
            }
            if ((cafeId == null || !cafeId.matches("\\d+")) && cafeName != null)
                cafeId = lookupCafeId(cafeName, userAgent);
        }
        if (cafeId == null || articleId == null || !cafeId.matches("\\d+") || !articleId.matches("\\d+"))
            throw new IOException("글 주소에서 카페 ID와 글 번호를 찾지 못했습니다. 다른 형태의 글 주소를 사용해 주세요.");
        String apiCafe = cafeName == null ? cafeId : cafeName;
        Uri.Builder api = Uri.parse("https://article.cafe.naver.com/gw/v4/cafes/").buildUpon()
                .appendPath(apiCafe).appendPath("articles").appendPath(articleId);
        String art = uri.getQueryParameter("art");
        if (art != null) api.appendQueryParameter("art", art);
        api.appendQueryParameter("useCafeId", cafeName == null ? "true" : "false");
        String apiUrl = api.build().toString();
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(apiUrl).openConnection();
            connection.setConnectTimeout(12000); connection.setReadTimeout(12000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json, text/plain, */*");
            connection.setRequestProperty("Referer", articleUrl);
            connection.setRequestProperty("User-Agent", userAgent);
            connection.setRequestProperty("X-Cafe-Product", "mweb");
            connection.setRequestProperty("X-Cafe-Client-Version", "1.0.0");
            connection.setRequestProperty("Origin", "https://m.cafe.naver.com");
            String cookie = CookieManager.getInstance().getCookie(apiUrl);
            if (cookie == null) cookie = "";
            if (!cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("글을 직접 가져오지 못했습니다 (HTTP " + status + "). 로그인 상태와 글 접근 권한을 확인해 주세요.");
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            try (InputStream input = connection.getInputStream()) {
                byte[] buffer = new byte[8192]; int count;
                while ((count = input.read(buffer)) != -1) {
                    if (!networkAllowed.getAsBoolean()) throw new IOException("와이파이 연결이 끊겼습니다.");
                    if (data.size() + count > 8 * 1024 * 1024) throw new IOException("글 데이터가 너무 큽니다.");
                    data.write(buffer, 0, count);
                }
            }
            JSONObject response = new JSONObject(data.toString("UTF-8"));
            String html = findContentHtml(response);
            if (html == null) throw new IOException("네이버 응답에서 글 본문을 찾지 못했습니다. 앱에서 글을 열어 저장해 주세요.");
            JSONObject result = response.optJSONObject("result");
            JSONObject article = result == null ? null : result.optJSONObject("article");
            String originalTitle = article == null ? "" : article.optString("subject", "");
            return new String[]{html, originalTitle};
        } catch (IOException ex) { throw ex; }
        catch (Exception ex) { throw new IOException("글 데이터를 읽지 못했습니다. 앱에서 글을 열어 저장해 주세요."); }
        finally { if (connection != null) connection.disconnect(); }
    }

    private String resolveCafeUrl(String address, String userAgent) throws IOException {
        for (int i = 0; i < 5; i++) {
            Uri uri = Uri.parse(address);
            if (!isAllowedEntryUrl(address) || !"https".equalsIgnoreCase(uri.getScheme()))
                throw new IOException("안전한 네이버 카페 주소가 아닙니다.");
            if (!"naver.me".equalsIgnoreCase(uri.getHost())) return address;
            HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(12000); connection.setReadTimeout(12000);
                connection.setRequestProperty("User-Agent", userAgent);
                int code = connection.getResponseCode();
                String location = connection.getHeaderField("Location");
                if (code < 300 || code >= 400 || location == null) throw new IOException("짧은 주소를 변환하지 못했습니다.");
                address = new URL(new URL(address), location).toString();
            } finally { connection.disconnect(); }
        }
        throw new IOException("짧은 주소를 변환하지 못했습니다.");
    }

    private String lookupCafeId(String cafeName, String userAgent) throws IOException {
        // 카페 이름 -> ID 는 거의 바뀌지 않으므로 한 번 찾으면 기억해 둔다. (cafeName 은 [A-Za-z0-9_]+ 로 이미 검증됨)
        String cacheKey = "cafeId_" + cafeName;
        String cached = settings.getString(cacheKey, null);
        if (cached != null && cached.matches("[0-9]{4,12}")) return cached;

        String homeUrl = "https://cafe.naver.com/" + cafeName;
        HttpURLConnection connection = (HttpURLConnection) new URL(homeUrl).openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(12000); connection.setReadTimeout(12000);
            connection.setRequestProperty("User-Agent", userAgent);
            String cookie = CookieManager.getInstance().getCookie(homeUrl);
            if (cookie != null) connection.setRequestProperty("Cookie", cookie);
            if (connection.getResponseCode() != 200) throw new IOException("카페 ID를 찾지 못했습니다. 카페 글의 다른 형식 주소를 사용해 주세요.");
            // ID 는 보통 페이지 앞쪽에 있으므로 찾는 즉시 멈춘다. (정규식 대상은 ASCII 라 ISO-8859-1 로 읽어도 안전)
            StringBuilder text = new StringBuilder();
            try (InputStream in = connection.getInputStream()) {
                byte[] buffer = new byte[8192]; int count; int total = 0;
                while ((count = in.read(buffer)) != -1) {
                    if (!networkAllowed.getAsBoolean()) throw new IOException("와이파이 연결이 끊겼습니다.");
                    if (total + count > 2 * 1024 * 1024) break;
                    total += count;
                    text.append(new String(buffer, 0, count, StandardCharsets.ISO_8859_1));
                    // 새로 들어온 부분 + 앞쪽 64자만 검사한다. 숫자가 청크 끝에서 잘렸을 수 있으니 뒤에 문자가 더 있을 때만 인정.
                    String window = text.substring(Math.max(0, text.length() - count - 64));
                    Matcher id = CAFE_ID_IN_HOME.matcher(window);
                    if (id.find() && id.end(1) < window.length()) {
                        settings.edit().putString(cacheKey, id.group(1)).apply();
                        return id.group(1);
                    }
                }
            }
            Matcher id = CAFE_ID_IN_HOME.matcher(text);
            if (id.find()) {
                settings.edit().putString(cacheKey, id.group(1)).apply();
                return id.group(1);
            }
            throw new IOException("카페 ID를 찾지 못했습니다. 카페 글의 다른 형식 주소를 사용해 주세요.");
        } finally { connection.disconnect(); }
    }

    private static String findContentHtml(Object value) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            String html = object.optString("contentHtml", "");
            if (!html.isEmpty() && !"null".equals(html)) return html;
            java.util.Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String found = findContentHtml(object.opt(keys.next()));
                if (found != null) return found;
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) {
                String found = findContentHtml(array.opt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

}
