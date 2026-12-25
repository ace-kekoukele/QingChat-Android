package com.qingchat.app;

import org.json.JSONException;
import org.json.JSONObject;
import java.util.Locale;

/** A reading from Settings > Usage. A rounded countdown is not an absolute timestamp. */
final class WebUsage {
    final WeeklyQuota quota;
    final String plan, credits, countdown;
    final long expireAt;

    private WebUsage(WeeklyQuota quota, String plan, String credits, String countdown) {
        this.quota=quota;
        this.plan=plan;
        this.credits=credits;
        this.countdown=countdown;
        this.expireAt=quota.resetMs>0 ? quota.resetMs : quota.observedMs + 3600000L;
    }

    static WebUsage fromPage(String value,long now) {
        if(value==null || value.length()>640 || !value.startsWith("{"))return null;
        try {
            JSONObject obj=new JSONObject(value);
            double left=obj.optDouble("remaining",Double.NaN);
            if(!Double.isFinite(left) || left<0 || left>100) return null;
            String plan=obj.optString("plan","").trim();
            if(!plan.matches("(?i)Pro( (100|200|500))?|Plus|Business|Go|Free|Team|Enterprise")) plan="";
            String credits=obj.optString("balance","");
            if(!credits.matches("[0-9]{1,12}(\\.[0-9]{1,8})?")) credits="";
            String countdown=obj.optString("countdown","").trim();
            if(!countdown.matches("[0-9A-Za-z天日小时時分钟鐘秒 ]{1,46}"))countdown="";
            long reset=obj.optLong("reset",0);
            WeeklyQuota q=WeeklyQuota.fromOfficialPage(left,reset,now);
            if(q==null) {
                if (countdown.isEmpty()) return null;
                q=WeeklyQuota.fromWeeklyCard(left,now);
            }
            return q==null ? null : new WebUsage(q,plan,credits,countdown);
        } catch(JSONException e) { return null; }
    }

    String save() {
        try {
            return new JSONObject().put("at",quota.observedMs).put("remaining",100d-quota.used)
                    .put("reset",quota.resetMs).put("countdown",countdown).put("plan",plan)
                    .put("balance",credits).toString();
        } catch(JSONException impossible) { return ""; }
    }
    static WebUsage restore(String value,long now) {
        if(value==null || value.isEmpty()) return null;
        try {
            long at=new JSONObject(value).optLong("at",0);
            if(at<=0 || at>now+60000L || now-at>=604800000L) return null;
            WebUsage w=fromPage(value,at);
            return w==null || w.expireAt<=now ? null : w;
        } catch(JSONException bad) {return null;}
    }
    String resetLabel() {
        if(quota.resetMs>0) return new java.text.SimpleDateFormat("M月d日 HH:mm:ss",Locale.CHINA).format(new java.util.Date(quota.resetMs));
        return countdown.isEmpty()?"未提供":countdown+"后（读取时）";
    }
}
