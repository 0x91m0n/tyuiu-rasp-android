package ru.tyuiu.rasp;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** User-defined elective classes merged into the personal timetable, widgets, and reminders. */
final class Electives {
    static final String PREF_KEY = "electives";
    static final int PARITY_ALL = 0;
    static final int PARITY_ODD = 1;
    static final int PARITY_EVEN = 2;

    static final String[] DAYS = {
            "Понедельник", "Вторник", "Среда", "Четверг", "Пятница", "Суббота", "Воскресенье"
    };
    static final String[] PARITIES = {
            "Каждую неделю", "Нечётная неделя", "Чётная неделя"
    };
    static final int[][] TIU_SLOTS = {
            {8 * 60, 9 * 60 + 35},
            {9 * 60 + 45, 11 * 60 + 20},
            {11 * 60 + 30, 13 * 60 + 5},
            {13 * 60 + 45, 15 * 60 + 20},
            {15 * 60 + 30, 17 * 60 + 5},
            {17 * 60 + 15, 18 * 60 + 50},
            {19 * 60, 20 * 60 + 35}
    };

    record Item(String id, String title, int dayOfWeek, int startMinute, int endMinute,
                int parity, String room, String teacher) {
        String timeLabel() {
            return formatMinute(startMinute) + "–" + formatMinute(endMinute);
        }

        String dayLabel() {
            int idx = Math.max(0, Math.min(DAYS.length - 1, dayOfWeek - 1));
            return DAYS[idx];
        }

        String parityLabel() {
            int idx = Math.max(0, Math.min(PARITIES.length - 1, parity));
            return PARITIES[idx];
        }

        boolean matches(LocalDate date) {
            if (date.getDayOfWeek().getValue() != dayOfWeek) return false;
            if (parity == PARITY_ALL) return true;
            boolean even = OfficialTiu.evenWeek(date);
            return parity == PARITY_EVEN ? even : !even;
        }
    }

    private Electives() {}

    static List<String> slotLabels() {
        var labels = new ArrayList<String>(TIU_SLOTS.length);
        for (int i = 0; i < TIU_SLOTS.length; i++) {
            labels.add((i + 1) + " пара · " + formatMinute(TIU_SLOTS[i][0]) + "–" + formatMinute(TIU_SLOTS[i][1]));
        }
        return labels;
    }

    static int matchingSlotIndex(int startMinute, int endMinute) {
        for (int i = 0; i < TIU_SLOTS.length; i++) {
            if (TIU_SLOTS[i][0] == startMinute && TIU_SLOTS[i][1] == endMinute) return i;
        }
        return 0;
    }

    static String formatMinute(int totalMinutes) {
        int clamped = Math.max(0, Math.min(23 * 60 + 59, totalMinutes));
        return String.format(Locale.US, "%02d:%02d", clamped / 60, clamped % 60);
    }

    static List<Item> load(SharedPreferences prefs) {
        return parse(prefs.getString(PREF_KEY, "[]"));
    }

    static List<Item> parse(String raw) {
        var result = new ArrayList<Item>();
        if (raw == null || raw.isBlank()) return result;
        try {
            var array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                String title = o.optString("title", "").strip();
                if (title.isEmpty()) continue;
                String id = o.optString("id", "").strip();
                if (id.isEmpty()) id = UUID.randomUUID().toString();
                int day = Math.max(1, Math.min(7, o.optInt("day", DayOfWeek.MONDAY.getValue())));
                int start = Math.max(0, Math.min(23 * 60 + 59, o.optInt("start", TIU_SLOTS[0][0])));
                int end = Math.max(start + 15, Math.min(23 * 60 + 59, o.optInt("end", TIU_SLOTS[0][1])));
                int parity = Math.max(0, Math.min(2, o.optInt("parity", PARITY_ALL)));
                result.add(new Item(id, title, day, start, end, parity,
                        o.optString("room", "").strip(), o.optString("teacher", "").strip()));
            }
        } catch (JSONException ignored) {}
        result.sort(Comparator.comparingInt(Item::dayOfWeek).thenComparingInt(Item::startMinute));
        return result;
    }

    static String encode(List<Item> items) {
        var array = new JSONArray();
        for (Item item : items) {
            try {
                array.put(new JSONObject()
                        .put("id", item.id())
                        .put("title", item.title())
                        .put("day", item.dayOfWeek())
                        .put("start", item.startMinute())
                        .put("end", item.endMinute())
                        .put("parity", item.parity())
                        .put("room", item.room())
                        .put("teacher", item.teacher()));
            } catch (JSONException ignored) {}
        }
        return array.toString();
    }

    static void upsert(SharedPreferences prefs, Item item) {
        var list = new ArrayList<>(load(prefs));
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id().equals(item.id())) {
                list.set(i, item);
                replaced = true;
                break;
            }
        }
        if (!replaced) list.add(item);
        prefs.edit().putString(PREF_KEY, encode(list)).apply();
    }

    static void remove(SharedPreferences prefs, String id) {
        var list = new ArrayList<>(load(prefs));
        list.removeIf(item -> item.id().equals(id));
        prefs.edit().putString(PREF_KEY, encode(list)).apply();
    }

    static Schedule merge(Schedule base, List<Item> electives, LocalDate today) {
        if (base == null || base.demo || base.group.isEmpty() || electives == null || electives.isEmpty()) {
            return base;
        }
        LocalDate from = today.minusDays(14);
        LocalDate to = today.plusDays(60);
        for (Schedule.Lesson lesson : base.lessons) {
            LocalDate d = lesson.start().toLocalDate();
            if (d.isBefore(from)) from = d;
            if (d.isAfter(to)) to = d;
        }
        var combined = new ArrayList<Schedule.Lesson>(base.lessons.size() + electives.size() * 12);
        combined.addAll(base.lessons);
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            for (Item item : electives) {
                if (!item.matches(d)) continue;
                LocalDateTime start = d.atTime(LocalTime.of(item.startMinute() / 60, item.startMinute() % 60));
                LocalDateTime end = d.atTime(LocalTime.of(item.endMinute() / 60, item.endMinute() % 60));
                combined.add(new Schedule.Lesson(start, end, item.title(), "Электив", item.room(), item.teacher(), ""));
            }
        }
        return new Schedule(base.group, base.source, combined, false);
    }
}
