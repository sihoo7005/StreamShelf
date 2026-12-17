package com.example.cafepocket;

import dev.streamshelf.app.R;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LibraryActivity extends Activity {
    private final List<Storage.Entry> articles = new ArrayList<>();
    // 글 id -> "날짜 · 용량". 백그라운드에서 미리 계산해 두어 getView 에서는 setText 만 한다.
    private final Map<String, String> subtitles = new HashMap<>();
    // 인덱스 읽기/파일 크기 계산/삭제 같은 디스크 작업은 모두 이 스레드에서 한다.
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private ArrayAdapter<Storage.Entry> adapter;
    private ListView list;
    private TextView empty;
    private boolean loadedOnce;
    private int refreshToken;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.cafe_activity_library);
        dev.streamshelf.app.UiInsets.INSTANCE.install(this, findViewById(android.R.id.content), true, () -> false);
        list = findViewById(R.id.cafe_items);
        empty = findViewById(R.id.cafe_empty);
        // 첫 로딩이 끝나기 전에 "비어 있음" 문구가 깜빡이지 않도록 로딩 후에 연결한다.
        empty.setVisibility(View.GONE);
        adapter = new ArrayAdapter<Storage.Entry>(this, android.R.layout.simple_list_item_2,
                android.R.id.text1, articles) {
            @Override public View getView(int position, View reusable, ViewGroup parent) {
                View view = super.getView(position, reusable, parent);
                Storage.Entry entry = getItem(position);
                if (entry != null) {
                    TextView name = view.findViewById(android.R.id.text1);
                    TextView subtitle = view.findViewById(android.R.id.text2);
                    name.setText(entry.title);
                    name.setTextColor(0xFF173936);
                    name.setTextSize(16f);
                    name.setMaxLines(2);
                    String text = subtitles.get(entry.id);
                    subtitle.setText(text == null ? "" : text);
                    subtitle.setTextColor(0xFF6A7774);
                    view.setBackgroundResource(R.drawable.cafe_bg_card);
                    view.setPadding(18, 16, 18, 16);
                }
                return view;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            Storage.Entry entry = articles.get(position);
            Intent intent = new Intent(this, ReaderActivity.class);
            intent.putExtra("id", entry.id);
            startActivity(intent);
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            Storage.Entry entry = articles.get(position);
            new AlertDialog.Builder(this).setTitle("저장글 삭제")
                    .setMessage("'" + entry.title + "' 파일을 기기에서 삭제할까요?")
                    .setNegativeButton("취소", null)
                    .setPositiveButton("삭제", (dialog, which) -> delete(entry)).show();
            return true;
        });
        refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        if (adapter != null) refresh();
    }

    @Override protected void onDestroy() {
        io.shutdown();
        super.onDestroy();
    }

    private void delete(Storage.Entry entry) {
        io.execute(() -> {
            boolean ok = Storage.delete(this, entry);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (!ok) Toast.makeText(this, "삭제에 실패했습니다.", Toast.LENGTH_SHORT).show();
                refresh();
            });
        });
    }

    private void refresh() {
        final int token = ++refreshToken;
        io.execute(() -> {
            List<Storage.Entry> loaded = Storage.all(this);
            DateFormat dateFormat = DateFormat.getDateTimeInstance(
                    DateFormat.SHORT, DateFormat.SHORT, Locale.KOREAN);
            Map<String, String> texts = new HashMap<>();
            for (Storage.Entry entry : loaded) {
                String saved = dateFormat.format(new Date(entry.savedAt));
                texts.put(entry.id, saved + " · " + formatSize(Storage.articleSize(this, entry.id)));
            }
            runOnUiThread(() -> {
                // 더 새로운 refresh 가 이미 시작됐거나 화면이 닫혔으면 결과를 버린다.
                if (isDestroyed() || token != refreshToken) return;
                articles.clear();
                articles.addAll(loaded);
                subtitles.clear();
                subtitles.putAll(texts);
                if (!loadedOnce) {
                    loadedOnce = true;
                    list.setEmptyView(empty);
                }
                adapter.notifyDataSetChanged();
            });
        });
    }

    private static String formatSize(long size) {
        return size < 1024L * 1024L
                ? String.format(Locale.KOREAN, "%.1f KB", size / 1024.0)
                : String.format(Locale.KOREAN, "%.1f MB", size / (1024.0 * 1024.0));
    }
}
