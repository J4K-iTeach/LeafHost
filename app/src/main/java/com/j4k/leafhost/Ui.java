package com.j4k.leafhost;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.View;

/** Theme palette + small drawing helpers. No emoji icons anywhere. */
public final class Ui {
    private Ui() {}

    public static boolean dark(Context c) {
        return prefs(c).getBoolean("dark", true);
    }

    public static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("leafhost", Context.MODE_PRIVATE);
    }

    public static int bg(Context c)      { return dark(c) ? 0xFF0B1210 : 0xFFF2F7F3; }
    public static int card(Context c)    { return dark(c) ? 0xFF14201C : 0xFFFFFFFF; }
    public static int navBg(Context c)   { return dark(c) ? 0xFF101A16 : 0xFFFFFFFF; }
    public static int border(Context c)  { return dark(c) ? 0xFF263A32 : 0xFFD6E4DA; }
    public static int text(Context c)    { return dark(c) ? 0xFFFFFFFF : 0xFF12211A; }
    public static int muted(Context c)   { return dark(c) ? 0xFF94A39B : 0xFF5B6B61; }
    public static int accent()           { return 0xFF10B981; }
    public static int accentSoft(Context c) { return dark(c) ? 0xFF143C2D : 0xFFD9F2E4; }
    public static int onAccent()         { return 0xFF06281E; }
    public static int logBg()            { return 0xFF050A08; }

    public static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    public static GradientDrawable round(Context c, int fill, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    public static GradientDrawable cardBg(Context c) {
        GradientDrawable g = round(c, card(c), 16);
        g.setStroke(Math.max(1, dp(c, 1)), border(c));
        return g;
    }

    public static int platformColor(String platform) {
        if ("Telegram".equals(platform)) return 0xFF229ED9;
        if ("Discord".equals(platform)) return 0xFF5865F2;
        return 0xFF14532D;
    }

    /** Bordered container card; selected = green border. */
    public static GradientDrawable selectableCardBg(Context c, boolean selected) {
        GradientDrawable g = round(c, card(c), 16);
        g.setStroke(Math.max(1, dp(c, selected ? 2 : 1)),
                selected ? accent() : border(c));
        return g;
    }

    /** Draw the Telegram plane / Discord mark in white inside a box. */
    static void drawPlatformMark(Canvas canvas, Paint p, String platform,
                                 float x, float y, float s) {
        p.setStyle(Paint.Style.FILL);
        if ("Telegram".equals(platform)) {
            p.setColor(Color.WHITE);
            Path plane = new Path();
            plane.moveTo(x + s * 0.08f, y + s * 0.52f);
            plane.lineTo(x + s * 0.94f, y + s * 0.10f);
            plane.lineTo(x + s * 0.66f, y + s * 0.92f);
            plane.lineTo(x + s * 0.46f, y + s * 0.66f);
            plane.lineTo(x + s * 0.24f, y + s * 0.80f);
            plane.lineTo(x + s * 0.30f, y + s * 0.58f);
            plane.close();
            canvas.drawPath(plane, p);
        } else if ("Discord".equals(platform)) {
            // Clean approximation of the Discord controller/face mark.
            p.setColor(Color.WHITE);
            Path head = new Path();
            head.moveTo(x + s * 0.20f, y + s * 0.30f);
            head.cubicTo(x + s * 0.30f, y + s * 0.16f, x + s * 0.42f, y + s * 0.14f,
                    x + s * 0.50f, y + s * 0.20f);
            head.cubicTo(x + s * 0.58f, y + s * 0.14f, x + s * 0.70f, y + s * 0.16f,
                    x + s * 0.80f, y + s * 0.30f);
            head.cubicTo(x + s * 0.92f, y + s * 0.52f, x + s * 0.90f, y + s * 0.74f,
                    x + s * 0.82f, y + s * 0.88f);
            head.cubicTo(x + s * 0.72f, y + s * 0.94f, x + s * 0.62f, y + s * 0.92f,
                    x + s * 0.58f, y + s * 0.84f);
            head.lineTo(x + s * 0.42f, y + s * 0.84f);
            head.cubicTo(x + s * 0.38f, y + s * 0.92f, x + s * 0.28f, y + s * 0.94f,
                    x + s * 0.18f, y + s * 0.88f);
            head.cubicTo(x + s * 0.10f, y + s * 0.74f, x + s * 0.08f, y + s * 0.52f,
                    x + s * 0.20f, y + s * 0.30f);
            head.close();
            canvas.drawPath(head, p);
            p.setColor(0xFF5865F2);
            canvas.drawCircle(x + s * 0.36f, y + s * 0.55f, s * 0.075f, p);
            canvas.drawCircle(x + s * 0.64f, y + s * 0.55f, s * 0.075f, p);
        }
    }

    /** Large clean platform icon: Telegram, Discord, Custom, Import. */
    public static class PlatformIconView extends View {
        private final String platform;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        public PlatformIconView(Context c, String platform) {
            super(c); this.platform = platform == null ? "Custom" : platform;
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight(), s = Math.min(w, h);
            float x = (w - s) / 2f, y = (h - s) / 2f;
            p.setStyle(Paint.Style.FILL);
            if ("Telegram".equals(platform)) {
                p.setColor(0xFF229ED9);
                canvas.drawCircle(w / 2f, h / 2f, s / 2f, p);
                drawPlatformMark(canvas, p, platform, x + s * 0.16f, y + s * 0.18f, s * 0.68f);
            } else if ("Discord".equals(platform)) {
                p.setColor(0xFF5865F2);
                canvas.drawRoundRect(new RectF(x, y, x + s, y + s), s * 0.28f, s * 0.28f, p);
                drawPlatformMark(canvas, p, platform, x + s * 0.13f, y + s * 0.15f, s * 0.74f);
            } else if ("Import".equals(platform)) {
                p.setColor(accentSoft(getContext()));
                canvas.drawRoundRect(new RectF(x, y, x + s, y + s), s * 0.28f, s * 0.28f, p);
                p.setColor(accent());
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(s * 0.09f);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeJoin(Paint.Join.ROUND);
                Path arrow = new Path();
                arrow.moveTo(w / 2f, y + s * 0.18f);
                arrow.lineTo(w / 2f, y + s * 0.58f);
                arrow.moveTo(w / 2f - s * 0.16f, y + s * 0.42f);
                arrow.lineTo(w / 2f, y + s * 0.60f);
                arrow.lineTo(w / 2f + s * 0.16f, y + s * 0.42f);
                arrow.moveTo(x + s * 0.18f, y + s * 0.66f);
                arrow.lineTo(x + s * 0.18f, y + s * 0.84f);
                arrow.lineTo(x + s * 0.82f, y + s * 0.84f);
                arrow.lineTo(x + s * 0.82f, y + s * 0.66f);
                canvas.drawPath(arrow, p);
                p.setStyle(Paint.Style.FILL);
            } else { // Custom: clean terminal mark
                p.setColor(0xFF14532D);
                canvas.drawRoundRect(new RectF(x, y, x + s, y + s), s * 0.28f, s * 0.28f, p);
                p.setColor(0xFF4ADE80);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(s * 0.10f);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeJoin(Paint.Join.ROUND);
                Path term = new Path();
                term.moveTo(x + s * 0.24f, y + s * 0.32f);
                term.lineTo(x + s * 0.46f, y + s * 0.50f);
                term.lineTo(x + s * 0.24f, y + s * 0.68f);
                term.moveTo(x + s * 0.54f, y + s * 0.70f);
                term.lineTo(x + s * 0.78f, y + s * 0.70f);
                canvas.drawPath(term, p);
                p.setStyle(Paint.Style.FILL);
            }
        }
    }

    /** Language badge icon (PY / JS / TS / Java / PHP / GO). */
    public static class LanguageIconView extends View {
        private final String language;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        public LanguageIconView(Context c, String language) {
            super(c); this.language = language == null ? "python" : language;
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight(), s = Math.min(w, h);
            float x = (w - s) / 2f, y = (h - s) / 2f;
            String label; int fill; int fg = Color.WHITE;
            switch (language) {
                case "node": label = "JS"; fill = 0xFFF7DF1E; fg = 0xFF111827; break;
                case "typescript": label = "TS"; fill = 0xFF3178C6; break;
                case "java": label = "Java"; fill = 0xFFED8B00; break;
                case "php": label = "PHP"; fill = 0xFF777BB4; break;
                case "go": label = "GO"; fill = 0xFF00ADD8; break;
                default: label = "PY"; fill = 0xFF3776AB; break;
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor(fill);
            canvas.drawRoundRect(new RectF(x, y, x + s, y + s), s * 0.26f, s * 0.26f, p);
            if ("python".equals(language)) { // yellow accent corner
                p.setColor(0xFFFFD343);
                canvas.drawRoundRect(new RectF(x + s * 0.52f, y + s * 0.52f, x + s, y + s),
                        s * 0.26f, s * 0.26f, p);
                p.setColor(fill);
                canvas.drawRect(x + s * 0.52f, y + s * 0.52f, x + s * 0.80f, y + s * 0.80f, p);
            }
            p.setColor(fg);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(s * (label.length() > 2 ? 0.30f : 0.40f));
            Paint.FontMetrics fm = p.getFontMetrics();
            canvas.drawText(label, w / 2f, h / 2f - (fm.ascent + fm.descent) / 2f, p);
        }
    }

    /** Real bot avatar: drawn bot head (antenna, ears, eyes), never a plain circle. */
    public static class BotAvatarView extends View {
        private final String platform;
        private final boolean running;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        public BotAvatarView(Context c, String platform, boolean running) {
            super(c);
            this.platform = platform == null ? "" : platform;
            this.running = running;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            float s = Math.min(w, h);
            float cx = w / 2f, cy = h / 2f + s * 0.04f;
            // container
            p.setColor(platformColor(platform));
            canvas.drawRoundRect(new RectF(0, 0, w, h), s * 0.26f, s * 0.26f, p);
            int ant = "Telegram".equals(platform) ? 0xFF38BDF8
                    : "Discord".equals(platform) ? 0xFFA5B4FC : 0xFF4ADE80;
            // antenna
            p.setColor(ant);
            p.setStrokeWidth(s * 0.07f);
            p.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawLine(cx, cy - s * 0.30f, cx, cy - s * 0.42f, p);
            canvas.drawCircle(cx, cy - s * 0.46f, s * 0.075f, p);
            // ears
            canvas.drawRoundRect(new RectF(cx - s * 0.42f, cy - s * 0.12f, cx - s * 0.34f, cy + s * 0.18f), s * 0.04f, s * 0.04f, p);
            canvas.drawRoundRect(new RectF(cx + s * 0.34f, cy - s * 0.12f, cx + s * 0.42f, cy + s * 0.18f), s * 0.04f, s * 0.04f, p);
            // head
            p.setColor(running ? 0xFFF0FDF4 : 0xFFE5E7EB);
            canvas.drawRoundRect(new RectF(cx - s * 0.34f, cy - s * 0.30f, cx + s * 0.34f, cy + s * 0.34f), s * 0.18f, s * 0.18f, p);
            // eyes + mouth
            p.setColor(0xFF14201C);
            canvas.drawCircle(cx - s * 0.15f, cy - s * 0.02f, s * 0.065f, p);
            canvas.drawCircle(cx + s * 0.15f, cy - s * 0.02f, s * 0.065f, p);
            canvas.drawRoundRect(new RectF(cx - s * 0.12f, cy + s * 0.14f, cx + s * 0.12f, cy + s * 0.20f), s * 0.03f, s * 0.03f, p);
            // platform corner badge (Telegram plane / Discord mark)
            if ("Telegram".equals(platform) || "Discord".equals(platform)) {
                float bx = s * 0.20f, by = h - s * 0.20f, br = s * 0.19f;
                p.setColor(Color.WHITE);
                canvas.drawCircle(bx, by, br, p);
                p.setColor(platformColor(platform));
                canvas.drawCircle(bx, by, br * 0.86f, p);
                drawPlatformMark(canvas, p, platform,
                        bx - br * 0.62f, by - br * 0.62f, br * 1.24f);
            }
            // platform corner badge (Telegram plane / Discord mark)
            if ("Telegram".equals(platform) || "Discord".equals(platform)) {
                float bx = s * 0.20f, by = h - s * 0.20f, br = s * 0.19f;
                p.setColor(Color.WHITE);
                canvas.drawCircle(bx, by, br, p);
                p.setColor(platformColor(platform));
                canvas.drawCircle(bx, by, br * 0.86f, p);
                drawPlatformMark(canvas, p, platform,
                        bx - br * 0.62f, by - br * 0.62f, br * 1.24f);
            }
            // status dot
            p.setColor(running ? 0xFF34D399 : 0xFF9CA3AF);
            canvas.drawCircle(w - s * 0.12f, h - s * 0.12f, s * 0.09f, p);
            p.setColor(Color.WHITE);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(s * 0.03f);
            canvas.drawCircle(w - s * 0.12f, h - s * 0.12f, s * 0.09f, p);
            p.setStyle(Paint.Style.FILL);
        }
    }

    /** Clean uniform line icon for bottom navigation (same stroke/style). */
    public static class NavIconView extends View {
        public static final int HOME = 0, BOTS = 1, LOGS = 2, DATABASE = 3, SETTINGS = 4;
        private final int type;
        private final int color;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        public NavIconView(Context c, int type, int color) {
            super(c);
            this.type = type;
            this.color = color;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            float s = Math.min(w, h);
            float cx = w / 2f, cy = h / 2f;
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(2f, s * 0.085f));
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            switch (type) {
                case HOME: {
                    android.graphics.Path path = new android.graphics.Path();
                    path.moveTo(cx - s * 0.36f, cy + s * 0.02f);
                    path.lineTo(cx, cy - s * 0.34f);
                    path.lineTo(cx + s * 0.36f, cy + s * 0.02f);
                    path.moveTo(cx - s * 0.26f, cy - s * 0.08f);
                    path.lineTo(cx - s * 0.26f, cy + s * 0.34f);
                    path.lineTo(cx + s * 0.26f, cy + s * 0.34f);
                    path.lineTo(cx + s * 0.26f, cy - s * 0.08f);
                    canvas.drawPath(path, p);
                    canvas.drawLine(cx, cy + s * 0.34f, cx, cy + s * 0.10f, p);
                    break;
                }
                case BOTS: {
                    canvas.drawLine(cx, cy - s * 0.24f, cx, cy - s * 0.38f, p);
                    p.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx, cy - s * 0.43f, s * 0.055f, p);
                    p.setStyle(Paint.Style.STROKE);
                    canvas.drawRoundRect(new RectF(cx - s * 0.34f, cy - s * 0.24f,
                            cx + s * 0.34f, cy + s * 0.34f), s * 0.14f, s * 0.14f, p);
                    canvas.drawLine(cx - s * 0.42f, cy - s * 0.02f, cx - s * 0.42f, cy + s * 0.16f, p);
                    canvas.drawLine(cx + s * 0.42f, cy - s * 0.02f, cx + s * 0.42f, cy + s * 0.16f, p);
                    p.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx - s * 0.15f, cy + s * 0.02f, s * 0.055f, p);
                    canvas.drawCircle(cx + s * 0.15f, cy + s * 0.02f, s * 0.055f, p);
                    p.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(cx - s * 0.12f, cy + s * 0.20f, cx + s * 0.12f, cy + s * 0.20f, p);
                    break;
                }
                case LOGS: {
                    float[] ys = {-0.24f, 0f, 0.24f};
                    for (float dy : ys) {
                        p.setStyle(Paint.Style.FILL);
                        canvas.drawCircle(cx - s * 0.32f, cy + s * dy, s * 0.05f, p);
                        p.setStyle(Paint.Style.STROKE);
                        canvas.drawLine(cx - s * 0.16f, cy + s * dy, cx + s * 0.34f, cy + s * dy, p);
                    }
                    break;
                }
                case DATABASE: {
                    RectF top = new RectF(cx - s * 0.32f, cy - s * 0.38f, cx + s * 0.32f, cy - s * 0.10f);
                    RectF mid = new RectF(cx - s * 0.32f, cy - s * 0.14f, cx + s * 0.32f, cy + s * 0.14f);
                    RectF bot = new RectF(cx - s * 0.32f, cy + s * 0.10f, cx + s * 0.32f, cy + s * 0.38f);
                    canvas.drawOval(top, p);
                    canvas.drawArc(mid, 0, 180, false, p);
                    canvas.drawArc(bot, 0, 180, false, p);
                    canvas.drawLine(cx - s * 0.32f, cy - s * 0.24f, cx - s * 0.32f, cy + s * 0.24f, p);
                    canvas.drawLine(cx + s * 0.32f, cy - s * 0.24f, cx + s * 0.32f, cy + s * 0.24f, p);
                    break;
                }
                default: { // SETTINGS gear
                    canvas.drawCircle(cx, cy, s * 0.17f, p);
                    for (int i = 0; i < 8; i++) {
                        double a = Math.PI * i / 4.0;
                        float x1 = cx + (float) Math.cos(a) * s * 0.27f;
                        float y1 = cy + (float) Math.sin(a) * s * 0.27f;
                        float x2 = cx + (float) Math.cos(a) * s * 0.40f;
                        float y2 = cy + (float) Math.sin(a) * s * 0.40f;
                        canvas.drawLine(x1, y1, x2, y2, p);
                    }
                    break;
                }
            }
            p.setStyle(Paint.Style.FILL);
        }
    }
}
