package com.example.cafepocket;

import android.content.Context;
import java.util.ArrayList;
import java.util.List;

public final class CafeLibrary {
    public static final class Article {
        public final String id, title;
        Article(String id, String title) { this.id = id; this.title = title; }
    }
    public static List<Article> list(Context context) {
        List<Article> result = new ArrayList<>();
        for (Storage.Entry entry : Storage.all(context)) result.add(new Article(entry.id, entry.title));
        return result;
    }
    public static boolean delete(Context context, String id) {
        Storage.Entry entry = Storage.find(context, id);
        return entry != null && Storage.delete(context, entry);
    }
    private CafeLibrary() { }
}
