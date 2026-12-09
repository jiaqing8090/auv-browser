package com.auv.browser;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/** AI 运行中保活：前台通知，切出去也继续分析。 */
public class AgentService extends Service {
  private static final String CHANNEL = "auv_agent";
  private static final int NOTIFICATION_ID = 4101;
  static volatile boolean running;
  static volatile String status = "";

  static void start(Context context, String text) {
    status = text;
    Intent intent = new Intent(context, AgentService.class).setAction("start").putExtra("status", text);
    if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
    else context.startService(intent);
  }

  static void update(Context context, String text) {
    status = text;
    Intent intent = new Intent(context, AgentService.class).setAction("update").putExtra("status", text);
    try { context.startService(intent); } catch (Exception ignored) {}
  }

  static void stop(Context context) {
    running = false;
    status = "";
    try { context.stopService(new Intent(context, AgentService.class)); } catch (Exception ignored) {}
  }

  @Override public void onCreate() {
    super.onCreate();
    if (Build.VERSION.SDK_INT >= 26) {
      NotificationChannel channel = new NotificationChannel(CHANNEL, "AI 运行状态", NotificationManager.IMPORTANCE_LOW);
      channel.setDescription("AI 分析任务的后台运行提示");
      channel.setShowBadge(false);
      NotificationManager manager = getSystemService(NotificationManager.class);
      if (manager != null) manager.createNotificationChannel(channel);
    }
  }

  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && "stop".equals(intent.getAction())) {
      AgentEngine.requestStop();
      stopForeground(true);
      stopSelf();
      return START_NOT_STICKY;
    }
    String text = intent != null && intent.getStringExtra("status") != null
        ? intent.getStringExtra("status") : "AI 正在分析…";
    if (intent != null && "update".equals(intent.getAction())) {
      if (running) {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, build(text));
      }
      return START_STICKY;
    }
    running = true;
    startForeground(NOTIFICATION_ID, build(text));
    return START_STICKY;
  }

  private Notification build(String text) {
    Intent open = new Intent(this, MainActivity.class);
    open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    int flag = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        : PendingIntent.FLAG_UPDATE_CURRENT;
    PendingIntent pending = PendingIntent.getActivity(this, 0, open, flag);

    Intent stopIntent = new Intent(this, AgentService.class).setAction("stop");
    PendingIntent stopPending = PendingIntent.getService(this, 1, stopIntent, flag);

    Notification.Builder builder = Build.VERSION.SDK_INT >= 26
        ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
    return builder.setContentTitle("auv AI 正在工作")
        .setContentText(text)
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(pending)
        .addAction(new Notification.Action.Builder(null, "停止", stopPending).build())
        .build();
  }

  @Override public void onDestroy() {
    running = false;
    super.onDestroy();
  }

  @Override public IBinder onBind(Intent intent) {
    return null;
  }
}
