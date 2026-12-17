package com.example.cafepocket;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.webkit.WebSettings;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Downloads one cafe article into the existing offline library. */
public final class CafeDownload {
    public static int save(Context context, String url, AtomicBoolean canceled,
                            BiConsumer<Integer, Integer> progress) throws Exception {
        Context app = context.getApplicationContext();
        BooleanSupplier wifi = () -> {
            ConnectivityManager manager = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network network = manager == null ? null : manager.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null : manager.getNetworkCapabilities(network);
            return caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
        };
        BooleanSupplier allowed = () -> !canceled.get() &&
                (!app.getSharedPreferences("cafe_pocket_settings", Context.MODE_PRIVATE).getBoolean("wifiOnly", true) || wifi.getAsBoolean());
        if (canceled.get()) throw new InterruptedException("취소됨");
        String[] article = new CafeArticleFetcher(app, wifi, allowed)
                .fetchArticleHtml(url, WebSettings.getDefaultUserAgent(app));
        if (canceled.get()) throw new InterruptedException("취소됨");
        String title = article[1] == null || article[1].trim().isEmpty() ? "카페 글" : article[1];
        final String[] error = {null};
        final int[] missingImages = {0};
        new CafeArticleWriter(app, allowed, new CafeArticleWriter.Listener() {
            @Override public void onProgress(int done, int total) { progress.accept(done, total); }
            @Override public void onSaved(int missing) { missingImages[0] = missing; }
            @Override public void onFailed(File file, String message) {
                if (file != null) file.delete();
                error[0] = message;
            }
        }).writeArticleHtml(title, url, article[0]);
        if (canceled.get()) throw new InterruptedException("취소됨");
        if (error[0] != null) throw new IOException(error[0]);
        return missingImages[0];
    }
    private CafeDownload() { }
}
