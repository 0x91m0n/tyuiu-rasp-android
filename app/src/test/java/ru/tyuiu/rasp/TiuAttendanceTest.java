package ru.tyuiu.rasp;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import org.junit.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class TiuAttendanceTest {
    @Test public void acceptsValidJournalConfirmUrls() {
        for (String url : List.of(
                "https://journal.tyuiu.ru/lesson/confirm/zedfA1qkiusEwEZzdnxWC9pGBql977sb0qgBg4Ca",
                "https://journal.tyuiu.ru/lesson/confirm/fuPk30cLPcCdL1kzbNvXupIyFvaWspqbGGz2eKRY",
                "https://journal.tyuiu.ru/lesson/confirm/xQuvaIg7NOFaxUUiHPhHt2xXQGeRJrPbpmZmmn9E",
                "https://journal.tyuiu.ru/lesson/confirm/Z2uhjmFNLyMmtDs5EhQaygRRIL2AvbPscVVbKsYP")) {
            URI parsed = TiuAttendance.parseConfirmUrl("  " + url + "\n");
            assertNotNull("Expected valid QR URL: " + url, parsed);
            assertEquals(url, parsed.toString());
        }
    }

    @Test public void rejectsUntrustedOrMalformedQrUrls() {
        for (String bad : List.of(
                "",
                "hello world",
                "http://journal.tyuiu.ru/lesson/confirm/zedfA1qkiusEwEZzdnxWC9pGBql977sb0qgBg4Ca",
                "https://journal.tyuiu.ru.evil.test/lesson/confirm/zedfA1qkiusEwEZzdnxWC9pGBql977sb0qgBg4Ca",
                "https://user@journal.tyuiu.ru/lesson/confirm/zedfA1qkiusEwEZzdnxWC9pGBql977sb0qgBg4Ca",
                "https://journal.tyuiu.ru/lesson/confirm/short",
                "https://journal.tyuiu.ru/lesson/confirm/../admin",
                "https://journal.tyuiu.ru/login",
                "https://my.tyuiu.ru/record-book")) {
            assertNull("Expected rejected QR text: " + bad, TiuAttendance.parseConfirmUrl(bad));
        }
    }

    @Test public void findsConfirmationPostFormAndIgnoresAuthForms() {
        URI page = URI.create("https://journal.tyuiu.ru/lesson/confirm/zedfA1qkiusEwEZzdnxWC9pGBql977sb0qgBg4Ca");
        String html = """
                <html>
                <head><meta name="csrf-token" content="metaToken"></head>
                <body>
                  <form method="post" action="/logout"><input type="hidden" name="_token" value="logoutTok"></form>
                  <form method="post" action="https://evil.example/lesson/confirm/x"><input type="hidden" name="_token" value="bad"></form>
                  <form method="post" action="/lesson/confirm/zedfA1qkiusEwEZzdnxWC9pGBql977sb0qgBg4Ca">
                    <input type="hidden" name="_token" value="confirmTok123">
                    <input type="hidden" name="lesson_id" value="42">
                    <button type="submit">Подтвердить, что я на паре</button>
                  </form>
                </body>
                </html>
                """;
        TiuAttendance.ConfirmForm form = TiuAttendance.findConfirmForm(html, page);
        assertNotNull(form);
        assertEquals(page, form.action());
        assertEquals("confirmTok123", form.csrfToken());
        String body = new String(form.body(), StandardCharsets.UTF_8);
        assertTrue(body.contains("_token=confirmTok123"));
        assertTrue(body.contains("lesson_id=42"));
    }

    @Test public void classifiesHtmlAndJsonOutcomes() {
        URI page = URI.create("https://journal.tyuiu.ru/");
        var ok = TiuAttendance.parseOutcome(200, page, "text/html",
                "<div class='alert alert-success'>Посещение успешно подтверждено</div>", false);
        assertEquals(TiuAttendance.Status.CONFIRMED, ok.status());
        assertTrue(ok.details().contains("подтверждено"));

        var already = TiuAttendance.parseOutcome(200, page, "text/html",
                "<div class='alert'>Вы уже отмечены на этой паре</div>", false);
        assertEquals(TiuAttendance.Status.ALREADY, already.status());

        var expired = TiuAttendance.parseOutcome(200, page, "text/html",
                "<div class='alert alert-danger'>Срок действия QR-кода истёк</div>", false);
        assertEquals(TiuAttendance.Status.EXPIRED, expired.status());

        var jsonOk = TiuAttendance.parseOutcome(200, page, "application/json",
                "{\"success\":true,\"message\":\"Отметка принята\"}", true);
        assertEquals(TiuAttendance.Status.CONFIRMED, jsonOk.status());
        assertEquals("Отметка принята", jsonOk.details());
    }

    @Test public void qrDecoderReadsRenderedLumaFrame() throws Exception {
        String expected = "https://journal.tyuiu.ru/lesson/confirm/zedfA1qkiusEwEZzdnxWC9pGBql977sb0qgBg4Ca";
        int size = 320;
        BitMatrix matrix = new QRCodeWriter().encode(expected, BarcodeFormat.QR_CODE, size, size);
        int frameW = 480;
        int frameH = 480;
        byte[] luma = new byte[frameW * frameH];
        java.util.Arrays.fill(luma, (byte) 240);
        int ox = (frameW - size) / 2;
        int oy = (frameH - size) / 2;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (matrix.get(x, y)) {
                    luma[(oy + y) * frameW + (ox + x)] = (byte) 20;
                }
            }
        }
        String decoded = new QrDecoder().decodeLuma(luma, frameW, frameH);
        assertEquals(expected, decoded);
    }

    @Test public void widgetQrShownByDefaultAndCanBeHidden() {
        var defaults = WidgetOptions.decode("{}", Widgets.Kind.DAY);
        assertTrue(defaults.showQr());
        var hidden = new WidgetOptions(defaults.kind(), defaults.subgroup(), defaults.theme(),
                defaults.opacity(), defaults.textSize(), defaults.compact(),
                defaults.fields() | WidgetOptions.HIDE_QR, defaults.title());
        assertTrue(!WidgetOptions.decode(hidden.encode(), Widgets.Kind.DAY).showQr());
    }

    @Test public void electivesRoundTripAndMergeIntoSchedule() {
        var item = new Electives.Item("e1", "Английский электив", 4, 13 * 60 + 45, 15 * 60 + 20,
                Electives.PARITY_EVEN, "315", "Иванов И. И.");
        var parsed = Electives.parse(Electives.encode(List.of(item)));
        assertEquals(1, parsed.size());
        assertEquals(item, parsed.get(0));

        // 2026-11-19 is Thursday in an even academic week; 2026-11-26 is Thursday in an odd academic week.
        var evenThu = java.time.LocalDate.of(2026, 11, 19);
        var oddThu = java.time.LocalDate.of(2026, 11, 26);
        var baseLesson = new Schedule.Lesson(evenThu.atTime(9, 45), evenThu.atTime(11, 20),
                "Математика", "Лекция", "101", "", "");
        var base = new Schedule("СМКб-26-1", "test", List.of(baseLesson), false);
        var merged = Electives.merge(base, parsed, evenThu);
        assertEquals(2, merged.day(evenThu, "").size());
        assertEquals("Электив", merged.day(evenThu, "").get(1).type());
        assertTrue(merged.day(oddThu, "").isEmpty());
    }

    @Test public void winterThemeAndCountdownWork() {
        assertEquals("До Нового года · 20 дней", WinterDecor.countdown(java.time.LocalDate.of(2026, 12, 12)));
        assertEquals("До Нового года · 1 день", WinterDecor.countdown(java.time.LocalDate.of(2026, 12, 31)));
        assertEquals("С Новым годом!", WinterDecor.countdown(java.time.LocalDate.of(2027, 1, 1)));
        assertEquals("", WinterDecor.countdown(java.time.LocalDate.of(2027, 3, 1)));
        assertEquals("20 дн. до НГ", WinterDecor.shortCountdown(java.time.LocalDate.of(2026, 12, 12)));
        assertEquals("С Новым годом!", WinterDecor.shortCountdown(java.time.LocalDate.of(2027, 1, 1)));
        assertEquals("", WinterDecor.shortCountdown(java.time.LocalDate.of(2027, 3, 1)));
        assertTrue(java.util.Arrays.asList(ThemePalette.KEYS).contains("winter"));
        assertTrue(java.util.Arrays.asList(ThemePalette.LABELS).contains("Новогодняя"));
    }
}
