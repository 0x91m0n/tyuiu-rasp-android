package ru.tyuiu.rasp;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.view.Window;
import android.widget.Button;

import java.util.List;
import java.util.function.IntConsumer;

/** Styles standard Android dialogs with rounded corners and the active ThemePalette. */
final class AppDialogs {
    private AppDialogs() {}

    static AlertDialog show(AlertDialog.Builder builder, ThemePalette palette) {
        AlertDialog dialog = builder.create();
        dialog.show();
        style(dialog, palette);
        return dialog;
    }

    static void style(AlertDialog dialog, ThemePalette palette) {
        if (dialog == null || palette == null) return;
        float density = dialog.getContext().getResources().getDisplayMetrics().density;
        int radius = Math.round(24 * density);
        int inset = Math.round(16 * density);
        var surface = new GradientDrawable();
        surface.setColor(palette.card);
        surface.setCornerRadius(radius);
        surface.setStroke(Math.round(density), palette.control);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new InsetDrawable(surface, inset));
        }
        Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (positive != null) {
            positive.setAllCaps(false);
            positive.setTextColor(palette.accent);
        }
        Button negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        if (negative != null) {
            negative.setAllCaps(false);
            negative.setTextColor(palette.muted);
        }
        Button neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        if (neutral != null) {
            neutral.setAllCaps(false);
            neutral.setTextColor(palette.text);
        }
    }

    static void pick(Context context, ThemePalette palette, String title, List<String> items,
                     int selected, IntConsumer onPick) {
        var builder = new AlertDialog.Builder(context)
                .setTitle(title)
                .setSingleChoiceItems(items.toArray(new String[0]), selected, (dialog, index) -> {
                    onPick.accept(index);
                    dialog.dismiss();
                })
                .setNegativeButton("Закрыть", null);
        show(builder, palette);
    }
}
