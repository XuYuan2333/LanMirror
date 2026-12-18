package com.xuyuan.lanmirror;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;
import android.text.TextUtils;

/**
 * Foreground helper for the notification-bar pairing flow. It owns the
 * persistent notification whose "输入配对码" action lets the user type the
 * 6-digit code without leaving the system wireless-debugging screen, and keeps
 * mDNS discovery alive while LanMirror is in the background.
 */
public class PairingService extends Service implements PairingAssistant.Listener {
    static final String ACTION_START = "com.xuyuan.lanmirror.action.QUICK_PAIR_START";
    static final String ACTION_STOP = "com.xuyuan.lanmirror.action.QUICK_PAIR_STOP";
    static final String ACTION_RETRY = "com.xuyuan.lanmirror.action.QUICK_PAIR_RETRY";
    static final String ACTION_REPAIR = "com.xuyuan.lanmirror.action.QUICK_PAIR_REPAIR";

    static final String EXTRA_AUTO_START = "quick_auto_start";
    static final String EXTRA_NEED_PAIR = "quick_need_pair";
    static final String EXTRA_HOST = "quick_host";
    static final String EXTRA_PAIR_PORT = "quick_pair_port";
    static final String EXTRA_CONNECT_PORT = "quick_connect_port";

    private static final String CHANNEL_ID = "lanmirror_pairing";
    static final int NOTIF_ID = 4102;

    private static final int REQ_CONTENT = 301;
    private static final int REQ_REPLY = 302;
    private static final int REQ_SETTINGS = 303;
    private static final int REQ_CANCEL = 304;
    private static final int REQ_RETRY = 305;
    private static final int REQ_REPAIR = 306;

    private NotificationManager notificationManager;
    private PairingAssistant assistant;

    static void start(Context context, boolean autoStart, boolean needPair,
                      String host, int pairPort, int connectPort) {
        Intent i = new Intent(context, PairingService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_AUTO_START, autoStart)
                .putExtra(EXTRA_NEED_PAIR, needPair)
                .putExtra(EXTRA_HOST, host == null ? "" : host)
                .putExtra(EXTRA_PAIR_PORT, pairPort)
                .putExtra(EXTRA_CONNECT_PORT, connectPort);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(i);
            } else {
                context.startService(i);
            }
        } catch (Throwable ignored) {
        }
    }

    static void stop(Context context) {
        try {
            Intent i = new Intent(context, PairingService.class).setAction(ACTION_STOP);
            if (context.startService(i) == null) {
                context.stopService(new Intent(context, PairingService.class));
            }
        } catch (Throwable t) {
            try {
                context.stopService(new Intent(context, PairingService.class));
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createNotificationChannel();
        assistant = PairingAssistant.get(this);
        assistant.addListener(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (assistant == null) assistant = PairingAssistant.get(this);
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            assistant.stop();
            stopForegroundCompat(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        ensureForeground();
        if (ACTION_RETRY.equals(action)) {
            assistant.retry();
            return START_NOT_STICKY;
        }
        if (ACTION_REPAIR.equals(action)) {
            assistant.repair();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            boolean autoStart = intent.getBooleanExtra(EXTRA_AUTO_START, false);
            boolean needPair = intent.getBooleanExtra(EXTRA_NEED_PAIR, true);
            String host = intent.getStringExtra(EXTRA_HOST);
            int pairPort = intent.getIntExtra(EXTRA_PAIR_PORT, 0);
            int connectPort = intent.getIntExtra(EXTRA_CONNECT_PORT, 0);
            assistant.start(autoStart, needPair, host, pairPort, connectPort);
        }
        return START_NOT_STICKY;
    }

    private void ensureForeground() {
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable ignored) {
        }
    }

    private void stopForegroundCompat(boolean removeNotification) {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(removeNotification
                        ? Service.STOP_FOREGROUND_REMOVE : Service.STOP_FOREGROUND_DETACH);
            } else {
                stopForeground(removeNotification);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onPairingChanged() {
        if (assistant == null) return;
        PairingAssistant.State s = assistant.getState();
        if (s == PairingAssistant.State.IDLE) {
            stopForegroundCompat(true);
            stopSelf();
            return;
        }
        Notification n = buildNotification();
        if (s == PairingAssistant.State.CONNECTED) {
            try {
                if (notificationManager != null) notificationManager.notify(NOTIF_ID, n);
            } catch (Throwable ignored) {
            }
            // Keep the final tappable notification, but leave foreground state.
            stopForegroundCompat(false);
            stopSelf();
            return;
        }
        try {
            if (notificationManager != null) notificationManager.notify(NOTIF_ID, n);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        try {
            if (assistant != null) assistant.removeListener(this);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        if (notificationManager == null) return;
        try {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "无线调试配对", NotificationManager.IMPORTANCE_DEFAULT);
            channel.setDescription("在通知栏直接输入 6 位配对码，自动完成无线调试配对");
            channel.setShowBadge(false);
            channel.setSound(null, null);
            channel.enableVibration(false);
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channel);
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification() {
        if (assistant == null) assistant = PairingAssistant.get(this);
        PairingAssistant.State s = assistant.getState();
        boolean connected = s == PairingAssistant.State.CONNECTED;

        String title;
        String text;
        switch (s) {
            case CONNECTED:
                title = "无线调试已连接";
                text = assistant.isAutoStart()
                        ? "点此返回 LanMirror，将自动开始投屏"
                        : "点此返回 LanMirror 开始投屏";
                break;
            case ERROR:
                title = "无线调试配对未完成";
                text = assistant.getMessage();
                break;
            case WAITING_CODE:
                title = "局域网投屏：输入配对码";
                text = "在无线调试页点「使用配对码配对设备」，下拉通知栏点下方「输入配对码」填 6 位数字即可，不用填端口";
                break;
            case WAITING_PAIR_PORT:
                title = "已收到配对码";
                text = assistant.getMessage();
                break;
            case PAIRING:
                title = "正在配对无线调试…";
                text = assistant.getMessage();
                break;
            case WAITING_CONNECT_PORT:
                title = "配对成功，正在查找连接端口…";
                text = assistant.getMessage();
                break;
            case CONNECTING:
                title = "正在连接无线调试…";
                text = assistant.getMessage();
                break;
            case CONNECTING_WAIT_PORT:
                title = "正在查找无线调试端口…";
                text = assistant.getMessage();
                break;
            default:
                title = "LanMirror 无线调试配对";
                text = "准备中…";
                break;
        }
        if (TextUtils.isEmpty(text)) text = title;

        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (s == PairingAssistant.State.ERROR) {
            open.putExtra(MainActivity.EXTRA_OPEN_MANUAL, true);
        }
        PendingIntent contentIntent = PendingIntent.getActivity(this, REQ_CONTENT, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_cast)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setOngoing(!connected)
                .setAutoCancel(connected)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setColor(0xFF0E8F72)
                .setContentIntent(contentIntent);
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }

        if (connected) {
            return b.build();
        }

        if (s == PairingAssistant.State.ERROR) {
            if (assistant.isNeedPair() && !assistant.hasPairedThisRun()) {
                b.addAction(buildReplyAction());
                b.addAction(buildSettingsAction());
            } else {
                b.addAction(buildServiceAction(ACTION_RETRY, REQ_RETRY, "重试"));
                b.addAction(buildServiceAction(ACTION_REPAIR, REQ_REPAIR, "重新配对"));
            }
            b.addAction(buildServiceAction(ACTION_STOP, REQ_CANCEL, "取消"));
            return b.build();
        }

        if (s == PairingAssistant.State.WAITING_CODE) {
            b.addAction(buildReplyAction());
            b.addAction(buildSettingsAction());
            b.addAction(buildServiceAction(ACTION_STOP, REQ_CANCEL, "取消"));
        } else if (s == PairingAssistant.State.WAITING_PAIR_PORT
                || s == PairingAssistant.State.CONNECTING_WAIT_PORT) {
            b.addAction(buildSettingsAction());
            b.addAction(buildServiceAction(ACTION_STOP, REQ_CANCEL, "取消"));
        } else {
            b.addAction(buildServiceAction(ACTION_STOP, REQ_CANCEL, "取消"));
        }
        return b.build();
    }

    private Notification.Action buildReplyAction() {
        RemoteInput remoteInput = new RemoteInput.Builder(PairingReplyReceiver.KEY_CODE)
                .setLabel("输入 6 位配对码")
                .build();
        Intent replyIntent = new Intent(this, PairingReplyReceiver.class)
                .setAction(PairingReplyReceiver.ACTION_REPLY);
        PendingIntent replyPending = PendingIntent.getBroadcast(this, REQ_REPLY, replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
        Notification.Action.Builder builder = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_cast),
                "输入配对码", replyPending);
        builder.addRemoteInput(remoteInput);
        return builder.build();
    }

    private Notification.Action buildSettingsAction() {
        Intent settings = SettingsHelper.wirelessDebuggingSettingsIntent(this);
        PendingIntent pi = PendingIntent.getActivity(this, REQ_SETTINGS, settings,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_cast),
                "无线调试", pi).build();
    }

    private Notification.Action buildServiceAction(String action, int requestCode, String label) {
        Intent i = new Intent(this, PairingService.class).setAction(action);
        PendingIntent pi = PendingIntent.getService(this, requestCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_cast),
                label, pi).build();
    }
}
