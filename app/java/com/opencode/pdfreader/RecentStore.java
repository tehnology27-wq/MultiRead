package com.opencode.pdfreader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class RecentStore {
    public static final class Entry {
        public String uri;
        public String name;
        public int page;
        public long time;
    }

    private static final String PREFS = "recent_documents";
    private static final String KEY = "items";
    private static final int MAX = 50;
    /** Entries not opened for this long are dropped from the list. */
    private static final long MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;

    private RecentStore() {
    }

    public static List<Entry> load(Context context) {
        List<Entry> result = new ArrayList<>();
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY, "[]");
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.optJSONObject(i);
                if (o == null) continue;
                Entry e = new Entry();
                e.uri = o.optString("uri", "");
                e.name = o.optString("name", "document.pdf");
                e.page = o.optInt("page", 0);
                e.time = o.optLong("time", 0);
                if (e.uri != null && !e.uri.isEmpty()) result.add(e);
            }
        } catch (Exception ignored) {
        }
        Collections.sort(result, new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                return Long.compare(b.time, a.time);
            }
        });
        long now = System.currentTimeMillis();
        List<Entry> kept = new ArrayList<>();
        for (Entry e : result) {
            if (e.time != 0 && now - e.time <= MAX_AGE_MS) kept.add(e);
        }
        boolean changed = kept.size() != result.size();
        result = kept;
        if (result.size() > MAX) {
            result = new ArrayList<>(result.subList(0, MAX));
            changed = true;
        }
        if (changed) save(context, result);
        return result;
    }

    public static void upsert(Context context, String uri, String name, int page) {
        if (uri == null || uri.isEmpty()) return;
        List<Entry> items = load(context);
        for (Entry e : items) {
            if (uri.equals(e.uri)) {
                e.name = name;
                e.page = page;
                e.time = System.currentTimeMillis();
                save(context, items);
                return;
            }
        }
        Entry e = new Entry();
        e.uri = uri;
        e.name = name;
        e.page = page;
        e.time = System.currentTimeMillis();
        items.add(0, e);
        save(context, items);
    }

    public static int pageFor(Context context, String uri) {
        if (uri == null) return 0;
        for (Entry e : load(context)) {
            if (uri.equals(e.uri)) return e.page;
        }
        return 0;
    }

    public static void remove(Context context, String uri) {
        List<Entry> items = load(context);
        List<Entry> kept = new ArrayList<>();
        for (Entry e : items) {
            if (!uri.equals(e.uri)) kept.add(e);
        }
        save(context, kept);
    }

    private static void save(Context context, List<Entry> items) {
        while (items.size() > MAX) items.remove(items.size() - 1);
        JSONArray array = new JSONArray();
        for (Entry e : items) {
            try {
                JSONObject o = new JSONObject();
                o.put("uri", e.uri);
                o.put("name", e.name);
                o.put("page", e.page);
                o.put("time", e.time);
                array.put(o);
            } catch (Exception ignored) {
            }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, array.toString()).apply();
    }
}
