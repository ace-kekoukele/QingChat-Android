package com.qingchat.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/** 轻量 UI 工具：浅色、蓝强调色、圆角与留白。 */
final class Ui {

    static final int BG = 0xFFFFFFFF;
    static final int DRAWER_BG = 0xFFF7F8FA;
    static final int TEXT = 0xFF1F2328;
    static final int TEXT_SECONDARY = 0xFF5F6B7A;
    static final int TEXT_MUTED = 0xFF98A1AE;
    static final int ACCENT = 0xFF4D6BFE;
    static final int ACCENT_DARK = 0xFF3A55E6;
    static final int ACCENT_SOFT = 0xFFEEF3FF;
    static final int USER_BUBBLE = 0xFFEFF4FF;
    static final int INPUT_BG = 0xFFF4F5F7;
    static final int DIVIDER = 0xFFE9ECF1;
    static final int ERROR_BG = 0xFFFFF4F2;
    static final int ERROR_TEXT = 0xFFB42318;
    static final int ERROR_BORDER = 0xFFF2C4BC;
    static final int WARN_BG = 0xFFFFF8E8;
    static final int WARN_TEXT = 0xFF8A5A00;
    static final int WARN_BORDER = 0xFFF0D9A6;
    static final int WHITE = 0xFFFFFFFF;
    static final int SCRIM = 0x66000000;

    private Ui() {
    }

    static int dp(Context c, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                c.getResources().getDisplayMetrics()));
    }

    static GradientDrawable roundRect(Context c, int fill, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    static GradientDrawable roundRectStroke(Context c, int fill, float radiusDp, int strokeColor,
                                            float strokeDp) {
        GradientDrawable g = roundRect(c, fill, radiusDp);
        g.setStroke(dp(c, strokeDp), strokeColor);
        return g;
    }

    static Drawable rippleRound(Context c, int fill, float radiusDp) {
        GradientDrawable content = roundRect(c, fill, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(0x1F000000), content, null);
    }

    static Drawable rippleRoundStroke(Context c, int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable content = roundRectStroke(c, fill, radiusDp, strokeColor, strokeDp);
        return new RippleDrawable(ColorStateList.valueOf(0x1F000000), content, null);
    }

    static Drawable rippleCircle(Context c, int fill) {
        GradientDrawable content = new GradientDrawable();
        content.setShape(GradientDrawable.OVAL);
        content.setColor(fill);
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), content, null);
    }

    static TextView text(Context c, CharSequence value, float sp, int color, boolean bold) {
        TextView tv = new TextView(c);
        tv.setText(value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setLineSpacing(0f, 1.18f);
        if (bold) tv.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        return tv;
    }

    static ImageButton iconButton(Context c, int res, int tint, String description, int sizeDp) {
        ImageButton b = new ImageButton(c);
        b.setImageResource(res);
        b.setColorFilter(tint);
        b.setContentDescription(description);
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(c, sizeDp * 0.24f);
        b.setPadding(pad, pad, pad, pad);
        b.setBackground(rippleCircle(c, 0x00000000));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
        return b;
    }

    static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    static LinearLayout.LayoutParams lp(int w, int h, float weight) {
        return new LinearLayout.LayoutParams(w, h, weight);
    }

    static LinearLayout.LayoutParams match() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT);
    }

    static LinearLayout.LayoutParams matchWidth() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    static String titleFrom(String raw) {
        if (raw == null) return "新对话";
        String s = raw.trim().replaceAll("\\s+", " ");
        if (s.isEmpty()) return "新对话";
        int cp = s.codePointCount(0, s.length());
        if (cp <= 26) return s;
        int end = s.offsetByCodePoints(0, 26);
        return s.substring(0, end) + "…";
    }

    static String timeLabel(long ts) {
        if (ts <= 0) return "";
        Calendar now = Calendar.getInstance();
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(ts);
        boolean sameYear = now.get(Calendar.YEAR) == then.get(Calendar.YEAR);
        boolean sameDay = sameYear && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR);
        if (sameDay) return new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(ts));
        Calendar y = (Calendar) now.clone();
        y.add(Calendar.DAY_OF_YEAR, -1);
        if (sameYear && y.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)) return "昨天";
        if (sameYear) return new SimpleDateFormat("M月d日", Locale.CHINA).format(new Date(ts));
        return new SimpleDateFormat("yyyy/M/d", Locale.CHINA).format(new Date(ts));
    }

    static int blend(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }
}
