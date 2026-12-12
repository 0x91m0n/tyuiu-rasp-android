package ru.tyuiu.rasp;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Lightweight local log of recent QR attendance check-ins. */
final class AttendanceHistory {
    private static final int MAX_ENTRIES = 20;
    private static final String KEY = "entries";

    record Entry(long timestamp, String status, String title, String lesson, String details) {}

    private AttendanceHistory() {}

    static void record(Context context, TiuAttendance.Result result, long timestamp) {
        if (result == null) return;
        if (result.status() != TiuAttendance.Status.CONFIRMED && result.status() != TiuAttendance.Status.ALREADY) {
            return;
        }
        String lessonName = activeLessonTitle(context, timestamp);
        var entries = new ArrayList<>(load(context));
        entries.add(0, new Entry(timestamp, result.status().name(), result.title(), lessonName, result.details()));
        if (entries.size() > MAX_ENTRIES) entries.subList(MAX_ENTRIES, entries.size()).clear();
        save(context, entries);
    }

    static List<Entry> load(Context context) {
        var list = new ArrayList<Entry>();
        String raw = prefs(context).getString(KEY, "[]");
        try {
            var array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);
                list.add(new Entry(
                        item.optLong("ts"),
                        item.optString("status"),
                        item.optString("title"),
                        item.optString("lesson"),
                        item.optString("details")));
            }
        } catch (JSONException ignored) {}
        return list;
    }

    static void clear(Context context) {
        prefs(context).edit().remove(KEY).apply();
    }

    private static void save(Context context, List<Entry> entries) {
        var array = new JSONArray();
        for (Entry e : entries) {
            try {
                array.put(new JSONObject()
                        .put("ts", e.timestamp())
                        .put("status", e.status())
                        .put("title", e.title())
                        .put("lesson", e.lesson())
                        .put("details", e.details()));
            } catch (JSONException ignored) {}
        }
        prefs(context).edit().putString(KEY, array.toString()).apply();
    }

    private static String activeLessonTitle(Context context, long timestamp) {
        try {
            var store = new ScheduleStore(context);
            Schedule schedule = store.read();
            if (schedule.group.isEmpty()) return "";
            Instant now = Instant.ofEpochMilli(timestamp);
            Schedule.Lesson next = schedule.next(now, store.subgroup());
            if (next != null && !next.starts().isAfter(now.plusSeconds(15 * 60L))) {
                return next.title();
            }
        } catch (RuntimeException ignored) {}
        return "";
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("attendance_history", Context.MODE_PRIVATE);
    }
}
