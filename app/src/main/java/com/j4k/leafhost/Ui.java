package com.j4k.leafhost;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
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
        if ("Telegram".equals(platform)) return 0xFF0E7490;
        if ("Discord".equals(platform)) return 0xFF4338CA;
        return 0xFF14532D;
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
}
