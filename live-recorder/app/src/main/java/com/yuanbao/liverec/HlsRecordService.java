package com.yuanbao.liverec;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

public class HlsRecordService extends Service {

    static final String ACTION_START = "com.yuanbao.liverec.HLS_START";
    static final String ACTION_STOP = "com.yuanbao.liverec.HLS_STOP";
    static final String EXTRA_URL = "url";
    static final String EXTRA_REFERER = "referer";
    static final String EXTRA_UA = "ua";
    static final String EXTRA_COOKIE = "cookie";

    private static final String CHANNEL_ID = "hlsrec";
    private static final int NOTIFY_ID = 2;

    private HlsRecorder recorder;
    private Thread worker;
    private String currentPath = "Movies/抖音直播";
    private volatile boolean active = false;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    /** 录制期间持有 CPU / WiFi 锁：避免息屏后 CPU 休眠或 WiFi 省电把长连接掐断。 */
    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "liverec:record");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Throwable t) {
            android.util.Log.e("HlsRec", "wake lock failed", t);
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "liverec:record");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Throwable t) {
            android.util.Log.e("HlsRec", "wifi lock failed", t);
        }
    }

    private void releaseLocks() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) { }
        wifiLock = null;
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) { }
        wakeLock = null;
    }

    /** 统一状态出口：通知栏与界面广播互不拖累，任一失败都不影响另一个。 */
    private void report(final String msg, final boolean recording) {
        try {
            notifyText(msg);
        } catch (Throwable t) {
            android.util.Log.e("HlsRec", "notify failed", t);
        }
        try {
            Intent i = new Intent(MainActivity.ACTION_STATUS);
            i.setPackage(getPackageName());
            i.putExtra(MainActivity.EXTRA_MSG, msg);
            i.putExtra(MainActivity.EXTRA_RECORDING, recording);
            sendBroadcast(i);
        } catch (Throwable t) {
            android.util.Log.e("HlsRec", "broadcast failed", t);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            // 系统以 START_STICKY 重建进程时 intent 为空、录制状态已丢失，
            // 不留下空壳前台服务，也不触发未调用 startForeground 的异常
            stopSelf();
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_START.equals(action)) {
            if (active || recorder != null) {
                report("已有录制任务在进行中", true);
                return START_NOT_STICKY;
            }
            final String url = intent.getStringExtra(EXTRA_URL);
            final String ref = intent.getStringExtra(EXTRA_REFERER);
            final String ua = intent.getStringExtra(EXTRA_UA);
            final String cookie = intent.getStringExtra(EXTRA_COOKIE);
            if (url == null || url.length() == 0) {
                report("缺少 m3u8 地址", false);
                return START_NOT_STICKY;
            }
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIFY_ID, buildNotification("准备录制…"),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                } else {
                    startForeground(NOTIFY_ID, buildNotification("准备录制…"));
                }
            } catch (Throwable t) {
                active = false;
                report("前台服务启动失败：" + t.getClass().getSimpleName() + " " + t.getMessage(), false);
                stopSelf();
                return START_NOT_STICKY;
            }

            acquireLocks();   // 前台服务已建立，开始持锁直到录制结束

            final HlsRecorder.Callback cb = new HlsRecorder.Callback() {
                @Override
                public void onStatus(String msg) {
                    report(msg, active);
                }
            };
            try {
                recorder = new HlsRecorder(this, url, ref, ua, cookie, cb);
                currentPath = recorder.getRelativePath();
            } catch (Throwable t) {
                active = false;
                report("录制器初始化失败：" + t.getClass().getSimpleName() + " " + t.getMessage(), false);
                recorder = null;
                releaseLocks();
                stopForeground(true);
                stopSelf();
                return START_NOT_STICKY;
            }

            active = true;
            final HlsRecorder rec = recorder;
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        rec.run();
                    } catch (Throwable t) {
                        report("录制线程异常：" + t.getClass().getSimpleName() + " " + t.getMessage(), false);
                    } finally {
                        active = false;
                        recorder = null;
                        releaseLocks();
                        // 只复位界面按钮，不覆盖录制线程给出的最终状态文案
                        try {
                            Intent i = new Intent(MainActivity.ACTION_STATUS);
                            i.setPackage(getPackageName());
                            i.putExtra(MainActivity.EXTRA_RECORDING, false);
                            sendBroadcast(i);
                        } catch (Throwable ignored) { }
                        stopSelf();
                    }
                }
            }, "hls-record");
            worker.setUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread t, Throwable e) {
                    report("录制线程崩溃：" + e.getClass().getSimpleName() + " " + e.getMessage(), false);
                }
            });
            worker.start();
            report("已启动录制线程，正在连接…", true);
        } else if (ACTION_STOP.equals(action)) {
            if (recorder != null) {
                recorder.stop();
                report("正在结束并封口…", false);
            } else {
                report("当前没有录制任务", false);
            }
        }
        return START_STICKY;
    }

    private Notification buildNotification(String text) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        try {
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            b.setContentIntent(PendingIntent.getActivity(this, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        } catch (Throwable ignored) { }
        return b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setPriority(Notification.PRIORITY_LOW)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build();
    }

    private void notifyText(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFY_ID, buildNotification(text));
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 从最近任务划掉时保留前台服务；配合 stopWithTask=false 与 START_STICKY
        try {
            if (active) notifyText("已从最近任务移除，录制继续在后台运行");
        } catch (Throwable ignored) { }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        if (recorder != null) recorder.stop();
        active = false;
        releaseLocks();
        // 不再无条件播报“已保存”，最终状态由录制线程负责
        try { stopForeground(true); } catch (Throwable ignored) { }
        super.onDestroy();
    }
}
