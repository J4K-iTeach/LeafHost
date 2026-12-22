package com.j4k.leafhost;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.LinearGradient;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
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

    /**
     * Exact brand glyphs from Simple Icons (CC0), stored as vector
     * drawables res/drawable/ic_brand_*.xml. Source:
     * https://cdn.simpleicons.org/{telegram,discord,python,javascript,
     * typescript,php,go,openjdk}. Trademarks belong to their owners;
     * nominative use in pickers/badges only.
     */
    static void drawBrand(Context c, Canvas canvas, int resId,
                          float x, float y, float s) {
        // Never let a brand drawable crash a screen: vector path parsing
        // failures (e.g. packed SVG arc flags) must degrade to the plain
        // container already drawn by the caller.
        try {
            Drawable d = c.getDrawable(resId);
            if (d == null) return;
            d = d.mutate();
            if (d == null) return;
            d.setBounds(Math.round(x), Math.round(y),
                    Math.round(x + s), Math.round(y + s));
            d.draw(canvas);
        } catch (Throwable ignored) {
        }
    }

    static int platformBrandRes(String platform) {
        if ("Telegram".equals(platform)) return R.drawable.ic_brand_telegram;
        if ("Discord".equals(platform)) return R.drawable.ic_brand_discord;
        return 0;
    }

    static int languageBrandRes(String language) {
        switch (language == null ? "python" : language) {
            case "node": return R.drawable.ic_brand_javascript;
            case "typescript": return R.drawable.ic_brand_typescript;
            case "java": return R.drawable.ic_brand_java;
            case "php": return R.drawable.ic_brand_php;
            case "go": return R.drawable.ic_brand_go;
            default: return R.drawable.ic_brand_python;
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
                // Exact Simple Icons Telegram; white disc behind makes
                // the transparent plane cutout read white.
                p.setColor(Color.WHITE);
                canvas.drawCircle(w / 2f, h / 2f, s / 2f, p);
                drawBrand(getContext(), canvas, R.drawable.ic_brand_telegram, x, y, s);
            } else if ("Discord".equals(platform)) {
                p.setColor(0xFF5865F2);
                canvas.drawRoundRect(new RectF(x, y, x + s, y + s), s * 0.28f, s * 0.28f, p);
                drawBrand(getContext(), canvas, R.drawable.ic_brand_discord,
                        x + s * 0.10f, y + s * 0.10f, s * 0.80f);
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

    /**
     * Actual language logo, drawn brand-accurately (nominative use):
     * Python two snakes, JS/TS letter squares, Java cup, PHP oval, Go.
     */
    public static class LanguageIconView extends View {
        private final String language;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        public LanguageIconView(Context c, String language) {
            super(c); this.language = language == null ? "python" : language;
        }
        private void container(Canvas canvas, float x, float y, float s, int fill) {
            p.setStyle(Paint.Style.FILL);
            p.setShader(null);
            p.setColor(fill);
            canvas.drawRoundRect(new RectF(x, y, x + s, y + s), s * 0.22f, s * 0.22f, p);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight(), s = Math.min(w, h);
            float x = (w - s) / 2f, y = (h - s) / 2f;
            // Exact Simple Icons glyphs; container only where the glyph
            // itself has no background (Python/Go/Java/PHP).
            switch (language) {
                case "node": // exact JS glyph; black behind = black JS
                    container(canvas, x, y, s, 0xFF000000);
                    drawBrand(getContext(), canvas,
                            R.drawable.ic_brand_javascript, x, y, s);
                    break;
                case "typescript": // exact TS glyph; white behind = white TS
                    container(canvas, x, y, s, Color.WHITE);
                    drawBrand(getContext(), canvas,
                            R.drawable.ic_brand_typescript, x, y, s);
                    break;
                case "java": // exact OpenJDK glyph, Java orange
                    container(canvas, x, y, s, 0xFFF8FAFC);
                    drawBrand(getContext(), canvas, R.drawable.ic_brand_java,
                            x + s * 0.08f, y + s * 0.08f, s * 0.84f);
                    break;
                case "php": // exact PHP glyph; white oval behind = white php
                    container(canvas, x, y, s, 0xFF111827);
                    p.setColor(Color.WHITE);
                    canvas.drawOval(new RectF(x + s * 0.04f, y + s * 0.25f,
                            x + s * 0.96f, y + s * 0.75f), p);
                    drawBrand(getContext(), canvas, R.drawable.ic_brand_php,
                            x + s * 0.04f, y + s * 0.04f, s * 0.92f);
                    break;
                case "go": // exact Go glyph
                    container(canvas, x, y, s, 0xFFF0FBFE);
                    drawBrand(getContext(), canvas, R.drawable.ic_brand_go,
                            x + s * 0.06f, y + s * 0.06f, s * 0.88f);
                    break;
                default: // exact Python snake glyph, brand blue
                    container(canvas, x, y, s, 0xFFF8FAFC);
                    drawBrand(getContext(), canvas, R.drawable.ic_brand_python,
                            x + s * 0.08f, y + s * 0.08f, s * 0.84f);
                    break;
            }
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
                if ("Discord".equals(platform)) {
                    p.setColor(platformColor(platform));
                    canvas.drawCircle(bx, by, br * 0.86f, p);
                    drawBrand(getContext(), canvas, R.drawable.ic_brand_discord,
                            bx - br * 0.62f, by - br * 0.62f, br * 1.24f);
                } else {
                    drawBrand(getContext(), canvas, R.drawable.ic_brand_telegram,
                            bx - br * 0.86f, by - br * 0.86f, br * 1.72f);
                }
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
                    // Terminal window: rounded frame, prompt chevron,
                    // input line and a status dot (live logs), instead
                    // of a plain bulleted list.
                    canvas.drawRoundRect(new RectF(cx - s * 0.38f, cy - s * 0.30f,
                            cx + s * 0.38f, cy + s * 0.30f), s * 0.10f, s * 0.10f, p);
                    android.graphics.Path prompt = new android.graphics.Path();
                    prompt.moveTo(cx - s * 0.24f, cy - s * 0.14f);
                    prompt.lineTo(cx - s * 0.10f, cy - s * 0.02f);
                    prompt.lineTo(cx - s * 0.24f, cy + s * 0.10f);
                    canvas.drawPath(prompt, p);
                    canvas.drawLine(cx + s * 0.02f, cy + s * 0.12f,
                            cx + s * 0.24f, cy + s * 0.12f, p);
                    p.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx + s * 0.24f, cy - s * 0.14f, s * 0.055f, p);
                    p.setStyle(Paint.Style.STROKE);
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
                default: { // SETTINGS: proper gear (toothed outline + hub),
                    // not a sun: teeth are part of one closed outline.
                    android.graphics.Path gear = new android.graphics.Path();
                    float rootR = s * 0.29f;  // radius at tooth roots
                    float tipR = s * 0.40f;   // radius at tooth tips
                    for (int i = 0; i < 8; i++) {
                        double a = Math.PI * i / 4.0;
                        // Per tooth: root -> tip -> tip -> root -> root
                        // midpoint, so the outline reads as one gear.
                        double[] angles = {a - 0.30, a - 0.16, a + 0.16,
                                a + 0.30, a + Math.PI / 8.0};
                        float[] radii = {rootR, tipR, tipR, rootR, rootR};
                        for (int k = 0; k < angles.length; k++) {
                            float x = cx + (float) Math.cos(angles[k]) * radii[k];
                            float y = cy + (float) Math.sin(angles[k]) * radii[k];
                            if (i == 0 && k == 0) gear.moveTo(x, y);
                            else gear.lineTo(x, y);
                        }
                    }
                    gear.close();
                    canvas.drawPath(gear, p);
                    canvas.drawCircle(cx, cy, s * 0.13f, p);
                    break;
                }
            }
            p.setStyle(Paint.Style.FILL);
        }
    }
}
