package com.xuyuan.lanmirror;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-process state shared by the foreground cast service, the accessibility
 * service and the UI. All listeners are notified on the main thread.
 */
public final class CastState {

    public static final class Snapshot {
        public boolean running;
        public boolean starting;
        public boolean accessibility;
        public String url = "";
        public String error;
        public int port;
        public int clients;
        public int fps;
        public int frameW;
        public int frameH;
        public int realW;
        public int realH;
        public String resolution = "960";
        public String resolutionLabel = "高清 960p";
        public String bitrateMode = "auto";
        public int bitrateKbps = 20000;
        public int bitrateTargetKbps = 24300;

        public Snapshot copy() {
            Snapshot s = new Snapshot();
            s.running = running;
            s.starting = starting;
            s.accessibility = accessibility;
            s.url = url;
            s.error = error;
            s.port = port;
            s.clients = clients;
            s.fps = fps;
            s.frameW = frameW;
            s.frameH = frameH;
            s.realW = realW;
            s.realH = realH;
            s.resolution = resolution;
            s.resolutionLabel = resolutionLabel;
            s.bitrateMode = bitrateMode;
            s.bitrateKbps = bitrateKbps;
            s.bitrateTargetKbps = bitrateTargetKbps;
            return s;
        }
    }

    public interface Listener {
        void onStateChanged(Snapshot snapshot);
    }

    private interface Mutator {
        void apply(Snapshot s);
    }

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static Snapshot current = new Snapshot();

    private CastState() {
    }

    public static Snapshot get() {
        synchronized (LOCK) {
            return current.copy();
        }
    }

    public static void addListener(Listener listener) {
        if (listener == null) return;
        LISTENERS.addIfAbsent(listener);
        final Snapshot snapshot = get();
        MAIN.post(() -> {
            if (LISTENERS.contains(listener)) {
                listener.onStateChanged(snapshot);
            }
        });
    }

    public static void removeListener(Listener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    private static void mutate(Mutator mutator) {
        final Snapshot snapshot;
        synchronized (LOCK) {
            Snapshot next = current.copy();
            mutator.apply(next);
            current = next;
            snapshot = next.copy();
        }
        MAIN.post(() -> {
            for (Listener l : LISTENERS) {
                l.onStateChanged(snapshot);
            }
        });
    }

    public static void markStarting() {
        mutate(s -> {
            s.starting = true;
            s.running = false;
            s.error = null;
            s.url = "";
            s.port = 0;
            s.clients = 0;
            s.fps = 0;
            s.frameW = 0;
            s.frameH = 0;
        });
    }

    public static void setRunning(String url, int port, int frameW, int frameH,
                                  int realW, int realH, int fps,
                                  String resolution, String resolutionLabel,
                                  String bitrateMode, int bitrateKbps, int bitrateTargetKbps) {
        mutate(s -> {
            s.running = true;
            s.starting = false;
            s.error = null;
            s.url = url == null ? "" : url;
            s.port = port;
            s.clients = 0;
            s.fps = fps;
            s.frameW = frameW;
            s.frameH = frameH;
            s.realW = realW;
            s.realH = realH;
            s.resolution = resolution;
            s.resolutionLabel = resolutionLabel;
            s.bitrateMode = bitrateMode;
            s.bitrateKbps = bitrateKbps;
            s.bitrateTargetKbps = bitrateTargetKbps;
        });
    }

    public static void markStopped(String error) {
        mutate(s -> {
            s.running = false;
            s.starting = false;
            s.url = "";
            s.port = 0;
            s.clients = 0;
            s.fps = 0;
            s.frameW = 0;
            s.frameH = 0;
            s.error = error;
        });
    }

    public static void updateAddress(String url) {
        final String value = url == null ? "" : url;
        synchronized (LOCK) {
            if (value.equals(current.url)) return;
        }
        mutate(s -> s.url = value);
    }

    public static void updateFrameInfo(int frameW, int frameH, int realW, int realH) {
        mutate(s -> {
            s.frameW = frameW;
            s.frameH = frameH;
            s.realW = realW;
            s.realH = realH;
        });
    }

    public static void updateClients(int count) {
        synchronized (LOCK) {
            if (current.clients == count) return;
        }
        mutate(s -> s.clients = count);
    }

    public static void updateConfig(String resolution, String resolutionLabel, int fps,
                                    String bitrateMode, int bitrateKbps, int bitrateTargetKbps) {
        mutate(s -> {
            s.resolution = resolution;
            s.resolutionLabel = resolutionLabel;
            s.fps = fps;
            s.bitrateMode = bitrateMode;
            s.bitrateKbps = bitrateKbps;
            s.bitrateTargetKbps = bitrateTargetKbps;
        });
    }

    public static void setAccessibility(boolean enabled) {
        synchronized (LOCK) {
            if (current.accessibility == enabled) return;
        }
        mutate(s -> s.accessibility = enabled);
    }
}