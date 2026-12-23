package ru.tyuiu.rasp;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

import java.time.LocalDate;
import java.util.Random;

/** Sapphire & Champagne New Year visual elements (snowfall, top double-arc garland, Santa hat) for WINTER theme. */
final class WinterDecor {
    static final int HERO_BG = 0xff182947;
    static final int HERO_STROKE = 0xff3f5d8f;
    static final int WIRE = 0xff536e9c;

    private WinterDecor() {}

    static String countdown(LocalDate today) {
        if (today == null) return "";
        if (today.getMonthValue() == 12) {
            int days = 32 - today.getDayOfMonth();
            String word;
            int mod100 = days % 100;
            if (mod100 >= 11 && mod100 <= 14) word = "дней";
            else word = switch (days % 10) {
                case 1 -> "день";
                case 2, 3, 4 -> "дня";
                default -> "дней";
            };
            return "До Нового года · " + days + " " + word;
        }
        if (today.getMonthValue() == 1 && today.getDayOfMonth() <= 7) {
            return "С Новым годом!";
        }
        return "";
    }

    static String shortCountdown(LocalDate today) {
        if (today == null) return "";
        if (today.getMonthValue() == 12) {
            return (32 - today.getDayOfMonth()) + " дн. до НГ";
        }
        if (today.getMonthValue() == 1 && today.getDayOfMonth() <= 7) {
            return "С Новым годом!";
        }
        return "";
    }

    /** Gentle Canvas snowfall behind schedule content. */
    static final class SnowView extends View {
        private static final int FLAKE_COUNT = 36;
        private static final int CRYSTAL_COUNT = 6;
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint crystalPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Flake[] flakes = new Flake[FLAKE_COUNT];
        private int areaW, areaH;
        private long lastFrameMs;
        private boolean running;

        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!running) return;
                invalidate();
                postOnAnimation(this);
            }
        };

        SnowView(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            dotPaint.setStyle(Paint.Style.FILL);
            crystalPaint.setStyle(Paint.Style.STROKE);
            crystalPaint.setStrokeCap(Paint.Cap.ROUND);
            crystalPaint.setStrokeWidth(Math.max(1.2f, context.getResources().getDisplayMetrics().density));
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            syncRunning();
        }

        @Override protected void onDetachedFromWindow() {
            stop();
            super.onDetachedFromWindow();
        }

        @Override protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            if (visibility == VISIBLE) syncRunning();
            else stop();
        }

        private void syncRunning() {
            if (!isAttachedToWindow() || getWindowVisibility() != VISIBLE) {
                stop();
                return;
            }
            if (!ValueAnimator.areAnimatorsEnabled()) {
                stop();
                invalidate();
                return;
            }
            if (!running) {
                running = true;
                lastFrameMs = 0;
                postOnAnimation(tick);
            }
        }

        private void stop() {
            running = false;
            lastFrameMs = 0;
            removeCallbacks(tick);
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            areaW = w;
            areaH = h;
            initFlakes();
        }

        private void initFlakes() {
            if (areaW <= 0 || areaH <= 0) return;
            float density = getResources().getDisplayMetrics().density;
            var rnd = new Random(202612L);
            for (int i = 0; i < FLAKE_COUNT; i++) {
                boolean crystal = i < CRYSTAL_COUNT;
                flakes[i] = new Flake(
                        rnd.nextFloat() * areaW,
                        rnd.nextFloat() * areaH,
                        (crystal ? 2.4f + rnd.nextFloat() * 1.1f : 1.1f + rnd.nextFloat() * 1.6f) * density,
                        (crystal ? 16f + rnd.nextFloat() * 12f : 14f + rnd.nextFloat() * 22f) * density,
                        (crystal ? 10f : 6f) * density + rnd.nextFloat() * 10f * density,
                        rnd.nextFloat() * (float) (Math.PI * 2),
                        0.6f + rnd.nextFloat() * 0.8f,
                        crystal ? 0.34f + rnd.nextFloat() * 0.22f : 0.18f + rnd.nextFloat() * 0.34f,
                        crystal
                );
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            if (areaW <= 0 || areaH <= 0) return;
            if (flakes[0] == null) initFlakes();
            long now = SystemClock.uptimeMillis();
            float dt = lastFrameMs == 0 ? 0.016f : Math.min(0.05f, Math.max(0.001f, (now - lastFrameMs) / 1000f));
            lastFrameMs = now;
            float t = now / 1000f;
            boolean animate = ValueAnimator.areAnimatorsEnabled();
            float margin = 10f * getResources().getDisplayMetrics().density;

            for (Flake f : flakes) {
                if (f == null) continue;
                if (animate) {
                    f.y += f.speed * dt;
                    if (f.y > areaH + margin) {
                        f.y = -margin;
                        f.x = ((f.x + areaW * 0.37f) % areaW);
                    }
                }
                float sway = animate ? (float) Math.sin(t * f.freq + f.phase) * f.drift : 0f;
                float drawX = f.x + sway;
                if (drawX < -margin) drawX += areaW + margin * 2;
                else if (drawX > areaW + margin) drawX -= areaW + margin * 2;

                int alpha = Math.max(16, Math.min(255, Math.round(f.alpha * 255)));
                if (f.crystal) {
                    crystalPaint.setColor((alpha << 24) | 0x00eaf7fa);
                    for (int arm = 0; arm < 3; arm++) {
                        double a = arm * Math.PI / 3.0;
                        float dx = (float) Math.cos(a) * f.r;
                        float dy = (float) Math.sin(a) * f.r;
                        canvas.drawLine(drawX - dx, f.y - dy, drawX + dx, f.y + dy, crystalPaint);
                    }
                } else {
                    dotPaint.setColor((alpha << 24) | 0x00eaf7fa);
                    canvas.drawCircle(drawX, f.y, f.r, dotPaint);
                }
            }
        }

        private static final class Flake {
            float x, y;
            final float r, speed, drift, phase, freq, alpha;
            final boolean crystal;

            Flake(float x, float y, float r, float speed, float drift, float phase, float freq, float alpha, boolean crystal) {
                this.x = x;
                this.y = y;
                this.r = r;
                this.speed = speed;
                this.drift = drift;
                this.phase = phase;
                this.freq = freq;
                this.alpha = alpha;
                this.crystal = crystal;
            }
        }
    }

    /** Full-bleed intersecting double-arc champagne & sapphire garland with twinkling bulbs and sparkles. */
    static final class TopGarlandView extends View {
        private static final int[] BULB_COLORS = {
                0xf5d58e, 0xdce8ff, 0xffebb7, 0x9cc2ff, 0xf5d58e, 0xffffff
        };
        private static final float[] BULB_X = {
                28f / 340f, 84f / 340f, 142f / 340f, 198f / 340f, 256f / 340f, 312f / 340f
        };
        private static final float[] BULB_Y = {
                16f / 36f, 17f / 36f, 14f / 36f, 17f / 36f, 14f / 36f, 16f / 36f
        };

        private final Paint wirePrimary = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint wireSecondary = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bulb = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sparkle = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arcPrimary = new Path();
        private final Path arcSecondary = new Path();
        private final Path sparkleOne = new Path();
        private final Path sparkleTwo = new Path();
        private boolean running;

        private final Runnable twinkle = new Runnable() {
            @Override public void run() {
                if (!running) return;
                invalidate();
                postDelayed(this, 65);
            }
        };

        TopGarlandView(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            float density = context.getResources().getDisplayMetrics().density;
            wirePrimary.setColor(WIRE);
            wirePrimary.setStyle(Paint.Style.STROKE);
            wirePrimary.setStrokeCap(Paint.Cap.ROUND);
            wirePrimary.setStrokeWidth(Math.max(1.3f, 1.4f * density));

            wireSecondary.setColor(0xa6536e9c);
            wireSecondary.setStyle(Paint.Style.STROKE);
            wireSecondary.setStrokeCap(Paint.Cap.ROUND);
            wireSecondary.setStrokeWidth(Math.max(1.1f, 1.15f * density));

            sparkle.setColor(0x8cf5d58e);
            sparkle.setStyle(Paint.Style.FILL);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            syncRunning();
        }

        @Override protected void onDetachedFromWindow() {
            stop();
            super.onDetachedFromWindow();
        }

        @Override protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            if (visibility == VISIBLE) syncRunning();
            else stop();
        }

        private void syncRunning() {
            if (!isAttachedToWindow() || getWindowVisibility() != VISIBLE || !ValueAnimator.areAnimatorsEnabled()) {
                stop();
                invalidate();
                return;
            }
            if (!running) {
                running = true;
                post(twinkle);
            }
        }

        private void stop() {
            running = false;
            removeCallbacks(twinkle);
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            buildPaths(w, h);
        }

        private void buildPaths(float w, float h) {
            if (w <= 0 || h <= 0) return;
            float sx = w / 340f;
            float sy = h / 36f;

            arcPrimary.reset();
            arcPrimary.moveTo(0, 5 * sy);
            arcPrimary.quadTo(56 * sx, 23 * sy, 113 * sx, 10 * sy);
            arcPrimary.quadTo(170 * sx, -3 * sy, 226 * sx, 10 * sy);
            arcPrimary.quadTo(283 * sx, 23 * sy, w, 7 * sy);

            arcSecondary.reset();
            arcSecondary.moveTo(0, 11 * sy);
            arcSecondary.quadTo(56 * sx, 2 * sy, 113 * sx, 17 * sy);
            arcSecondary.quadTo(170 * sx, 32 * sy, 226 * sx, 17 * sy);
            arcSecondary.quadTo(283 * sx, 2 * sy, w, 10 * sy);

            buildSparkle(sparkleOne, 56 * sx, 26 * sy, 4.2f * getResources().getDisplayMetrics().density);
            buildSparkle(sparkleTwo, 282 * sx, 25 * sy, 3.6f * getResources().getDisplayMetrics().density);
        }

        private static void buildSparkle(Path target, float cx, float cy, float r) {
            float inner = r * 0.28f;
            target.reset();
            target.moveTo(cx, cy - r);
            target.lineTo(cx + inner, cy - inner);
            target.lineTo(cx + r, cy);
            target.lineTo(cx + inner, cy + inner);
            target.lineTo(cx, cy + r);
            target.lineTo(cx - inner, cy + inner);
            target.lineTo(cx - r, cy);
            target.lineTo(cx - inner, cy - inner);
            target.close();
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            canvas.drawPath(arcSecondary, wireSecondary);
            canvas.drawPath(arcPrimary, wirePrimary);
            canvas.drawPath(sparkleOne, sparkle);
            canvas.drawPath(sparkleTwo, sparkle);

            float density = getResources().getDisplayMetrics().density;
            float r = 3.1f * density;
            boolean animate = ValueAnimator.areAnimatorsEnabled();
            double time = SystemClock.uptimeMillis() / 1000.0;
            for (int i = 0; i < BULB_COLORS.length; i++) {
                float cx = BULB_X[i] * w;
                float cy = BULB_Y[i] * h;
                double wave = animate ? (Math.sin(time * (i % 2 == 0 ? 2.1 : 1.65) + i * 1.4) + 1.0) * 0.5 : 0.85;
                int bulbAlpha = Math.round((float) (135 + 120 * wave));
                int glowAlpha = Math.round((float) (28 + 56 * wave));
                int rgb = BULB_COLORS[i] & 0x00ffffff;
                glow.setColor((glowAlpha << 24) | rgb);
                canvas.drawCircle(cx, cy, r * 2.5f, glow);
                bulb.setColor((bulbAlpha << 24) | rgb);
                canvas.drawCircle(cx, cy, r, bulb);
            }
        }
    }

    /** Crisp Santa hat with champagne-gold highlight, white cuff, and pom-pom perched on the letter П. */
    static final class SantaHatView extends View {
        private final Paint redPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint goldTrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint whitePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path hatBody = new Path();
        private final Path trimCurve = new Path();
        private final RectF cuff = new RectF();

        SantaHatView(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            redPaint.setColor(0xffd93848);
            redPaint.setStyle(Paint.Style.FILL);

            goldTrimPaint.setColor(0xb3f6cf7d);
            goldTrimPaint.setStyle(Paint.Style.STROKE);
            goldTrimPaint.setStrokeCap(Paint.Cap.ROUND);
            goldTrimPaint.setStrokeWidth(Math.max(1.1f, 1.2f * context.getResources().getDisplayMetrics().density));

            whitePaint.setColor(0xfff4fafc);
            whitePaint.setStyle(Paint.Style.FILL);
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w <= 0 || h <= 0) return;
            float sx = w / 36f;
            float sy = h / 28f;

            hatBody.reset();
            hatBody.moveTo(8 * sx, 18 * sy);
            hatBody.cubicTo(9 * sx, 7 * sy, 19 * sx, 3 * sy, 27 * sx, 8 * sy);
            hatBody.cubicTo(30 * sx, 10 * sy, 32 * sx, 14 * sy, 31 * sx, 17 * sy);
            hatBody.cubicTo(29 * sx, 15 * sy, 26 * sx, 14 * sy, 23 * sx, 14 * sy);
            hatBody.cubicTo(19 * sx, 14 * sy, 14 * sx, 16 * sy, 8 * sx, 18 * sy);
            hatBody.close();

            trimCurve.reset();
            trimCurve.moveTo(10 * sx, 16 * sy);
            trimCurve.cubicTo(12 * sx, 8 * sy, 20 * sx, 5 * sy, 26 * sx, 9 * sy);

            cuff.set(6 * sx, 15.5f * sy, 24.5f * sx, 21f * sy);
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float sx = w / 36f;
            float sy = h / 28f;
            canvas.drawPath(hatBody, redPaint);
            canvas.drawPath(trimCurve, goldTrimPaint);
            float r = 2.75f * sy;
            canvas.drawRoundRect(cuff, r, r, whitePaint);
            canvas.drawCircle(30.5f * sx, 16.5f * sy, 3.4f * Math.min(sx, sy), whitePaint);
        }
    }
}
