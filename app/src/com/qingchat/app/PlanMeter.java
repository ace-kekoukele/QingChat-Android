package com.qingchat.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** All inputs belong to the active phone account. Never read the external snapshot. */
final class PlanMeter {
    private final SharedPreferences prefs;
    private final QuotaRing ring;
    private String current = "", notice = "";
    private long lastAttempt;
    private boolean checking;
    private TextView check;
    private String balance = "";
    private final Runnable expire = this::refresh;
    private AlertDialog dialog;
    private TextView summary, status;

    PlanMeter(SharedPreferences prefs, QuotaRing ring) {
        this.prefs = prefs;
        this.ring = ring;
    }
    void resume() { refresh(); }
    void pause() { ring.removeCallbacks(expire); }

    void update(String key, WeeklyQuota q, String plan, String credits) {
        if (key == null || key.isEmpty()) return;
        // A generic API window has no verified link to the account's plan-wide limit.
        // Retain it only as an independently labelled diagnostic reading.
        long now = System.currentTimeMillis();
        WeeklyQuota old = WeeklyQuota.restore(prefs.getString("phone_api7_" + key,""),now);
        WeeklyQuota fresh = WeeklyQuota.fresher(old,q);
        SharedPreferences.Editor editor = prefs.edit();
        if (fresh != null && fresh != old) editor.putString("phone_api7_" + key, fresh.save());
        if (credits != null && credits.trim().matches("[0-9]{1,12}(\\.[0-9]{1,8})?")) {
            editor.putString("phone_balance_" + key, new java.math.BigDecimal(credits.trim()).stripTrailingZeros().toPlainString());
            editor.putLong("phone_balance_at_" + key,now);
        }
        editor.apply();
        if (current.equals(key)) refresh();
    }
    private WebUsage web(long now) {
        return WebUsage.restore(prefs.getString("site_week_"+current,""),now);
    }
    boolean refreshDue() {
        long now=System.currentTimeMillis();
        WebUsage w=web(now);
        return !current.isEmpty() && !checking && now-lastAttempt>30000L
                && current.equals(prefs.getString("usage_site_owner",""))
                && (w==null || w.quota.resetMs==0 || now-w.quota.observedMs>=120000L);
    }
    boolean beginCheck(String key) {
        if (!current.equals(key) || checking) return false;
        String owner = prefs.getString("usage_site_owner","");
        if (!owner.isEmpty() && !owner.equals(key)) {
            state(key,"已切换 App 账号，请先在官方用量页核对网页账号。");
            return false;
        }
        checking=true;
        lastAttempt=System.currentTimeMillis();
        refresh();
        return true;
    }
    void finishCheck(String key) {
        if (!current.equals(key)) return;
        checking=false;
        refresh();
    }
    void receive(String key,WebUsage data) {
        if (!current.equals(key) || current.isEmpty()) return;
        String owner = prefs.getString("usage_site_owner","");
        if (!owner.isEmpty() && !owner.equals(key)) {
            state(key,"网页账号尚未与本账号核对，未写入周限。");
            return;
        }
        prefs.edit().putString("usage_site_owner",key).putString("site_week_"+key,data.save()).apply();
        notice="";
        refresh();
    }
    void state(String key, String text) {
        if (!current.equals(key) || current.isEmpty()) return;
        notice = text;
        refresh();
    }
    void bind(Models.Account account) {
        String key = account!=null && account.hasTokens() && account.planEnabled() ? account.key : "";
        if (!key.equals(current)) {
            ring.dismiss();
            if (dialog!=null) dialog.dismiss();
            notice="";
            checking=false;
            lastAttempt=0;
            current=key;
        }
        ring.setVisibility(current.isEmpty()?View.GONE:View.VISIBLE);
        refresh();
    }
    private void refresh() {
        ring.removeCallbacks(expire);
        if (current.isEmpty()) return;
        long now=System.currentTimeMillis();
        WeeklyQuota reading=WeeklyQuota.restore(prefs.getString("phone_api7_"+current,""),now);
        WebUsage site=web(now);
        if(site!=null)reading=site.quota;
        long delta=now-prefs.getLong("phone_balance_at_"+current,0);
        balance = delta>=0 && delta<86400000L ? prefs.getString("phone_balance_"+current,"") : "";
        if(site!=null)balance=site.credits;
        boolean loginRequired = notice.startsWith("官方用量页需要");
        ring.bindPhone(reading,balance,loginRequired,site);
        if (dialog!=null) {
            String main = "每周限额尚未核实";
            if (site!=null) {
                main="ChatGPT"+(site.plan.isEmpty()?"":" "+site.plan)+" · 每周限额\n已用 " + reading.consumed() + "    剩余 " + reading.remaining()
                    + "\n重置  " + site.resetLabel() + "\n额外额度  "+(balance.isEmpty()?"未提供":balance)
                    + "\n更新时间  " + date(reading.observedMs);
            } else if (reading != null) {
                main="手机接口七天窗口\n已用 " + reading.consumed() + "    剩余 " + reading.remaining()
                    + "\n重置  " + (reading.resetMs > 0 ? date(reading.resetMs) : "未提供")
                    + "\n更新  " + date(reading.observedMs) + "\n此窗口未与套餐周限核对。";
            }
            summary.setText(main);
            String sub = !notice.isEmpty() ? notice : site==null ? "请在官方用量页登录与 App 相同的账号。" : "数据来自本机登录的 ChatGPT 网页。";
            if (checking) sub="正在刷新官网用量…";
            status.setText(sub);
            check.setEnabled(!checking);
            check.setText(checking ? "正在刷新…" : "刷新用量");
        }
        long next = reading==null ? Long.MAX_VALUE : (reading.resetMs > 0 ? reading.resetMs : reading.observedMs + 604800000L);
        if (site!=null) next=site.expireAt;
        else if (!balance.isEmpty()) next=Math.min(next,now+86400000L-delta);
        if (next!=Long.MAX_VALUE) ring.postDelayed(expire,Math.max(1000L,next-now));
    }
    private static String date(long ms) { return new SimpleDateFormat("M月d日 HH:mm:ss", Locale.CHINA).format(new Date(ms)); }
    void show(Activity host,Runnable openOfficial,Runnable runCheck) {
        if (dialog!=null || current.isEmpty()) return;
        LinearLayout box=Ui.column(host);
        int side=Ui.dp(host,22);
        box.setPadding(side,Ui.dp(host,14),side,Ui.dp(host,4));
        summary=Ui.text(host,"",16,Ui.TEXT,true);
        box.addView(summary,Ui.matchWidth());
        status=Ui.text(host,"",14,Ui.TEXT_SECONDARY,false);
        status.setPadding(0,Ui.dp(host,10),0,Ui.dp(host,6));
        box.addView(status,Ui.matchWidth());
        check = Ui.text(host,"刷新用量",15,Ui.ACCENT,true);
        check.setGravity(android.view.Gravity.CENTER);
        check.setBackground(Ui.rippleRound(host,Ui.ACCENT_SOFT,14));
        check.setOnClickListener(v -> runCheck.run());
        LinearLayout.LayoutParams actionLp=Ui.lp(-1,Ui.dp(host,46));
        actionLp.topMargin=Ui.dp(host,10);
        box.addView(check,actionLp);
        android.widget.ScrollView scroll=new android.widget.ScrollView(host);
        scroll.addView(box);
        dialog=new AlertDialog.Builder(host).setTitle("管理用量").setView(scroll)
                .setNegativeButton("关闭",null).setPositiveButton("打开官方用量",(d,w)->openOfficial.run()).create();
        dialog.setOnDismissListener(d->{dialog=null;summary=status=check=null;});
        refresh();
        dialog.show();
    }
    void detach() {
        ring.removeCallbacks(expire);
        if (dialog!=null) dialog.dismiss();
        ring.dismiss();
    }
}
