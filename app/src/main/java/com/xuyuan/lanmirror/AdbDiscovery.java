package com.xuyuan.lanmirror;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Discovers the phone's own Android Wireless Debugging endpoints via mDNS
 * (_adb-tls-pairing._tcp / _adb-tls-connect._tcp).
 *
 * Notable details learned from Shizuku's working implementation:
 *  - resolve one service at a time, using the classic resolveService() overload;
 *  - a resolved service may carry an IPv6 or scoped address, so accept it when
 *    ANY local interface matches or the port is bound on 127.0.0.1;
 *  - remember the service type per discovery listener instead of guessing from
 *    the service name (pairing/connect names can collide).
 */
final class AdbDiscovery {
    interface Callback {
        void onPairingService(String host, int port);
        void onConnectService(String host, int port);
    }

    private static final class Pending {
        final NsdServiceInfo info;
        final boolean connect;
        int attempts;

        Pending(NsdServiceInfo info, boolean connect) {
            this.info = info;
            this.connect = connect;
        }
    }

    private final Context appContext;
    private final Callback callback;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<NsdManager.DiscoveryListener> listeners = new ArrayList<>();
    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private final NsdManager.ResolveListener resolutionListener;

    private NsdManager nsdManager;
    private WifiManager.MulticastLock multicastLock;
    private Pending currentResolving;
    private boolean resolving = false;
    private boolean started = false;
    private volatile boolean wanted = false;
    private Set<String> localAddresses = Collections.emptySet();
    private volatile String lastStatus = "";

    AdbDiscovery(Context context, Callback callback) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        this.resolutionListener = new NsdManager.ResolveListener() {
            @Override
            public void onServiceResolved(NsdServiceInfo serviceInfo) {
                main.post(() -> {
                    Pending p = currentResolving;
                    currentResolving = null;
                    if (p != null && started) {
                        handleResolved(serviceInfo, p.connect);
                    }
                    resolving = false;
                    resolveNext();
                });
            }

            @Override
            public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                main.post(() -> {
                    lastStatus = "resolve失败 code=" + errorCode;
                    Pending p = currentResolving;
                    currentResolving = null;
                    if (p != null && started && p.attempts < 2) {
                        p.attempts++;
                        synchronized (queue) {
                            queue.addLast(p);
                        }
                    }
                    resolving = false;
                    resolveNext();
                });
            }
        };
    }

    String getLastStatus() {
        return lastStatus == null ? "" : lastStatus;
    }

    void start() {
        wanted = true;
        main.post(() -> {
            if (!wanted || started) return;
            started = true;
            localAddresses = localAddressStrings();
            lastStatus = "start";
            try {
                WifiManager wm = (WifiManager) appContext.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    multicastLock = wm.createMulticastLock("LanMirrorNsd");
                    multicastLock.setReferenceCounted(false);
                    multicastLock.acquire();
                }
            } catch (Throwable ignored) {
            }
            try {
                nsdManager = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
                if (nsdManager == null) {
                    lastStatus = "NsdManager=null";
                    return;
                }
                startDiscovery("_adb-tls-pairing._tcp.", false);
                startDiscovery("_adb-tls-connect._tcp.", true);
            } catch (Throwable t) {
                lastStatus = "start异常:" + t.getClass().getSimpleName();
            }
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
        wanted = false;
        if (!started) return;
        started = false;
        for (NsdManager.DiscoveryListener l : listeners) {
            try {
                if (nsdManager != null) nsdManager.stopServiceDiscovery(l);
            } catch (Throwable ignored) {
            }
        }
        listeners.clear();
        synchronized (queue) {
            queue.clear();
        }
        currentResolving = null;
        resolving = false;
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Throwable ignored) {
        }
        multicastLock = null;
    }

    private void startDiscovery(String serviceType, boolean connect) {
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String regType) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                lastStatus = "found " + (connect ? "connect" : "pairing");
                synchronized (queue) {
                    queue.addLast(new Pending(serviceInfo, connect));
                }
                resolveNext();
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                lastStatus = "discover失败(" + serviceType + ") code=" + errorCode;
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
            }
        };
        listeners.add(listener);
        try {
            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (Throwable t) {
            lastStatus = "discover异常:" + t.getClass().getSimpleName();
        }
    }

    private void resolveNext() {
        main.post(() -> {
            if (!started || resolving || nsdManager == null) return;
            Pending next;
            synchronized (queue) {
                next = queue.pollFirst();
            }
            if (next == null) return;
            resolving = true;
            currentResolving = next;
            try {
                // Classic overload works on every API level (including 34) and
                // matches what Shizuku uses on ColorOS.
                nsdManager.resolveService(next.info, resolutionListener);
            } catch (Throwable t) {
                lastStatus = "resolve异常:" + t.getClass().getSimpleName();
                currentResolving = null;
                resolving = false;
                if (next.attempts < 2) {
                    next.attempts++;
                    synchronized (queue) {
                        queue.addLast(next);
                    }
                    main.postDelayed(this::resolveNext, 250L);
                } else {
                    resolveNext();
                }
            }
        });
    }

    private void handleResolved(NsdServiceInfo info, boolean connect) {
        if (info == null) return;
        int port = info.getPort();
        if (port <= 0 || port > 65535) return;

        String foundHost = "";
        boolean localMatch = false;
        try {
            List<InetAddress> addresses = new ArrayList<>();
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    List<InetAddress> list = info.getHostAddresses();
                    if (list != null) addresses.addAll(list);
                } catch (Throwable ignored) {
                }
            }
            InetAddress single = info.getHost();
            if (single != null) addresses.add(single);
            for (InetAddress a : addresses) {
                if (a == null) continue;
                String h = normalizeHost(a.getHostAddress());
                if (TextUtils.isEmpty(h)) continue;
                if (TextUtils.isEmpty(foundHost)) foundHost = h;
                if (localAddresses.contains(h)) {
                    localMatch = true;
                    foundHost = h;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }

        // A port bound on loopback is a very strong signal that this is our own
        // adbd pairing/connect service, even when mDNS gives an odd address.
        boolean loopbackInUse = isLoopbackPortInUse(port);
        // Same validation as Shizuku: the advertised address must belong to
        // one of our interfaces AND the port must actually be bound locally.
        if (!localMatch || !loopbackInUse) {
            lastStatus = "忽略非本机服务 port=" + port + " local=" + localMatch + " used=" + loopbackInUse;
            return;
        }
        if (TextUtils.isEmpty(foundHost)) foundHost = primaryLocalIpv4();
        if (TextUtils.isEmpty(foundHost)) foundHost = "127.0.0.1";
        lastStatus = (connect ? "connect" : "pairing") + " " + foundHost + ":" + port;
        final String cbHost = foundHost;
        final int cbPort = port;
        // Already on main thread (posted by resolutionListener).
        if (connect) callback.onConnectService(cbHost, cbPort);
        else callback.onPairingService(cbHost, cbPort);
    }

    private static String normalizeHost(String host) {
        if (host == null) return null;
        int pct = host.indexOf('%');
        if (pct >= 0) host = host.substring(0, pct);
        // Strip IPv6 brackets if present.
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static boolean isLoopbackPortInUse(int port) {
        ServerSocket socket = null;
        try {
            socket = new ServerSocket();
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress("127.0.0.1", port), 1);
            return false;
        } catch (IOException e) {
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static Set<String> localAddressStrings() {
        Set<String> set = new HashSet<>();
        set.add("127.0.0.1");
        set.add("::1");
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                try {
                    Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        String h = normalizeHost(a.getHostAddress());
                        if (!TextUtils.isEmpty(h)) set.add(h);
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return set;
    }

    static List<String> localIpv4Addresses() {
        List<String> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                } catch (Throwable ignored) {
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String ip = a.getHostAddress();
                        if (ip != null && !result.contains(ip)) result.add(ip);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return result;
    }

    static String primaryLocalIpv4() {
        List<String> ips = localIpv4Addresses();
        if (ips.isEmpty()) return "";
        // Prefer common private LAN ranges (Wi-Fi station or hotspot).
        for (String ip : ips) {
            if (ip.startsWith("192.168.") || ip.startsWith("10.")) return ip;
        }
        for (String ip : ips) {
            String[] parts = ip.split("\\.");
            if (parts.length == 4 && parts[0].equals("172")) {
                try {
                    int second = Integer.parseInt(parts[1]);
                    if (second >= 16 && second <= 31) return ip;
                } catch (Throwable ignored) {
                }
            }
        }
        return ips.get(0);
    }
}
