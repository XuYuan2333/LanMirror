package com.xuyuan.lanmirror;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Drives the one-tap wireless-debugging pairing flow:
 *   - watches Android's mDNS pairing/connect ports in the background
 *   - accepts the 6-digit code from the notification inline reply (or a system
 *     notification when the ROM exposes it)
 *   - pairs, waits for the connect port, connects, and optionally asks the app
 *     to start casting once connected
 *
 * All state mutations happen on the main thread. Worker threads only talk to
 * ADB and post results back with a generation guard so cancelled runs are safe.
 */
final class PairingAssistant {
    enum State {
        IDLE, WAITING_CODE, WAITING_PAIR_PORT, PAIRING,
        CONNECTING_WAIT_PORT, WAITING_CONNECT_PORT, CONNECTING, CONNECTED, ERROR
    }

    interface Listener {
        void onPairingChanged();
    }

    static final String PREF_PAIRED = "adb_paired";
    static final String PREF_HOST = "adb_host";
    static final String PREF_PORT = "adb_port";
    static final String PREF_AUTO_START_ONCE = "adb_auto_start_once";
    static final String PREF_PENDING_CODE = "pending_pair_code";

    private static volatile PairingAssistant instance;

    static PairingAssistant get(Context context) {
        PairingAssistant local = instance;
        if (local != null) return local;
        synchronized (PairingAssistant.class) {
            if (instance == null) {
                instance = new PairingAssistant(context.getApplicationContext());
            }
            return instance;
        }
    }

    private final Context appContext;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private volatile State state = State.IDLE;
    private volatile String message = "";
    private volatile String error = "";
    private volatile boolean active = false;
    private volatile boolean needPair = true;
    private volatile boolean pairedThisRun = false;
    private volatile boolean autoStart = false;
    private volatile boolean workerRunning = false;
    private volatile int generation = 0;

    private volatile String code = "";
    private volatile String host = "";
    private volatile int pairPort = 0;
    private volatile int connectPort = 0;
    private volatile String lastDiscoveryStatus = "";
    private volatile List<Integer> scanCandidates = Collections.emptyList();

    private AdbDiscovery discovery;

    private PairingAssistant(Context context) {
        this.appContext = context.getApplicationContext();
        this.prefs = appContext.getSharedPreferences("lanmirror_prefs", Context.MODE_PRIVATE);
    }

    void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    void removeListener(Listener l) {
        if (l != null) listeners.remove(l);
    }

    State getState() {
        return state;
    }

    String getMessage() {
        return message == null ? "" : message;
    }

    String getError() {
        return error == null ? "" : error;
    }

    boolean isActive() {
        return active;
    }

    boolean isNeedPair() {
        return needPair;
    }

    boolean hasPairedThisRun() {
        return pairedThisRun;
    }

    boolean isAutoStart() {
        return autoStart;
    }

    String getPendingCode() {
        return code == null ? "" : code;
    }

    String getLastDiscoveryStatus() {
        return lastDiscoveryStatus == null ? "" : lastDiscoveryStatus;
    }

    private boolean isCurrent(int gen) {
        return active && generation == gen && !Thread.currentThread().isInterrupted();
    }

    private void notifyListeners() {
        for (Listener l : listeners) {
            try {
                l.onPairingChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Public actions (safe to call from any thread)
    // ------------------------------------------------------------------

    void start(final boolean autoStart, final boolean needPair,
               final String hostHint, final int pairPortHint, final int connectPortHint) {
        main.post(() -> {
            if (active) {
                if (autoStart && !this.autoStart) {
                    this.autoStart = true;
                    if (state == State.CONNECTED) {
                        prefs.edit().putBoolean(PREF_AUTO_START_ONCE, true).apply();
                    }
                }
                notifyListeners();
                return;
            }
            generation++;
            active = true;
            this.needPair = needPair;
            this.autoStart = autoStart;
            pairedThisRun = false;
            workerRunning = false;
            code = "";
            error = "";
            scanCandidates = Collections.emptyList();
            String h = (!TextUtils.isEmpty(hostHint) && isLocalHost(hostHint))
                    ? hostHint : AdbDiscovery.primaryLocalIpv4();
            host = h == null ? "" : h;
            pairPort = validPort(pairPortHint) ? pairPortHint : 0;
            connectPort = validPort(connectPortHint) ? connectPortHint : 0;
            startDiscoveryLocked();
            if (needPair) {
                state = State.WAITING_CODE;
                message = "请打开「无线调试」→「使用配对码配对设备」，再下拉通知栏，在本应用通知里输入 6 位配对码";
            } else {
                state = State.CONNECTING_WAIT_PORT;
                message = "正在查找无线调试端口，请确认「无线调试」开关已打开…";
                startConnectWorkerLocked();
            }
            notifyListeners();
        });
    }

    void submitCode(final String rawCode) {
        main.post(() -> {
            if (!active || !needPair) return;
            State s = state;
            if (s != State.WAITING_CODE && s != State.WAITING_PAIR_PORT && s != State.ERROR) return;
            handleCodeLocked(rawCode);
        });
    }

    void retry() {
        main.post(() -> {
            if (!active) return;
            generation++;
            workerRunning = false;
            error = "";
            code = "";
            scanCandidates = Collections.emptyList();
            if (needPair && !pairedThisRun) {
                pairPort = 0;
                state = State.WAITING_CODE;
                message = "请回到无线调试页点「使用配对码配对设备」，再在通知栏输入新的 6 位配对码";
                startDiscoveryLocked();
                notifyListeners();
            } else {
                needPair = false;
                connectPort = 0;
                state = State.CONNECTING_WAIT_PORT;
                message = "正在重新查找无线调试端口…";
                startDiscoveryLocked();
                startConnectWorkerLocked();
                notifyListeners();
            }
        });
    }

    void repair() {
        main.post(() -> {
            if (!active) return;
            generation++;
            workerRunning = false;
            pairedThisRun = false;
            needPair = true;
            code = "";
            error = "";
            pairPort = 0;
            connectPort = 0;
            scanCandidates = Collections.emptyList();
            String h = host;
            if (TextUtils.isEmpty(h) || "127.0.0.1".equals(h)) h = AdbDiscovery.primaryLocalIpv4();
            host = h == null ? "" : h;
            prefs.edit().remove(PREF_PENDING_CODE).apply();
            state = State.WAITING_CODE;
            message = "请打开「无线调试」→「使用配对码配对设备」，再下拉通知栏输入 6 位配对码";
            startDiscoveryLocked();
            notifyListeners();
        });
    }

    void stop() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopLocked();
        } else {
            main.post(this::stopLocked);
        }
    }

    private void stopLocked() {
        generation++;
        active = false;
        workerRunning = false;
        pairedThisRun = false;
        state = State.IDLE;
        message = "";
        error = "";
        code = "";
        scanCandidates = Collections.emptyList();
        stopDiscoveryLocked();
        notifyListeners();
    }

    // ------------------------------------------------------------------
    // Main-thread state machine
    // ------------------------------------------------------------------

    private void handleCodeLocked(String rawCode) {
        String digits = rawCode == null ? "" : rawCode.replaceAll("[^0-9]", "");
        if (digits.length() > 6) digits = digits.substring(0, 6);
        if (digits.length() != 6) {
            message = "配对码应为 6 位数字，请重新输入";
            notifyListeners();
            return;
        }
        State s = state;
        if (s == State.ERROR) {
            generation++;
            workerRunning = false;
            pairedThisRun = false;
            pairPort = 0;
            scanCandidates = Collections.emptyList();
            String h = host;
            if (TextUtils.isEmpty(h) || "127.0.0.1".equals(h)) h = AdbDiscovery.primaryLocalIpv4();
            host = h == null ? "" : h;
            startDiscoveryLocked();
        }
        code = digits;
        error = "";
        prefs.edit().putString(PREF_PENDING_CODE, digits).apply();
        if (pairPort > 0) {
            startPairWorkerLocked();
        } else {
            // Restart discovery now that the pairing dialog is definitely open;
            // a discovery started before the dialog appeared can go stale on
            // some ColorOS builds.
            restartDiscoveryLocked();
            state = State.WAITING_PAIR_PORT;
            message = "已收到配对码，正在查找配对端口…";
            notifyListeners();
            final int gen = generation;
            // mDNS is the primary path; if it hasn't reported the pairing
            // port after 2.5s, scan 127.0.0.1's ephemeral range as a fallback.
            main.postDelayed(() -> {
                if (active && generation == gen && state == State.WAITING_PAIR_PORT
                        && pairPort <= 0 && !workerRunning) {
                    startPortScanLocked(gen);
                }
            }, 2500L);
            main.postDelayed(() -> {
                if (active && generation == gen && state == State.WAITING_PAIR_PORT) {
                    finishError(gen, "没有找到配对端口，请回到无线调试页重新点「使用配对码配对设备」，或点此手动填写端口");
                }
            }, 15000L);
        }
    }

    private void handlePairingPort(String h, int p) {
        if (!active) return;
        if (!TextUtils.isEmpty(h) && isLocalHost(h)) host = h;
        if (!validPort(p)) return;
        pairPort = p;
        if (needPair && !pairedThisRun && state == State.WAITING_PAIR_PORT && validCode(code)) {
            startPairWorkerLocked();
        }
    }

    private void handleConnectPort(String h, int p) {
        if (!active) return;
        if (!TextUtils.isEmpty(h) && isLocalHost(h)) host = h;
        if (!validPort(p)) return;
        connectPort = p;
        if (!needPair && state == State.CONNECTING_WAIT_PORT && !workerRunning) {
            startConnectWorkerLocked();
        }
    }

    private void startDiscoveryLocked() {
        if (discovery != null) return;
        discovery = new AdbDiscovery(appContext, new AdbDiscovery.Callback() {
            @Override
            public void onPairingService(String serviceHost, int port) {
                main.post(() -> handlePairingPort(serviceHost, port));
            }

            @Override
            public void onConnectService(String serviceHost, int port) {
                main.post(() -> handleConnectPort(serviceHost, port));
            }
        });
        discovery.start();
    }

    private void stopDiscoveryLocked() {
        if (discovery != null) {
            try {
                String st = discovery.getLastStatus();
                if (!TextUtils.isEmpty(st)) lastDiscoveryStatus = st;
            } catch (Throwable ignored) {
            }
            discovery.stop();
            discovery = null;
        }
    }

    private void restartDiscoveryLocked() {
        stopDiscoveryLocked();
        final int gen = generation;
        // NsdManager tears down discovery asynchronously; give it a short
        // grace period so the fresh listeners don't hit FAILURE_ALREADY_ACTIVE.
        main.postDelayed(() -> {
            if (active && generation == gen && discovery == null
                    && state == State.WAITING_PAIR_PORT) {
                startDiscoveryLocked();
            }
        }, 300L);
    }

    private void startPortScanLocked(final int gen) {
        Thread t = new Thread(() -> {
            final List<Integer> found = LocalPortScanner.scanLoopback(32768, 60999, 4500L, 8);
            main.post(() -> {
                if (gen != generation || !active) return;
                String st = lastDiscoveryStatus == null ? "" : lastDiscoveryStatus;
                st = (st + " scan=" + found).trim();
                lastDiscoveryStatus = st;
                if (found.isEmpty()) return;
                scanCandidates = new ArrayList<>(found);
                if (state == State.WAITING_PAIR_PORT && pairPort <= 0
                        && !workerRunning && validCode(code)) {
                    List<Integer> order = new ArrayList<>(found);
                    if (validPort(connectPort)) order.remove(Integer.valueOf(connectPort));
                    if (order.isEmpty()) order.addAll(found);
                    pairPort = order.get(0);
                    startPairWorkerLocked(order);
                }
            });
        }, "LanMirror-PortScan");
        t.setDaemon(true);
        t.start();
    }

    private void startPairWorkerLocked() {
        startPairWorkerLocked(null);
    }

    private void startPairWorkerLocked(List<Integer> probeCandidates) {
        if (!active || workerRunning) return;
        workerRunning = true;
        final int gen = generation;
        // adbd's pairing listener is reachable on loopback; Shizuku uses
        // 127.0.0.1 for this step and it avoids any mDNS host/address quirks.
        final String pairHost = "127.0.0.1";
        final List<Integer> tryPorts = new ArrayList<>();
        if (probeCandidates != null && !probeCandidates.isEmpty()) {
            tryPorts.addAll(probeCandidates);
        } else {
            tryPorts.add(pairPort);
        }
        final boolean probing = tryPorts.size() > 1;
        final String c = code;
        state = State.PAIRING;
        message = "正在配对，请稍候…";
        notifyListeners();
        Thread t = new Thread(() -> {
            AdbClient client;
            try {
                client = AdbClient.getInstance(appContext);
            } catch (Throwable e) {
                final String msg = "ADB 初始化失败：" + safeMessage(e);
                main.post(() -> finishError(gen, msg));
                return;
            }
            int pairedPort = -1;
            Throwable lastPairError = null;
            for (int candidate : tryPorts) {
                if (!isCurrent(gen)) return;
                if (!validPort(candidate)) continue;
                try {
                    if (probing) {
                        // Short timeouts: wrong ports (e.g. the connect port)
                        // fail fast so the right candidate is reached quickly.
                        client.pairDevice(pairHost, candidate, c, 600, 1500);
                    } else {
                        client.pairDevice(pairHost, candidate, c);
                    }
                    pairedPort = candidate;
                    lastPairError = null;
                    break;
                } catch (Throwable e) {
                    lastPairError = e;
                    if (probing && isCodeRejected(e)) {
                        // We reached an adbd pairing server and the code did
                        // not match; trying other ports won't help.
                        break;
                    }
                }
            }
            if (!isCurrent(gen)) return;
            if (pairedPort <= 0) {
                final String msg;
                if (probing && !isCodeRejected(lastPairError)) {
                    msg = "配对失败：没有找到可用的配对端口，请回到无线调试页重新点「使用配对码配对设备」后再试（"
                            + safeMessage(lastPairError) + "）";
                } else {
                    msg = "配对失败：" + friendlyError(lastPairError);
                }
                main.post(() -> finishError(gen, msg));
                return;
            }
            final int chosenPairPort = pairedPort;
            pairPort = chosenPairPort;
            pairedThisRun = true;
            prefs.edit().putBoolean(PREF_PAIRED, true).putString(PREF_PENDING_CODE, "").apply();
            main.post(() -> {
                if (!isCurrent(gen)) return;
                state = State.WAITING_CONNECT_PORT;
                message = "配对成功，正在查找连接端口…";
                notifyListeners();
            });

            int cp = waitForConnectPort(gen, 7000L);
            if (!isCurrent(gen)) return;
            boolean fallbackConnected = false;

            if (cp <= 0) {
                // mDNS never gave us a connect port. Try the other loopback
                // ports found by the fallback scanner (if any).
                List<Integer> fallback = new ArrayList<>(scanCandidates);
                fallback.remove(Integer.valueOf(chosenPairPort));
                int tried = 0;
                for (int candidate : fallback) {
                    if (tried >= 2 || !isCurrent(gen)) break;
                    if (!validPort(candidate)) continue;
                    tried++;
                    final String cmsg = "配对成功，正在连接无线调试…";
                    main.post(() -> {
                        if (!isCurrent(gen)) return;
                        state = State.CONNECTING;
                        message = cmsg;
                        notifyListeners();
                    });
                    try {
                        client.connect(resolveHost(), candidate, 3000L);
                        cp = candidate;
                        connectPort = candidate;
                        fallbackConnected = true;
                        break;
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (!isCurrent(gen)) return;
            if (cp <= 0) {
                main.post(() -> finishError(gen,
                        "配对成功，但没有找到连接端口。可点「重试」，或手动填写连接端口"));
                return;
            }
            if (fallbackConnected) {
                final int chosen = cp;
                main.post(() -> finishConnected(gen, chosen));
                return;
            }
            main.post(() -> {
                if (!isCurrent(gen)) return;
                state = State.CONNECTING;
                message = "配对成功，正在连接无线调试…";
                notifyListeners();
            });

            Throwable last = null;
            for (int attempt = 0; attempt < 4 && isCurrent(gen); attempt++) {
                if (attempt > 0) {
                    try {
                        Thread.sleep(600L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                String h = resolveHost();
                try {
                    client.connect(h, cp);
                    last = null;
                    break;
                } catch (Throwable e) {
                    last = e;
                    int newer = connectPort;
                    if (validPort(newer)) cp = newer;
                }
            }
            if (!isCurrent(gen)) return;
            if (last != null) {
                final String msg = "配对成功，但连接失败：" + friendlyError(last);
                main.post(() -> finishError(gen, msg));
                return;
            }
            final int chosen = cp;
            main.post(() -> finishConnected(gen, chosen));
        }, "LanMirror-PairWorker");
        t.setDaemon(true);
        t.start();
    }

    private void startConnectWorkerLocked() {
        if (!active || workerRunning) return;
        workerRunning = true;
        final int gen = generation;
        Thread t = new Thread(() -> {
            int cp = waitForConnectPort(gen, 12000L);
            if (!isCurrent(gen)) return;
            if (cp <= 0) {
                main.post(() -> finishError(gen,
                        "没有找到无线调试端口，请确认「无线调试」开关已打开，或点此手动填写端口"));
                return;
            }
            main.post(() -> {
                if (!isCurrent(gen)) return;
                state = State.CONNECTING;
                message = "正在连接无线调试…";
                notifyListeners();
            });
            AdbClient client;
            try {
                client = AdbClient.getInstance(appContext);
            } catch (Throwable e) {
                final String msg = "ADB 初始化失败：" + safeMessage(e);
                main.post(() -> finishError(gen, msg));
                return;
            }
            Throwable last = null;
            for (int attempt = 0; attempt < 4 && isCurrent(gen); attempt++) {
                if (attempt > 0) {
                    try {
                        Thread.sleep(600L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                try {
                    client.connect(resolveHost(), cp);
                    last = null;
                    break;
                } catch (Throwable e) {
                    last = e;
                    int newer = connectPort;
                    if (validPort(newer)) cp = newer;
                }
            }
            if (!isCurrent(gen)) return;
            if (last != null) {
                final String msg = "连接失败：" + friendlyError(last);
                main.post(() -> finishError(gen, msg));
                return;
            }
            final int chosen = cp;
            main.post(() -> finishConnected(gen, chosen));
        }, "LanMirror-ConnectWorker");
        t.setDaemon(true);
        t.start();
    }

    private int waitForConnectPort(int gen, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (isCurrent(gen)) {
            int p = connectPort;
            if (validPort(p)) return p;
            if (SystemClock.elapsedRealtime() >= deadline) break;
            try {
                Thread.sleep(120L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 0;
            }
        }
        return 0;
    }

    private void finishConnected(int gen, int port) {
        if (generation != gen || !active) return;
        String h = resolveHost();
        prefs.edit()
                .putString(PREF_HOST, h)
                .putInt(PREF_PORT, port)
                .putBoolean(PREF_PAIRED, true)
                .putString(PREF_PENDING_CODE, "")
                .apply();
        if (autoStart) {
            prefs.edit().putBoolean(PREF_AUTO_START_ONCE, true).apply();
        }
        active = false;
        workerRunning = false;
        state = State.CONNECTED;
        error = "";
        message = "已连接无线调试";
        stopDiscoveryLocked();
        notifyListeners();
    }

    private void finishError(int gen, String msg) {
        if (generation != gen || !active) return;
        error = msg == null ? "操作失败" : msg;
        message = error;
        workerRunning = false;
        state = State.ERROR;
        stopDiscoveryLocked();
        notifyListeners();
    }

    private String resolveHost() {
        String h = host;
        if (TextUtils.isEmpty(h) || "127.0.0.1".equals(h)) h = AdbDiscovery.primaryLocalIpv4();
        if (TextUtils.isEmpty(h)) h = "127.0.0.1";
        return h;
    }

    boolean isLocalHost(String addr) {
        if (TextUtils.isEmpty(addr)) return false;
        if ("127.0.0.1".equals(addr) || "::1".equals(addr)) return true;
        List<String> ips = AdbDiscovery.localIpv4Addresses();
        return ips.isEmpty() || ips.contains(addr);
    }

    private static boolean validPort(int p) {
        return p > 0 && p <= 65535;
    }

    private static boolean validCode(String c) {
        return c != null && c.matches("[0-9]{6}");
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.isEmpty()) m = t.getClass().getSimpleName();
        return m;
    }

    private static boolean isCodeRejected(Throwable t) {
        String low = safeMessage(t).toLowerCase(Locale.ROOT);
        return low.contains("password") || low.contains("auth") || low.contains("pair")
                || low.contains("spake") || low.contains("signature") || low.contains("verification")
                || low.contains("peer info");
    }

    private static String friendlyError(Throwable t) {
        String raw = safeMessage(t);
        String low = raw.toLowerCase(Locale.ROOT);
        if (low.contains("password") || low.contains("auth") || low.contains("pair")
                || low.contains("spake") || low.contains("signature") || low.contains("verification")) {
            return "配对码错误或已过期，请重新点「使用配对码配对设备」获取新配对码（" + raw + "）";
        }
        if (low.contains("timeout") || low.contains("timed out")) {
            return "连接超时，请确认「无线调试」开关已打开（" + raw + "）";
        }
        if (low.contains("refused") || low.contains("connect")) {
            return "无法连接无线调试端口，请确认无线调试已打开、端口未变化（" + raw + "）";
        }
        return raw;
    }
}
