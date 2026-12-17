package com.example.cafepocket;

import dev.streamshelf.app.R;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

final class Storage {
    private static final String PREFS = "saved_articles";
    private static final String KEY = "index";

    // 매번 compile 하지 않도록 한 번만 만들어 둔다.
    private static final Pattern ID_PATTERN = Pattern.compile("[a-f0-9]{32}");
    private static final Pattern IMAGE_NAME_PATTERN = Pattern.compile("[0-9]{1,3}\\.(jpg|png|webp|gif)");

    // 저장이 끝난 글은 파일이 바뀌지 않으므로 크기를 한 번만 계산해 둔다.
    private static final ConcurrentHashMap<String, Long> SIZE_CACHE = new ConcurrentHashMap<>();

    static final class Entry {
        final String id;
        final String title;
        final String url;
        final long savedAt;

        Entry(String id, String title, String url, long savedAt) {
            this.id = id;
            this.title = title;
            this.url = url;
            this.savedAt = savedAt;
        }

        JSONObject json() throws Exception {
            JSONObject obj = new JSONObject();
            obj.put("id", id);
            obj.put("title", title);
            obj.put("url", url);
            obj.put("savedAt", savedAt);
            return obj;
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static boolean validId(String id) {
        return id != null && ID_PATTERN.matcher(id).matches();
    }

    static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static File articleFile(Context context, String id) {
        if (!validId(id)) {
            throw new IllegalArgumentException("Invalid article id");
        }
        File directory = new File(context.getFilesDir(), "saved");
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IllegalStateException("Could not create saved directory");
        }
        return new File(directory, id + ".html");
    }

    static File imageFile(Context context, String id, String name) {
        if (!validId(id) || name == null || !IMAGE_NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid saved image path");
        }
        File directory = new File(context.getFilesDir(), "saved/" + id + "_images");
        // 이미지를 병렬로 받으면 여러 스레드가 동시에 mkdirs 할 수 있으므로 한 번 더 확인한다.
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IllegalStateException("Could not create image directory");
        }
        return new File(directory, name);
    }

    /** 디스크를 훑는 작업이므로 UI 스레드에서 부르지 말 것 (LibraryActivity 가 백그라운드에서 호출). */
    static long articleSize(Context context, String id) {
        Long cached = SIZE_CACHE.get(id);
        if (cached != null) return cached;
        long size = articleFile(context, id).length();
        File directory = new File(context.getFilesDir(), "saved/" + id + "_images");
        File[] images = directory.listFiles();
        if (images != null) for (File image : images) if (image.isFile()) size += image.length();
        SIZE_CACHE.put(id, size);
        return size;
    }

    static synchronized List<Entry> all(Context context) {
        List<Entry> results = new ArrayList<>();
        String json = prefs(context).getString(KEY, "[]");
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.getJSONObject(i);
                String id = obj.optString("id", "");
                if (validId(id) && articleFile(context, id).isFile()) {
                    results.add(new Entry(id, obj.optString("title", "카페 글"),
                            obj.optString("url", ""), obj.optLong("savedAt", 0L)));
                }
            }
        } catch (Exception ignored) {
            // Invalid metadata never exposes or deletes private files.
        }
        return results;
    }

    static synchronized void add(Context context, Entry entry) throws Exception {
        List<Entry> entries = all(context);
        entries.add(0, entry);
        if (!write(context, entries)) throw new IllegalStateException("Could not save index");
    }

    static synchronized boolean delete(Context context, Entry entry) {
        File html = articleFile(context, entry.id);
        if (html.exists() && !html.delete()) return false;
        File images = new File(context.getFilesDir(), "saved/" + entry.id + "_images");
        if (images.isDirectory()) {
            File[] files = images.listFiles();
            if (files != null) for (File image : files) image.delete();
            images.delete();
        }
        SIZE_CACHE.remove(entry.id);
        List<Entry> entries = all(context);
        entries.removeIf(item -> item.id.equals(entry.id));
        return write(context, entries);
    }

    static Entry find(Context context, String id) {
        for (Entry entry : all(context)) {
            if (entry.id.equals(id)) return entry;
        }
        return null;
    }

    private static boolean write(Context context, List<Entry> entries) {
        JSONArray arr = new JSONArray();
        try {
            for (Entry entry : entries) arr.put(entry.json());
            return prefs(context).edit().putString(KEY, arr.toString()).commit();
        } catch (Exception ignored) {
            return false;
        }
    }
}
