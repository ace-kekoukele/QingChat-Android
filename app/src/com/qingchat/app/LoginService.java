package com.qingchat.app;

import android.app.*;
import android.content.Intent;
import android.os.*;
import android.content.pm.ServiceInfo;

public final class LoginService extends Service {
    private final Handler handler = new Handler(Looper.getMainLooper());
    @Override public IBinder onBind(Intent i){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        String channel="login";
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(channel,"登录连接",NotificationManager.IMPORTANCE_LOW));
        Notification n=new Notification.Builder(this,channel)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("GPT 正在等待授权")
            .setContentText("登录期间保持连接，完成或取消后自动停止")
            .setOngoing(true).setContentIntent(PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_IMMUTABLE)).build();
        if(Build.VERSION.SDK_INT>=34)startForeground(24,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(24,n);
        handler.removeCallbacksAndMessages(null);
        handler.postDelayed(()->stopSelf(id),610000L);
        return START_NOT_STICKY;
    }
    @Override public void onDestroy(){
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
