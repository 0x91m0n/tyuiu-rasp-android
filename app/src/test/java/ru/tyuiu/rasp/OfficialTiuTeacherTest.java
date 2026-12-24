package ru.tyuiu.rasp;

import org.junit.Test;

import java.net.URL;
import java.time.LocalDate;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class OfficialTiuTeacherTest {
    @Test
    public void urlClassificationDistinguishesGroupsAndTeachers() throws Exception {
        URL group = new URL("https://timetable.tyuiu.ru/schedule/group/550");
        URL teacher = new URL("https://timetable.tyuiu.ru/schedule/teacher/1323");
        URL home = new URL("https://timetable.tyuiu.ru/");

        assertTrue(OfficialTiu.group(group));
        assertFalse(OfficialTiu.teacher(group));
        assertTrue(OfficialTiu.entity(group));

        assertTrue(OfficialTiu.teacher(teacher));
        assertFalse(OfficialTiu.group(teacher));
        assertTrue(OfficialTiu.entity(teacher));

        assertFalse(OfficialTiu.teacher(new URL("https://timetable.tyuiu.ru/schedule/teacher/abc")));
        assertFalse(OfficialTiu.teacher(new URL("https://timetable.tyuiu.ru/schedule/teacher/1323?x=1")));
        assertFalse(OfficialTiu.entity(home));
    }

    @Test
    public void parsesTeachersListFromWelcomePage() throws Exception {
        String html = """
                <html><head></head><body>
                <script data-page="app" type="application/json">
                {
                  "component": "Welcome",
                  "props": {
                    "name": "Public_schedule_TIU",
                    "groups": [],
                    "teachers": [
                      {
                        "id": 1323,
                        "name": "Абайдуллина Татьяна Николаевна",
                        "department": "Кафедра Строительных материалов",
                        "institute": "ИСОУ",
                        "studyForm": "full_time",
                        "url": "https://timetable.tyuiu.ru/schedule/teacher/1323"
                      },
                      {
                        "id": 99,
                        "name": "Без института",
                        "department": "Кафедра Физики",
                        "institute": "",
                        "url": "https://timetable.tyuiu.ru/schedule/teacher/99"
                      },
                      {
                        "id": 100,
                        "name": "Неверная ссылка",
                        "url": "https://timetable.tyuiu.ru/schedule/teacher/101"
                      }
                    ]
                  }
                }
                </script>
                </body></html>
                """;
        List<Schedule.Group> teachers = OfficialTiu.teachers(html);
        assertEquals(2, teachers.size());
        assertEquals("Абайдуллина Татьяна Николаевна", teachers.get(0).name());
        assertEquals("Кафедра Строительных материалов · ИСОУ", teachers.get(0).details());
        assertEquals("https://timetable.tyuiu.ru/schedule/teacher/1323", teachers.get(0).url().toString());
        assertEquals("Кафедра Физики", teachers.get(1).details());
    }

    @Test
    public void parsesTeacherScheduleWithGroupInTeacherMetaSlot() throws Exception {
        String html = """
                <html><body>
                <script data-page="app" type="application/json">
                {
                  "component": "Schedule",
                  "props": {
                    "name": "Public_schedule_TIU",
                    "entityType": "teacher",
                    "entity": { "id": 1323, "name": "Абайдуллина Татьяна Николаевна" },
                    "slots": [
                      { "id": 1, "start": "09:45", "end": "11:20" }
                    ],
                    "weeks": ["2026-12-21"],
                    "lessons": [
                      {
                        "slotId": 1,
                        "dayNumber": 2,
                        "subject": "Строительные материалы",
                        "lessonType": "Лекция",
                        "room": "Ауд. 201",
                        "teacher": "Абайдуллина Татьяна Николаевна",
                        "group": "ПГСбоз-24-1",
                        "isEven": false,
                        "date": "2026-12-22",
                        "subgroup": 0
                      },
                      {
                        "slotId": 1,
                        "dayNumber": 3,
                        "subject": "Технология бетона",
                        "lessonType": "Практика",
                        "room": "Ауд. 305",
                        "teacher": "Абайдуллина Татьяна Николаевна",
                        "group": "ПГСбоз-24-2",
                        "isEven": true,
                        "date": "",
                        "subgroup": 1
                      }
                    ]
                  }
                }
                </script>
                </body></html>
                """;
        URL url = new URL("https://timetable.tyuiu.ru/schedule/teacher/1323");
        Schedule schedule = OfficialTiu.schedule(html, url, LocalDate.of(2026, 12, 22));
        assertEquals("Абайдуллина Татьяна Николаевна", schedule.group);
        assertFalse(schedule.lessons.isEmpty());

        List<Schedule.Lesson> tuesday = schedule.day(LocalDate.of(2026, 12, 22), "");
        assertEquals(1, tuesday.size());
        assertEquals("ПГСбоз-24-1", tuesday.get(0).teacher());
        assertTrue(tuesday.get(0).meta().contains("ПГСбоз-24-1"));
        assertFalse(tuesday.get(0).meta().contains("Абайдуллина"));

        // Next week (2026-12-30) is even -> template should expand
        List<Schedule.Lesson> nextWed = schedule.day(LocalDate.of(2026, 12, 30), "");
        assertEquals(1, nextWed.size());
        assertEquals("ПГСбоз-24-2", nextWed.get(0).teacher());
        assertEquals("1", nextWed.get(0).subgroup());
    }

    @Test
    public void splitsAndMatchesTeacherNamesIncludingInitialsAndYo() throws Exception {
        assertEquals(List.of(), OfficialTiu.splitNames("—"));
        assertEquals(List.of(), OfficialTiu.splitNames("  -  "));
        assertEquals(List.of("Богданова М.В.", "Зырянов В. А."),
                OfficialTiu.splitNames("Богданова М.В., —, Зырянов В. А."));

        var catalog = List.of(
                new Schedule.Group("Богданова Марина Владимировна",
                        new URL("https://timetable.tyuiu.ru/schedule/teacher/10"), "Кафедра 1"),
                new Schedule.Group("Зырянов Виктор Александрович",
                        new URL("https://timetable.tyuiu.ru/schedule/teacher/11"), "Кафедра 2"),
                new Schedule.Group("Мальцева Алёна Анатольевна",
                        new URL("https://timetable.tyuiu.ru/schedule/teacher/12"), "Кафедра 3"),
                new Schedule.Group("Иванов Иван Иванович",
                        new URL("https://timetable.tyuiu.ru/schedule/teacher/13"), "Кафедра 4"),
                new Schedule.Group("Иванов Пётр Сергеевич",
                        new URL("https://timetable.tyuiu.ru/schedule/teacher/14"), "Кафедра 5")
        );

        assertEquals(1, OfficialTiu.matchTeachers(catalog, "Богданова М.В.").size());
        assertEquals("Богданова Марина Владимировна",
                OfficialTiu.matchTeachers(catalog, "Богданова М.В.").get(0).name());
        assertEquals(1, OfficialTiu.matchTeachers(catalog, "Зырянов В. А.").size());
        assertEquals("Зырянов Виктор Александрович",
                OfficialTiu.matchTeachers(catalog, "Зырянов В. А.").get(0).name());
        assertEquals(1, OfficialTiu.matchTeachers(catalog, "Мальцева Алена Анатольевна").size());
        assertEquals(2, OfficialTiu.matchTeachers(catalog, "Иванов").size());
        assertEquals(1, OfficialTiu.matchTeachers(catalog, "Иванов П.С.").size());
        assertEquals("Иванов Пётр Сергеевич",
                OfficialTiu.matchTeachers(catalog, "Иванов П.С.").get(0).name());
    }

    @Test
    public void extractsPersonalTeachersFromScheduleRespectingSubgroupAndOrder() throws Exception {
        var catalog = List.of(
                new Schedule.Group("Богданова Марина Владимировна",
                        new URL("https://timetable.tyuiu.ru/schedule/teacher/10"), "Кафедра 1"),
                new Schedule.Group("Мальцева Алёна Анатольевна",
                        new URL("https://timetable.tyuiu.ru/schedule/teacher/12"), "Кафедра 3"),
                new Schedule.Group("Чужой Преподаватель Иванович",
                        new URL("https://timetable.tyuiu.ru/schedule/teacher/99"), "Кафедра 9")
        );
        LocalDate d = LocalDate.of(2026, 12, 22);
        Schedule schedule = new Schedule("СМКб-26-1", "Сайт ТИУ", List.of(
                new Schedule.Lesson(d.atTime(8, 0), d.atTime(9, 35), "Физика", "Лекция", "101", "Богданова М.В.", ""),
                new Schedule.Lesson(d.atTime(9, 45), d.atTime(11, 20), "Оптика", "Практика", "102", "Богданова М.В.", ""),
                new Schedule.Lesson(d.atTime(11, 30), d.atTime(13, 5), "Химия", "Лабораторная", "201", "Мальцева Алена Анатольевна", "2"),
                new Schedule.Lesson(d.atTime(13, 45), d.atTime(15, 20), "Без имени", "Лекция", "301", "—", "")
        ), false);

        var sub1 = OfficialTiu.personalTeachers(schedule, "1", catalog);
        assertEquals(1, sub1.size());
        assertEquals("Богданова Марина Владимировна", sub1.get(0).teacher().name());
        assertEquals("Физика, Оптика", sub1.get(0).subjects());

        var all = OfficialTiu.personalTeachers(schedule, "", catalog);
        assertEquals(2, all.size());
        assertEquals("Богданова Марина Владимировна", all.get(0).teacher().name());
        assertEquals("Мальцева Алёна Анатольевна", all.get(1).teacher().name());
        assertEquals("Химия", all.get(1).subjects());
    }
}
