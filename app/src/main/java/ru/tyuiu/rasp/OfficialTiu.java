package ru.tyuiu.rasp;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URL;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

final class OfficialTiu {
    static final String HOME = "https://timetable.tyuiu.ru/";
    private static final Pattern PAGE = Pattern.compile(
            "<script\\b[^>]*\\bdata-page\\s*=\\s*[\"']app[\"'][^>]*>(.*?)</script\\s*>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern GROUP_PATH = Pattern.compile("/schedule/group/[0-9]+");
    private static final Pattern TEACHER_PATH = Pattern.compile("/schedule/teacher/[0-9]+");

    private record Slot(LocalTime start, LocalTime end) {}
    private record Template(int weekday, boolean even, Slot slot, String title, String type,
                            String room, String teacher, String subgroup) {
        Schedule.Lesson on(LocalDate date) {
            return new Schedule.Lesson(date.atTime(slot.start), date.atTime(slot.end),
                    title, type, room, teacher, subgroup);
        }
    }

    static boolean catalog(URL url) {
        return isOfficial(url) && url.getQuery() == null && (url.getPath().isEmpty() || "/".equals(url.getPath()));
    }

    static boolean group(URL url) {
        return isOfficial(url) && url.getQuery() == null && GROUP_PATH.matcher(url.getPath()).matches();
    }

    static boolean teacher(URL url) {
        return isOfficial(url) && url.getQuery() == null && TEACHER_PATH.matcher(url.getPath()).matches();
    }

    static boolean entity(URL url) {
        return group(url) || teacher(url);
    }

    private static boolean isOfficial(URL url) {
        return "https".equals(url.getProtocol()) && "timetable.tyuiu.ru".equalsIgnoreCase(url.getHost())
                && (url.getPort() == -1 || url.getPort() == 443);
    }

    private static JSONObject props(String html, String component) throws Exception {
        var marker = PAGE.matcher(html);
        if (!marker.find()) throw new IOException("На сайте ТИУ изменился формат расписания");
        JSONObject page = new JSONObject(marker.group(1));
        JSONObject props = page.getJSONObject("props");
        if (!component.equals(page.getString("component")) || !"Public_schedule_TIU".equals(props.getString("name"))) {
            throw new IOException("Получена другая страница сайта ТИУ");
        }
        return props;
    }

    static List<Schedule.Group> groups(String html) throws Exception {
        JSONArray groups = props(html, "Welcome").getJSONArray("groups");
        var result = new ArrayList<Schedule.Group>();
        for (int i = 0; i < groups.length(); i++) {
            JSONObject group = groups.getJSONObject(i);
            String name = Schedule.field(group, "name");
            URL target = Schedule.https(group.getString("url"));
            if (name.isBlank() || !group(target) || !target.getPath().endsWith("/" + group.getLong("id"))) continue;
            String form = switch (Schedule.field(group, "studyForm")) {
                case "full_time" -> "Очная";
                case "part_time" -> "Заочная";
                default -> "";
            };
            String institute = Schedule.field(group, "institute");
            String details = institute.isBlank() || form.isBlank() ? institute + form : institute + " · " + form;
            result.add(new Schedule.Group(name, target, details));
        }
        if (result.isEmpty()) throw new IOException("Сайт ТИУ не вернул список групп");
        return result;
    }

    static List<Schedule.Group> teachers(String html) throws Exception {
        JSONArray teachers = props(html, "Welcome").getJSONArray("teachers");
        var result = new ArrayList<Schedule.Group>();
        for (int i = 0; i < teachers.length(); i++) {
            JSONObject item = teachers.getJSONObject(i);
            String name = Schedule.field(item, "name");
            URL target = Schedule.https(item.getString("url"));
            if (name.isBlank() || !teacher(target) || !target.getPath().endsWith("/" + item.getLong("id"))) continue;
            String department = Schedule.field(item, "department");
            String institute = Schedule.field(item, "institute");
            String details = department.isBlank() || institute.isBlank() ? department + institute : department + " · " + institute;
            result.add(new Schedule.Group(name, target, details));
        }
        if (result.isEmpty()) throw new IOException("Сайт ТИУ не вернул список преподавателей");
        return result;
    }

    static Schedule schedule(String html, URL url, LocalDate today) throws Exception {
        JSONObject props = props(html, "Schedule");
        JSONObject entity = props.getJSONObject("entity");
        String entityType = props.getString("entityType");
        String name = Schedule.field(entity, "name");
        boolean isGroup = "group".equals(entityType) && group(url);
        boolean isTeacher = "teacher".equals(entityType) && teacher(url);
        if ((!isGroup && !isTeacher) || name.isBlank()
                || !url.getPath().endsWith("/" + entity.getLong("id"))) {
            throw new IOException("На сайте ТИУ открылась другая страница");
        }
        var slots = new HashMap<Long, Slot>();
        JSONArray slotData = props.getJSONArray("slots");
        for (int i = 0; i < slotData.length(); i++) {
            JSONObject entry = slotData.getJSONObject(i);
            LocalTime start = LocalTime.parse(entry.getString("start"));
            LocalTime end = LocalTime.parse(entry.getString("end"));
            if (!end.isAfter(start)) throw new IOException("Некорректное время пары на сайте ТИУ");
            slots.put(entry.getLong("id"), new Slot(start, end));
        }
        var lessons = new ArrayList<Schedule.Lesson>();
        var templates = new ArrayList<Template>();
        var datedWeeks = new HashSet<LocalDate>();
        JSONArray weeks = props.getJSONArray("weeks");
        for (int i = 0; i < weeks.length(); i++) datedWeeks.add(monday(LocalDate.parse(weeks.getString(i))));
        JSONArray entries = props.getJSONArray("lessons");
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.getJSONObject(i);
            Slot slot = slots.get(entry.getLong("slotId"));
            String title = Schedule.field(entry, "subject");
            if (slot == null || title.isBlank()) throw new IOException("Не удалось прочитать пару на сайте ТИУ");
            int subgroup = entry.optInt("subgroup");
            String date = Schedule.field(entry, "date");
            Template lesson = new Template(entry.getInt("dayNumber"), date.isBlank() && entry.getBoolean("isEven"),
                    slot, title,
                    Schedule.field(entry, "lessonType"), Schedule.field(entry, "room"),
                    isTeacher ? Schedule.field(entry, "group") : Schedule.field(entry, "teacher"),
                    subgroup > 0 ? Integer.toString(subgroup) : "");
            if (date.isBlank()) {
                templates.add(lesson);
            } else {
                LocalDate actual = LocalDate.parse(date);
                lessons.add(lesson.on(actual));
                datedWeeks.add(monday(actual));
            }
        }
        LocalDate september = LocalDate.of(today.getYear(), 9, 1);
        if (today.isBefore(september)) september = september.minusYears(1);
        LocalDate from = today.minusDays(14).isAfter(september) ? today.minusDays(14) : september;
        LocalDate until = today.plusDays(28).isBefore(september.plusYears(1)) ? today.plusDays(28) : september.plusYears(1).minusDays(1);
        for (LocalDate date = from; !date.isAfter(until) && !templates.isEmpty(); date = date.plusDays(1)) {
            if (datedWeeks.contains(monday(date))) continue;
            boolean even = evenWeek(date);
            for (Template lesson : templates) {
                if (lesson.weekday == date.getDayOfWeek().getValue() && lesson.even == even) lessons.add(lesson.on(date));
            }
        }
        String source = templates.isEmpty() ? "Сайт ТИУ" : "Сайт ТИУ · типовые недели";
        return new Schedule(name, source, lessons, false);
    }

    static boolean evenWeek(LocalDate date) {
        LocalDate september = LocalDate.of(date.getYear(), 9, 1);
        if (date.isBefore(september)) september = september.minusYears(1);
        return ChronoUnit.WEEKS.between(monday(september), monday(date)) % 2 != 0;
    }

    private static LocalDate monday(LocalDate date) {
        return date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    static List<String> splitNames(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        var names = new ArrayList<String>();
        for (String part : raw.split("[,;]")) {
            String trimmed = part.trim();
            if (normKey(trimmed).length() >= 2) names.add(trimmed);
        }
        return names;
    }

    static List<Schedule.Group> matchTeachers(List<Schedule.Group> teachers, String query) {
        String qKey = normKey(query);
        if (qKey.length() < 2) return List.of();
        String[] qTokens = normTokens(query);

        var exact = new ArrayList<Schedule.Group>();
        var initials = new ArrayList<Schedule.Group>();
        var partial = new ArrayList<Schedule.Group>();

        for (Schedule.Group candidate : teachers) {
            String cName = candidate.name();
            String cKey = normKey(cName);
            if (cKey.equals(qKey)) {
                exact.add(candidate);
                continue;
            }
            String[] cTokens = normTokens(cName);
            if (qTokens.length > 0 && cTokens.length > 0 && qTokens[0].equals(cTokens[0])) {
                int compare = Math.min(qTokens.length, cTokens.length);
                boolean allMatch = compare > 1;
                for (int i = 1; i < compare; i++) {
                    if (!cTokens[i].startsWith(qTokens[i]) && !qTokens[i].startsWith(cTokens[i])) {
                        allMatch = false;
                        break;
                    }
                }
                if (allMatch) {
                    initials.add(candidate);
                    continue;
                }
                partial.add(candidate);
            } else if (cKey.contains(qKey)) {
                partial.add(candidate);
            }
        }
        if (!exact.isEmpty()) return exact;
        if (!initials.isEmpty()) return initials;
        return partial;
    }

    private static String normKey(String value) {
        if (value == null) return "";
        return value.toLowerCase(Schedule.RU).replace('ё', 'е').replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    record PersonalTeacher(Schedule.Group teacher, String subjects) {}

    private static final class TeacherStats {
        final Schedule.Group teacher;
        int count;
        final java.util.LinkedHashSet<String> subjects = new java.util.LinkedHashSet<>();
        TeacherStats(Schedule.Group teacher) { this.teacher = teacher; }
    }

    static List<PersonalTeacher> personalTeachers(Schedule schedule, String subgroup, List<Schedule.Group> catalog) {
        if (schedule == null || catalog == null || catalog.isEmpty()) return List.of();
        var statsByUrl = new java.util.LinkedHashMap<String, TeacherStats>();
        for (Schedule.Lesson lesson : schedule.lessons) {
            if (!Schedule.matches(lesson, subgroup)) continue;
            for (String name : splitNames(lesson.teacher())) {
                List<Schedule.Group> matches = matchTeachers(catalog, name);
                if (matches.size() != 1) continue;
                Schedule.Group matched = matches.get(0);
                String key = matched.url().toString();
                TeacherStats stats = statsByUrl.computeIfAbsent(key, ignored -> new TeacherStats(matched));
                stats.count++;
                if (!lesson.title().isBlank()) stats.subjects.add(lesson.title().trim());
            }
        }
        var sorted = new ArrayList<>(statsByUrl.values());
        sorted.sort((a, b) -> {
            int byCount = Integer.compare(b.count, a.count);
            if (byCount != 0) return byCount;
            return a.teacher.name().compareToIgnoreCase(b.teacher.name());
        });
        var result = new ArrayList<PersonalTeacher>(sorted.size());
        for (TeacherStats stats : sorted) {
            var subjectList = new ArrayList<>(stats.subjects);
            String summary = subjectList.size() <= 3
                    ? String.join(", ", subjectList)
                    : String.join(", ", subjectList.subList(0, 3)) + "…";
            result.add(new PersonalTeacher(stats.teacher, summary));
        }
        return result;
    }

    private static String[] normTokens(String value) {
        if (value == null) return new String[0];
        String cleaned = value.toLowerCase(Schedule.RU).replace('ё', 'е').trim();
        if (cleaned.isEmpty()) return new String[0];
        var tokens = new ArrayList<String>();
        for (String part : cleaned.split("[\\s.]+")) {
            String word = part.replaceAll("[^\\p{L}\\p{N}]+", "");
            if (!word.isEmpty()) tokens.add(word);
        }
        return tokens.toArray(new String[0]);
    }
}
