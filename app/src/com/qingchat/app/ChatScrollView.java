package com.qingchat.app;

import android.content.Context;
import android.graphics.Rect;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ScrollView;

/** Keeps a reader's position while a response continues below it. */
final class ChatScrollView extends ScrollView {
    private final ImageButton jump;
    private final int tolerance;
    private boolean follow = true;
    private boolean layingOut;
    private boolean touching;
    private final Runnable scroll = this::settle;

    ChatScrollView(Context context) {
        super(context);
        tolerance = Ui.dp(context, 12);
        jump = Ui.iconButton(context, R.drawable.ds_up, Ui.TEXT, "回到最新消息", 40);
        jump.setRotation(180f);
        jump.setElevation(Ui.dp(context, 3));
        jump.setBackground(Ui.rippleCircle(context, Ui.WHITE));
        jump.setVisibility(GONE);
        jump.setOnClickListener(v -> followLatest());
    }

    void attachButton(FrameLayout frame) {
        int size = Ui.dp(getContext(), 40);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = Ui.dp(getContext(), 9);
        frame.addView(jump, lp);
    }

    void followLatest() {
        follow = true;
        jump.setVisibility(GONE);
        removeCallbacks(scroll);
        post(scroll);
    }

    private int bottom() {
        if (getChildCount() == 0) return 0;
        return Math.max(0, getChildAt(0).getHeight() + getPaddingTop() + getPaddingBottom() - getHeight());
    }

    private void settle() {
        if (getVisibility() != VISIBLE || getHeight() == 0) {
            jump.setVisibility(GONE);
            return;
        }
        if (follow && !touching) scrollTo(0, bottom());
        jump.setVisibility(bottom() - getScrollY() > tolerance && !follow ? VISIBLE : GONE);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        layingOut = true;
        try { super.onLayout(changed, l, t, r, b); }
        finally { layingOut = false; }
        settle();
    }

    @Override protected void onScrollChanged(int l, int y, int oldL, int oldY) {
        super.onScrollChanged(l, y, oldL, oldY);
        if (layingOut || jump == null) return;
        int distance = bottom() - y;
        if (distance <= tolerance) follow = true;
        else if (y < oldY) follow = false;
        jump.setVisibility(!follow && distance > tolerance && getVisibility() == VISIBLE ? VISIBLE : GONE);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) touching = true;
        boolean consumed = super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL || !consumed) {
            touching = false;
            if (follow) post(scroll);
        }
        return consumed;
    }

    boolean onCodeBlock(MotionEvent event) {
        return onHorizontalChild(this, (int) event.getRawX(), (int) event.getRawY(), new Rect());
    }

    private boolean onHorizontalChild(View v, int x, int y, Rect bounds) {
        if (!(v instanceof ViewGroup) || !v.getGlobalVisibleRect(bounds) || !bounds.contains(x, y)) return false;
        if (v instanceof HorizontalScrollView) return true;
        ViewGroup group = (ViewGroup) v;
        for (int i = 0; i < group.getChildCount(); i++) {
            if (onHorizontalChild(group.getChildAt(i), x, y, bounds)) return true;
        }
        return false;
    }
}
