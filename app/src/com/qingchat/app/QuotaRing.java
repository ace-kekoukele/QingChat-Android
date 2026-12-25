package com.qingchat.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * 侧栏每周限额圆环与用量浮层。
 * 只做绘制与展示：套餐名、剩余比例与余额全部由调用方通过 bind 传入，不读取网络或凭据。
 */
final class QuotaRing extends View {
    private static final float RING_OUTER_DP = 27f;
    private static final float RING_STROKE_DP = 2.2f;

    private static final int TRACK_COLOR = 0xFFD0D5DD;
    private static final int PROGRESS_COLOR = 0xFF1F2328;
    private static final int DIAMOND_COLOR = 0xFF7A828F;
    private static final int PRESSED_COLOR = 0x14000000;

    private static final int PANEL_BG = 0xFF2C2C2C;
    private static final int PANEL_STROKE = 0xFF45484D;
    private static final int DIVIDER_COLOR = 0xFF404040;
    private static final int TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int TEXT_MUTED = 0xFFAEB4BD;
    private static final int MANAGE_RIPPLE = 0x26FFFFFF;

    private static final int POPUP_MAX_WIDTH_DP = 324;
    private static final int POPUP_SCREEN_MARGIN_DP = 12;
    private static final int POPUP_GAP_DP = 4;
    private static final int POPUP_CORNER_DP = 14;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcBounds = new RectF();
    private final RectF diamondRect = new RectF();
    private final Path diamondPath = new Path();
    private final Runnable onManage;

    private String balance = "";
    private WeeklyQuota quota;
    private WebUsage website;
    private boolean webLoginRequired;
    private TextView weeklyLabel;

    private PopupWindow popup;
    private LinearLayout popupContent;
    private TextView popupSource;
    private LinearLayout popupWeeklyRow;
    private TextView popupRemaining;
    private TextView popupTimes;
    private TextView popupCredits;
    private TextView popupManage;

    QuotaRing(Context context, Runnable onManage) {
        super(context);
        this.onManage = onManage;
        paint.setAntiAlias(true);
        paint.setStrokeCap(Paint.Cap.BUTT);
        setClickable(true);
        setFocusable(true);
        setLongClickable(false);
        setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                togglePopup();
            }
        });
        updateContentDescription();
    }

    /** 更新展示数据；空字符串或 null 表示未获取，不绘制或显示任何示例数值。 */
    void bindPhone(WeeklyQuota quota, String balance, boolean webLoginRequired, WebUsage website) {
        this.website = website;
        this.webLoginRequired = webLoginRequired;
        this.balance = clean(balance);
        this.quota = quota;
        updateContentDescription();
        if (popup != null && popup.isShowing()) refreshPopup();
        invalidate();
    }

    /** 关闭浮层；侧栏收起或宿主页面切换时可调用。 */
    public void dismiss() {
        PopupWindow current = popup;
        if (current == null) return;
        try {
            if (current.isShowing()) current.dismiss();
        } catch (IllegalArgumentException ignored) {
            // 宿主窗口已经销毁
        }
        if (popup == current) releasePopup();
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName("android.widget.Button");
        info.setClickable(true);
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
    }

    @Override
    protected void onDetachedFromWindow() {
        dismiss();
        releasePopup();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE) dismiss();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) dismiss();
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        dismiss();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w != oldw || h != oldh) dismiss();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) return;
        float cx = width / 2f;
        float cy = height / 2f;
        float outerRadius = Math.min(dp(RING_OUTER_DP / 2f), Math.min(width, height) / 2f);
        if (outerRadius <= 0f) return;
        float stroke = Math.max(dp(1f), Math.min(dp(RING_STROKE_DP), outerRadius * 0.5f));

        if (isPressed()) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(PRESSED_COLOR);
            float pressRadius = Math.min(outerRadius * 1.45f, Math.min(width, height) / 2f - dp(1f));
            if (pressRadius > 0f) canvas.drawCircle(cx, cy, pressRadius, paint);
        }

        float arcRadius = outerRadius - stroke / 2f;
        arcBounds.set(cx - arcRadius, cy - arcRadius, cx + arcRadius, cy + arcRadius);

        // 灰色底轨：缺值时只画这一圈，不画任何进度。
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setColor(TRACK_COLOR);
        canvas.drawCircle(cx, cy, arcRadius, paint);

        if (quota != null) {
            double remaining = (100d - quota.used) / 100d;
            if (!Double.isNaN(remaining)) {
                float fraction = (float) Math.max(0d, Math.min(1d, remaining));
                if (fraction >= 1f) {
                    paint.setColor(PROGRESS_COLOR);
                    canvas.drawCircle(cx, cy, arcRadius, paint);
                } else if (fraction > 0f) {
                    paint.setColor(PROGRESS_COLOR);
                    paint.setStrokeCap(Paint.Cap.ROUND);
                    // 从十二点方向顺时针按真实剩余比例绘制。
                    canvas.drawArc(arcBounds, -90f, 360f * fraction, false, paint);
                }
            }
        }

        float halfDiagonal = outerRadius * 0.37f;
        float side = (float) (halfDiagonal * Math.sqrt(2d));
        float corner = outerRadius * 0.08f;
        diamondRect.set(-side / 2f, -side / 2f, side / 2f, side / 2f);
        diamondPath.reset();
        diamondPath.addRoundRect(diamondRect, corner, corner, Path.Direction.CW);
        canvas.save();
        canvas.translate(cx, cy);
        canvas.rotate(45f);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(DIAMOND_COLOR);
        canvas.drawPath(diamondPath, paint);
        canvas.restore();
    }

    private void updateContentDescription() {
        String status = webLoginRequired ? "需网页登录" : "尚未核实";
        if (website!=null) setContentDescription("每周限额，已用 " + quota.consumed() + "，剩余 " + quota.remaining());
        else setContentDescription(quota == null ? "每周限额，" + status : "每周限额，接口七天窗口剩余 " + quota.remaining() + "，范围待核实");
    }

    private void togglePopup() {
        if (popup != null && popup.isShowing()) {
            dismiss();
        } else {
            openPopup();
        }
    }

    private void openPopup() {
        if (getWindowToken() == null || getWidth() <= 0 || getHeight() <= 0) return;
        if (popup != null && popup.isShowing()) return;
        ensurePopupContent();
        applyPopupTexts();
        Rect frame = visibleFrame();
        int popupWidth = popupWidth(frame);
        if (popupWidth <= 0) return;
        popupContent.measure(
                MeasureSpec.makeMeasureSpec(popupWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        int popupHeight = Math.max(popupContent.getMeasuredHeight(), 1);
        int[] position = popupPosition(popupWidth, popupHeight, frame);

        final PopupWindow window = new PopupWindow(popupContent, popupWidth, popupHeight, true);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setOutsideTouchable(true);
        window.setTouchable(true);
        window.setFocusable(true);
        window.setElevation(dpi(getContext(), 10f));
        window.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        window.setOnDismissListener(new PopupWindow.OnDismissListener() {
            @Override
            public void onDismiss() {
                if (popup == window) releasePopup();
                invalidate();
            }
        });
        popup = window;
        try {
            window.showAtLocation(this, Gravity.TOP | Gravity.LEFT, position[0], position[1]);
        } catch (RuntimeException e) {
            if (popup == window) releasePopup();
        }
    }

    private void refreshPopup() {
        if (popup == null || !popup.isShowing() || popupContent == null) return;
        applyPopupTexts();
        Rect frame = visibleFrame();
        int popupWidth = popupWidth(frame);
        if (popupWidth <= 0) {
            dismiss();
            return;
        }
        popupContent.measure(
                MeasureSpec.makeMeasureSpec(popupWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        int popupHeight = Math.max(popupContent.getMeasuredHeight(), 1);
        int[] position = popupPosition(popupWidth, popupHeight, frame);
        popupContent.requestLayout();
        popup.update(position[0], position[1], popupWidth, popupHeight);
    }

    private void releasePopup() {
        popup = null;
        popupContent = null;
        popupSource = null;
        popupWeeklyRow = null;
        weeklyLabel = null;
        popupRemaining = null;
        popupTimes = null;
        popupCredits = null;
        popupManage = null;
    }

    private Rect visibleFrame() {
        Rect frame = new Rect();
        View root = getRootView();
        if (root != null) root.getWindowVisibleDisplayFrame(frame);
        if (frame.width() <= 0 || frame.height() <= 0) {
            DisplayMetrics metrics = getResources().getDisplayMetrics();
            frame.set(0, 0, metrics.widthPixels, metrics.heightPixels);
        }
        return frame;
    }

    private int popupWidth(Rect frame) {
        int margin = dpi(getContext(), POPUP_SCREEN_MARGIN_DP);
        int available = frame.width() - margin * 2;
        if (available <= 0) return 0;
        return Math.min(dpi(getContext(), POPUP_MAX_WIDTH_DP), available);
    }

    private int[] popupPosition(int popupWidth, int popupHeight, Rect frame) {
        int margin = dpi(getContext(), POPUP_SCREEN_MARGIN_DP);
        int gap = dpi(getContext(), POPUP_GAP_DP);
        int[] location = new int[2];
        getLocationOnScreen(location);
        int anchorWidth = Math.max(getWidth(), 1);
        int anchorHeight = Math.max(getHeight(), 1);

        int x = location[0] + (anchorWidth - popupWidth) / 2;
        int minX = frame.left + margin;
        int maxX = Math.max(minX, frame.right - margin - popupWidth);
        x = Math.max(minX, Math.min(x, maxX));

        int minY = frame.top + margin;
        int maxY = Math.max(minY, frame.bottom - margin - popupHeight);
        int above = location[1] - gap - popupHeight;
        int y;
        if (above >= minY) {
            y = Math.min(above, maxY);
        } else {
            int below = location[1] + anchorHeight + gap;
            if (below <= maxY) {
                y = Math.max(below, minY);
            } else {
                y = Math.max(minY, Math.min(above, maxY));
            }
        }
        // 子窗口坐标相对宿主窗口原点，按屏幕坐标计算后再换算。
        int[] rootLocation = new int[2];
        View root = getRootView();
        if (root != null) root.getLocationOnScreen(rootLocation);
        return new int[]{x - rootLocation[0], y - rootLocation[1]};
    }

    private void ensurePopupContent() {
        if (popupContent != null) return;
        Context c = getContext();
        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.RECTANGLE);
        background.setColor(PANEL_BG);
        background.setCornerRadius(dpi(c, POPUP_CORNER_DP));
        background.setStroke(Math.max(1, dpi(c, 1f)), PANEL_STROKE);
        root.setBackground(background);
        root.setClickable(true);
        int padH = dpi(c, 16f);
        root.setPadding(padH, dpi(c, 14f), padH, 0);

        popupSource = createText(c, 15f, TEXT_MUTED, false);
        popupSource.setLineSpacing(0f, 1.15f);
        LinearLayout.LayoutParams sourceLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sourceLp.bottomMargin = dpi(c, 12f);
        root.addView(popupSource, sourceLp);

        root.addView(createDivider(c));

        popupWeeklyRow = createRow(c);
        weeklyLabel = createText(c, 17f, TEXT_PRIMARY, true);
        weeklyLabel.setText("每周限额");
        popupWeeklyRow.addView(weeklyLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        popupRemaining = createText(c, 17f, TEXT_PRIMARY, true);
        popupRemaining.setGravity(Gravity.END);
        popupWeeklyRow.addView(popupRemaining, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams weeklyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        weeklyLp.topMargin = dpi(c, 12f);
        weeklyLp.bottomMargin = dpi(c, 14f);
        root.addView(popupWeeklyRow, weeklyLp);

        popupTimes = createText(c, 12f, TEXT_MUTED, false);
        popupTimes.setLineSpacing(0f, 1.15f);
        LinearLayout.LayoutParams timesLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        timesLp.bottomMargin = dpi(c, 4f);
        root.addView(popupTimes, timesLp);

        LinearLayout creditsRow = createRow(c);
        TextView creditsLabel = createText(c, 17f, TEXT_PRIMARY, true);
        creditsLabel.setText("额外额度");
        creditsRow.addView(creditsLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        popupCredits = createText(c, 17f, TEXT_PRIMARY, true);
        popupCredits.setGravity(Gravity.END);
        creditsRow.addView(popupCredits, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams creditsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        creditsLp.bottomMargin = dpi(c, 12f);
        root.addView(creditsRow, creditsLp);

        root.addView(createDivider(c));

        popupManage = createText(c, 17f, TEXT_PRIMARY, true);
        popupManage.setText("管理用量");
        popupManage.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        popupManage.setPadding(0, dpi(c, 14f), 0, dpi(c, 14f));
        popupManage.setMinHeight(dpi(c, 48f));
        popupManage.setClickable(true);
        popupManage.setFocusable(true);
        popupManage.setBackground(new RippleDrawable(
                ColorStateList.valueOf(MANAGE_RIPPLE), null, null));
        popupManage.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Runnable action = onManage;
                dismiss();
                if (action != null) action.run();
            }
        });
        root.addView(popupManage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        popupContent = root;
    }

    private void applyPopupTexts() {
        if (popupContent == null) return;
        Context c = getContext();
        popupSource.setText(sourceLabel());
        weeklyLabel.setText(website!=null || quota==null ? "每周限额" : "接口七天窗口");
        if (quota == null) {
            popupRemaining.setText(webLoginRequired ? "需网页登录" : "尚未核实");
            popupTimes.setText("");
            popupTimes.setVisibility(GONE);
        } else {
            popupRemaining.setText("剩余 " + quota.remaining());
            String times = timesLabel(quota, System.currentTimeMillis());
            if (website!=null) {
                times = "已用 " + quota.consumed() + "  ·  " + (quota.resetMs>0 ? website.resetLabel()+" 重置" : website.countdown+"后重置")
                        + "\n更新于 " + formatTime(quota.observedMs,System.currentTimeMillis());
            } else times = "已用 " + quota.consumed() + "  ·  " + times;
            if (times.isEmpty()) {
                popupTimes.setText("");
                popupTimes.setVisibility(GONE);
            } else {
                popupTimes.setText(times);
                popupTimes.setVisibility(VISIBLE);
            }
        }
        LinearLayout.LayoutParams weeklyLp =
                (LinearLayout.LayoutParams) popupWeeklyRow.getLayoutParams();
        weeklyLp.bottomMargin = dpi(c, popupTimes.getVisibility() == VISIBLE ? 2f : 14f);
        popupWeeklyRow.setLayoutParams(weeklyLp);
        popupCredits.setText(balance.isEmpty() ? "未提供" : balance);
    }

    private String sourceLabel() {
        if (website!=null) return "ChatGPT" + (website.plan.isEmpty()?"":" " + website.plan) + " · 官网用量";
        return quota == null ? "ChatGPT 用量" : "手机接口 · 与官网周限的关系待核实";
    }

    private static String timesLabel(WeeklyQuota q, long now) {
        String reset = q.resetMs > 0 ? "重置 " + formatTime(q.resetMs, now) : "";
        String updated = q.observedMs > 0 ? "更新于 " + formatTime(q.observedMs, now) : "";
        if (reset.isEmpty()) return updated;
        if (updated.isEmpty()) return reset;
        return reset + " · " + updated;
    }

    private static String formatTime(long ms, long now) {
        Calendar target = Calendar.getInstance();
        target.setTimeInMillis(ms);
        Calendar current = Calendar.getInstance();
        current.setTimeInMillis(now);
        boolean sameYear = target.get(Calendar.YEAR) == current.get(Calendar.YEAR);
        if (sameYear && target.get(Calendar.DAY_OF_YEAR) == current.get(Calendar.DAY_OF_YEAR)) {
            return "今天 " + clock(ms);
        }
        Calendar nextDay = (Calendar) current.clone();
        nextDay.add(Calendar.DAY_OF_YEAR, 1);
        if (target.get(Calendar.YEAR) == nextDay.get(Calendar.YEAR)
                && target.get(Calendar.DAY_OF_YEAR) == nextDay.get(Calendar.DAY_OF_YEAR)) {
            return "明天 " + clock(ms);
        }
        String pattern = sameYear ? "M月d日 HH:mm" : "yyyy年M月d日 HH:mm";
        return new SimpleDateFormat(pattern, Locale.CHINA).format(new Date(ms));
    }

    private static String clock(long ms) {
        return new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(ms));
    }

    private static String clean(String value) {
        if (value == null) return "";
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(trimmed.length());
        boolean pendingSpace = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (Character.isWhitespace(ch)) {
                pendingSpace = true;
            } else {
                if (pendingSpace && sb.length() > 0) sb.append(' ');
                sb.append(ch);
                pendingSpace = false;
            }
        }
        return sb.toString();
    }

    private LinearLayout createRow(Context c) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private View createDivider(Context c) {
        View divider = new View(c);
        divider.setBackgroundColor(DIVIDER_COLOR);
        divider.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dpi(c, 1f))));
        return divider;
    }

    private TextView createText(Context c, float sp, int color, boolean bold) {
        TextView tv = new TextView(c);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        tv.setLineSpacing(0f, 1.18f);
        return tv;
    }

    private float dp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
    }

    private static int dpi(Context c, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                c.getResources().getDisplayMetrics()));
    }
}
