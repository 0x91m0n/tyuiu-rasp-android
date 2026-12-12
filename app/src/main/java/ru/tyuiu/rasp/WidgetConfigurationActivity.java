package ru.tyuiu.rasp;

import android.app.Activity;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.util.SizeF;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;

public final class WidgetConfigurationActivity extends Activity {
    private final LinkedHashMap<Integer, CheckBox> checks = new LinkedHashMap<>();
    private ScheduleStore store;
    private ThemePalette palette;
    private int id;
    private SizeF previewSize;
    private List<String> subgroups;
    private final List<String> themes = new ArrayList<>();
    private int modeIndex, subgroupIndex, themeIndex, textSizeIndex;
    private CheckBox compact, qrButton;
    private EditText title;
    private SeekBar opacity;
    private TextView opacityTitle;
    private FrameLayout preview;
    private LinearLayout form;

    static Intent intent(Context context, int id) {
        return new Intent(context, WidgetConfigurationActivity.class).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id);
    }

    @Override protected void onCreate(Bundle state) {
        store = new ScheduleStore(this);
        palette = ThemePalette.resolve(this, store.theme());
        if (palette.light()) setTheme(R.style.AppThemeLight);
        super.onCreate(state);
        id = getIntent().getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID);
        var result = new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id);
        setResult(RESULT_CANCELED, result);
        Widgets.Kind fallback = Widgets.providerFor(this, id);
        if (fallback == null) { finish(); return; }
        var manager = AppWidgetManager.getInstance(this);
        SizeF widgetSize = Widgets.sizes(manager.getAppWidgetOptions(id), fallback).get(0);
        var metrics = getResources().getDisplayMetrics();
        previewSize = new SizeF(Math.min(widgetSize.getWidth(), Math.max(1, metrics.widthPixels / metrics.density - 40)),
                widgetSize.getHeight());
        var initial = state == null ? WidgetOptions.load(this, id, fallback)
                : WidgetOptions.decode(state.getString("draft", "{}"), fallback);
        getWindow().setDecorFitsSystemWindows(false);
        var root = column();
        root.setBackgroundColor(palette.background);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            var edge = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(edge.left, edge.top, edge.right, edge.bottom);
            return insets;
        });
        var scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        form = column();
        form.setPadding(dp(20), dp(17), dp(20), dp(24));
        scroll.addView(form);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        var actions = new LinearLayout(this);
        actions.setGravity(Gravity.END);
        actions.setPadding(dp(20), dp(8), dp(20), dp(12));
        var cancel = actionButton("Отмена", false, this::finish);
        var save = actionButton("Сохранить", true, () -> {
            if (Widgets.providerFor(this, id) == null) { finish(); return; }
            WidgetOptions.save(this, id, options());
            ScheduleEvents.run(this, false);
            setResult(RESULT_OK, result);
            finish();
        });
        actions.addView(cancel, new LinearLayout.LayoutParams(0, -2, 1));
        var saveParams = new LinearLayout.LayoutParams(0, -2, 1);
        saveParams.setMarginStart(dp(10));
        actions.addView(save, saveParams);
        root.addView(actions);
        setContentView(root);

        var bars = getWindow().getInsetsController();
        int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if (bars != null) bars.setSystemBarsAppearance(palette.light() ? mask : 0, mask);

        var heading = label("Настройка виджета", 27, true);
        DisplayFonts.heading(heading, palette);
        add(heading, 0);
        add(label("Предпросмотр", 14, true), 14);
        preview = new AppWidgetHostView(this);
        preview.setBackground(shape(palette.control, 19));
        var frame = new LinearLayout.LayoutParams(dp(previewSize.getWidth()), dp(previewSize.getHeight()));
        frame.gravity = Gravity.CENTER_HORIZONTAL;
        frame.topMargin = dp(8);
        preview.setLayoutParams(frame);
        form.addView(preview);

        section("Расписание");
        var names = java.util.Arrays.stream(Widgets.Kind.values()).map(kind -> getString(kind.title)).collect(Collectors.toList());
        modeIndex = initial.kind().ordinal();
        picker("Формат", names, () -> modeIndex, idx -> { modeIndex = idx; refresh(); });

        var groupNames = new ArrayList<>(List.of("Как в приложении", "Вся группа"));
        subgroups = new ArrayList<>(List.of(WidgetOptions.FOLLOW_GROUP, ""));
        for (String group : store.read().subgroups()) {
            subgroups.add(group);
            groupNames.add("Подгруппа " + group);
        }
        if (!subgroups.contains(initial.subgroup())) {
            subgroups.add(initial.subgroup());
            groupNames.add("Подгруппа " + initial.subgroup() + " · сохранена");
        }
        subgroupIndex = Math.max(0, subgroups.indexOf(initial.subgroup()));
        picker("Подгруппа", groupNames, () -> subgroupIndex, idx -> { subgroupIndex = idx; refresh(); });

        section("Оформление");
        themes.add(WidgetOptions.FOLLOW_THEME);
        themes.addAll(java.util.Arrays.asList(ThemePalette.KEYS));
        var themeNames = new ArrayList<>(List.of("Как в приложении"));
        themeNames.addAll(java.util.Arrays.asList(ThemePalette.LABELS));
        themeIndex = Math.max(0, themes.indexOf(initial.theme()));
        picker("Тема виджета", themeNames, () -> themeIndex, idx -> { themeIndex = idx; refresh(); });

        var sizeNames = List.of("Мелкий", "Обычный", "Крупный");
        textSizeIndex = Math.max(0, Math.min(2, initial.textSize() + 1));
        picker("Размер текста", sizeNames, () -> textSizeIndex, idx -> { textSizeIndex = idx; refresh(); });

        opacityTitle = label("", 14, false);
        add(opacityTitle, 14);
        opacity = new SeekBar(this);
        opacity.setContentDescription("Непрозрачность фона");
        opacity.setMax(100);
        opacity.setProgress(initial.opacity());
        opacity.setProgressTintList(ColorStateList.valueOf(palette.accent));
        opacity.setThumbTintList(ColorStateList.valueOf(palette.accent));
        opacity.setProgressBackgroundTintList(ColorStateList.valueOf(palette.control));
        add(opacity, 4);

        compact = checkbox("Компактные отступы", initial.compact());
        title = new EditText(this);
        title.setSingleLine(true);
        title.setHint("Свой заголовок");
        title.setHintTextColor(palette.muted);
        title.setTextColor(palette.text);
        title.setContentDescription("Свой заголовок");
        title.setFilters(new InputFilter[]{new InputFilter.LengthFilter(32)});
        title.setText(initial.title());
        title.setBackground(shape(palette.card, 14));
        title.setPadding(dp(14), dp(10), dp(14), dp(10));
        title.setMinimumHeight(dp(48));
        add(title, 8);

        section("Показывать");
        field(initial, WidgetOptions.HEADER, "Заголовок");
        field(initial, WidgetOptions.GROUP, "Название группы");
        field(initial, WidgetOptions.TIME, "Время пар");
        field(initial, WidgetOptions.ROOM, "Аудитории");
        field(initial, WidgetOptions.TEACHER, "Преподавателей");
        field(initial, WidgetOptions.TYPE, "Тип занятия");
        field(initial, WidgetOptions.GAPS, "Окна между парами");
        field(initial, WidgetOptions.COUNTDOWN, "Таймер до начала или конца");
        field(initial, WidgetOptions.WEEK_CLASSES, "Список пар в недельном обзоре");
        qrButton = checkbox("Кнопка QR-сканера в углу", initial.showQr());
        connect();
        refresh();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (title != null) state.putString("draft", options().encode());
    }

    private WidgetOptions options() {
        int fields = 0;
        for (var pair : checks.entrySet()) if (pair.getValue().isChecked()) fields |= pair.getKey();
        if (qrButton != null && !qrButton.isChecked()) fields |= WidgetOptions.HIDE_QR;
        return new WidgetOptions(Widgets.Kind.values()[modeIndex],
                subgroups.get(subgroupIndex), themes.get(themeIndex),
                opacity.getProgress(), textSizeIndex - 1,
                compact.isChecked(), fields, title.getText().toString().trim());
    }

    private void refresh() {
        var current = options();
        boolean week = current.kind() == Widgets.Kind.WEEK;
        boolean timer = current.kind() == Widgets.Kind.NEXT || current.kind() == Widgets.Kind.PROGRESS;
        boolean details = !week || current.has(WidgetOptions.WEEK_CLASSES);
        visibility(WidgetOptions.WEEK_CLASSES, week);
        visibility(WidgetOptions.COUNTDOWN, timer);
        visibility(WidgetOptions.GAPS, !timer && details);
        visibility(WidgetOptions.GROUP, !timer);
        visibility(WidgetOptions.ROOM, details);
        visibility(WidgetOptions.TEACHER, details);
        visibility(WidgetOptions.TYPE, details);
        opacityTitle.setText(getString(R.string.widget_opacity, current.opacity()));
        var schedule = store.read();
        if (schedule.group.isEmpty()) schedule = Schedule.example();
        var sample = Widgets.make(this, store, schedule, Instant.now(), AppWidgetManager.INVALID_APPWIDGET_ID, current, previewSize);
        preview.removeAllViews();
        preview.addView(sample.apply(this, preview));
    }

    private void visibility(int field, boolean show) { checks.get(field).setVisibility(show ? View.VISIBLE : View.GONE); }

    private void connect() {
        compact.setOnCheckedChangeListener((button, checked) -> refresh());
        qrButton.setOnCheckedChangeListener((button, checked) -> refresh());
        for (var check : checks.values()) check.setOnCheckedChangeListener((button, checked) -> refresh());
        opacity.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int percent, boolean fromUser) { refresh(); }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        title.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { refresh(); }
            @Override public void afterTextChanged(Editable text) {}
        });
    }

    private void picker(String name, List<String> values, java.util.function.IntSupplier current,
                        java.util.function.IntConsumer onChange) {
        add(label(name, 13, false), 10);
        var row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(48));
        row.setPadding(dp(14), dp(10), dp(14), dp(10));
        var bg = shape(palette.card, 14);
        bg.setStroke(dp(1), palette.control);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x287f7f7f), bg, null));

        var valueText = new TextView(this);
        valueText.setText(values.get(current.getAsInt()));
        valueText.setTextColor(palette.text);
        valueText.setTextSize(15);
        valueText.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        row.addView(valueText, new LinearLayout.LayoutParams(0, -2, 1));

        var chevron = new TextView(this);
        chevron.setText("▾");
        chevron.setTextColor(palette.muted);
        chevron.setTextSize(16);
        row.addView(chevron);

        row.setContentDescription(name + ": " + values.get(current.getAsInt()));
        row.setOnClickListener(v -> AppDialogs.pick(this, palette, name, values, current.getAsInt(), index -> {
            valueText.setText(values.get(index));
            row.setContentDescription(name + ": " + values.get(index));
            onChange.accept(index);
        }));
        add(row, 4);
    }

    private void field(WidgetOptions options, int flag, String name) {
        checks.put(flag, checkbox(name, options.has(flag)));
    }

    private CheckBox checkbox(String name, boolean checked) {
        var check = new CheckBox(this);
        check.setText(name);
        check.setTextColor(palette.text);
        check.setTextSize(15);
        check.setButtonTintList(ColorStateList.valueOf(palette.accent));
        check.setChecked(checked);
        check.setMinimumHeight(dp(44));
        add(check, 0);
        return check;
    }

    private Button actionButton(String text, boolean primary, Runnable run) {
        var button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(primary ? palette.onAccent : palette.text);
        button.setMinHeight(dp(48));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x307f7f7f),
                shape(primary ? palette.accent : palette.control, 14), null));
        button.setOnClickListener(v -> run.run());
        return button;
    }

    private LinearLayout column() {
        var result = new LinearLayout(this);
        result.setOrientation(LinearLayout.VERTICAL);
        return result;
    }

    private TextView label(String name, int size, boolean heading) {
        var result = new TextView(this);
        result.setText(name);
        result.setTextColor(heading ? palette.text : palette.muted);
        result.setTextSize(size);
        if (heading) {
            result.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            result.setAccessibilityHeading(true);
        }
        return result;
    }

    private void section(String name) { add(label(name, 20, true), 20); }

    private void add(View item, int margin) {
        var size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(margin);
        form.addView(item, size);
    }

    private GradientDrawable shape(int color, int radius) {
        var style = new GradientDrawable();
        style.setColor(color);
        style.setCornerRadius(dp(radius));
        return style;
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
