package com.example.cafepocket;

import dev.streamshelf.app.R;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceRequest;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
public class ReaderActivity extends Activity {
    private WebView reader;
    private int returnX = -1, returnY = -1;
    private int restoreX = -1, restoreY = -1;
    private boolean touchedAfterLoad;
    private float touchX, touchY;
    private boolean moved, multiTouch;
    private long touchStarted;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state); setContentView(R.layout.cafe_activity_reader);
        dev.streamshelf.app.UiInsets.INSTANCE.install(this, findViewById(android.R.id.content), true, () -> false);
        Storage.Entry entry = Storage.find(this, getIntent().getStringExtra("id"));
        if (entry == null) { Toast.makeText(this, "저장된 글을 찾을 수 없습니다.", Toast.LENGTH_SHORT).show(); finish(); return; }
        ((TextView) findViewById(R.id.cafe_articleTitle)).setText(entry.title);
        reader = findViewById(R.id.cafe_reader);
        if (state != null && state.containsKey("reader_scroll_y")) {
            restoreX = state.getInt("reader_scroll_x");
            restoreY = state.getInt("reader_scroll_y");
        }
        reader.getSettings().setJavaScriptEnabled(false);
        reader.getSettings().setBlockNetworkLoads(true);
        reader.getSettings().setAllowContentAccess(false);
        reader.getSettings().setAllowFileAccess(true);
        reader.getSettings().setAllowFileAccessFromFileURLs(true);
        reader.getSettings().setAllowUniversalAccessFromFileURLs(false);
        reader.getSettings().setBuiltInZoomControls(true);
        reader.getSettings().setDisplayZoomControls(false);
        reader.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { return true; }
            @Override public void onPageFinished(WebView view, String url) {
                if (restoreY < 0) return;
                int x = restoreX, y = restoreY;
                restoreX = -1; restoreY = -1;
                view.post(() -> view.scrollTo(x, y));
                view.postDelayed(() -> { if (!touchedAfterLoad) view.scrollTo(x, y); }, 500);
            }
        });
        Handler imageHandler = new Handler(Looper.getMainLooper(), message -> {
            String address = message.getData().getString("url");
            if (address == null || isFinishing() || isDestroyed()) return true;
            try {
                Uri uri = Uri.parse(address);
                if (!"file".equalsIgnoreCase(uri.getScheme()) || uri.getPath() == null) return true;
                File selected = new File(uri.getPath()).getCanonicalFile();
                File allowed = Storage.imageFile(this, entry.id, selected.getName()).getCanonicalFile();
                if (selected.equals(allowed) && selected.isFile()) {
                    returnX = reader.getScrollX();
                    returnY = reader.getScrollY();
                    Intent intent = new Intent(this, ImageActivity.class);
                    intent.putExtra("id", entry.id);
                    intent.putExtra("name", selected.getName());
                    startActivity(intent);
                }
            } catch (Exception ignored) { }
            return true;
        });
        int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        reader.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    touchedAfterLoad = true;
                    touchX = event.getX(); touchY = event.getY();
                    touchStarted = event.getEventTime(); moved = false; multiTouch = false;
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    multiTouch = true;
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (Math.abs(event.getX() - touchX) > slop || Math.abs(event.getY() - touchY) > slop)
                        moved = true;
                    break;
                case MotionEvent.ACTION_UP:
                    if (!moved && !multiTouch && event.getEventTime() - touchStarted < ViewConfiguration.getLongPressTimeout()) {
                        WebView.HitTestResult hit = reader.getHitTestResult();
                        if (hit != null && (hit.getType() == WebView.HitTestResult.IMAGE_TYPE ||
                                hit.getType() == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE)) {
                            reader.requestImageRef(imageHandler.obtainMessage());
                            MotionEvent cancel = MotionEvent.obtain(event);
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            reader.onTouchEvent(cancel);
                            cancel.recycle();
                            return true;
                        }
                    }
                    break;
            }
            return false;
        });
        try {
            // 예전에는 파일 전체를 byte[] 로 읽어 버리기만 하고 쓰지 않았다. WebView 가 직접 읽으므로 존재 여부만 확인한다.
            File file = Storage.articleFile(this, entry.id);
            if (!file.isFile()) throw new IOException("missing");
            reader.loadUrl(Uri.fromFile(file).toString());
        } catch (Exception ex) {
            Toast.makeText(this, "저장한 글을 읽지 못했습니다.", Toast.LENGTH_SHORT).show();
            finish();
        }
    }
    @Override protected void onResume() {
        super.onResume();
        if (reader != null && returnY >= 0) {
            int x = returnX, y = returnY;
            returnX = -1; returnY = -1;
            reader.post(() -> reader.scrollTo(x, y));
        }
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        if (reader != null) {
            out.putInt("reader_scroll_x", returnY >= 0 ? returnX : reader.getScrollX());
            out.putInt("reader_scroll_y", returnY >= 0 ? returnY : reader.getScrollY());
        }
        super.onSaveInstanceState(out);
    }
    @Override protected void onDestroy() { if (reader != null) reader.destroy(); super.onDestroy(); }
}
