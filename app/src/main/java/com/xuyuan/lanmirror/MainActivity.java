package com.xuyuan.lanmirror;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.app.ApplicationExitInfo;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

public class MainActivity extends Activity implements CastState.Listener, PairingAssistant.Listener {

    private static final int REQ_NOTIFICATIONS = 1002;
    private static final int REQ_PROJECTION = 1004;
    private TextView[] tabBtns;
    private View setupCardView;
    private View stepsCardView;
    private LinearLayout compatCard;
    private TextView accStateText;
    static final String EXTRA_AUTO_START = "lanmirror_auto_start";
    static final String EXTRA_OPEN_MANUAL = "lanmirror_open_manual";
    private static final String PREF_ADB_HOST = "adb_host";
    private static final String PREF_ADB_PORT = "adb_port";
    private static final String PREF_ADB_PAIRED = "adb_paired";

    private static final int C_BG = 0xFFF3F6F9;
    private static final int C_TEXT = 0xFF101828;
    private static final int C_SUB = 0xFF667085;
    private static final int C_MUTED = 0xFF98A2B3;
    private static final int C_LINE = 0xFFEEF2F6;
    private static final int C_ACCENT = 0xFF0E8F72;

    private float density;
    private SharedPreferences prefs;
    private ScrollView scrollView;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private View statusDot;
    private TextView statusText;
    private TextView heroTitle;
    private TextView heroDesc;
    private TextView heroNote;
    private TextView primaryBtn;

    private LinearLayout accessCard;
    private TextView accessStateText;
    private TextView urlText;
    private TextView copyBtn;
    private TextView statsText;

    private TextView wdSubtitle;
    private TextView wdBtn;

    private volatile AdbClient adbClient;
    private volatile boolean adbInitializing = false;
    private volatile String adbStatus = "";
    private volatile boolean connecting = false;
    private AdbDiscovery discovery;
    private volatile String discoveredHost = "";
    private volatile int discoveredPairPort = 0;
    private volatile int discoveredConnectPort = 0;
    private String lastAutoConnectKey = "";
    private long lastAutoConnectMs = 0L;

    private AlertDialog pairDialog;
    private EditText pairPortInput;
    private EditText connectPortInput;
    private EditText codeInput;
    private TextView pairHintText;
    private TextView pairProgressText;

    private boolean lastRunning = false;
    private String lastShownError = null;
    private boolean exitInfoChecked = false;

    private boolean pendingOpenManual = false;
    private Runnable afterNotifPermission = null;
    private Runnable afterNotifFallback = null;
    private long quickFlowLaunchAt = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        density = getResources().getDisplayMetrics().density;
        prefs = getSharedPreferences("lanmirror_prefs", MODE_PRIVATE);
        // v4.2: 新版本首次进入自动落在兼容模式；之后尊重用户手动切换。
        if (!prefs.getBoolean("capture_mode_default_projection_v1", false)) {
            prefs.edit()
                    .putString("capture_mode_pref", "projection")
                    .putBoolean("capture_mode_default_projection_v1", true)
                    .apply();
        }
        configureWindow();
        setContentView(buildUi());
        refreshModeChips();
        ensureAdbClient(null);
        handleLaunchIntent(getIntent());
    }

    // ---------------------------------------------------------------------
    // ADB client / wireless debugging discovery
    // ---------------------------------------------------------------------

    private final List<Runnable> adbReadyCallbacks = new ArrayList<>();

    private void ensureAdbClient(final Runnable onReady) {
        AdbClient local = adbClient;
        if (local != null) {
            if (onReady != null) onReady.run();
            return;
        }
        boolean startThread = false;
        synchronized (adbReadyCallbacks) {
            if (onReady != null) adbReadyCallbacks.add(onReady);
            if (!adbInitializing) {
                adbInitializing = true;
                startThread = true;
            }
        }
        if (!startThread) return;
        Thread t = new Thread(() -> {
            try {
                adbClient = AdbClient.getInstance(MainActivity.this);
                adbStatus = "";
            } catch (Throwable e) {
                adbStatus = "ADB 初始化失败：" + safeMessage(e);
            } finally {
                adbInitializing = false;
            }
            final List<Runnable> callbacks = new ArrayList<>();
            synchronized (adbReadyCallbacks) {
                callbacks.addAll(adbReadyCallbacks);
                adbReadyCallbacks.clear();
            }
            ui.post(() -> {
                for (Runnable r : callbacks) {
                    try {
                        r.run();
                    } catch (Throwable ignored) {
                    }
                }
                refreshWirelessUi();
                render(CastState.get());
            });
        }, "LanMirror-AdbInit");
        t.setDaemon(true);
        t.start();
    }

    private boolean isAdbConnected() {
        AdbClient c = adbClient;
        return c != null && c.isConnected();
    }

    private void startDiscovery() {
        if (discovery != null) return;
        discovery = new AdbDiscovery(this, new AdbDiscovery.Callback() {
            @Override
            public void onPairingService(String host, int port) {
                discoveredHost = host;
                discoveredPairPort = port;
                ui.post(() -> {
                    if (pairPortInput != null && TextUtils.isEmpty(pairPortInput.getText())) {
                        pairPortInput.setText(String.valueOf(port));
                    }
                    updatePairHint();
                    refreshWirelessUi();
                });
            }

            @Override
            public void onConnectService(String host, int port) {
                discoveredHost = host;
                discoveredConnectPort = port;
                ui.post(() -> {
                    if (connectPortInput != null && TextUtils.isEmpty(connectPortInput.getText())) {
                        connectPortInput.setText(String.valueOf(port));
                    }
                    updatePairHint();
                    refreshWirelessUi();
                });
                maybeAutoConnectKnownPaired(host, port);
            }
        });
        discovery.start();
    }

    private void stopDiscovery() {
        if (discovery != null) {
            discovery.stop();
            discovery = null;
        }
    }

    private void maybeAutoConnectKnownPaired(String host, int port) {
        if (!prefs.getBoolean(PREF_ADB_PAIRED, false)) return;
        if (PairingAssistant.get(this).isActive()) return;
        if (SystemClock.elapsedRealtime() - quickFlowLaunchAt < 4000L) return;
        CastState.Snapshot cs = CastState.get();
        if (isAdbConnected() || connecting || cs.running || cs.starting) return;
        String key = host + ":" + port;
        long now = SystemClock.elapsedRealtime();
        if (key.equals(lastAutoConnectKey) && now - lastAutoConnectMs < 8000L) return;
        lastAutoConnectKey = key;
        lastAutoConnectMs = now;
        connectTo(host, port, false);
    }

    private void tryAutoConnectSaved() {
        if (PairingAssistant.get(this).isActive()) return;
        if (SystemClock.elapsedRealtime() - quickFlowLaunchAt < 4000L) return;
        CastState.Snapshot cs = CastState.get();
        if (isAdbConnected() || connecting || cs.running || cs.starting) return;
        String host = prefs.getString(PREF_ADB_HOST, "");
        int port = prefs.getInt(PREF_ADB_PORT, 0);
        if (host.isEmpty() || port <= 0 || port > 65535) return;
        String key = host + ":" + port;
        long now = SystemClock.elapsedRealtime();
        if (key.equals(lastAutoConnectKey) && now - lastAutoConnectMs < 8000L) return;
        lastAutoConnectKey = key;
        lastAutoConnectMs = now;
        connectTo(host, port, false);
    }

    private void connectTo(final String host, final int port, final boolean showToast) {
        if (connecting) return;
        if (adbClient == null) {
            ensureAdbClient(() -> {
                if (adbClient != null) {
                    connectTo(host, port, showToast);
                } else {
                    adbStatus = "ADB 初始化失败";
                    refreshWirelessUi();
                    if (showToast) {
                        Toast.makeText(this, "ADB 初始化失败：" + adbStatus, Toast.LENGTH_LONG).show();
                    }
                }
            });
            return;
        }
        connecting = true;
        adbStatus = "正在连接 " + host + ":" + port + "…";
        refreshWirelessUi();
        runOnUiThread(() -> setPairProgress("正在连接无线调试端口 " + port + "…"));
        Thread t = new Thread(() -> {
            String error = null;
            try {
                adbClient.connect(host, port);
                prefs.edit().putString(PREF_ADB_HOST, host).putInt(PREF_ADB_PORT, port).apply();
                adbStatus = "已连接 " + host + ":" + port;
            } catch (Throwable e) {
                error = friendlyAdbError(e);
                adbStatus = "连接失败：" + error;
            }
            final String err = error;
            ui.post(() -> {
                connecting = false;
                refreshWirelessUi();
                render(CastState.get());
                if (err == null) {
                    if (showToast) {
                        Toast.makeText(this, "无线调试已连接，点「一键开始投屏」即可", Toast.LENGTH_SHORT).show();
                    }
                    if (pairDialog != null && pairDialog.isShowing() && !"pairing".equals(pairStage)) {
                        dismissPairDialog();
                    }
                    setPairProgress("");
                    maybeAutoStartOnce();
                } else {
                    setPairProgress("连接失败：" + err);
                    if (showToast) Toast.makeText(this, "连接失败：" + err, Toast.LENGTH_LONG).show();
                }
                if (pairDialog != null && pairDialog.isShowing()) updatePairHint();
            });
        }, "LanMirror-AdbConnect");
        t.setDaemon(true);
        t.start();
    }

    private volatile String pairStage = "";

    private void refreshWirelessUi() {
        if (wdSubtitle == null || wdBtn == null) return;
        PairingAssistant pa = PairingAssistant.get(this);
        if (isAdbConnected()) {
            String host = prefs.getString(PREF_ADB_HOST, "");
            int port = prefs.getInt(PREF_ADB_PORT, 0);
            wdSubtitle.setText("已连接无线调试"
                    + (host.isEmpty() ? "" : "（" + host + ":" + port + "）")
                    + "：系统级全屏采集，通知栏、控制中心、顶部状态栏和导航栏完整可见。");
            wdSubtitle.setTextColor(C_SUB);
            wdBtn.setText("已连接");
            wdBtn.setTextColor(0xFF667085);
            wdBtn.setBackground(pressable(solidBg(0xFFEEF2F6, 12), 0x22000000));
            wdBtn.setEnabled(false);
            wdBtn.setAlpha(1f);
            return;
        }
        if (pa.isActive()) {
            PairingAssistant.State st = pa.getState();
            wdSubtitle.setText(pa.getMessage());
            if (st == PairingAssistant.State.ERROR) {
                wdSubtitle.setTextColor(0xFFB54708);
                wdBtn.setText("重试");
                wdBtn.setTextColor(Color.WHITE);
                wdBtn.setBackground(pressable(solidBg(C_ACCENT, 12), 0x33FFFFFF));
                wdBtn.setEnabled(true);
                wdBtn.setAlpha(1f);
            } else {
                wdSubtitle.setTextColor(C_ACCENT);
                wdBtn.setText(st == PairingAssistant.State.CONNECTING ? "连接中" : "处理中");
                wdBtn.setTextColor(0xFF667085);
                wdBtn.setBackground(pressable(solidBg(0xFFEEF2F6, 12), 0x22000000));
                wdBtn.setEnabled(false);
                wdBtn.setAlpha(1f);
            }
            return;
        }
        if (!prefs.getBoolean(PREF_ADB_PAIRED, false)) {
            wdSubtitle.setText("点「一键配对」，在通知栏输入 6 位配对码即可。"
                    + (adbStatus.isEmpty() ? "" : "（" + adbStatus + "）"));
            wdSubtitle.setTextColor(0xFFB54708);
            wdBtn.setText("一键配对");
            wdBtn.setTextColor(Color.WHITE);
            wdBtn.setBackground(pressable(solidBg(C_ACCENT, 12), 0x33FFFFFF));
            wdBtn.setEnabled(true);
            wdBtn.setAlpha(1f);
        } else {
            wdSubtitle.setText("无线调试未连接：点「连接」或「打开无线调试」。"
                    + (adbStatus.isEmpty() ? "" : "（" + adbStatus + "）"));
            wdSubtitle.setTextColor(0xFFB54708);
            wdBtn.setText("连接");
            wdBtn.setTextColor(Color.WHITE);
            wdBtn.setBackground(pressable(solidBg(C_ACCENT, 12), 0x33FFFFFF));
            wdBtn.setEnabled(true);
            wdBtn.setAlpha(1f);
        }
    }

    private boolean isConnectingOrStarting() {
        if (connecting) return true;
        CastState.Snapshot cs = CastState.get();
        return cs.running || cs.starting;
    }

    private void onWirelessButtonClicked() {
        if (isAdbConnected()) return;
        PairingAssistant pa = PairingAssistant.get(this);
        if (pa.isActive() && pa.getState() != PairingAssistant.State.ERROR) {
            Toast.makeText(this,
                    "请按通知栏提示输入配对码；若已离开无线调试页，点下方「打开无线调试」重新打开",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (pa.isActive()) {
            PairingAssistant.get(this).stop();
        }
        boolean autoStart = prefs.getBoolean(PairingAssistant.PREF_AUTO_START_ONCE, false);
        ensureNotificationPermissionThen(() -> beginQuickFlow(autoStart), () -> showPairDialog());
    }

    // ---------------------------------------------------------------------
    // Pairing dialog
    // ---------------------------------------------------------------------

    private EditText makeInput(String hint, int inputType) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setHintTextColor(C_MUTED);
        input.setTextColor(C_TEXT);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        input.setInputType(inputType);
        input.setSingleLine(true);
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        input.setBackground(strokeBg(0xFFF9FAFB, 10, 0xFFD0D5DD, 1));
        return input;
    }

    private TextView makeFieldLabel(String text) {
        TextView label = textView(text, 12, C_SUB, true);
        label.setPadding(dp(2), dp(10), 0, dp(4));
        return label;
    }

    private void showPairDialog() {
        if (pairDialog != null && pairDialog.isShowing()) return;
        PairingAssistant.get(this).stop();
        startDiscovery();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(4), dp(22), dp(8));

        TextView intro = textView(
                "通常不用手动填写：主界面点「一键配对」，按提示打开无线调试，在通知栏直接输入 6 位配对码即可。只有自动识别失败时才在这里补充端口，已识别到的会自动填好。",
                12.5f, C_SUB, false);
        intro.setLineSpacing(dp(2), 1.0f);
        box.addView(intro);

        pairHintText = textView("", 12, C_ACCENT, true);
        pairHintText.setLineSpacing(dp(2), 1.0f);
        box.addView(pairHintText, lpTop(MATCH_PARENT, WRAP_CONTENT, 8));

        box.addView(makeFieldLabel("6 位配对码（无线调试弹窗中显示）"));
        codeInput = makeInput("例如 123456", InputType.TYPE_CLASS_NUMBER);
        codeInput.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(6)});
        String pendingCode = prefs.getString(PairingAssistant.PREF_PENDING_CODE, "");
        if (pendingCode != null && pendingCode.matches("[0-9]{6}")) {
            codeInput.setText(pendingCode);
        }
        box.addView(codeInput, lp(MATCH_PARENT, WRAP_CONTENT));

        box.addView(makeFieldLabel("配对端口（配对码弹窗中的端口）"));
        pairPortInput = makeInput("自动识别，也可手填", InputType.TYPE_CLASS_NUMBER);
        pairPortInput.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(5)});
        if (discoveredPairPort > 0) pairPortInput.setText(String.valueOf(discoveredPairPort));
        box.addView(pairPortInput, lp(MATCH_PARENT, WRAP_CONTENT));

        box.addView(makeFieldLabel("连接端口（无线调试主页「IP 地址和端口」）"));
        connectPortInput = makeInput("自动识别，也可手填", InputType.TYPE_CLASS_NUMBER);
        connectPortInput.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(5)});
        if (discoveredConnectPort > 0) {
            connectPortInput.setText(String.valueOf(discoveredConnectPort));
        } else if (prefs.getBoolean(PREF_ADB_PAIRED, false)) {
            int saved = prefs.getInt(PREF_ADB_PORT, 0);
            if (saved > 0) connectPortInput.setText(String.valueOf(saved));
        }
        box.addView(connectPortInput, lp(MATCH_PARENT, WRAP_CONTENT));

        pairProgressText = textView("", 12, 0xFFB54708, true);
        pairProgressText.setLineSpacing(dp(2), 1.0f);
        box.addView(pairProgressText, lpTop(MATCH_PARENT, WRAP_CONTENT, 10));

        updatePairHint();

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("手动配对 / 连接")
                .setView(box)
                .setPositiveButton("配对并连接", null)
                .setNeutralButton("仅连接", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> pairAndConnect());
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v -> connectOnlyClicked());
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener(v -> {
                if (!connecting) dialog.dismiss();
            });
        });
        dialog.setOnDismissListener(d -> {
            if (pairDialog == d) {
                pairDialog = null;
                pairPortInput = null;
                connectPortInput = null;
                codeInput = null;
                pairHintText = null;
                pairProgressText = null;
            }
            stopDiscovery();
        });
        pairDialog = dialog;
        dialog.show();
    }

    private void dismissPairDialog() {
        if (pairDialog != null) {
            try {
                pairDialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    private void updatePairHint() {
        if (pairHintText == null) return;
        String ip = discoveredHost;
        if (ip == null || ip.isEmpty()) ip = AdbDiscovery.primaryLocalIpv4();
        if (ip == null || ip.isEmpty()) ip = "127.0.0.1";
        StringBuilder sb = new StringBuilder();
        sb.append("本机 IP：").append(ip);
        if (discoveredPairPort > 0) {
            sb.append(" · 配对端口 ").append(discoveredPairPort).append("（已识别）");
        } else {
            sb.append(" · 正在识别配对端口，可手填");
        }
        if (discoveredConnectPort > 0) {
            sb.append("\n连接端口 ").append(discoveredConnectPort).append("（已识别）");
        } else {
            sb.append("\n未识别到连接端口：按「IP 地址和端口」冒号后的数字填写");
        }
        if (pairProgressText != null && pairProgressText.getText().length() == 0) {
            // keep hint concise
        }
        pairHintText.setText(sb.toString());
    }

    private void setPairProgress(String text) {
        if (pairProgressText != null) {
            pairProgressText.setText(text == null ? "" : text);
        }
    }

    private String resolvePairHost() {
        String host = discoveredHost;
        if (host == null || host.isEmpty()) host = AdbDiscovery.primaryLocalIpv4();
        if (host == null || host.isEmpty()) host = "127.0.0.1";
        return host;
    }

    private int parsePort(EditText input) {
        if (input == null) return 0;
        String s = input.getText() == null ? "" : input.getText().toString().trim();
        if (s.isEmpty()) return 0;
        try {
            int p = Integer.parseInt(s);
            return (p > 0 && p <= 65535) ? p : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private void pairAndConnect() {
        if (connecting) return;
        if (adbClient == null) {
            setPairProgress("ADB 密钥正在初始化，请稍后重试");
            ensureAdbClient(null);
            return;
        }
        final String host = resolvePairHost();
        final int pairPort = parsePort(pairPortInput);
        if (pairPort <= 0) {
            setPairProgress("请填写正确的配对端口（1-65535）");
            return;
        }
        int connPort = parsePort(connectPortInput);
        if (connPort == 0) {
            connPort = discoveredConnectPort;
            if (connPort > 0 && connectPortInput != null) {
                connectPortInput.setText(String.valueOf(connPort));
            }
        }
        if (connPort < 0) {
            setPairProgress("连接端口格式不正确（1-65535）");
            return;
        }
        final int initialConnectPort = connPort;
        final String code = codeInput == null || codeInput.getText() == null
                ? "" : codeInput.getText().toString().trim();
        if (!code.matches("[0-9]{6}")) {
            setPairProgress("请输入无线调试弹窗中的 6 位配对码");
            return;
        }
        connecting = true;
        pairStage = "pairing";
        setPairProgress("正在配对 " + host + ":" + pairPort + " …");
        refreshWirelessUi();
        Thread t = new Thread(() -> {
            String error = null;
            boolean paired = false;
            boolean missingPort = false;
            try {
                adbClient.pairDevice(host, pairPort, code);
                paired = true;
                prefs.edit().putBoolean(PREF_ADB_PAIRED, true)
                        .putString(PairingAssistant.PREF_PENDING_CODE, "").apply();
                int cp = initialConnectPort > 0 ? initialConnectPort : discoveredConnectPort;
                long waitUntil = SystemClock.elapsedRealtime() + 2500L;
                while (cp <= 0 && SystemClock.elapsedRealtime() < waitUntil) {
                    Thread.sleep(150);
                    cp = discoveredConnectPort;
                }
                if (cp <= 0) {
                    missingPort = true;
                    adbStatus = "配对成功，等待填写连接端口";
                } else {
                    final int chosen = cp;
                    runOnUiThread(() -> {
                        if (connectPortInput != null && TextUtils.isEmpty(connectPortInput.getText())) {
                            connectPortInput.setText(String.valueOf(chosen));
                        }
                        setPairProgress("配对成功，正在连接 " + host + ":" + chosen + " …");
                    });
                    adbClient.connect(host, chosen);
                    prefs.edit().putString(PREF_ADB_HOST, host).putInt(PREF_ADB_PORT, chosen).apply();
                    adbStatus = "已连接 " + host + ":" + chosen;
                }
            } catch (Throwable e) {
                error = friendlyAdbError(e);
                adbStatus = (paired ? "连接失败：" : "配对失败：") + error;
            }
            final String err = error;
            final boolean didPair = paired;
            final boolean needPort = missingPort;
            pairStage = "";
            ui.post(() -> {
                connecting = false;
                if (err == null && !needPort) {
                    dismissPairDialog();
                    Toast.makeText(this, "无线调试已连接，点「一键开始投屏」即可", Toast.LENGTH_LONG).show();
                    maybeAutoStartOnce();
                } else if (err == null) {
                    setPairProgress("配对成功！请在无线调试主页「IP 地址和端口」冒号后的数字填入「连接端口」，再点「仅连接」");
                } else {
                    setPairProgress((didPair ? "配对成功但连接失败：" : "配对失败：") + err
                            + (didPair ? "（可检查连接端口后点「仅连接」重试）" : ""));
                }
                refreshWirelessUi();
                render(CastState.get());
                if (pairDialog != null && pairDialog.isShowing()) updatePairHint();
            });
        }, "LanMirror-AdbPair");
        t.setDaemon(true);
        t.start();
    }

    private void connectOnlyClicked() {
        if (connecting) return;
        if (adbClient == null) {
            setPairProgress("ADB 密钥正在初始化，请稍后重试");
            ensureAdbClient(null);
            return;
        }
        int port = parsePort(connectPortInput);
        if (port == 0) port = discoveredConnectPort;
        if (port == 0) port = prefs.getInt(PREF_ADB_PORT, 0);
        if (port <= 0) {
            setPairProgress("请填写正确的连接端口（无线调试主页「IP 地址和端口」中的端口）");
            return;
        }
        final String host = resolvePairHost();
        final int connectPort = port;
        connecting = true;
        pairStage = "connecting";
        setPairProgress("正在连接 " + host + ":" + connectPort + " …");
        refreshWirelessUi();
        Thread t = new Thread(() -> {
            String error = null;
            try {
                adbClient.connect(host, connectPort);
                prefs.edit().putString(PREF_ADB_HOST, host).putInt(PREF_ADB_PORT, connectPort).apply();
                adbStatus = "已连接 " + host + ":" + connectPort;
            } catch (Throwable e) {
                error = friendlyAdbError(e);
                adbStatus = "连接失败：" + error;
            }
            final String err = error;
            pairStage = "";
            ui.post(() -> {
                connecting = false;
                if (err == null) {
                    dismissPairDialog();
                    Toast.makeText(this, "无线调试已连接，点「一键开始投屏」即可", Toast.LENGTH_LONG).show();
                    maybeAutoStartOnce();
                } else {
                    setPairProgress("连接失败：" + err);
                }
                refreshWirelessUi();
                render(CastState.get());
                if (pairDialog != null && pairDialog.isShowing()) updatePairHint();
            });
        }, "LanMirror-AdbConnectOnly");
        t.setDaemon(true);
        t.start();
    }

    private static String friendlyAdbError(Throwable t) {
        String raw = safeMessage(t);
        String low = raw.toLowerCase(Locale.ROOT);
        if (low.contains("password") || low.contains("auth") || low.contains("pair")
                || low.contains("spake") || low.contains("signature") || low.contains("verification")) {
            return "配对码错误或已过期，请在手机上重新打开「使用配对码配对设备」后再试（" + raw + "）";
        }
        if (low.contains("timeout") || low.contains("timed out")) {
            return "连接超时，请确认系统「无线调试」开关已打开（" + raw + "）";
        }
        if (low.contains("refused") || low.contains("connect")) {
            return "无法连接端口，请确认端口和无线调试开关（" + raw + "）";
        }
        return raw;
    }

    // ---------------------------------------------------------------------
    // Window / layout helpers
    // ---------------------------------------------------------------------

    private void configureWindow() {
        Window window = getWindow();
        window.setStatusBarColor(C_BG);
        window.setNavigationBarColor(Color.WHITE);
        int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= 26) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        window.getDecorView().setSystemUiVisibility(flags);
    }

    private int dp(float value) {
        return Math.round(value * density);
    }

    private String currentMode() {
        String cur = prefs.getString("capture_mode_pref", "projection");
        // Default to compatibility mode; legacy/empty values must not leave
        // both management panels expanded on a fresh launch.
        if (!"scrcpy".equals(cur) && !"projection".equals(cur)) {
            cur = "projection";
            prefs.edit().putString("capture_mode_pref", cur).apply();
        }
        return cur;
    }

    private void refreshModeChips() {
        if (tabBtns == null) return;
        String cur = currentMode();
        String[] vals = {"scrcpy", "projection"};
        for (int i = 0; i < tabBtns.length; i++) {
            boolean on = vals[i].equals(cur);
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(14));
            g.setColor(on ? 0xFF0E8F72 : 0xFFE8EDF3);
            tabBtns[i].setBackground(g);
            tabBtns[i].setTextColor(on ? 0xFFFFFFFF : C_SUB);
        }
        boolean scrcpy = "scrcpy".equals(cur);
        if (setupCardView != null) setupCardView.setVisibility(scrcpy ? View.VISIBLE : View.GONE);
        if (stepsCardView != null) stepsCardView.setVisibility(scrcpy ? View.VISIBLE : View.GONE);
        if (compatCard != null) compatCard.setVisibility(scrcpy ? View.GONE : View.VISIBLE);
        refreshCompatStatus();
    }

    private void refreshCompatStatus() {
        if (accStateText == null) return;
        boolean on = RemoteControlService.isReady();
        accStateText.setText(on ? "● 已开启" : "● 未开启");
        accStateText.setTextColor(on ? C_ACCENT : 0xFFD97706);
    }

    private View buildTabBar() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[] vals = {"scrcpy", "projection"};
        String[] labels = {"增强模式", "兼容模式"};
        tabBtns = new TextView[2];
        for (int i = 0; i < 2; i++) {
            final String mv = vals[i];
            TextView t = textView(labels[i], 14f, C_SUB, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(10), dp(11), dp(10), dp(11));
            t.setOnClickListener(v -> {
                prefs.edit().putString("capture_mode_pref", mv).apply();
                refreshModeChips();
                render(CastState.get());
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
            lp.leftMargin = dp(4);
            lp.rightMargin = dp(4);
            tabBtns[i] = t;
            row.addView(t, lp);
        }
        return row;
    }

    private View buildCompatCard() {
        compatCard = card();
        compatCard.setBackground(solidBg(Color.WHITE, 24));
        compatCard.addView(textView("兼容模式管理", 15.5f, C_TEXT, true));
        TextView desc = textView("录屏采集通道：不需要无线调试配对。点开始后允许一次系统录屏权限；浏览器不支持 MSE 时自动降级 MJPEG。", 11.5f, C_SUB, false);
        desc.setLineSpacing(dp(2), 1.0f);
        compatCard.addView(desc, lpTop(MATCH_PARENT, WRAP_CONTENT, 6));
        LinearLayout accRow = new LinearLayout(this);
        accRow.setOrientation(LinearLayout.HORIZONTAL);
        accRow.setGravity(Gravity.CENTER_VERTICAL);
        accRow.addView(textView("遥控无障碍服务", 12.5f, C_TEXT, true), lpWeight(0, WRAP_CONTENT, 0, 1f));
        accStateText = textView("● 未开启", 11.5f, 0xFFD97706, true);
        accRow.addView(accStateText);
        TextView goBtn = textView("去开启", 12f, C_ACCENT, true);
        goBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        goBtn.setBackground(solidBg(0xFFE6F4EF, 12));
        goBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Throwable t) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS));
                } catch (Throwable ignored) {
                }
            }
        });
        accRow.addView(goBtn, lpLeft(WRAP_CONTENT, WRAP_CONTENT, 8));
        compatCard.addView(accRow, lpTop(MATCH_PARENT, WRAP_CONTENT, 10));
        TextView accNote = textView("在系统列表里找到「局域网投屏远程控制」并允许；开启后电脑端点击 / 滑动 / 三键 / 键盘才可用，未开启只能看画面。", 11f, C_MUTED, false);
        accNote.setLineSpacing(dp(2), 1.0f);
        compatCard.addView(accNote, lpTop(MATCH_PARENT, WRAP_CONTENT, 6));
        return compatCard;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                CastState.markStarting();
                Intent service = new Intent(this, CastService.class)
                        .setAction(CastService.ACTION_START)
                        .putExtra(CastService.EXTRA_CAPTURE_MODE, CastService.CAPTURE_MODE_PROJECTION)
                        .putExtra(CastService.EXTRA_RESULT_CODE, resultCode)
                        .putExtra(CastService.EXTRA_RESULT_DATA, data);
                try {
                    startForegroundService(service);
                } catch (Throwable t) {
                    CastState.markStopped("无法启动投屏服务：" + t.getMessage());
                }
            } else {
                CastState.markStopped("已取消录屏授权，未开始投屏");
            }
        }
    }

    private TextView textView(String text, float sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    private GradientDrawable solidBg(int color, float radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radiusDp));
        return drawable;
    }

    private GradientDrawable strokeBg(int fillColor, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable drawable = solidBg(fillColor, radiusDp);
        drawable.setStroke(dp(strokeDp), strokeColor);
        return drawable;
    }

    private GradientDrawable gradientBg(int startColor, int endColor, float radiusDp,
                                        GradientDrawable.Orientation orientation) {
        GradientDrawable drawable = new GradientDrawable(orientation,
                new int[]{startColor, endColor});
        drawable.setCornerRadius(dp(radiusDp));
        return drawable;
    }

    private Drawable pressable(Drawable base, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), base, null);
    }

    private TextView button(String label, float sizeSp, int textColor, Drawable background,
                            int rippleColor) {
        TextView button = textView(label, sizeSp, textColor, true);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(14), dp(10), dp(14), dp(10));
        button.setBackground(pressable(background, rippleColor));
        button.setClickable(true);
        button.setFocusable(true);
        return button;
    }

    private LinearLayout.LayoutParams lp(int width, int height) {
        return new LinearLayout.LayoutParams(width, height);
    }

    private LinearLayout.LayoutParams lpTop(int width, int height, float topDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height);
        params.topMargin = dp(topDp);
        return params;
    }

    private LinearLayout.LayoutParams lpLeft(int width, int height, float leftDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height);
        params.leftMargin = dp(leftDp);
        return params;
    }

    private LinearLayout.LayoutParams lpWeight(int width, int height, float leftDp, float weight) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height);
        if (leftDp != 0f) params.leftMargin = dp(leftDp);
        params.weight = weight;
        return params;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        card.setBackground(solidBg(Color.WHITE, 24));
        card.setElevation(dp(1.2f));
        return card;
    }

    private View divider() {
        View divider = new View(this);
        divider.setBackgroundColor(C_LINE);
        LinearLayout.LayoutParams params = lp(MATCH_PARENT, dp(1));
        params.topMargin = dp(14);
        params.bottomMargin = dp(14);
        divider.setLayoutParams(params);
        return divider;
    }

    // ---------------------------------------------------------------------
    // UI
    // ---------------------------------------------------------------------

    private View buildUi() {
        scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.setClipToPadding(false);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setBackgroundColor(C_BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(12), dp(18), dp(30));

        root.addView(buildHeader());
        root.addView(buildTabBar(), lpTop(MATCH_PARENT, WRAP_CONTENT, 12));
        root.addView(buildHero(), lpTop(MATCH_PARENT, WRAP_CONTENT, 12));
        root.addView(buildCompatCard(), lpTop(MATCH_PARENT, WRAP_CONTENT, 12));
        root.addView(buildAccessCard(), lpTop(MATCH_PARENT, WRAP_CONTENT, 12));
        setupCardView = buildSetupCard();
        root.addView(setupCardView, lpTop(MATCH_PARENT, WRAP_CONTENT, 12));
        stepsCardView = buildStepsCard();
        root.addView(stepsCardView, lpTop(MATCH_PARENT, WRAP_CONTENT, 12));

        TextView footer = textView(
                "仅在可信局域网内使用：投屏开启期间，同一网络内知道地址的设备都能查看并操作手机；不用时请及时停止投屏。",
                11.5f, C_MUTED, false);
        footer.setLineSpacing(dp(2), 1.0f);
        LinearLayout.LayoutParams footerLp = lpTop(MATCH_PARENT, WRAP_CONTENT, 14);
        footerLp.leftMargin = dp(4);
        footerLp.rightMargin = dp(4);
        root.addView(footer, footerLp);

        TextView diagBtn = textView("诊断信息", 12, C_ACCENT, true);
        diagBtn.setGravity(Gravity.CENTER);
        diagBtn.setPadding(dp(10), dp(10), dp(10), dp(10));
        diagBtn.setOnClickListener(v -> showDiagnosticsDialog());
        root.addView(diagBtn, lpTop(MATCH_PARENT, WRAP_CONTENT, 6));

        scrollView.addView(root);
        return scrollView;
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout logo = new FrameLayout(this);
        logo.setBackground(gradientBg(0xFF24C79C, 0xFF0B8B7E, 13,
                GradientDrawable.Orientation.TL_BR));
        TextView mark = textView("投", 18, Color.WHITE, true);
        mark.setGravity(Gravity.CENTER);
        logo.addView(mark, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        header.addView(logo, lp(dp(42), dp(42)));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(textView("局域网投屏", 22, C_TEXT, true));
        TextView tagline = textView("手机一键开启 · 电脑浏览器直接操控", 11.5f, C_SUB, false);
        tagline.setSingleLine(true);
        tagline.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(tagline, lpTop(WRAP_CONTENT, WRAP_CONTENT, 2));
        header.addView(titleCol, lpWeight(0, WRAP_CONTENT, 11, 1f));

        TextView badge = textView("局域网 · 免安装", 10.5f, 0xFF0B7A63, true);
        badge.setPadding(dp(9), dp(5), dp(9), dp(5));
        badge.setBackground(solidBg(0xFFE1F5EF, 20));
        header.addView(badge);
        return header;
    }

    private View buildHero() {
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setPadding(dp(20), dp(18), dp(20), dp(18));
        GradientDrawable background = gradientBg(0xFF152541, 0xFF0B1628, 26,
                GradientDrawable.Orientation.TOP_BOTTOM);
        background.setStroke(dp(1), 0xFF243A5B);
        hero.setBackground(background);
        hero.setElevation(dp(2));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        statusDot = new View(this);
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(0xFF64748B);
        statusDot.setBackground(dot);
        statusRow.addView(statusDot, lp(dp(8), dp(8)));

        statusText = textView("投屏未开启", 12.5f, 0xFFE2E8F0, true);
        statusRow.addView(statusText, lpLeft(WRAP_CONTENT, WRAP_CONTENT, 7));
        statusRow.addView(new View(this), lpWeight(0, 1, 0, 1f));

        TextView chip = textView("同一 Wi-Fi 可用", 10.5f, 0xFFB8D4F0, false);
        chip.setPadding(dp(9), dp(4), dp(9), dp(4));
        chip.setBackground(solidBg(0xFF203553, 20));
        statusRow.addView(chip);
        hero.addView(statusRow);

        heroTitle = textView("一键投屏，电脑即开即看", 25, Color.WHITE, true);
        hero.addView(heroTitle, lpTop(MATCH_PARENT, WRAP_CONTENT, 15));

        heroDesc = textView("", 12.5f, 0xFFA9BCD6, false);
        heroDesc.setLineSpacing(dp(2), 1.0f);
        hero.addView(heroDesc, lpTop(MATCH_PARENT, WRAP_CONTENT, 6));

        primaryBtn = button("●  一键开始投屏", 16.5f, 0xFF04261E,
                gradientBg(0xFF3BD8AB, 0xFF17B38A, 18, GradientDrawable.Orientation.LEFT_RIGHT),
                0x33FFFFFF);
        primaryBtn.setOnClickListener(v -> onPrimaryClicked());
        hero.addView(primaryBtn, lpTop(MATCH_PARENT, dp(54), 18));

        heroNote = textView("", 11, 0xFF8FA6C5, false);
        heroNote.setGravity(Gravity.CENTER);
        heroNote.setLineSpacing(dp(1), 1.0f);
        hero.addView(heroNote, lpTop(MATCH_PARENT, WRAP_CONTENT, 10));
        return hero;
    }

    private View buildAccessCard() {
        accessCard = card();
        accessCard.setVisibility(View.GONE);
        accessCard.setBackground(solidBg(Color.WHITE, 24));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = textView("电脑浏览器访问", 12, C_SUB, true);
        topRow.addView(label, lpWeight(0, WRAP_CONTENT, 0, 1f));
        accessStateText = textView("● 已就绪", 11.5f, C_ACCENT, true);
        topRow.addView(accessStateText);
        accessCard.addView(topRow);

        urlText = textView("", 18, 0xFF0B1B2B, true);
        urlText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        urlText.setTextIsSelectable(true);
        urlText.setLineSpacing(dp(2), 1.0f);
        accessCard.addView(urlText, lpTop(MATCH_PARENT, WRAP_CONTENT, 8));

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        copyBtn = button("复制地址", 12.5f, Color.WHITE, solidBg(C_ACCENT, 12), 0x33FFFFFF);
        copyBtn.setPadding(dp(16), dp(10), dp(16), dp(10));
        copyBtn.setOnClickListener(v -> copyAddress());
        actionRow.addView(copyBtn, lp(WRAP_CONTENT, WRAP_CONTENT));
        statsText = textView("", 12, C_SUB, false);
        statsText.setGravity(Gravity.CENTER_VERTICAL);
        actionRow.addView(statsText, lpWeight(0, WRAP_CONTENT, 12, 1f));
        accessCard.addView(actionRow, lpTop(MATCH_PARENT, WRAP_CONTENT, 12));

        TextView hint = textView(
                "在电脑浏览器地址栏输入上方地址。手机和电脑需连接同一个 Wi-Fi，用手机热点也可以。电脑端「画面设置」可调分辨率、帧率和码率。",
                11.5f, C_MUTED, false);
        hint.setLineSpacing(dp(2), 1.0f);
        accessCard.addView(hint, lpTop(MATCH_PARENT, WRAP_CONTENT, 10));
        return accessCard;
    }

    private View buildSetupCard() {
        LinearLayout card = card();

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(textView("使用前准备", 15.5f, C_TEXT, true),
                lpWeight(0, WRAP_CONTENT, 0, 1f));
        TextView once = textView("配对一次，之后自动直连", 10.5f, C_MUTED, false);
        once.setGravity(Gravity.END);
        titleRow.addView(once);
        card.addView(titleRow);

        // Wireless debugging (on-device ADB) row. No Shizuku required.
        LinearLayout wdRow = new LinearLayout(this);
        wdRow.setOrientation(LinearLayout.HORIZONTAL);
        wdRow.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout wdIcon = new FrameLayout(this);
        wdIcon.setBackground(solidBg(0xFFEEF3FA, 13));
        TextView wdIconText = textView("连", 14, 0xFF3563A8, true);
        wdIconText.setGravity(Gravity.CENTER);
        wdIcon.addView(wdIconText, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        wdRow.addView(wdIcon, lp(dp(40), dp(40)));

        LinearLayout wdCol = new LinearLayout(this);
        wdCol.setOrientation(LinearLayout.VERTICAL);
        wdCol.addView(textView("无线调试直连", 14, C_TEXT, true));
        wdSubtitle = textView("", 11.5f, C_SUB, false);
        wdSubtitle.setLineSpacing(dp(1), 1.0f);
        wdCol.addView(wdSubtitle, lpTop(MATCH_PARENT, WRAP_CONTENT, 3));
        wdRow.addView(wdCol, lpWeight(0, WRAP_CONTENT, 11, 1f));

        wdBtn = button("一键配对", 12, Color.WHITE, solidBg(C_ACCENT, 12), 0x33FFFFFF);
        wdBtn.setPadding(dp(13), dp(9), dp(13), dp(9));
        wdBtn.setOnClickListener(v -> onWirelessButtonClicked());
        wdRow.addView(wdBtn, lpLeft(WRAP_CONTENT, WRAP_CONTENT, 8));
        card.addView(wdRow, lpTop(MATCH_PARENT, WRAP_CONTENT, 14));

        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView openWdBtn = button("打开无线调试", 11.5f, 0xFF0B7A63,
                solidBg(0xFFE7F5F0, 10), 0x22000000);
        openWdBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        openWdBtn.setOnClickListener(v -> openWirelessDebugging());
        quickRow.addView(openWdBtn, lpWeight(0, WRAP_CONTENT, 0, 1f));

        TextView devBtn = button("开发者选项", 11.5f, 0xFF344054,
                strokeBg(Color.WHITE, 10, 0xFFD0D5DD, 1), 0x22000000);
        devBtn.setPadding(dp(8), dp(8), dp(8), dp(8));
        devBtn.setOnClickListener(v -> openDeveloperOptions());
        quickRow.addView(devBtn, lpWeight(0, WRAP_CONTENT, 8, 1f));

        TextView manualLink = textView("手动填写", 11.5f, C_ACCENT, true);
        manualLink.setGravity(Gravity.CENTER);
        manualLink.setPadding(dp(8), dp(8), dp(4), dp(8));
        manualLink.setOnClickListener(v -> showPairDialog());
        quickRow.addView(manualLink, lpLeft(WRAP_CONTENT, WRAP_CONTENT, 4));

        card.addView(quickRow, lpTop(MATCH_PARENT, WRAP_CONTENT, 10));

        card.addView(divider());

        // Background running row
        LinearLayout bgRow = new LinearLayout(this);
        bgRow.setOrientation(LinearLayout.HORIZONTAL);
        bgRow.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout bgIcon = new FrameLayout(this);
        bgIcon.setBackground(solidBg(0xFFEEF3FA, 13));
        TextView bgIconText = textView("后", 14, 0xFF3563A8, true);
        bgIconText.setGravity(Gravity.CENTER);
        bgIcon.addView(bgIconText, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        bgRow.addView(bgIcon, lp(dp(40), dp(40)));

        LinearLayout bgCol = new LinearLayout(this);
        bgCol.setOrientation(LinearLayout.VERTICAL);
        bgCol.addView(textView("保持后台运行", 14, C_TEXT, true));
        TextView bgSubtitle = textView(
                "在应用设置中允许后台运行 / 自启动，避免 ColorOS 在锁屏或切后台后回收投屏服务。",
                11.5f, C_SUB, false);
        bgSubtitle.setLineSpacing(dp(1), 1.0f);
        bgCol.addView(bgSubtitle, lpTop(MATCH_PARENT, WRAP_CONTENT, 3));
        bgRow.addView(bgCol, lpWeight(0, WRAP_CONTENT, 11, 1f));

        TextView bgBtn = button("应用设置", 12, 0xFF344054,
                strokeBg(Color.WHITE, 12, 0xFFD0D5DD, 1), 0x22000000);
        bgBtn.setPadding(dp(13), dp(9), dp(13), dp(9));
        bgBtn.setOnClickListener(v -> openAppSettings());
        bgRow.addView(bgBtn, lpLeft(WRAP_CONTENT, WRAP_CONTENT, 8));
        card.addView(bgRow, lpTop(MATCH_PARENT, WRAP_CONTENT, 14));

        return card;
    }

    private View buildStepsCard() {
        LinearLayout card = card();
        card.addView(textView("三步开始投屏", 15.5f, C_TEXT, true));
        addStep(card, "1", "手机和电脑连同一个 Wi-Fi（手机热点也可以）。点「打开无线调试」，打开开关后点「使用配对码配对设备」。");
        addStep(card, "2", "首次点「一键配对」：按提示允许通知后会自动跳到无线调试页。下拉通知栏，在本应用通知里直接输入 6 位配对码，自动完成配对和连接，不用填端口。");
        addStep(card, "3", "点「一键开始投屏」，电脑浏览器打开显示的地址即可；页面「画面设置」可调分辨率、帧率和码率。");
        return card;
    }

    private void addStep(LinearLayout parent, String number, String content) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(solidBg(0xFFE7F5F0, 12));
        TextView num = textView(number, 11.5f, C_ACCENT, true);
        num.setGravity(Gravity.CENTER);
        badge.addView(num, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        row.addView(badge, lp(dp(24), dp(24)));

        TextView body = textView(content, 12.5f, 0xFF344054, false);
        body.setLineSpacing(dp(2), 1.0f);
        row.addView(body, lpWeight(0, WRAP_CONTENT, 10, 1f));
        parent.addView(row, lpTop(MATCH_PARENT, WRAP_CONTENT, 12));
    }

    // ---------------------------------------------------------------------
    // State rendering
    // ---------------------------------------------------------------------

    @Override
    public void onStateChanged(CastState.Snapshot snapshot) {
        try {
            if (!isFinishing() && !isDestroyed()) {
                render(snapshot);
            }
        } catch (Throwable ignored) {
        }
    }

    private void setPrimaryStyle(String mode) {
        if ("stop".equals(mode)) {
            primaryBtn.setText("■  停止投屏");
            primaryBtn.setTextColor(Color.WHITE);
            primaryBtn.setBackground(pressable(solidBg(0xFF475467, 18), 0x33FFFFFF));
            primaryBtn.setEnabled(true);
            primaryBtn.setAlpha(1f);
        } else if ("starting".equals(mode)) {
            primaryBtn.setText("正在启动…");
            primaryBtn.setTextColor(0xFF04261E);
            primaryBtn.setBackground(pressable(solidBg(0xFF9BE8D2, 18), 0x22FFFFFF));
            primaryBtn.setEnabled(false);
            primaryBtn.setAlpha(0.8f);
        } else {
            primaryBtn.setText("●  一键开始投屏");
            primaryBtn.setTextColor(0xFF04261E);
            primaryBtn.setBackground(pressable(
                    gradientBg(0xFF3BD8AB, 0xFF17B38A, 18, GradientDrawable.Orientation.LEFT_RIGHT),
                    0x33FFFFFF));
            primaryBtn.setEnabled(true);
            primaryBtn.setAlpha(1f);
        }
    }

    private void render(CastState.Snapshot s) {
        if (statusDot == null) return;
        boolean running = s.running;
        boolean starting = s.starting;

        int dotColor = running ? 0xFF34D399 : (starting ? 0xFFFBBF24 : 0xFF64748B);
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(dotColor);
        statusDot.setBackground(dot);
        statusText.setText(running ? "投屏运行中" : (starting ? "正在启动投屏…" : "投屏未开启"));

        boolean adbConnected = isAdbConnected();

        if (running) {
            heroTitle.setText("投屏进行中");
            heroDesc.setText("系统级全屏采集，通知栏 / 控制中心 / 导航栏均可见、可操作。");
            heroNote.setText("");
            setPrimaryStyle("stop");
        } else if (starting) {
            heroTitle.setText("正在准备屏幕画面…");
            heroDesc.setText("scrcpy".equals(currentMode()) ? "正在启动 scrcpy 采集与局域网服务…" : "正在启动录屏采集与局域网服务…");
            heroNote.setText("");
            setPrimaryStyle("starting");
        } else {
            heroTitle.setText("一键投屏，电脑即开即看");
            if ("scrcpy".equals(currentMode())) {
                heroDesc.setText(adbConnected
                        ? "已连接无线调试：点一下直接开始，通知栏、控制中心和导航栏都完整可见，不需要 Shizuku。"
                        : "点一下开始；首次配对只需在通知栏输入一次 6 位配对码，端口自动识别，之后一键直连。电脑端用浏览器打开即可。");
                heroNote.setText(adbConnected
                        ? "使用系统原生物理屏采集与注入，远程控制无需开启无障碍。"
                        : "无需安装 Shizuku：自动识别端口，不用手填 IP / 端口。");
            } else {
                heroDesc.setText("无需无线调试：点开始后允许一次录屏权限，电脑浏览器打开地址即可看画面。");
                heroNote.setText("遥控（点击 / 滑动 / 三键）需在下方开启无障碍；未开启只能看画面。");
            }
            setPrimaryStyle("start");
        }

        refreshCompatStatus();
        accessCard.setVisibility(running ? View.VISIBLE : View.GONE);
        boolean hasUrl = s.url != null && !s.url.isEmpty();
        copyBtn.setEnabled(running && hasUrl);
        copyBtn.setAlpha(copyBtn.isEnabled() ? 1f : 0.45f);
        if (running) {
            if (hasUrl) {
                urlText.setText(s.url);
                urlText.setTextColor(0xFF0B1B2B);
                accessStateText.setText("● 已就绪");
                accessStateText.setTextColor(C_ACCENT);
            } else {
                urlText.setText("未检测到 Wi-Fi 地址");
                urlText.setTextColor(0xFFB54708);
                accessStateText.setText("● 等待 Wi-Fi");
                accessStateText.setTextColor(0xFFB54708);
            }
            String dims = s.frameW > 0 ? (s.frameW + "×" + s.frameH) : "--";
            String fps = s.fps > 0 ? (s.fps + " FPS") : "--";
            statsText.setText("在线 " + s.clients + " 台 · " + dims + " · " + fps);
        }

        refreshWirelessUi();

        if (s.error != null && !s.error.isEmpty()) {
            if (!s.error.equals(lastShownError)) {
                lastShownError = s.error;
                Toast.makeText(this, s.error, Toast.LENGTH_LONG).show();
            }
        } else {
            lastShownError = null;
        }

        if (running && !lastRunning) {
            scrollView.post(() -> scrollView.smoothScrollTo(0, 0));
        }
        lastRunning = running;
    }

    // ---------------------------------------------------------------------
    // Interactions
    // ---------------------------------------------------------------------

    private void ensureNotificationPermissionThen(Runnable grantedAction, Runnable fallbackManual) {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            boolean asked = prefs.getBoolean("asked_notifications", false);
            if (!asked || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                prefs.edit().putBoolean("asked_notifications", true).apply();
                afterNotifPermission = grantedAction;
                afterNotifFallback = fallbackManual;
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        REQ_NOTIFICATIONS);
                return;
            }
            if (fallbackManual != null) {
                Toast.makeText(this, "通知权限未开启，无法在通知栏输入配对码，改用手动填写",
                        Toast.LENGTH_LONG).show();
                fallbackManual.run();
            } else {
                new AlertDialog.Builder(this)
                        .setTitle("需要通知权限")
                        .setMessage("投屏状态通知和通知栏配对都需要通知权限，请在系统设置里允许本应用发送通知。")
                        .setPositiveButton("去设置", (d, w) -> SettingsHelper.openAppNotificationSettings(this))
                        .setNegativeButton("取消", null)
                        .show();
            }
            return;
        }
        grantedAction.run();
    }

    private void onPrimaryClicked() {
        CastState.Snapshot state = CastState.get();
        if (state.running) {
            Intent stop = new Intent(this, CastService.class).setAction(CastService.ACTION_STOP);
            try {
                startService(stop);
            } catch (Throwable t) {
                Toast.makeText(this, "停止失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (state.starting) return;
        ensureNotificationPermissionThen(this::continueStartFlow, null);
    }

    private void continueStartFlow() {
        if (isAdbConnected()) {
            startScrcpyCast();
            return;
        }
        if (adbClient == null) {
            ensureAdbClient(this::continueStartFlow);
            return;
        }
        beginQuickFlow(true);
    }

    /**
     * One-tap flow: foreground pairing notification -> system wireless debugging
     * page -> enter the 6-digit code directly in the notification shade. No
     * notification-listener permission and no manual IP/port fields.
     */
    private void beginQuickFlow(boolean autoStart) {
        if (isAdbConnected()) {
            if (autoStart) startScrcpyCast();
            return;
        }
        PairingAssistant pa = PairingAssistant.get(this);
        if (pa.isActive() && pa.getState() != PairingAssistant.State.ERROR) {
            if (autoStart) {
                prefs.edit().putBoolean(PairingAssistant.PREF_AUTO_START_ONCE, true).apply();
                PairingService.start(this, true, pa.isNeedPair(), discoveredHost,
                        discoveredPairPort, discoveredConnectPort);
            }
            Toast.makeText(this,
                    "请按通知栏里的提示输入 6 位配对码；若已离开无线调试页，可点下方「打开无线调试」",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (pa.isActive()) {
            PairingAssistant.get(this).stop();
        }
        launchQuickFlowNow(autoStart);
    }

    private void launchQuickFlowNow(boolean autoStart) {
        quickFlowLaunchAt = SystemClock.elapsedRealtime();
        boolean needPair = !prefs.getBoolean(PREF_ADB_PAIRED, false);
        PairingService.start(this, autoStart, needPair, discoveredHost,
                discoveredPairPort, discoveredConnectPort);
        // Mark the assistant active immediately so MainActivity's own mDNS
        // auto-connect cannot race with the pairing helper.
        PairingAssistant.get(this).start(autoStart, needPair, discoveredHost,
                discoveredPairPort, discoveredConnectPort);
        ui.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            boolean direct = SettingsHelper.openWirelessDebugging(this);
            if (!direct) {
                Toast.makeText(this, "已打开开发者选项，请点「无线调试」",
                        Toast.LENGTH_LONG).show();
            }
        }, 350L);
    }

    private void maybeAutoStartOnce() {
        if (!prefs.getBoolean(PairingAssistant.PREF_AUTO_START_ONCE, false)) return;
        if (!isAdbConnected()) return;
        CastState.Snapshot st = CastState.get();
        prefs.edit().putBoolean(PairingAssistant.PREF_AUTO_START_ONCE, false).apply();
        if (!st.running && !st.starting) {
            startScrcpyCast();
        }
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent == null) return;
        try {
            if (intent.getBooleanExtra(EXTRA_OPEN_MANUAL, false)) {
                pendingOpenManual = true;
                intent.removeExtra(EXTRA_OPEN_MANUAL);
            }
            if (intent.getBooleanExtra(EXTRA_AUTO_START, false)) {
                prefs.edit().putBoolean(PairingAssistant.PREF_AUTO_START_ONCE, true).apply();
                intent.removeExtra(EXTRA_AUTO_START);
            }
        } catch (Throwable ignored) {
        }
    }

    private void startScrcpyCast() {
        boolean useScrcpy = "scrcpy".equals(currentMode());
        if (!useScrcpy) {
            // Fallback channel: MediaProjection, no wireless debugging needed.
            try {
                android.media.projection.MediaProjectionManager m =
                        (android.media.projection.MediaProjectionManager)
                                getSystemService(MEDIA_PROJECTION_SERVICE);
                startActivityForResult(m.createScreenCaptureIntent(), REQ_PROJECTION);
            } catch (Throwable t) {
                CastState.markStopped("无法启动兼容模式：" + t.getMessage());
            }
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(PairingService.NOTIF_ID);
        } catch (Throwable ignored) {
        }
        CastState.markStarting();
        Intent service = new Intent(this, CastService.class)
                .setAction(CastService.ACTION_START)
                .putExtra(CastService.EXTRA_CAPTURE_MODE, CastService.CAPTURE_MODE_SCRCPY);
        try {
            startForegroundService(service);
        } catch (Throwable t) {
            CastState.markStopped("无法启动投屏服务：" + t.getMessage());
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIFICATIONS) {
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            Runnable action = afterNotifPermission;
            Runnable fallback = afterNotifFallback;
            afterNotifPermission = null;
            afterNotifFallback = null;
            if (granted && action != null) {
                action.run();
            } else if (!granted && fallback != null) {
                Toast.makeText(this, "通知权限未开启，无法在通知栏输入配对码，改用手动填写",
                        Toast.LENGTH_LONG).show();
                fallback.run();
            }
        }
    }

    @Override
    public void onPairingChanged() {
        ui.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            try {
                refreshWirelessUi();
                render(CastState.get());
                maybeAutoStartOnce();
            } catch (Throwable ignored) {
            }
        });
    }

    private void openWirelessDebugging() {
        boolean direct = SettingsHelper.openWirelessDebugging(this);
        if (!direct) {
            Toast.makeText(this, "已打开开发者选项，请点「无线调试」",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void openDeveloperOptions() {
        if (!SettingsHelper.openDeveloperOptions(this)) {
            Toast.makeText(this, "无法打开开发者选项，请手动进入系统设置",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void copyAddress() {
        String url = urlText.getText() == null ? "" : urlText.getText().toString();
        if (!url.startsWith("http")) return;
        try {
            ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("局域网投屏地址", url));
                Toast.makeText(this, "地址已复制，到电脑浏览器粘贴打开即可", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败，请长按地址手动复制", Toast.LENGTH_SHORT).show();
        }
    }

    private void openAppSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开应用设置", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        CastState.addListener(this);
        PairingAssistant.get(this).addListener(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startDiscovery();
        try {
            refreshWirelessUi();
            render(CastState.get());
        } catch (Throwable ignored) {
        }
        ensureAdbClient(() -> {
            tryAutoConnectSaved();
            maybeAutoStartOnce();
        });

        if (pendingOpenManual) {
            pendingOpenManual = false;
            showPairDialog();
            return;
        }
        tryAutoConnectSaved();
        maybeAutoStartOnce();
        maybeShowLastCrashDialog();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
        if (pendingOpenManual) {
            pendingOpenManual = false;
            showPairDialog();
            return;
        }
        maybeAutoStartOnce();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (pairDialog == null || !pairDialog.isShowing()) {
            stopDiscovery();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        CastState.removeListener(this);
        PairingAssistant.get(this).removeListener(this);
    }

    @Override
    protected void onDestroy() {
        stopDiscovery();
        try {
            if (pairDialog != null) pairDialog.dismiss();
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------------
    // Diagnostics
    // ---------------------------------------------------------------------

    private String appVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        return (m == null || m.isEmpty()) ? t.getClass().getSimpleName() : m;
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        if (text.length() <= max) return text;
        return text.substring(0, max) + "\n…（已截断）";
    }

    private static String exitReasonName(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_EXIT_SELF: return "正常退出";
            case ApplicationExitInfo.REASON_SIGNALED: return "被信号终止";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "内存不足被回收";
            case ApplicationExitInfo.REASON_CRASH: return "Java 崩溃";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "Native 崩溃";
            case ApplicationExitInfo.REASON_ANR: return "无响应 ANR";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "初始化失败";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "权限变更";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "用户停止";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "用户强行停止";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "依赖进程终止";
            case ApplicationExitInfo.REASON_OTHER: return "其他";
            default: return "reason=" + reason;
        }
    }

    private String readExitTrace(ApplicationExitInfo info) {
        if (Build.VERSION.SDK_INT < 30) return "";
        try (InputStream in = info.getTraceInputStream()) {
            if (in == null) return "";
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < 6000) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private String buildDiagnosticsReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("LanMirror ").append(appVersionName()).append("\n");
        sb.append("设备：").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
                .append(" / Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("采集方案：本机无线调试 ADB + scrcpy-server（无 Shizuku）\n");
        sb.append("快速配对：状态=").append(PairingAssistant.get(this).getState())
                .append(" 消息=").append(PairingAssistant.get(this).getMessage())
                .append(" mDNS=").append(PairingAssistant.get(this).getLastDiscoveryStatus())
                .append("\n");
        sb.append("无线调试：已连接=").append(isAdbConnected())
                .append(" 已配对=").append(prefs.getBoolean(PREF_ADB_PAIRED, false))
                .append(" 已保存端口=")
                .append(prefs.getString(PREF_ADB_HOST, "")).append(":")
                .append(prefs.getInt(PREF_ADB_PORT, 0)).append("\n");
        if (!adbStatus.isEmpty()) sb.append("ADB 状态：").append(adbStatus).append("\n");
        sb.append("本机 IPv4：").append(AdbDiscovery.localIpv4Addresses()).append("\n");

        String crash = LanMirrorApp.readLastCrash(this);
        if (!crash.isEmpty()) {
            sb.append("\n[App 最近一次 Java 崩溃]\n").append(truncate(crash, 6000)).append("\n");
        }

        if (Build.VERSION.SDK_INT >= 30) {
            try {
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                List<ApplicationExitInfo> list = am == null ? null
                        : am.getHistoricalProcessExitReasons(getPackageName(), 0, 5);
                sb.append("\n[系统记录的最近退出]\n");
                if (list == null || list.isEmpty()) {
                    sb.append("（暂无记录）\n");
                } else {
                    SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA);
                    int index = 0;
                    for (ApplicationExitInfo info : list) {
                        if (index++ >= 3) break;
                        sb.append("- ").append(fmt.format(new Date(info.getTimestamp())))
                                .append(" ").append(exitReasonName(info.getReason()))
                                .append(" status=").append(info.getStatus());
                        String desc = info.getDescription();
                        if (desc != null && !desc.isEmpty()) {
                            sb.append(" desc=").append(desc);
                        }
                        sb.append("\n");
                        int reason = info.getReason();
                        if (reason == ApplicationExitInfo.REASON_CRASH
                                || reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                                || reason == ApplicationExitInfo.REASON_ANR) {
                            String trace = readExitTrace(info);
                            if (!trace.isEmpty()) {
                                sb.append(truncate(trace, 4000)).append("\n");
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                sb.append("读取系统退出记录失败：").append(t).append("\n");
            }
        }
        return sb.toString();
    }

    private void copyText(String text, String label) {
        try {
            ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText(label, text));
                Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {
        }
    }

    private void showDiagnosticsDialog() {
        String report = buildDiagnosticsReport();
        try {
            new AlertDialog.Builder(this)
                    .setTitle("诊断信息")
                    .setMessage(report)
                    .setPositiveButton("复制", (d, w) -> copyText(report, "LanMirror 诊断信息"))
                    .setNegativeButton("关闭", null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    private void maybeShowLastCrashDialog() {
        if (exitInfoChecked) return;
        exitInfoChecked = true;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                List<ApplicationExitInfo> list = am == null ? null
                        : am.getHistoricalProcessExitReasons(getPackageName(), 0, 2);
                if (list == null || list.isEmpty()) return;
                ApplicationExitInfo info = list.get(0);
                long seen = prefs.getLong("seen_exit_ts", 0L);
                if (info.getTimestamp() <= seen) return;
                prefs.edit().putLong("seen_exit_ts", info.getTimestamp()).apply();
                int reason = info.getReason();
                boolean abnormal = reason == ApplicationExitInfo.REASON_CRASH
                        || reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                        || reason == ApplicationExitInfo.REASON_ANR
                        || reason == ApplicationExitInfo.REASON_SIGNALED;
                if (abnormal && System.currentTimeMillis() - info.getTimestamp() < 15 * 60 * 1000L) {
                    showDiagnosticsDialog();
                }
            } catch (Throwable ignored) {
            }
        } else if (!LanMirrorApp.readLastCrash(this).isEmpty()) {
            showDiagnosticsDialog();
        }
    }
}
