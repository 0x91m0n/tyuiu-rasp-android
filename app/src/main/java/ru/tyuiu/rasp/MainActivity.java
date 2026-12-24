package ru.tyuiu.rasp;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.appwidget.AppWidgetManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.AlarmClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsetsController;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int IMPORT = 101, EXPORT = 102, NOTIFICATIONS = 103;
    private static final String OFFICIAL = OfficialTiu.HOME;
    private static final DateTimeFormatter FULL_DATE = DateTimeFormatter.ofPattern("EEEE, d MMMM", Schedule.RU);
    private static final DateTimeFormatter UPDATED = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Schedule.RU);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService executor = Executors.newSingleThreadExecutor();
    private ScheduleStore store;
    private GlyphProgress glyph;
    private LinearLayout page;
    private ScrollView scroll;
    private LocalDate date;
    private LocalDate shownToday;
    private ThemePalette palette;
    private boolean followDay = true;
    private boolean week;
    private String viewedSubgroup;
    private ScheduleStore.SavedGroup otherGroup;
    private String settingsPage = "";
    private int agendaScroll;
    private final OnBackInvokedCallback settingsBack = this::backFromSettings;
    private TextView featuredStatus;
    private ProgressBar featuredProgress;
    private String featuredKey = "";
    private List<Schedule.Group> cachedGroups = List.of();
    private List<Schedule.Group> cachedTeachers = List.of();
    private final java.util.Map<String, Long> previewAttempts = new java.util.HashMap<>();
    private String cachedCatalog = "";
    private long catalogFetchedAt;
    private long teachersFetchedAt;
    private android.content.SharedPreferences.OnSharedPreferenceChangeListener preferenceListener;
    private boolean busy;
    private boolean foreground;
    private boolean glyphTesting;
    private String glyphStatus = "";
    private GestureDetector swipeDetector;
    private boolean swipeLockedHorizontal;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            Schedule schedule = currentSchedule();
            Instant now = Instant.now();
            LocalDate today = Schedule.today();
            String key = featuredKey(schedule.next(now, visibleSubgroup(schedule)), now);
            boolean switchDay = followDay && !date.equals(schedule.defaultDay(now, visibleSubgroup(schedule)));
            if (settingsPage.isEmpty() && (switchDay || !today.equals(shownToday) || !key.equals(featuredKey))) render(!switchDay);
            else updateProgress(now);
            handler.postDelayed(this, 5_000);
        }
    };

    @Override protected void onCreate(Bundle state) {
        store = new ScheduleStore(this);
        palette = ThemePalette.resolve(this, store.theme());
        if (palette.light()) setTheme(R.style.AppThemeLight);
        super.onCreate(state);
        getWindow().setDecorFitsSystemWindows(false);
        glyph = new GlyphProgress(this);
        swipeDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                if (e1 == null || e2 == null || !settingsPage.isEmpty() || swipeLockedHorizontal) return false;
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dx) < dp(64) || Math.abs(dx) < Math.abs(dy) * 1.6f || Math.abs(velocityX) < 350f) {
                    return false;
                }
                if (currentSchedule().group.isEmpty()) return false;
                moveDay(dx < 0 ? 1 : -1);
                return true;
            }
        });
        otherGroup = (ScheduleStore.SavedGroup) getLastNonConfigurationInstance();
        date = state == null ? Schedule.today() : LocalDate.parse(state.getString("date", Schedule.today().toString()));
        if (state == null) applyEntry(getIntent());
        else {
            followDay = state.getBoolean("followDay", true);
            week = state.getBoolean("week");
            viewedSubgroup = state.getString("viewedSubgroup");
            settingsPage = state.getString("settingsPage", "");
            agendaScroll = state.getInt("agendaScroll");
            if (!settingsPage.isEmpty()) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, settingsBack);
        }
        preferenceListener = (prefs, key) -> {
            if (("data".equals(key) || "lastSync".equals(key)) && foreground && !busy) render(true);
        };
        store.prefs.registerOnSharedPreferenceChangeListener(preferenceListener);
        RefreshJob.configure(this);
        render(false);
        var insets = getWindow().getInsetsController();
        if (insets != null) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            insets.setSystemBarsAppearance(palette.light() ? mask : 0, mask);
        }
        if (state == null && "week-alarms".equals(getIntent().getStringExtra(ScheduleEvents.OPEN_VIEW))) {
            WeekAlarmSettings.show(this);
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("date", date.toString());
        state.putBoolean("followDay", followDay);
        state.putBoolean("week", week);
        state.putString("viewedSubgroup", viewedSubgroup);
        state.putString("settingsPage", settingsPage);
        state.putInt("agendaScroll", agendaScroll);
    }

    @Override public Object onRetainNonConfigurationInstance() { return otherGroup; }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyEntry(intent);
        if (!settingsPage.isEmpty()) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(settingsBack);
            settingsPage = "";
        }
        render(false);
        if ("week-alarms".equals(intent.getStringExtra(ScheduleEvents.OPEN_VIEW))) WeekAlarmSettings.show(this);
    }

    private void applyEntry(Intent intent) {
        String view = intent.getStringExtra(ScheduleEvents.OPEN_VIEW);
        otherGroup = null;
        week = "week".equals(view);
        followDay = !"tomorrow".equals(view);
        viewedSubgroup = intent.getStringExtra(ScheduleEvents.OPEN_SUBGROUP);
        if (!followDay) date = Schedule.nextScheduleDay(Schedule.today());
        String widgetDate = intent.getStringExtra(ScheduleEvents.OPEN_DATE);
        if (widgetDate != null) {
            try {
                LocalDate target = LocalDate.parse(widgetDate);
                if (Math.abs(ChronoUnit.DAYS.between(Schedule.today(), target)) < 370) {
                    date = target;
                    followDay = false;
                }
            } catch (java.time.format.DateTimeParseException ignored) {}
        }
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        ScheduleEvents.run(this, true);
        WeekAlarms.reschedule(this);
        RefreshJob.configure(this);
        RefreshJob.catchUp(this);
        render(true);
        handler.post(ticker);
    }

    @Override protected void onPause() {
        foreground = false;
        handler.removeCallbacks(ticker);
        glyph.stop();
        super.onPause();
    }

    @Override protected void onDestroy() {
        store.prefs.unregisterOnSharedPreferenceChangeListener(preferenceListener);
        executor.shutdownNow();
        super.onDestroy();
    }

    private void render(boolean keepScroll) {
        if (!settingsPage.isEmpty()) {
            renderSettings(keepScroll);
            return;
        }
        int scrollY = keepScroll && scroll != null ? scroll.getScrollY() : 0;
        renderSchedule(scrollY);
    }

    private void renderSchedule(int scrollY) {
        shownToday = Schedule.today();
        Schedule schedule = currentSchedule();
        String subgroup = visibleSubgroup(schedule);
        Instant now = Instant.now();
        if (followDay) date = schedule.defaultDay(now, subgroup);
        Schedule.Lesson next = schedule.next(now, subgroup);
        featuredKey = featuredKey(next, now);
        featuredStatus = null;
        featuredProgress = null;

        beginPage(scrollY);

        LinearLayout top = row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        var heading = label("Пары ТИУ", 29, palette.text, true);
        if (palette == ThemePalette.WINTER) {
            top.setClipChildren(false);
            top.setClipToPadding(false);
            pad(top, 0, 10, 0, 0);
            var titleWrap = new FrameLayout(this);
            titleWrap.setClipChildren(false);
            titleWrap.setClipToPadding(false);
            titleWrap.addView(heading, new FrameLayout.LayoutParams(-2, -2));
            var hat = new WinterDecor.SantaHatView(this);
            var hatParams = new FrameLayout.LayoutParams(dp(30), dp(24), Gravity.TOP | Gravity.START);
            hatParams.topMargin = -dp(13);
            hatParams.setMarginStart(-dp(6));
            titleWrap.addView(hat, hatParams);
            top.addView(titleWrap, new LinearLayout.LayoutParams(0, -2, 1));
        } else {
            top.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        }
        top.addView(button("Настройки", false, this::settings));
        page.addView(top);

        String group = schedule.group;
        ScheduleStore.SavedGroup visible = currentGroup();
        boolean viewingTeacher = otherGroup != null && isTeacherFeed(otherGroup.feed());
        String groupLabel = group.isEmpty() ? "Выбрать группу" : group;
        if (viewingTeacher) groupLabel = "Преподаватель · " + group;
        else if (schedule.demo) groupLabel += " · демо";
        var groupButton = button(groupLabel + "  ▾", false, viewingTeacher ? this::chooseTeacher : this::chooseGroup);
        if (!group.isEmpty()) {
            groupButton.setContentDescription((viewingTeacher ? "Выбрать преподавателя. Сейчас " : "Выбрать группу. Сейчас ") + groupLabel);
        }
        var groupRow = row();
        groupRow.addView(groupButton, new LinearLayout.LayoutParams(0, -2, 1));
        if (!viewingTeacher && !visible.feed().isBlank() && !schedule.demo) {
            boolean starred = store.isFavorite(visible.feed());
            var star = button(starred ? "★" : "☆", starred, () -> {
                store.toggleFavorite(visible);
                render(true);
            });
            star.setTextSize(20);
            star.setContentDescription(starred ? "Убрать из избранного" : "Добавить в избранное");
            var space = new LinearLayout.LayoutParams(-2, -2);
            space.setMarginStart(dp(8));
            groupRow.addView(star, space);
        }
        add(page, groupRow, 12);
        addFavorites(visible.feed());
        var quickActions = row();
        quickActions.setBaselineAligned(false);
        quickActions.addView(button("Зачётка", false, () ->
                startActivity(CredentialVaultActivity.recordBookIntent(this))),
                new LinearLayout.LayoutParams(0, -1, 1));
        var qrParams = new LinearLayout.LayoutParams(0, -1, 1);
        qrParams.setMarginStart(dp(8));
        quickActions.addView(button("QR-код", true, () ->
                startActivity(AttendanceQrActivity.intent(this))), qrParams);
        var linksParams = new LinearLayout.LayoutParams(0, -1, 1);
        linksParams.setMarginStart(dp(8));
        quickActions.addView(button("Ссылки", false, () -> openFromSchedule("links")), linksParams);
        add(page, quickActions, 10);
        if (otherGroup != null) {
            if (viewingTeacher) {
                if (!store.read().group.isEmpty()) {
                    add(page, button("Вернуться к моей группе", false, () -> viewGroup(null)), 8);
                }
            } else {
                var useGroup = button("Сделать моей группой", false, () -> useAsPersonal(visible));
                add(page, useGroup, 8);
            }
        }
        if (busy) {
            var progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            progress.setIndeterminate(true);
            progress.setContentDescription("Загрузка расписания");
            add(page, progress, 8);
        }

        if (group.isEmpty()) {
            var welcome = box(palette.card);
            welcome.addView(label("Расписание твоей группы", 24, palette.text, true));
            add(welcome, label("Выбери группу, чтобы увидеть пары, аудитории и преподавателей.", 15, palette.muted, false), 10);
            add(welcome, button("Посмотреть демо", false, () -> save(Schedule.example(), "")), 14);
            add(page, welcome, 22);
            return;
        }

        addSubgroupFilter(schedule, subgroup);
        if (next != null) {
            boolean active = !next.starts().isAfter(now);
            boolean winter = palette == ThemePalette.WINTER;
            var featured = box(winter ? WinterDecor.HERO_BG : palette.accent);
            if (winter) {
                var bg = shape(WinterDecor.HERO_BG, 21);
                bg.setStroke(dp(1), WinterDecor.HERO_STROKE);
                featured.setBackground(bg);
            }
            featuredStatus = label(active ? "СЕЙЧАС ИДЁТ" : "БЛИЖАЙШАЯ ПАРА", 13,
                    winter ? palette.accent : palette.onAccent, true);
            DisplayFonts.heading(featuredStatus, palette);
            String badge = winter ? WinterDecor.shortCountdown(shownToday) : "";
            if (!badge.isEmpty()) {
                var statusRow = row();
                statusRow.setGravity(Gravity.CENTER_VERTICAL);
                statusRow.addView(featuredStatus, new LinearLayout.LayoutParams(0, -2, 1));
                var pill = label("❄ " + badge, 12, palette.accent, true);
                pill.setBackground(shape(0x18ffffff, 12));
                pad(pill, 8, 3, 8, 3);
                statusRow.addView(pill);
                featured.addView(statusRow);
            } else {
                featured.addView(featuredStatus);
            }
            add(featured, label(next.title(), 25, winter ? palette.text : palette.onAccent, true), 7);
            String day = next.start().toLocalDate().equals(shownToday) ? "" : next.start().format(Schedule.DATE) + " · ";
            add(featured, label(day + next.time() + (next.room().isBlank() ? "" : "  ·  " + next.room()),
                    15, winter ? palette.muted : palette.onAccent, false), 7);
            if (active) {
                featuredProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                featuredProgress.setProgressTintList(ColorStateList.valueOf(winter ? palette.accent : palette.onAccent));
                featuredProgress.setContentDescription("Прогресс пары");
                add(featured, featuredProgress, 7);
            }
            featured.setOnLongClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                showLessonActions(List.of(next));
                return true;
            });
            add(page, featured, 22);
        }

        LinearLayout dateRow = row();
        dateRow.setGravity(Gravity.CENTER_VERTICAL);
        var previous = button("‹", false, () -> moveDay(-1));
        previous.setContentDescription(week ? "Предыдущие 7 дней" : "Предыдущий день");
        dateRow.addView(previous);
        TextView dateTitle = label(week ? date.format(Schedule.DATE) + " — " + date.plusDays(6).format(Schedule.DATE)
                : capitalize(date.format(FULL_DATE)), 18, palette.text, true);
        DisplayFonts.heading(dateTitle, palette);
        dateTitle.setGravity(Gravity.CENTER);
        dateTitle.setOnClickListener(v -> new android.app.DatePickerDialog(this, (picker, year, month, dayOfMonth) -> {
            date = LocalDate.of(year, month + 1, dayOfMonth);
            followDay = false;
            render(false);
        }, date.getYear(), date.getMonthValue() - 1, date.getDayOfMonth()).show());
        dateRow.addView(dateTitle, new LinearLayout.LayoutParams(0, -2, 1));
        var following = button("›", false, () -> moveDay(1));
        following.setContentDescription(week ? "Следующие 7 дней" : "Следующий день");
        dateRow.addView(following);
        add(page, dateRow, 22);

        LinearLayout shortcuts = row();
        LocalDate nextDay = Schedule.nextScheduleDay(shownToday);
        String nextDayLabel = nextDay.equals(shownToday.plusDays(1)) ? "Завтра" : "Понедельник";
        for (int offset = 0; offset < 3; offset++) {
            LocalDate target = offset == 1 ? nextDay : shownToday;
            boolean showWeek = offset == 2;
            String name = showWeek ? "7 дней" : offset == 0 ? "Сегодня" : nextDayLabel;
            var dayButton = button(name, showWeek ? week : !week && date.equals(target), () -> {
                if (!showWeek) {
                    date = target;
                    followDay = false;
                } else if (!week) {
                    date = schedule.defaultDay(now, subgroup);
                    followDay = false;
                }
                week = showWeek;
                render(false);
            });
            var weight = new LinearLayout.LayoutParams(0, -2, 1);
            if (offset > 0) weight.setMarginStart(dp(8));
            shortcuts.addView(dayButton, weight);
        }
        add(page, shortcuts, 9);
        if (!week && schedule.source.endsWith("типовые недели")) {
            String parity = OfficialTiu.evenWeek(date) ? "Чётная учебная неделя" : "Нечётная учебная неделя";
            add(page, label(parity, 13, palette.muted, false), 9);
        }
        List<Schedule.Lesson> lessons = schedule.day(date, subgroup);
        if (week) {
            for (int offset = 0; offset < 7; offset++) {
                LocalDate target = date.plusDays(offset);
                var dayHeading = label(capitalize(target.format(FULL_DATE)), 18, palette.text, true);
                DisplayFonts.heading(dayHeading, palette);
                add(page, dayHeading, 16);
                addLessons(schedule.day(target, subgroup));
            }
        } else {
            addLessons(lessons);
        }
        if (!schedule.demo && visible.updatedAt() > 0) {
            String updated = Instant.ofEpochMilli(visible.updatedAt()).atZone(ZoneId.systemDefault()).format(UPDATED);
            var footer = label("Обновлено · " + updated, 12, palette.muted, false);
            if (!visible.feed().isEmpty()) {
                footer.setMinHeight(dp(36));
                footer.setGravity(Gravity.CENTER_VERTICAL);
                footer.setContentDescription("Обновлено " + updated + ". Нажми, чтобы обновить расписание");
                footer.setOnClickListener(v -> refresh());
            }
            add(page, footer, 15);
        }
        updateProgress(now);
    }

    private void beginPage(int scrollY) {
        var outer = column();
        outer.setBackgroundColor(palette.background);
        outer.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        page = column();
        if (palette == ThemePalette.WINTER) {
            scroll.setClipChildren(false);
            page.setClipChildren(false);
            page.setClipToPadding(false);
            pad(page, 20, 4, 20, 29);
            var scrollRoot = column();
            scrollRoot.setClipChildren(false);
            scrollRoot.setClipToPadding(false);
            scrollRoot.addView(new WinterDecor.TopGarlandView(this), new LinearLayout.LayoutParams(-1, dp(34)));
            scrollRoot.addView(page, new LinearLayout.LayoutParams(-1, -2));
            scroll.addView(scrollRoot);
            var stage = new FrameLayout(this);
            stage.addView(new WinterDecor.SnowView(this), new FrameLayout.LayoutParams(-1, -1));
            stage.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
            outer.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            pad(page, 20, 22, 20, 29);
            scroll.addView(page);
            outer.addView(scroll);
        }
        setContentView(outer);
        if (scrollY != 0) {
            ScrollView current = scroll;
            current.post(() -> current.scrollTo(0, scrollY));
        }
    }

    private String visibleSubgroup(Schedule schedule) {
        if (viewedSubgroup != null && (viewedSubgroup.isBlank() || schedule.subgroups().contains(viewedSubgroup))) {
            return viewedSubgroup;
        }
        return otherGroup == null ? store.subgroup() : "";
    }

    private void addSubgroupFilter(Schedule schedule, String selected) {
        List<String> subgroups = schedule.subgroups();
        if (subgroups.isEmpty()) return;
        var viewport = new HorizontalScrollView(this);
        viewport.setHorizontalScrollBarEnabled(false);
        var options = row();
        var values = new java.util.ArrayList<String>();
        values.add("");
        values.addAll(subgroups);
        for (String value : values) {
            boolean active = value.equals(selected);
            var chip = button(value.isEmpty() ? "Все" : value, active, () -> {
                if (value.equals(selected)) return;
                viewedSubgroup = value;
                render(true);
            });
            chip.setSelected(active);
            chip.setContentDescription(value.isEmpty() ? "Все подгруппы" : "Подгруппа " + value);
            var space = new LinearLayout.LayoutParams(-2, -2);
            space.setMarginEnd(dp(7));
            options.addView(chip, space);
        }
        viewport.addView(options);
        add(page, viewport, 9);
    }

    private void addLessons(List<Schedule.Lesson> lessons) {
        if (lessons.isEmpty()) {
            var empty = box(palette.card);
            empty.addView(label("Пар нет", 16, palette.muted, false));
            add(page, empty, 10);
        }
        Instant previousEnd = null;
        for (List<Schedule.Lesson> lessonsAtTime : Schedule.slots(lessons)) {
            Schedule.Lesson first = lessonsAtTime.get(0);
            String gap = Schedule.gapLabel(previousEnd, first.starts());
            if (!gap.isEmpty()) add(page, label(gap, 13, palette.muted, false), 10);
            var slot = box(palette.card);
            slot.addView(label(first.time(), 14, palette.accent, true));
            for (Schedule.Lesson lesson : lessonsAtTime) {
                add(slot, label(lesson.title(), 19, palette.text, true), 6);
                if (!lesson.meta().isBlank()) add(slot, label(lesson.meta(), 14, palette.muted, false), 4);
            }
            slot.setOnLongClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                showLessonActions(lessonsAtTime);
                return true;
            });
            add(page, slot, 10);
            if (previousEnd == null || first.ends().isAfter(previousEnd)) previousEnd = first.ends();
        }
    }

    private static String featuredKey(Schedule.Lesson next, Instant now) {
        return next == null ? "" : next.key() + next.starts().isAfter(now);
    }

    private void updateProgress(Instant now) {
        Schedule schedule = currentSchedule();
        Schedule.Lesson lesson = schedule.next(now, visibleSubgroup(schedule));
        boolean active = lesson != null && !lesson.starts().isAfter(now);
        int percent = active ? lesson.progress(now) : 0;
        if (featuredProgress != null && featuredStatus != null && active) {
            featuredProgress.setProgress(percent);
            long minutes = Math.max(1, (lesson.ends().getEpochSecond() - now.getEpochSecond() + 59) / 60);
            featuredStatus.setText(getString(R.string.class_remaining, minutes));
        }
        Schedule.Lesson personalLesson = foreground && store.glyph() && !GlyphProgress.tileRunning()
                ? GlyphOptions.activeLesson(store, now) : null;
        glyph.show(personalLesson != null ? personalLesson.progress(now) : -1, GlyphOptions.load(store.prefs));
    }

    private Schedule.Lesson firstUpcomingDay(Schedule schedule, Instant now) {
        for (Schedule.Lesson lesson : schedule.lessons) {
            if (lesson.start().toLocalDate().isAfter(shownToday) && lesson.starts().isAfter(now)
                    && Schedule.matches(lesson, store.subgroup())) return lesson;
        }
        return null;
    }

    private void moveDay(int delta) {
        followDay = false;
        date = date.plusDays(week ? 7L * delta : delta);
        render(false);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            swipeLockedHorizontal = isInsideHorizontalScroll(getWindow().getDecorView(), event.getRawX(), event.getRawY());
        }
        if (swipeDetector != null && swipeDetector.onTouchEvent(event)) return true;
        return super.dispatchTouchEvent(event);
    }

    private static boolean isInsideHorizontalScroll(View view, float rawX, float rawY) {
        if (view == null || view.getVisibility() != View.VISIBLE) return false;
        int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        if (rawX < loc[0] || rawX > loc[0] + view.getWidth() || rawY < loc[1] || rawY > loc[1] + view.getHeight()) {
            return false;
        }
        if (view instanceof HorizontalScrollView) return true;
        if (view instanceof android.view.ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                if (isInsideHorizontalScroll(group.getChildAt(i), rawX, rawY)) return true;
            }
        }
        return false;
    }

    private Schedule currentSchedule() { return otherGroup == null ? store.read() : otherGroup.schedule(); }

    private ScheduleStore.SavedGroup currentGroup() {
        return otherGroup == null ? new ScheduleStore.SavedGroup(store.feed(), store.read(), store.lastSync()) : otherGroup;
    }

    private void addFavorites(String currentFeed) {
        var favorites = store.favorites();
        if (favorites.isEmpty() && otherGroup == null) return;
        var viewport = new HorizontalScrollView(this);
        viewport.setHorizontalScrollBarEnabled(false);
        var chips = row();
        if (otherGroup != null && favorites.stream().noneMatch(item -> item.feed().equals(store.feed()))) {
            addFavoriteChip(chips, "Моя группа", false, () -> viewGroup(null));
        }
        for (var favorite : favorites) {
            boolean active = favorite.feed().equals(currentFeed);
            addFavoriteChip(chips, favorite.name(), active, () -> {
                if (!active) openGroup(favorite);
            });
        }
        viewport.addView(chips);
        add(page, viewport, 7);
    }

    private void addFavoriteChip(LinearLayout row, String name, boolean selected, Runnable action) {
        var chip = button(name, selected, action);
        chip.setSelected(selected);
        var spacing = new LinearLayout.LayoutParams(-2, -2);
        spacing.setMarginEnd(dp(7));
        row.addView(chip, spacing);
    }

    private void viewGroup(ScheduleStore.SavedGroup group) {
        otherGroup = group;
        viewedSubgroup = null;
        render(false);
    }

    private void openGroup(ScheduleStore.Favorite group) {
        if (busy) return;
        if (group.feed().equals(store.feed())) {
            viewGroup(null);
            return;
        }
        var cached = store.cachedFavorite(group);
        if (cached != null) {
            viewGroup(cached);
            long now = System.currentTimeMillis();
            if (now - cached.updatedAt() < 24 * 3600_000L
                    || now - previewAttempts.getOrDefault(group.feed(), 0L) < 2 * 3600_000L) return;
            previewAttempts.put(group.feed(), now);
            executor.execute(() -> {
                try {
                    var snapshot = loadGroup(group);
                    store.cacheFavorite(snapshot);
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed() && otherGroup == cached) {
                            otherGroup = snapshot;
                            render(true);
                        }
                    });
                } catch (Exception unavailable) {
                    // The saved timetable is available when the network is down.
                }
            });
        } else {
            work(() -> loadGroup(group), snapshot -> {
                if (!isTeacherFeed(group.feed()) && (store.read().group.isEmpty() || store.read().demo)) useAsPersonal(snapshot);
                else viewGroup(snapshot);
            });
        }
    }

    private static ScheduleStore.SavedGroup loadGroup(ScheduleStore.Favorite group) throws Exception {
        Schedule data = Schedule.load(Schedule.https(group.feed()));
        if (data.demo || !data.group.equals(group.name())) {
            throw new IllegalArgumentException("Источник вернул другое расписание");
        }
        return new ScheduleStore.SavedGroup(group.feed(), data, System.currentTimeMillis());
    }

    private void useAsPersonal(ScheduleStore.SavedGroup group) {
        boolean changed = !store.read().group.equals(group.schedule().group);
        if (save(group) && changed && !group.schedule().subgroups().isEmpty()) subgroup();
    }

    private void chooseGroup() {
        String catalog = store.catalog();
        if (catalog.isEmpty()) {
            AppDialogs.show(new AlertDialog.Builder(this).setTitle("Выбор группы")
                    .setMessage("Для списка групп нужен каталог расписания. Можно подключить HTTPS-каталог или открыть файл своей группы.")
                    .setPositiveButton("Подключить каталог", (dialog, which) -> catalogSettings())
                    .setNeutralButton("Открыть файл", (dialog, which) -> importSchedule())
                    .setNegativeButton("Закрыть", null), palette);
            return;
        }
        if (catalog.equals(cachedCatalog) && android.os.SystemClock.elapsedRealtime() - catalogFetchedAt < 15 * 60_000L) {
            groupList(cachedGroups);
        } else {
            work(() -> Schedule.groups(Schedule.https(catalog)), groups -> showCatalog(catalog, groups));
        }
    }

    private void showCatalog(String catalog, List<Schedule.Group> groups) {
        cachedCatalog = catalog;
        cachedGroups = groups;
        catalogFetchedAt = android.os.SystemClock.elapsedRealtime();
        groupList(groups);
    }

    private void groupList(List<Schedule.Group> groups) {
        LinearLayout panel = column();
        pad(panel, 22, 2, 22, 8);
        EditText search = edit("Название группы", "");
        panel.addView(search);
        var adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1);
        var entries = new ListView(this);
        var filtered = new java.util.ArrayList<Schedule.Group>();
        entries.setAdapter(adapter);
        panel.addView(entries, new LinearLayout.LayoutParams(-1,
                Math.min(dp(360), getResources().getDisplayMetrics().heightPixels / 2)));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Группы ТИУ").setView(panel)
                .setNegativeButton("Закрыть", null).create();
        Runnable filter = () -> {
            filtered.clear();
            String query = groupKey(search.getText().toString());
            var names = new java.util.ArrayList<String>();
            for (Schedule.Group group : groups) {
                if (!groupKey(group.name()).contains(query)) continue;
                filtered.add(group);
                String subtitle = group.details().isBlank() ? "" : "\n" + group.details();
                names.add(group.name() + subtitle);
            }
            adapter.setNotifyOnChange(false);
            adapter.clear();
            adapter.addAll(names.isEmpty() ? List.of("Группы не найдены") : names);
            adapter.notifyDataSetChanged();
            entries.setSelection(0);
        };
        entries.setOnItemClickListener((list, view, position, id) -> {
            if (filtered.isEmpty()) return;
            Schedule.Group group = filtered.get(position);
            dialog.dismiss();
            openGroup(new ScheduleStore.Favorite(group.name(), group.url().toString()));
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { filter.run(); }
            @Override public void afterTextChanged(Editable content) {}
        });
        dialog.show();
        AppDialogs.style(dialog, palette);
        filter.run();
    }

    private static String groupKey(String value) {
        return value.toLowerCase(Schedule.RU).replace('ё', 'е').replaceAll("[\\s\\p{Pd}]+", "");
    }

    private static boolean isTeacherFeed(String feed) {
        return feed != null && feed.startsWith(OFFICIAL + "schedule/teacher/");
    }

    private void withTeachers(java.util.function.Consumer<List<Schedule.Group>> ready) {
        if (!cachedTeachers.isEmpty() && android.os.SystemClock.elapsedRealtime() - teachersFetchedAt < 15 * 60_000L) {
            ready.accept(cachedTeachers);
        } else {
            work(() -> Schedule.teachers(Schedule.https(OFFICIAL)), teachers -> {
                cachedTeachers = teachers;
                teachersFetchedAt = android.os.SystemClock.elapsedRealtime();
                ready.accept(teachers);
            });
        }
    }

    private void chooseTeacher() {
        withTeachers(teachers -> teacherList(teachers, ""));
    }

    private void openTeacherByName(String teacherName) {
        withTeachers(teachers -> {
            List<Schedule.Group> matches = OfficialTiu.matchTeachers(teachers, teacherName);
            if (matches.size() == 1) {
                Schedule.Group target = matches.get(0);
                openGroup(new ScheduleStore.Favorite(target.name(), target.url().toString()));
            } else {
                String surname = teacherName.trim().split("\\s+")[0];
                if (matches.isEmpty()) toast("Точного совпадения нет — выбери из списка");
                teacherList(teachers, surname);
            }
        });
    }

    private void openGroupByName(String groupName) {
        String catalog = store.catalog();
        if (catalog.isEmpty()) {
            chooseGroup();
            return;
        }
        java.util.function.Consumer<List<Schedule.Group>> handle = groups -> {
            String key = groupKey(groupName);
            var exact = new java.util.ArrayList<Schedule.Group>();
            for (Schedule.Group g : groups) {
                if (groupKey(g.name()).equals(key)) exact.add(g);
            }
            if (exact.size() == 1) {
                Schedule.Group target = exact.get(0);
                openGroup(new ScheduleStore.Favorite(target.name(), target.url().toString()));
            } else {
                groupList(groups);
            }
        };
        if (catalog.equals(cachedCatalog) && !cachedGroups.isEmpty()
                && android.os.SystemClock.elapsedRealtime() - catalogFetchedAt < 15 * 60_000L) {
            handle.accept(cachedGroups);
        } else {
            work(() -> Schedule.groups(Schedule.https(catalog)), groups -> {
                cachedCatalog = catalog;
                cachedGroups = groups;
                catalogFetchedAt = android.os.SystemClock.elapsedRealtime();
                handle.accept(groups);
            });
        }
    }

    private void showLessonActions(List<Schedule.Lesson> lessonsAtTime) {
        if (lessonsAtTime.isEmpty()) return;
        boolean viewingTeacher = otherGroup != null && isTeacherFeed(otherGroup.feed());
        var names = new java.util.LinkedHashSet<String>();
        var titles = new java.util.LinkedHashSet<String>();
        for (Schedule.Lesson lesson : lessonsAtTime) {
            titles.add(lesson.title());
            names.addAll(OfficialTiu.splitNames(lesson.teacher()));
        }
        String heading = titles.size() == 1 ? titles.iterator().next() : "Занятие";
        var nameList = new java.util.ArrayList<>(names);
        if (!viewingTeacher) {
            if (nameList.isEmpty()) {
                AppDialogs.show(new AlertDialog.Builder(this).setTitle(heading)
                        .setMessage("Для этой пары преподаватель не указан.")
                        .setPositiveButton("Все преподаватели", (d, w) -> chooseTeacher())
                        .setNegativeButton("Закрыть", null), palette);
                return;
            }
            String[] items = new String[nameList.size() + 1];
            for (int i = 0; i < nameList.size(); i++) items[i] = "Расписание · " + nameList.get(i);
            items[nameList.size()] = "Все преподаватели ТИУ";
            AppDialogs.show(new AlertDialog.Builder(this).setTitle(heading).setItems(items, (d, which) -> {
                if (which < nameList.size()) openTeacherByName(nameList.get(which));
                else chooseTeacher();
            }).setNegativeButton("Закрыть", null), palette);
        } else {
            boolean hasPersonal = !store.read().group.isEmpty();
            var items = new java.util.ArrayList<String>();
            for (String g : nameList) items.add("Группа · " + g);
            if (hasPersonal) items.add("Вернуться к моей группе");
            items.add("Все преподаватели ТИУ");
            AppDialogs.show(new AlertDialog.Builder(this).setTitle(heading)
                    .setItems(items.toArray(new String[0]), (d, which) -> {
                        if (which < nameList.size()) openGroupByName(nameList.get(which));
                        else if (hasPersonal && which == nameList.size()) viewGroup(null);
                        else chooseTeacher();
                    }).setNegativeButton("Закрыть", null), palette);
        }
    }

    private void teacherList(List<Schedule.Group> teachers, String initialQuery) {
        List<OfficialTiu.PersonalTeacher> mine = OfficialTiu.personalTeachers(store.read(), store.subgroup(), teachers);
        var myUrls = new java.util.HashSet<String>();
        for (OfficialTiu.PersonalTeacher item : mine) myUrls.add(item.teacher().url().toString());

        LinearLayout panel = column();
        pad(panel, 22, 2, 22, 8);
        EditText search = edit("ФИО или кафедра", initialQuery);
        if (!initialQuery.isEmpty()) search.setSelection(initialQuery.length());
        panel.addView(search);
        TextView hint = label("", 13, palette.muted, false);
        pad(hint, 4, 8, 4, 4);
        panel.addView(hint);
        var adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1);
        var entries = new ListView(this);
        var filtered = new java.util.ArrayList<Schedule.Group>();
        entries.setAdapter(adapter);
        panel.addView(entries, new LinearLayout.LayoutParams(-1,
                Math.min(dp(360), getResources().getDisplayMetrics().heightPixels / 2)));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Преподаватели ТИУ").setView(panel)
                .setNegativeButton("Закрыть", null).create();
        Runnable filter = () -> {
            filtered.clear();
            String query = groupKey(search.getText().toString());
            var names = new java.util.ArrayList<String>();
            if (query.isEmpty()) {
                if (!mine.isEmpty()) {
                    hint.setText("Твои преподаватели · остальных ищи через поиск");
                    hint.setVisibility(View.VISIBLE);
                    for (OfficialTiu.PersonalTeacher item : mine) {
                        Schedule.Group teacher = item.teacher();
                        filtered.add(teacher);
                        String subtitle = !item.subjects().isBlank() ? item.subjects() : teacher.details();
                        names.add(subtitle.isBlank() ? teacher.name() : teacher.name() + "\n" + subtitle);
                    }
                } else {
                    hint.setText("Введи фамилию или кафедру для поиска");
                    hint.setVisibility(View.VISIBLE);
                    for (Schedule.Group teacher : teachers) {
                        filtered.add(teacher);
                        String subtitle = teacher.details().isBlank() ? "" : "\n" + teacher.details();
                        names.add(teacher.name() + subtitle);
                        if (names.size() >= 60) break;
                    }
                }
            } else {
                hint.setVisibility(View.GONE);
                for (OfficialTiu.PersonalTeacher item : mine) {
                    Schedule.Group teacher = item.teacher();
                    if (!groupKey(teacher.name()).contains(query)
                            && !groupKey(teacher.details()).contains(query)
                            && !groupKey(item.subjects()).contains(query)) continue;
                    filtered.add(teacher);
                    String subtitle = !item.subjects().isBlank() ? item.subjects() : teacher.details();
                    names.add(subtitle.isBlank() ? teacher.name() : teacher.name() + "\n" + subtitle);
                }
                for (Schedule.Group teacher : teachers) {
                    if (names.size() >= 120) break;
                    if (myUrls.contains(teacher.url().toString())) continue;
                    if (!groupKey(teacher.name()).contains(query)
                            && !groupKey(teacher.details()).contains(query)) continue;
                    filtered.add(teacher);
                    String subtitle = teacher.details().isBlank() ? "" : "\n" + teacher.details();
                    names.add(teacher.name() + subtitle);
                }
            }
            adapter.setNotifyOnChange(false);
            adapter.clear();
            adapter.addAll(names.isEmpty() ? List.of("Преподаватели не найдены") : names);
            adapter.notifyDataSetChanged();
            entries.setSelection(0);
        };
        entries.setOnItemClickListener((list, view, position, id) -> {
            if (filtered.isEmpty()) return;
            Schedule.Group teacher = filtered.get(position);
            dialog.dismiss();
            if (!settingsPage.isEmpty()) {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(settingsBack);
                settingsPage = "";
            }
            openGroup(new ScheduleStore.Favorite(teacher.name(), teacher.url().toString()));
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { filter.run(); }
            @Override public void afterTextChanged(Editable content) {}
        });
        dialog.show();
        AppDialogs.style(dialog, palette);
        filter.run();
    }

    private void catalogSettings() {
        EditText input = edit("HTTPS-адрес каталога групп", store.catalog());
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        var dialog = new AlertDialog.Builder(this).setTitle("Каталог расписания").setView(wrap(input))
                .setPositiveButton("Подключить", null).setNegativeButton("Отмена", null).create();
        dialog.setOnShowListener(v -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String value = input.getText().toString().trim();
            try {
                Schedule.https(value);
            } catch (Exception invalid) {
                input.setError("Введите HTTPS-адрес каталога");
                return;
            }
            dialog.dismiss();
            work(() -> Schedule.groups(Schedule.https(value)), groups -> {
                store.prefs.edit().putString("catalog", value).apply();
                showCatalog(value, groups);
            });
        }));
        dialog.show();
        AppDialogs.style(dialog, palette);
    }

    static boolean isNextOccurrence(LocalDateTime wake, LocalDateTime now) {
        LocalDateTime occurrence = now.toLocalDate().atTime(wake.toLocalTime());
        if (!occurrence.isAfter(now)) occurrence = occurrence.plusDays(1);
        return wake.equals(occurrence);
    }

    private void refresh() {
        if (otherGroup != null) {
            var visible = otherGroup;
            var group = new ScheduleStore.Favorite(visible.schedule().group, visible.feed());
            work(() -> loadGroup(group), snapshot -> {
                store.cacheFavorite(snapshot);
                if (otherGroup == visible) otherGroup = snapshot;
                render(true);
                toast("Расписание обновлено");
            });
            return;
        }
        String url = store.feed();
        if (url.isEmpty()) return;
        work(() -> RefreshJob.refresh(this, url, true, () -> !Thread.currentThread().isInterrupted()), updated -> {
            RefreshJob.configure(this);
            render(true);
            if (updated) toast("Расписание обновлено");
        });
    }

    private void save(Schedule schedule, String feed) {
        save(new ScheduleStore.SavedGroup(feed, schedule, System.currentTimeMillis()));
    }

    private boolean save(ScheduleStore.SavedGroup group) {
        try {
            store.select(group);
            ScheduleEvents.run(this, false);
            RefreshJob.configure(this);
            date = Schedule.today();
            followDay = true;
            week = false;
            viewGroup(null);
            return true;
        } catch (Exception failure) {
            report(failure);
            return false;
        }
    }

    private void settings() {
        openFromSchedule("settings");
    }

    private void openFromSchedule(String section) {
        agendaScroll = scroll.getScrollY();
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, settingsBack);
        openSettingsPage(section);
    }

    private void openSettingsPage(String value) {
        settingsPage = value;
        renderSettings(false);
    }

    private void backFromSettings() {
        if (!"settings".equals(settingsPage) && !"links".equals(settingsPage)) {
            boolean stopPreview = "glyph".equals(settingsPage) && glyphTesting;
            openSettingsPage("settings");
            if (stopPreview) glyph.stop();
            return;
        }
        getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(settingsBack);
        settingsPage = "";
        renderSchedule(agendaScroll);
    }

    // Android 13 can still dispatch a hardware back key through this method.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        if (settingsPage.isEmpty()) super.onBackPressed();
        else backFromSettings();
    }

    private void renderSettings(boolean keepScroll) {
        beginPage(keepScroll && scroll != null ? scroll.getScrollY() : 0);
        featuredStatus = null;
        featuredProgress = null;
        String heading = switch (settingsPage) {
            case "widgets" -> "Виджеты";
            case "alerts" -> "Уведомления и будильники";
            case "data" -> "Данные расписания";
            case "themes" -> "Оформление";
            case "glyph" -> "Glyph Interface";
            case "links" -> "Важные ссылки";
            case "electives" -> "Элективы";
            default -> "Настройки";
        };
        var top = row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        var back = button("‹", false, this::backFromSettings);
        back.setContentDescription("Назад");
        top.addView(back);
        var title = label(heading, 26, palette.text, true);
        title.setAccessibilityHeading(true);
        var space = new LinearLayout.LayoutParams(0, -2, 1);
        space.setMarginStart(dp(13));
        top.addView(title, space);
        page.addView(top);

        Schedule schedule = store.read();
        switch (settingsPage) {
            case "links" -> importantLinks();
            case "widgets" -> {
                var controls = settingsCard();
                setting(controls, "Добавить виджет", "Выбор стартового формата", this::pinWidget);
                setting(controls, "Настроить установленные", "У каждого виджета свои параметры", this::configureWidgets);
            }
            case "alerts" -> {
                var controls = settingsCard();
                setting(controls, "Будильники по учебным неделям", "Время подъёма для каждого дня",
                        () -> WeekAlarmSettings.show(this));
                setting(controls, "Напоминания о парах", store.notifications() ? "За " + store.lead() + " мин" : "Выключены",
                        this::reminderSettings);
                Instant now = Instant.now();
                var first = firstClassForAlarm(schedule, now);
                if (first != null && !schedule.demo) {
                    setting(controls, "Разовый будильник к первой паре", first.start().format(Schedule.DATE) + " · " + first.time(),
                            () -> clock(first));
                    setting(controls, "Когда будить", "За " + store.wakeLead() + " мин до пары",
                            () -> minutes("Когда будить", "wakeLead", store.wakeLead(), 360));
                }
            }
            case "themes" -> themeGallery();
            case "glyph" -> glyphControls();
            case "electives" -> electivesPage();
            case "data" -> {
                var controls = settingsCard();
                if (busy) add(page, label("Обновляю расписание…", 14, palette.muted, false), 10);
                var visible = currentGroup();
                if (!visible.feed().isEmpty()) {
                    setting(controls, "Обновить сейчас", visible.schedule().group, this::refresh);
                    if (visible.feed().startsWith(OFFICIAL + "schedule/group/")) {
                        setting(controls, "Эта группа на сайте ТИУ", visible.schedule().group, () -> openLink(visible.feed()));
                    } else if (isTeacherFeed(visible.feed())) {
                        setting(controls, "Этот преподаватель на сайте ТИУ", visible.schedule().group, () -> openLink(visible.feed()));
                    }
                }
                setting(controls, "Каталог групп", "", this::catalogSettings);
                setting(controls, "Открыть файл расписания", "Импорт JSON", this::importSchedule);
                if (!schedule.group.isEmpty() && !schedule.demo) {
                    setting(controls, "Экспорт расписания в JSON", "", this::exportSchedule);
                }
                setting(controls, "Сайт расписания ТИУ", "", () -> openLink(OFFICIAL));
            }
            default -> {
                var personalize = settingsCard();
                setting(personalize, "Виджеты", "Содержимое, оформление и размер текста", () -> openSettingsPage("widgets"));
                int theme = java.util.Arrays.asList(ThemePalette.KEYS).indexOf(store.theme());
                setting(personalize, "Тема оформления", ThemePalette.LABELS[Math.max(theme, 0)], () -> openSettingsPage("themes"));
                if (!schedule.subgroups().isEmpty()) {
                    String subgroup = store.subgroup().isBlank() ? "Вся группа" : "Подгруппа " + store.subgroup();
                    setting(personalize, "Моя подгруппа", subgroup, this::subgroup);
                }
                if (GlyphProgress.supported()) {
                    setting(personalize, "Glyph Interface", "Плитка и режимы подсветки", () -> openSettingsPage("glyph"));
                }
                var tools = settingsCard();
                int electiveCount = store.electives().size();
                setting(tools, "Элективы", electiveCount == 0 ? "Добавить свои пары в расписание" : "Добавлено: " + electiveCount,
                        () -> openSettingsPage("electives"));
                setting(tools, "Расписание преподавателей", "Твои преподаватели и поиск по ТИУ", this::chooseTeacher);
                setting(tools, "Логин и пароль ТИУ", "Хранилище для зачётки и QR",
                        () -> startActivity(new Intent(this, CredentialVaultActivity.class)));
                setting(tools, "Добавить плитку QR в шторку", "Быстрые настройки Android",
                        () -> QrTile.requestAdd(this));
                setting(tools, "Уведомления и будильники", "", () -> openSettingsPage("alerts"));
                setting(tools, "Данные расписания", "", () -> openSettingsPage("data"));
                setting(tools, "О приложении", "", this::about);
            }
        }
    }

    private Schedule.Lesson firstClassForAlarm(Schedule schedule, Instant now) {
        var lessons = schedule.day(date, store.subgroup());
        return lessons.isEmpty() || !lessons.get(0).starts().isAfter(now)
                ? firstUpcomingDay(schedule, now) : lessons.get(0);
    }

    private LinearLayout settingsCard() {
        var panel = column();
        panel.setBackground(shape(palette.card, 21));
        pad(panel, 8, 4, 8, 4);
        add(page, panel, 15);
        return panel;
    }

    private void setting(LinearLayout panel, String name, String detail, Runnable action) {
        var line = row();
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setMinimumHeight(dp(56));
        pad(line, 12, 9, 10, 9);
        line.setBackground(new RippleDrawable(ColorStateList.valueOf(0x247f7f7f), null, shape(0xffffffff, 12)));
        var wording = column();
        wording.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        wording.addView(label(name, 16, palette.text, true));
        if (!detail.isBlank()) add(wording, label(detail, 13, palette.muted, false), 3);
        line.addView(wording, new LinearLayout.LayoutParams(0, -2, 1));
        var arrow = label("›", 22, palette.muted, false);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        line.addView(arrow);
        line.setContentDescription(detail.isBlank() ? name : name + ". " + detail);
        line.setFocusable(true);
        line.setOnClickListener(v -> action.run());
        panel.addView(line, new LinearLayout.LayoutParams(-1, -2));
    }

    private void subgroup() {
        List<String> available = store.read().subgroups();
        if (available.isEmpty()) {
            toast("В расписании группы нет раздельных занятий");
            return;
        }
        var choices = new java.util.ArrayList<String>();
        choices.add("Вся группа");
        for (String group : available) choices.add("Подгруппа " + group);
        int current = available.indexOf(store.subgroup()) + 1;
        AppDialogs.show(new AlertDialog.Builder(this).setTitle("Подгруппа")
                .setSingleChoiceItems(choices.toArray(new String[0]), current, (dialog, which) -> {
                    store.prefs.edit().putString("subgroup", which == 0 ? "" : available.get(which - 1)).apply();
                    viewedSubgroup = null;
                    ScheduleEvents.run(this, false);
                    render(true);
                    dialog.dismiss();
                }).setNegativeButton("Закрыть", null), palette);
    }

    private void reminderSettings() {
        String timing = ScheduleEvents.exact(this) ? "Точные напоминания разрешены" : "Android может задерживать напоминания";
        String state = store.notifications()
                ? (ScheduleEvents.notificationsAvailable(this) ? "Напоминания включены." : "Уведомления выключены в Android.")
                : "Напоминания выключены.";
        String[] items = {store.notifications() && ScheduleEvents.notificationsAvailable(this) ? "Выключить" : "Включить",
                "За " + store.lead() + " мин до начала", timing};
        AppDialogs.show(new AlertDialog.Builder(this).setTitle(state).setItems(items, (dialog, which) -> {
            if (which == 0) {
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATIONS);
                } else if (!ScheduleEvents.notificationsAvailable(this)) {
                    startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
                } else {
                    store.prefs.edit().putBoolean("notifications", !store.notifications()).apply();
                    ScheduleEvents.run(this, false);
                }
            } else if (which == 1) {
                minutes("Когда напоминать", "lead", store.lead(), 180);
            } else if (!ScheduleEvents.exact(this)) {
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:" + getPackageName())));
                } catch (ActivityNotFoundException unavailable) { toast("Настройка недоступна"); }
            }
        }).setNegativeButton("Закрыть", null), palette);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] result) {
        super.onRequestPermissionsResult(requestCode, permissions, result);
        if (requestCode == NOTIFICATIONS && result.length > 0) {
            if (result[0] == PackageManager.PERMISSION_GRANTED) {
                store.prefs.edit().putBoolean("notifications", true).apply();
                ScheduleEvents.run(this, false);
            } else {
                toast("Уведомления можно разрешить в настройках Android");
            }
        }
    }

    private void minutes(String title, String key, int value, int max) {
        EditText input = edit("Минут до пары", Integer.toString(value));
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        var dialog = new AlertDialog.Builder(this).setTitle(title).setView(wrap(input))
                .setPositiveButton("Сохранить", null).setNegativeButton("Отмена", null).create();
        dialog.setOnShowListener(v -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            try {
                int lead = Integer.parseInt(input.getText().toString());
                if (lead < 1 || lead > max) throw new NumberFormatException();
                store.prefs.edit().putInt(key, lead).apply();
                ScheduleEvents.run(this, false);
                dialog.dismiss();
            } catch (NumberFormatException invalid) { input.setError("От 1 до " + max + " мин"); }
        }));
        dialog.show();
        AppDialogs.style(dialog, palette);
    }

    private void clock(Schedule.Lesson first) {
        if (!store.feed().isEmpty() && System.currentTimeMillis() - store.lastSync() > 48 * 3600_000L) {
            toast("Обновите расписание перед установкой будильника");
            return;
        }
        ZoneId deviceZone = ZoneId.systemDefault();
        LocalDateTime wake = first.starts().minus(store.wakeLead(), ChronoUnit.MINUTES)
                .atZone(deviceZone).toLocalDateTime().truncatedTo(ChronoUnit.MINUTES);
        String message = capitalize(wake.format(FULL_DATE)) + " в " + wake.format(Schedule.TIME)
                + " по времени телефона. Первая пара — " + first.title() + ".";
        var dialog = new AlertDialog.Builder(this).setTitle("Будильник к первой паре").setNegativeButton("Закрыть", null);
        if (!isNextOccurrence(wake, LocalDateTime.now(deviceZone))) {
            dialog.setMessage(message + "\n\nДля этой даты установи будильник вручную в приложении «Часы».")
                    .setPositiveButton("Открыть часы", (d, which) -> startClock(new Intent(AlarmClock.ACTION_SHOW_ALARMS)));
        } else {
            dialog.setMessage(message).setPositiveButton("Установить в часах", (d, which) -> {
                if (!isNextOccurrence(wake, LocalDateTime.now(deviceZone)) || !deviceZone.equals(ZoneId.systemDefault())) {
                    toast("Время изменилось. Откройте расчёт будильника ещё раз.");
                    return;
                }
                Intent alarm = new Intent(AlarmClock.ACTION_SET_ALARM)
                        .putExtra(AlarmClock.EXTRA_HOUR, wake.getHour())
                        .putExtra(AlarmClock.EXTRA_MINUTES, wake.getMinute())
                        .putExtra(AlarmClock.EXTRA_MESSAGE, "Пары ТИУ")
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, false);
                startClock(alarm);
            });
        }
        AppDialogs.show(dialog, palette);
    }

    private void startClock(Intent intent) {
        try { startActivity(intent); }
        catch (ActivityNotFoundException unavailable) { toast("Приложение «Часы» не найдено"); }
    }

    private void about() {
        AppDialogs.show(new AlertDialog.Builder(this).setTitle("О приложении")
                .setMessage("Пары ТИУ " + BuildConfig.VERSION_NAME + "\n"
                        + "Исходный код доступен по лицензии GNU GPL v3.\n\n"
                        + "Предложения и замечания можно отправить @gnomecore.")
                .setPositiveButton("Предложить идею", (dialog, choice) -> openLink("https://t.me/gnomecore"))
                .setNeutralButton("Исходный код", (dialog, choice) ->
                        openLink("https://github.com/0x91m0n/tyuiu-rasp-android"))
                .setNegativeButton("Закрыть", null), palette);
    }

    private void pinWidget() {
        AppWidgetManager manager = AppWidgetManager.getInstance(this);
        if (!manager.isRequestPinAppWidgetSupported()) {
            toast("Добавьте виджет через меню домашнего экрана");
            return;
        }
        var types = Widgets.Kind.providers();
        String[] titles = types.stream().map(item -> getString(item.title)).toArray(String[]::new);
        AppDialogs.show(new AlertDialog.Builder(this).setTitle("Виджеты ТИУ").setItems(titles,
                (dialog, choice) -> manager.requestPinAppWidget(new ComponentName(this, types.get(choice).provider), null, null))
                .setNegativeButton("Закрыть", null), palette);
    }

    private void configureWidgets() {
        var installed = Widgets.installed(this);
        if (installed.isEmpty()) {
            toast("Добавь виджет на главный экран");
            return;
        }
        String[] names = installed.stream().map(entry -> {
            var options = WidgetOptions.load(this, entry.id(), entry.kind());
            return options.title().isBlank() ? getString(options.kind().title) : options.title();
        }).toArray(String[]::new);
        AppDialogs.show(new AlertDialog.Builder(this).setTitle("Установленные виджеты").setItems(names, (dialog, which) ->
                startActivity(WidgetConfigurationActivity.intent(this, installed.get(which).id())))
                .setNegativeButton("Закрыть", null), palette);
    }

    private void themeGallery() {
        var config = getResources().getConfiguration();
        int columns = config.screenWidthDp >= 340 && config.fontScale <= 1.3f ? 2 : 1;
        for (int index = 0; index < ThemePalette.KEYS.length;) {
            var tiles = row();
            for (int column = 0; column < columns; column++) {
                var space = new LinearLayout.LayoutParams(0, -1, 1);
                if (column != 0) space.setMarginStart(dp(9));
                if (index == ThemePalette.KEYS.length) tiles.addView(new View(this), space);
                else {
                    tiles.addView(themeTile(ThemePalette.KEYS[index], ThemePalette.LABELS[index]), space);
                    index++;
                }
            }
            add(page, tiles, 10);
        }
    }

    private View themeTile(String key, String name) {
        ThemePalette preview = ThemePalette.resolve(this, key);
        boolean selected = key.equals(store.theme());
        var tile = column();
        pad(tile, 13, 12, 13, 12);
        var background = shape(preview.card, 17);
        background.setStroke(dp(selected ? 2 : 1), selected ? preview.accent : preview.control);
        tile.setBackground(new RippleDrawable(ColorStateList.valueOf(0x3d7f7f7f), background, null));
        var sample = label("08:00", 26, preview.accent, true);
        DisplayFonts.time(sample, preview);
        DisplayFonts.heading(sample, preview);
        var title = label(name, 15, preview.text, true);
        tile.addView(sample);
        add(tile, title, 5);
        tile.setContentDescription(name + (selected ? " · выбрана" : ""));
        tile.setSelected(selected);
        tile.setFocusable(true);
        tile.setOnClickListener(view -> {
            if (selected) return;
            store.prefs.edit().putString("theme", key).apply();
            ScheduleEvents.run(this, false);
            recreate();
        });
        return tile;
    }

    private void glyphControls() {
        var controls = settingsCard();
        var options = GlyphOptions.load(store.prefs);
        setting(controls, "Добавить плитку Glyph", "Быстрые настройки Android", () -> GlyphProgress.requestTile(this));
        var effects = GlyphOptions.Effect.values();
        setting(controls, "Режим подсветки", options.effect().label, () -> glyphChoice(
                "Режим подсветки", java.util.Arrays.stream(effects).map(effect -> effect.label).toArray(String[]::new),
                options.effect().ordinal(), index -> store.prefs.edit().putString("glyph.effect", effects[index].name()).apply()));
        String[] brightness = {"10%", "25%", "50%", "75%", "100%"};
        int[] levels = {10, 25, 50, 75, 100};
        setting(controls, "Яркость", options.brightness() + "%", () -> {
            int selected = java.util.Arrays.binarySearch(levels, options.brightness());
            glyphChoice("Яркость", brightness, Math.max(-1, selected),
                    index -> store.prefs.edit().putInt("glyph.brightness", levels[index]).apply());
        });
        if (options.effect() != GlyphOptions.Effect.PULSE && options.effect() != GlyphOptions.Effect.STEADY) {
            setting(controls, "Направление индикатора", options.reverse() ? "Обратное" : "Обычное",
                    () -> glyphChoice("Направление индикатора", new String[]{"Обычное", "Обратное"},
                            options.reverse() ? 1 : 0,
                            index -> store.prefs.edit().putBoolean("glyph.reverse", index == 1).apply()));
        }
        var timers = GlyphOptions.Cutoff.values();
        setting(controls, "Таймер плитки", options.cutoff().label, () -> glyphChoice(
                "Таймер плитки", java.util.Arrays.stream(timers).map(timer -> timer.label).toArray(String[]::new),
                options.cutoff().ordinal(), index -> store.prefs.edit().putString("glyph.cutoff", timers[index].name()).apply()));
        add(page, label("Плитка запускает подсветку текущей пары и показывает кнопку остановки в уведомлении. "
                + "Подсветка выключается по таймеру или после пары.", 14, palette.muted, false), 12);
        var extra = settingsCard();
        boolean enabled = store.glyph();
        setting(extra, "Включать в приложении", enabled ? "Автоматически во время пары" : "Выключено", () -> {
            store.prefs.edit().putBoolean("glyph", !enabled).apply();
            renderSettings(true);
            updateProgress(Instant.now());
        });
        setting(extra, "Проверить подсветку", glyphTesting ? "Идёт проверка…" : "На три секунды", () -> {
            if (glyphTesting || GlyphProgress.tileRunning()) {
                if (GlyphProgress.tileRunning()) toast("Сначала останови Glyph в шторке");
                return;
            }
            glyphTesting = true;
            glyphStatus = "";
            renderSettings(true);
            glyph.preview(result -> {
                glyphTesting = false;
                glyphStatus = switch (result) {
                    case LIT -> "Проверка завершена. Подсветка получила команду.";
                    case NO_SERVICE -> "Служба Glyph не ответила. Проверь, включён ли Glyph Interface в настройках телефона.";
                    case REJECTED -> "Nothing OS отклонила доступ к Glyph. Проверь настройки интерфейса и версию Nothing OS.";
                    case ERROR -> "Не удалось запустить подсветку. Попробуй проверить ещё раз.";
                    case CANCELLED -> "";
                };
                if (foreground && "glyph".equals(settingsPage)) renderSettings(true);
            });
        });
        setting(extra, "Запустить в окне", "Если Nothing OS отклоняет фоновый сеанс", () -> GlyphProgress.openWindow(this));
        setting(extra, "Экран при запуске в окне", options.keepScreenOn() ? "Не гасить" : "По настройке Android", () -> {
            store.prefs.edit().putBoolean("glyph.keepScreen", !options.keepScreenOn()).apply();
            renderSettings(true);
        });
        if (!glyphStatus.isEmpty()) {
            var status = label(glyphStatus, 14, palette.text, false);
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            add(page, status, 10);
        }
    }

    private void glyphChoice(String title, String[] labels, int selected, java.util.function.IntConsumer update) {
        AppDialogs.show(new AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(labels, selected, (dialog, index) -> {
            update.accept(index);
            dialog.dismiss();
            renderSettings(true);
            updateProgress(Instant.now());
        }).setNegativeButton("Закрыть", null), palette);
    }

    private void electivesPage() {
        var items = store.electives();
        add(page, button("Добавить электив", true, () -> editElective(null)), 14);
        if (items.isEmpty()) {
            var empty = box(palette.card);
            empty.addView(label("Элективов пока нет", 16, palette.text, true));
            add(empty, label("Добавленные элективы автоматически появятся в расписании, виджетах и напоминаниях.", 14, palette.muted, false), 6);
            add(page, empty, 12);
            return;
        }
        var list = settingsCard();
        for (Electives.Item item : items) {
            var meta = new java.util.StringJoiner(" · ");
            meta.add(item.dayLabel());
            meta.add(item.timeLabel());
            if (item.parity() != Electives.PARITY_ALL) meta.add(item.parityLabel());
            if (!item.room().isBlank()) meta.add(item.room());
            setting(list, item.title(), meta.toString(), () -> editElective(item));
        }
    }

    private void editElective(Electives.Item existing) {
        var form = column();
        pad(form, 20, 8, 20, 4);
        EditText titleField = edit("Название электива", existing == null ? "" : existing.title());
        form.addView(titleField);

        int[] dayIdx = {existing == null ? 0 : existing.dayOfWeek() - 1};
        int[] slotIdx = {existing == null ? 0 : Electives.matchingSlotIndex(existing.startMinute(), existing.endMinute())};
        int[] parityIdx = {existing == null ? Electives.PARITY_ALL : existing.parity()};
        var slots = Electives.slotLabels();

        var dayBtn = pickerRow("День", Electives.DAYS[dayIdx[0]], () ->
                AppDialogs.pick(this, palette, "День недели", java.util.Arrays.asList(Electives.DAYS), dayIdx[0], idx -> {
                    dayIdx[0] = idx;
                    ((TextView) ((LinearLayout) form.getChildAt(1)).getChildAt(1)).setText(Electives.DAYS[idx]);
                }));
        add(form, dayBtn, 8);

        var slotBtn = pickerRow("Время", slots.get(slotIdx[0]), () ->
                AppDialogs.pick(this, palette, "Пара", slots, slotIdx[0], idx -> {
                    slotIdx[0] = idx;
                    ((TextView) ((LinearLayout) form.getChildAt(2)).getChildAt(1)).setText(slots.get(idx));
                }));
        add(form, slotBtn, 8);

        var parityBtn = pickerRow("Неделя", Electives.PARITIES[parityIdx[0]], () ->
                AppDialogs.pick(this, palette, "Повтор", java.util.Arrays.asList(Electives.PARITIES), parityIdx[0], idx -> {
                    parityIdx[0] = idx;
                    ((TextView) ((LinearLayout) form.getChildAt(3)).getChildAt(1)).setText(Electives.PARITIES[idx]);
                }));
        add(form, parityBtn, 8);

        EditText roomField = edit("Аудитория (необязательно)", existing == null ? "" : existing.room());
        add(form, roomField, 8);
        EditText teacherField = edit("Преподаватель (необязательно)", existing == null ? "" : existing.teacher());
        add(form, teacherField, 8);

        var builder = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Новый электив" : "Редактировать электив")
                .setView(form)
                .setPositiveButton("Сохранить", null)
                .setNegativeButton("Отмена", null);
        if (existing != null) {
            builder.setNeutralButton("Удалить", (d, w) -> {
                Electives.remove(store.prefs, existing.id());
                ScheduleEvents.run(this, false);
                renderSettings(true);
            });
        }
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(v -> {
            AppDialogs.style(dialog, palette);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(btn -> {
                String name = titleField.getText().toString().trim();
                if (name.isEmpty()) {
                    titleField.setError("Введи название");
                    return;
                }
                int[] times = Electives.TIU_SLOTS[slotIdx[0]];
                String id = existing == null ? java.util.UUID.randomUUID().toString() : existing.id();
                Electives.upsert(store.prefs, new Electives.Item(
                        id, name, dayIdx[0] + 1, times[0], times[1], parityIdx[0],
                        roomField.getText().toString().trim(), teacherField.getText().toString().trim()));
                ScheduleEvents.run(this, false);
                dialog.dismiss();
                renderSettings(true);
            });
        });
        dialog.show();
    }

    private LinearLayout pickerRow(String caption, String value, Runnable onClick) {
        var line = row();
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setMinimumHeight(dp(46));
        pad(line, 12, 8, 12, 8);
        var bg = shape(palette.background, 12);
        line.setBackground(new RippleDrawable(ColorStateList.valueOf(0x287f7f7f), bg, null));
        line.addView(label(caption, 13, palette.muted, false));
        var val = label(value, 14, palette.text, true);
        val.setGravity(Gravity.END);
        var p = new LinearLayout.LayoutParams(0, -2, 1);
        p.setMarginStart(dp(8));
        line.addView(val, p);
        line.setOnClickListener(v -> onClick.run());
        return line;
    }

    private void importSchedule() {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*"), IMPORT);
    }

    private void exportSchedule() {
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json").putExtra(Intent.EXTRA_TITLE, "schedule-tiu.json"), EXPORT);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (request == IMPORT) {
            work(() -> {
                try (var input = getContentResolver().openInputStream(uri)) {
                    return Schedule.parse(Schedule.read(input));
                }
            }, schedule -> save(schedule, ""));
        } else if (request == EXPORT) {
            byte[] snapshot = store.read().json().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            work(() -> {
                try (var output = getContentResolver().openOutputStream(uri)) {
                    if (output == null) throw new java.io.IOException("Не удалось открыть файл");
                    output.write(snapshot);
                }
                return true;
            }, saved -> toast("Файл сохранён"));
        }
    }

    private void openLink(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
        catch (ActivityNotFoundException unavailable) { toast("Браузер не найден"); }
    }

    private void importantLinks() {
        String feed = currentGroup().feed();
        String timetable = (feed.startsWith(OFFICIAL + "schedule/group/") || isTeacherFeed(feed)) ? feed : OFFICIAL;
        var links = settingsCard();
        setting(links, "Мой ТИУ", "Личный кабинет",
                () -> TiuServices.openBrowser(this, TiuServices.MY_TIU));
        setting(links, "Эдукон", "Учебные материалы и задания",
                () -> TiuServices.openBrowser(this, TiuServices.EDUCON));
        setting(links, "Журнал посещаемости", "Отметка на парах",
                () -> TiuServices.openBrowser(this, TiuServices.JOURNAL));
        setting(links, "Расписание ТИУ", "", () -> openLink(timetable));
    }

    private <T> void work(java.util.concurrent.Callable<T> task, java.util.function.Consumer<T> result) {
        if (busy) return;
        busy = true;
        render(true);
        executor.execute(() -> {
            try {
                T value = task.call();
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    busy = false;
                    render(true);
                    result.accept(value);
                });
            } catch (Exception failure) {
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    busy = false;
                    render(true);
                    report(failure);
                });
            }
        });
    }

    private void report(Exception error) {
        String details = (error instanceof java.io.IOException || error instanceof IllegalArgumentException)
                ? error.getMessage() : "Проверь формат файла и доступ к расписанию";
        if (details == null || details.contains("://")) details = "Проверь источник и соединение";
        AppDialogs.show(new AlertDialog.Builder(this).setTitle("Не удалось загрузить расписание")
                .setMessage(details).setPositiveButton("Закрыть", null), palette);
    }

    private EditText edit(String hint, String value) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(hint);
        input.setHintTextColor(palette.muted);
        input.setTextColor(palette.text);
        input.setText(value);
        input.setBackground(shape(palette.background, 12));
        pad(input, 12, 10, 12, 10);
        input.setMinimumHeight(dp(46));
        return input;
    }

    private LinearLayout wrap(View input) {
        var content = column();
        pad(content, 22, 8, 22, 4);
        content.addView(input);
        return content;
    }

    private LinearLayout box(int color) {
        var result = column();
        result.setBackground(shape(color, 21));
        pad(result, 17, 15, 17, 15);
        return result;
    }

    private LinearLayout column() {
        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() { return new LinearLayout(this); }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void pad(View view, int left, int top, int right, int bottom) {
        view.setPadding(dp(left), dp(top), dp(right), dp(bottom));
    }

    private void add(LinearLayout parent, View child, int margin) {
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        parent.addView(child, params);
    }

    private GradientDrawable shape(int color, int radius) {
        var style = new GradientDrawable();
        style.setColor(color);
        style.setCornerRadius(dp(radius));
        return style;
    }

    private TextView label(String value, int size, int color, boolean bold) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (bold) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        if (size >= 26) DisplayFonts.heading(label, palette);
        if ((palette == ThemePalette.MONO || palette == ThemePalette.TERMINAL || palette == ThemePalette.BLUEPRINT)
                && value.matches("[0-9]{2}:[0-9]{2}(–[0-9]{2}:[0-9]{2})?")) {
            DisplayFonts.time(label, palette);
        }
        return label;
    }

    private TextView button(String title, boolean active, Runnable action) {
        var button = label(title, 14, active ? palette.onAccent : palette.text, true);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(48));
        pad(button, 13, 8, 13, 8);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff),
                shape(active ? palette.accent : palette.control, 16), null));
        button.setOnClickListener(v -> action.run());
        button.setFocusable(true);
        button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return button;
    }

    private static String capitalize(String value) {
        return value.substring(0, 1).toUpperCase(Schedule.RU) + value.substring(1);
    }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
}
