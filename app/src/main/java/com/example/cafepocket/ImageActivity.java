package com.example.cafepocket;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.io.File;

/** Shows only a saved image, without creating or recompressing a copy. */
public class ImageActivity extends Activity {
    private WebView imageView;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        String id = getIntent().getStringExtra("id");
        String name = getIntent().getStringExtra("name");
        try {
            if (Storage.find(this, id) == null) throw new IllegalArgumentException("missing article");
            File image = Storage.imageFile(this, id, name);
            if (!image.isFile()) throw new IllegalArgumentException("missing image");
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(android.graphics.Color.BLACK);
            Button close = new Button(this);
            close.setText("‹  글로 돌아가기");
            close.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            close.setOnClickListener(view -> finish());
            root.addView(close, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            imageView = new WebView(this);
            imageView.setBackgroundColor(android.graphics.Color.BLACK);
            imageView.getSettings().setJavaScriptEnabled(false);
            imageView.getSettings().setBlockNetworkLoads(true);
            imageView.getSettings().setAllowContentAccess(false);
            imageView.getSettings().setAllowFileAccess(true);
            imageView.getSettings().setAllowFileAccessFromFileURLs(true);
            imageView.getSettings().setAllowUniversalAccessFromFileURLs(false);
            imageView.getSettings().setBuiltInZoomControls(true);
            imageView.getSettings().setDisplayZoomControls(false);
            imageView.setWebViewClient(new WebViewClient());
            root.addView(imageView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            setContentView(root);
            dev.streamshelf.app.UiInsets.INSTANCE.install(this, root, false, () -> false);
            String html = "<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=10'>"
                    + "<style>html,body{margin:0;background:#000}img{display:block;width:100%;height:auto}</style>"
                    + "</head><body><img src='" + name + "'></body></html>";
            imageView.loadDataWithBaseURL(Uri.fromFile(image.getParentFile()).toString() + "/", html, "text/html", "UTF-8", null);
        } catch (Exception ex) {
            Toast.makeText(this, "저장한 사진을 열지 못했습니다.", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    @Override protected void onDestroy() {
        if (imageView != null) imageView.destroy();
        super.onDestroy();
    }
}
