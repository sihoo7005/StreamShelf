package com.example.cafepocket;

import android.app.Activity;
import android.os.Bundle;
import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

public class CafeLoginActivity extends Activity {
    private WebView web;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                String host = Uri.parse(url).getHost();
                String cookies = CookieManager.getInstance().getCookie("https://naver.com");
                if (host != null && (host.equalsIgnoreCase("naver.com") ||
                        host.toLowerCase(java.util.Locale.ROOT).endsWith(".naver.com")) &&
                        !host.equalsIgnoreCase("nid.naver.com") && cookies != null &&
                        java.util.regex.Pattern.compile("(?:^|;\\s*)NID_SES=[^;\\s]+")
                                .matcher(cookies).find()) {
                    CookieManager.getInstance().flush();
                    Toast.makeText(CafeLoginActivity.this, "네이버 로그인 완료", Toast.LENGTH_SHORT).show();
                    finish();
                }
            }
        });
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        setContentView(web);
        if (state == null) web.loadUrl("https://nid.naver.com/nidlogin.login");
        else web.restoreState(state);
    }
    @Override protected void onSaveInstanceState(Bundle state) { web.saveState(state); super.onSaveInstanceState(state); }
    @Override protected void onDestroy() { CookieManager.getInstance().flush(); web.destroy(); super.onDestroy(); }
}
