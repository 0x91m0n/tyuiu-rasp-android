package ru.tyuiu.rasp;

import org.json.JSONException;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.FormElement;

import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import javax.net.ssl.HttpsURLConnection;

/** Direct HTTPS client for TIU attendance QR confirmation without loading blocked external web assets. */
final class TiuAttendance {
    static final String HOME = "https://journal.tyuiu.ru/";
    static final String JOURNAL_HOST = "journal.tyuiu.ru";
    static final String CONFIRM_PREFIX = "/lesson/confirm/";
    private static final String AUTH_REDIRECT = "/auth/redirect";
    private static final String AUTH_CALLBACK = "/auth/callback";
    private static final String LOGIN_PAGE = "/login";
    private static final String LOGOUT_PAGE = "/logout";
    private static final String SSO_AUTH = "/realms/master/protocol/openid-connect/auth";
    private static final String SSO_ACTION = "/realms/master/login-actions/authenticate";
    private static final int MAX_BODY = 2 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 7_000;
    private static final int READ_TIMEOUT_MS = 9_000;

    enum Status {
        CONFIRMED,
        ALREADY,
        EXPIRED,
        ERROR,
        UNKNOWN
    }

    record Result(Status status, String title, String details, URI url, boolean formSubmitted) {}

    record ConfirmForm(URI action, byte[] body, String csrfToken) {}

    private record HttpReply(int status, URI url, String contentType, String body) {}

    private TiuAttendance() {}

    static URI parseConfirmUrl(String raw) {
        if (raw == null) return null;
        String text = raw.strip();
        if (text.isEmpty() || text.length() > 512) return null;
        URI uri;
        try {
            uri = URI.create(text);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        if (!TiuRecordBook.origin(uri, JOURNAL_HOST)) return null;
        String path = uri.getRawPath();
        if (path == null || !path.startsWith(CONFIRM_PREFIX)) return null;
        String token = path.substring(CONFIRM_PREFIX.length());
        if (token.endsWith("/")) token = token.substring(0, token.length() - 1);
        if (token.length() < 8 || token.length() > 128) return null;
        for (int i = 0; i < token.length(); i++) {
            char ch = token.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '-' || ch == '_';
            if (!ok) return null;
        }
        return uri;
    }

    static ConfirmForm findConfirmForm(String html, URI page) {
        if (html == null || html.isBlank() || !TiuRecordBook.origin(page, JOURNAL_HOST)) return null;
        Document document = Jsoup.parse(html, page.toString());
        Element csrfMeta = document.selectFirst("meta[name=csrf-token]");
        String metaToken = csrfMeta != null ? csrfMeta.attr("content").strip() : "";
        for (FormElement form : document.select("form").forms()) {
            if (!"post".equalsIgnoreCase(form.attr("method"))) continue;
            String rawAction = form.attr("action").strip();
            URI action;
            try {
                action = rawAction.isEmpty() ? page : page.resolve(rawAction);
            } catch (IllegalArgumentException invalid) {
                continue;
            }
            if (!TiuRecordBook.origin(action, JOURNAL_HOST)) continue;
            String path = action.getRawPath();
            if (path == null || LOGIN_PAGE.equals(path) || LOGOUT_PAGE.equals(path)
                    || path.endsWith("/logout") || path.endsWith("/login")) {
                continue;
            }
            boolean hasToken = form.selectFirst("input[name=_token]") != null;
            String lowerPath = path.toLowerCase(Locale.ROOT);
            boolean confirmAction = lowerPath.contains("confirm") || lowerPath.contains("lesson")
                    || lowerPath.contains("attendance") || lowerPath.contains("check");
            if (!hasToken && !confirmAction) continue;

            var body = new StringJoiner("&");
            String token = metaToken;
            for (var field : form.formData()) {
                if ("_token".equals(field.key()) && !field.value().isBlank()) token = field.value();
                body.add(URLEncoder.encode(field.key(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(field.value(), StandardCharsets.UTF_8));
            }
            return new ConfirmForm(action, body.toString().getBytes(StandardCharsets.UTF_8), token);
        }
        return null;
    }

    static Result parseOutcome(int statusCode, URI finalUrl, String contentType, String body, boolean formSubmitted) {
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (type.contains("application/json")) {
            return parseJsonOutcome(statusCode, finalUrl, body, formSubmitted);
        }
        Document document = Jsoup.parse(body == null ? "" : body);
        document.select("script, style, noscript, svg, nav, header, footer, .dash__menu, .user__menu__mobile").remove();

        String successBanner = joinText(document.select(".alert-success, .success, .text-success"));
        String errorBanner = joinText(document.select(".alert-danger, .alert-error, .error, .text-danger"));
        String anyBanner = joinText(document.select(".alert, [role=alert], .message, .status, .notification"));
        String headings = joinText(document.select("h1, h2, h3"));
        String paragraphs = joinText(document.select("main p, .card p, .container p, p"));
        String fallback = cleanText(document.body() != null ? document.body().text() : "");

        String primary = firstNonBlank(errorBanner, successBanner, anyBanner, headings, paragraphs, fallback);
        String summary = combineSummary(primary, headings, paragraphs, fallback);
        String lower = (primary + " " + summary).toLowerCase(Locale.forLanguageTag("ru"));

        if (containsAny(lower, "уже отмеч", "уже подтвержд", "повторн", "already confirmed", "already marked")) {
            return new Result(Status.ALREADY, "Посещение уже отмечено", summary, finalUrl, formSubmitted);
        }
        if (statusCode == 404 || statusCode == 410 || statusCode == 419
                || containsAny(lower, "истёк", "истек", "устарел", "просроч", "недействит",
                "не найден", "expired", "invalid token", "неактуал", "время вышло")) {
            return new Result(Status.EXPIRED, "QR-код уже устарел",
                    summary.isBlank() ? "Отсканируй свежий QR-код с экрана." : summary, finalUrl, formSubmitted);
        }
        boolean hasNegative = !errorBanner.isBlank() || statusCode >= 400
                || containsAny(lower, "ошибк", "не удалось", "не подтвержд", "отклон", "запрещ",
                "нет доступа", "не принадлежит", "не ваша группа", "error", "failed", "forbidden");
        if (hasNegative) {
            return new Result(Status.ERROR, "Отметка не принята",
                    summary.isBlank() ? "Сервер вернул код " + statusCode + "." : summary, finalUrl, formSubmitted);
        }
        boolean hasPositive = !successBanner.isBlank()
                || containsAny(lower, "подтвержд", "отмечен", "отметка принята", "посещение записано",
                "присутствие", "успешн", "вы на паре", "success", "confirmed");
        if (statusCode >= 200 && statusCode < 300 && hasPositive) {
            return new Result(Status.CONFIRMED, "Посещение отмечено",
                    summary.isBlank() ? "Сервер ТИУ подтвердил отметку." : summary, finalUrl, formSubmitted);
        }
        if (statusCode >= 200 && statusCode < 300 && formSubmitted) {
            return new Result(Status.CONFIRMED, "Запрос подтверждения отправлен",
                    summary.isBlank() ? "Форма подтверждения отправлена на journal.tyuiu.ru." : summary,
                    finalUrl, true);
        }
        return new Result(Status.UNKNOWN, "Ответ получен от журнала ТИУ",
                summary.isBlank() ? "Код ответа: " + statusCode + ". Проверь статус в журнале." : summary,
                finalUrl, formSubmitted);
    }

    private static Result parseJsonOutcome(int statusCode, URI finalUrl, String body, boolean formSubmitted) {
        String message = "";
        boolean explicitSuccess = false;
        boolean explicitError = false;
        try {
            var json = new JSONObject(body == null ? "{}" : body);
            message = firstNonBlank(json.optString("message"), json.optString("error"),
                    json.optString("detail"), json.optString("status"));
            if (json.has("success")) {
                explicitSuccess = json.optBoolean("success");
                explicitError = !explicitSuccess;
            }
            if (json.has("ok")) {
                explicitSuccess = json.optBoolean("ok");
                explicitError = !explicitSuccess;
            }
        } catch (JSONException ignored) {
            message = cleanText(body == null ? "" : body);
        }
        String lower = message.toLowerCase(Locale.forLanguageTag("ru"));
        if (containsAny(lower, "уже отмеч", "уже подтвержд", "already")) {
            return new Result(Status.ALREADY, "Посещение уже отмечено", message, finalUrl, formSubmitted);
        }
        if (containsAny(lower, "истёк", "истек", "устарел", "expired", "недействит", "не найден")) {
            return new Result(Status.EXPIRED, "QR-код уже устарел", message, finalUrl, formSubmitted);
        }
        if (explicitError || statusCode >= 400 || containsAny(lower, "ошибк", "error", "fail")) {
            return new Result(Status.ERROR, "Отметка не принята",
                    message.isBlank() ? "Сервер вернул код " + statusCode + "." : message, finalUrl, formSubmitted);
        }
        if (explicitSuccess || (statusCode >= 200 && statusCode < 300)) {
            return new Result(Status.CONFIRMED, "Посещение отмечено",
                    message.isBlank() ? "Сервер ТИУ подтвердил отметку." : message, finalUrl, formSubmitted);
        }
        return new Result(Status.UNKNOWN, "Ответ получен от журнала ТИУ", message, finalUrl, formSubmitted);
    }

    private static String joinText(org.jsoup.select.Elements elements) {
        var unique = new LinkedHashSet<String>();
        for (Element element : elements) {
            String value = cleanText(element.text());
            if (!value.isBlank()) unique.add(value);
        }
        return String.join("\n", unique);
    }

    private static String combineSummary(String primary, String headings, String paragraphs, String fallback) {
        var lines = new LinkedHashSet<String>();
        addLines(lines, primary);
        if (lines.size() < 2) addLines(lines, headings);
        if (lines.size() < 2) addLines(lines, paragraphs);
        if (lines.isEmpty()) addLines(lines, fallback);
        String joined = String.join("\n", lines);
        return joined.length() > 360 ? joined.substring(0, 357) + "…" : joined;
    }

    private static void addLines(LinkedHashSet<String> target, String text) {
        if (text == null || text.isBlank()) return;
        for (String line : text.split("\n")) {
            String clean = cleanText(line);
            if (!clean.isBlank() && !clean.equalsIgnoreCase("iuniversity") && !clean.equalsIgnoreCase("главная")) {
                target.add(clean);
            }
            if (target.size() >= 3) break;
        }
    }

    private static String cleanText(String text) {
        return text == null ? "" : text.replace('\u00A0', ' ').replaceAll("\\s+", " ").strip();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String needle : needles) {
            if (haystack.contains(needle)) return true;
        }
        return false;
    }

    static final class Session implements AutoCloseable {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
        private final Object lock = new Object();
        private volatile boolean signedIn;

        boolean isSignedIn() { return signedIn; }

        void warmUp(CredentialVault.Entry entry) throws IOException {
            synchronized (lock) {
                if (signedIn) return;
                IOException lastFailure = null;
                for (int attempt = 0; attempt < 2; attempt++) {
                    try {
                        signInLocked(entry);
                        return;
                    } catch (TiuRecordBook.InteractiveLogin loginFailed) {
                        throw loginFailed;
                    } catch (IOException transientError) {
                        lastFailure = transientError;
                        cookies.getCookieStore().removeAll();
                        signedIn = false;
                        if (attempt == 0 && !Thread.currentThread().isInterrupted()) {
                            try {
                                Thread.sleep(350);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw transientError;
                            }
                        }
                    }
                }
                throw lastFailure;
            }
        }

        Result confirm(URI qrUrl, CredentialVault.Entry entry) throws IOException {
            URI valid = parseConfirmUrl(qrUrl == null ? null : qrUrl.toString());
            if (valid == null) throw new IllegalArgumentException("Ссылка не относится к отметке посещаемости ТИУ");
            synchronized (lock) {
                if (!signedIn) signInLocked(entry);
                for (int attempt = 0; attempt < 2; attempt++) {
                    HttpReply reply = followJournalGetLocked(valid);
                    if (isAuthRedirect(reply.url())) {
                        signedIn = false;
                        if (attempt == 1) throw new TiuRecordBook.InteractiveLogin();
                        signInLocked(entry);
                        continue;
                    }
                    boolean submitted = false;
                    if (reply.status() >= 200 && reply.status() < 300
                            && (reply.contentType() == null || reply.contentType().toLowerCase(Locale.ROOT).contains("html"))) {
                        ConfirmForm form = findConfirmForm(reply.body(), reply.url());
                        if (form != null) {
                            reply = submitConfirmFormLocked(form, reply.url());
                            submitted = true;
                            if (isAuthRedirect(reply.url())) {
                                signedIn = false;
                                if (attempt == 1) throw new TiuRecordBook.InteractiveLogin();
                                signInLocked(entry);
                                continue;
                            }
                        }
                    }
                    return parseOutcome(reply.status(), reply.url(), reply.contentType(), reply.body(), submitted);
                }
                throw new TiuRecordBook.InteractiveLogin();
            }
        }

        private void signInLocked(CredentialVault.Entry entry) throws IOException {
            URI page = URI.create(HOME).resolve(AUTH_REDIRECT);
            boolean submitted = false;
            byte[] form = null;
            try {
                for (int hop = 0; hop < 12; hop++) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("Request interrupted");
                    if (!allowedAuthPage(page)) throw new TiuRecordBook.InteractiveLogin();
                    var connection = open(page);
                    try {
                        connection.setRequestProperty("Accept", "text/html, application/xhtml+xml");
                        if (form != null) {
                            connection.setRequestMethod("POST");
                            connection.setDoOutput(true);
                            connection.setRequestProperty("Origin", "https://" + TiuRecordBook.SSO_HOST);
                            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                            connection.setFixedLengthStreamingMode(form.length);
                            try (var output = connection.getOutputStream()) {
                                output.write(form);
                            } finally {
                                Arrays.fill(form, (byte) 0);
                                form = null;
                            }
                        }
                        int status = connection.getResponseCode();
                        cookies.put(page, connection.getHeaderFields());
                        if (isRedirect(status)) {
                            URI next = resolve(page, connection.getHeaderField("Location"));
                            if (AUTH_CALLBACK.equals(page.getRawPath()) && TiuRecordBook.origin(next, JOURNAL_HOST)
                                    && !LOGIN_PAGE.equals(next.getRawPath())) {
                                // The callback has already issued qr_check_session; avoid extra HTML download.
                                signedIn = true;
                                return;
                            }
                            page = next;
                        } else if (status == 200 && TiuRecordBook.origin(page, TiuRecordBook.SSO_HOST)) {
                            if (submitted || !SSO_AUTH.equals(page.getRawPath())) {
                                throw new TiuRecordBook.InteractiveLogin();
                            }
                            String html = readBody(connection, false);
                            var login = TiuRecordBook.loginForm(html, page, entry);
                            form = login.body();
                            page = login.action();
                            submitted = true;
                        } else if (status == 200 && TiuRecordBook.origin(page, JOURNAL_HOST)) {
                            if (LOGIN_PAGE.equals(page.getRawPath())) throw new TiuRecordBook.InteractiveLogin();
                            signedIn = true;
                            return;
                        } else if (status >= 400 && status < 500) {
                            throw new TiuRecordBook.InteractiveLogin();
                        } else {
                            throw new IOException("Сервер ТИУ вернул ошибку " + status);
                        }
                    } finally {
                        connection.disconnect();
                    }
                }
                throw new TiuRecordBook.InteractiveLogin();
            } finally {
                if (form != null) Arrays.fill(form, (byte) 0);
            }
        }

        private HttpReply followJournalGetLocked(URI start) throws IOException {
            URI page = start;
            URI referer = URI.create(HOME);
            for (int hop = 0; hop < 8; hop++) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Request interrupted");
                if (isAuthRedirect(page)) return new HttpReply(302, page, null, "");
                if (!TiuRecordBook.origin(page, JOURNAL_HOST)) throw new TiuRecordBook.InteractiveLogin();
                var connection = open(page);
                try {
                    connection.setRequestProperty("Accept", "text/html, application/xhtml+xml, application/json");
                    connection.setRequestProperty("Referer", referer.toString());
                    int status = connection.getResponseCode();
                    cookies.put(page, connection.getHeaderFields());
                    if (isRedirect(status)) {
                        referer = page;
                        page = resolve(page, connection.getHeaderField("Location"));
                        continue;
                    }
                    String body = readBody(connection, status >= 400);
                    return new HttpReply(status, page, connection.getContentType(), body);
                } finally {
                    connection.disconnect();
                }
            }
            throw new IOException("Слишком много перенаправлений от журнала ТИУ");
        }

        private HttpReply submitConfirmFormLocked(ConfirmForm form, URI referer) throws IOException {
            URI page = form.action();
            byte[] payload = form.body();
            var connection = open(page);
            try {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Accept", "text/html, application/xhtml+xml, application/json");
                connection.setRequestProperty("Origin", "https://" + JOURNAL_HOST);
                connection.setRequestProperty("Referer", referer.toString());
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                if (form.csrfToken() != null && !form.csrfToken().isBlank()) {
                    connection.setRequestProperty("X-CSRF-TOKEN", form.csrfToken());
                }
                connection.setFixedLengthStreamingMode(payload.length);
                try (var output = connection.getOutputStream()) {
                    output.write(payload);
                }
                int status = connection.getResponseCode();
                cookies.put(page, connection.getHeaderFields());
                if (isRedirect(status)) {
                    URI next = resolve(page, connection.getHeaderField("Location"));
                    return followJournalGetLocked(next);
                }
                String body = readBody(connection, status >= 400);
                return new HttpReply(status, page, connection.getContentType(), body);
            } finally {
                connection.disconnect();
            }
        }

        private HttpsURLConnection open(URI page) throws IOException {
            var connection = (HttpsURLConnection) page.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("Cache-Control", "no-store");
            connection.setRequestProperty("Connection", "close");
            for (var header : cookies.get(page, Map.of()).entrySet()) {
                for (String value : header.getValue()) connection.addRequestProperty(header.getKey(), value);
            }
            return connection;
        }

        @Override public void close() {
            synchronized (lock) {
                signedIn = false;
                cookies.getCookieStore().removeAll();
            }
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static boolean isAuthRedirect(URI page) {
        if (page == null) return false;
        if (TiuRecordBook.origin(page, TiuRecordBook.SSO_HOST)) return true;
        if (!TiuRecordBook.origin(page, JOURNAL_HOST)) return false;
        String path = page.getRawPath();
        return LOGIN_PAGE.equals(path) || AUTH_REDIRECT.equals(path);
    }

    private static boolean allowedAuthPage(URI url) {
        if (TiuRecordBook.origin(url, JOURNAL_HOST)) {
            String path = url.getRawPath();
            return path != null && (AUTH_REDIRECT.equals(path) || AUTH_CALLBACK.equals(path)
                    || LOGIN_PAGE.equals(path) || "/".equals(path) || path.startsWith("/student")
                    || path.startsWith("/dashboard") || path.startsWith("/home") || path.startsWith("/lesson"));
        }
        return TiuRecordBook.origin(url, TiuRecordBook.SSO_HOST)
                && (SSO_AUTH.equals(url.getRawPath()) || SSO_ACTION.equals(url.getRawPath()));
    }

    private static URI resolve(URI page, String location) throws TiuRecordBook.InteractiveLogin {
        if (location == null || location.isBlank()) throw new TiuRecordBook.InteractiveLogin();
        try {
            return page.resolve(location);
        } catch (IllegalArgumentException invalid) {
            throw new TiuRecordBook.InteractiveLogin();
        }
    }

    private static String readBody(HttpsURLConnection connection, boolean errorStream) throws IOException {
        InputStream stream = errorStream ? connection.getErrorStream() : connection.getInputStream();
        if (stream == null) return "";
        try (var input = stream) {
            byte[] bytes = input.readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) throw new IOException("Ответ журнала ТИУ слишком большой");
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }
}
