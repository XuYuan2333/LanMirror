package com.xuyuan.lanmirror;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;

/**
 * Desktop JVM harness for the real LanHttpServer + FrameHub implementation.
 * It uses the same HTTP server and frame hub classes as the Android app, feeds
 * them frames produced by the mock phone, and emulates the /api/* responses so
 * the Playwright browser test can exercise the actual server code end to end.
 *
 * Usage: java com.xuyuan.lanmirror.JvmServerTest <preferredPort> <framesDir> <index.html>
 */
public final class JvmServerTest {

    private static final Object LOCK = new Object();
    private static final List<String> LOG = new ArrayList<>();
    private static final FrameHub HUB = new FrameHub();
    private static volatile boolean accessible = true;
    private static volatile String resolution = "960";
    private static volatile int fps = 30;
    private static volatile String bitrateMode = "auto";
    private static volatile int manualBitrateKbps = 20000;
    private static volatile byte[] html;
    private static final int REAL_W = 1264;
    private static final int REAL_H = 2780;
    private static List<byte[]> baseFrames;
    private static final Map<String, List<byte[]>> FRAME_CACHE = new HashMap<>();
    private static LanHttpServer server;
    private static boolean wsEnabled = false;
    private static volatile boolean rejectWs = false;
    private static volatile boolean rejectHevc = false;
    private static String wsConfigJson = null;
    private static final List<byte[]> wsPayloads = new ArrayList<>();
    private static final List<Boolean> wsKeys = new ArrayList<>();
    private static boolean wsHasSecond = false;
    private static String wsConfig2 = null;
    private static final List<byte[]> wsPayloads2 = new ArrayList<>();
    private static final List<Boolean> wsKeys2 = new ArrayList<>();
    private static volatile String activeWsConfig = null;
    private static volatile List<byte[]> activeWsPayloads = wsPayloads;
    private static volatile List<Boolean> activeWsKeys = wsKeys;
    private static String wsHevcConfig = null;
    private static final List<byte[]> wsHevcPayloads = new ArrayList<>();
    private static final List<Boolean> wsHevcKeys = new ArrayList<>();
    private static volatile String wsCodec = null;
    private static volatile boolean wsActive = false;
    private static volatile int wsIndex = 0;
    private static long wsSeq = 0;
    private static long wsLastSentMs = 0;
    private static volatile long wsIdleUntilMs = 0;
    private static volatile long wsPtsGapUs = 0;
    private static volatile boolean wsIdleResumeKey = false;
    // Optional AAC fixture (args[6]): mimics scrcpy-server's audio stream.
    private static byte[] audioAsc = null;
    private static final List<byte[]> audioFrames = new ArrayList<>();
    private static volatile boolean audioConfigPending = false;
    private static volatile long audioGapUntilNs = 0L;
    private static volatile boolean audioGapBurst = false;
    private static volatile boolean audioGapFreeze = false;
    private static final List<byte[]> audioGapBacklog = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        int preferred = Integer.parseInt(args[0]);
        File framesDir = new File(args[1]);
        html = Files.readAllBytes(Paths.get(args[2]));

        final List<byte[]> frames = new ArrayList<>();
        File[] files = framesDir.listFiles((dir, name) -> name.endsWith(".jpg"));
        if (files == null || files.length == 0) {
            throw new IllegalStateException("no jpg frames in " + framesDir);
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File f : files) frames.add(Files.readAllBytes(f.toPath()));
        baseFrames = frames;

        if (args.length >= 4) {
            File wsDir = new File(args[3]);
            File cfg = new File(wsDir, "config.json");
            File bin = new File(wsDir, "frames.bin");
            if (cfg.isFile() && bin.isFile()) {
                wsConfigJson = new String(Files.readAllBytes(cfg.toPath()), StandardCharsets.UTF_8).trim();
                try (DataInputStream in = new DataInputStream(new FileInputStream(bin))) {
                    int count = in.readInt();
                    for (int i = 0; i < count; i++) {
                        boolean key = in.readUnsignedByte() != 0;
                        int len = in.readInt();
                        byte[] payload = new byte[len];
                        in.readFully(payload);
                        wsKeys.add(key);
                        wsPayloads.add(payload);
                    }
                }
                wsEnabled = true;
            }
        }
        if (args.length >= 5) {
            File wsDir2 = new File(args[4]);
            File cfg2 = new File(wsDir2, "config.json");
            File bin2 = new File(wsDir2, "frames.bin");
            if (wsEnabled && cfg2.isFile() && bin2.isFile()) {
                wsConfig2 = new String(Files.readAllBytes(cfg2.toPath()), StandardCharsets.UTF_8).trim();
                try (DataInputStream in = new DataInputStream(new FileInputStream(bin2))) {
                    int count = in.readInt();
                    for (int i = 0; i < count; i++) {
                        boolean key = in.readUnsignedByte() != 0;
                        int len = in.readInt();
                        byte[] payload = new byte[len];
                        in.readFully(payload);
                        wsKeys2.add(key);
                        wsPayloads2.add(payload);
                    }
                }
                wsHasSecond = true;
                activeWsConfig = wsConfigJson;
            }
        }
        if (args.length >= 6) {
            File hevcDir = new File(args[5]);
            File cfgH = new File(hevcDir, "config.json");
            File binH = new File(hevcDir, "frames.bin");
            if (cfgH.isFile() && binH.isFile()) {
                wsHevcConfig = new String(Files.readAllBytes(cfgH.toPath()), StandardCharsets.UTF_8).trim();
                try (DataInputStream in = new DataInputStream(new FileInputStream(binH))) {
                    int count = in.readInt();
                    for (int i = 0; i < count; i++) {
                        boolean key = in.readUnsignedByte() != 0;
                        int len = in.readInt();
                        byte[] payload = new byte[len];
                        in.readFully(payload);
                        wsHevcKeys.add(key);
                        wsHevcPayloads.add(payload);
                    }
                }
            }
        }
        if (args.length >= 7) {
            File ad = new File(args[6]);
            File cfgA = new File(ad, "config.json");
            File binA = new File(ad, "frames.bin");
            if (cfgA.isFile() && binA.isFile()) {
                String cfgText = new String(Files.readAllBytes(cfgA.toPath()), StandardCharsets.UTF_8);
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("\"csd0\"\\s*:\\s*\"([^\"]+)\"").matcher(cfgText);
                if (m.find()) audioAsc = java.util.Base64.getDecoder().decode(m.group(1));
                try (DataInputStream in = new DataInputStream(new FileInputStream(binA))) {
                    int count = in.readInt();
                    for (int i = 0; i < count; i++) {
                        int len = in.readInt();
                        byte[] payload = new byte[len];
                        in.readFully(payload);
                        audioFrames.add(payload);
                    }
                }
            }
        }
        if (activeWsConfig == null) activeWsConfig = wsConfigJson;

        // Occupy the preferred port so the fallback path of LanHttpServer.start() is exercised too.
        ServerSocket blocker = new ServerSocket();
        blocker.setReuseAddress(true);
        blocker.bind(new InetSocketAddress("0.0.0.0", preferred));

        server = new LanHttpServer(new LanHttpServer.Handler() {
            @Override
            public byte[] indexHtml() {
                return html;
            }

            @Override
            public FrameHub hub() {
                return HUB;
            }

            @Override
            public String handleApi(String path, String body) {
                String b = body == null ? "" : body;
                String r = handle(path, b);
                if (r != null && r.contains("not_found") && path.startsWith("/api/")) {
                    r = handle(path.substring(4), b);
                }
                return r;
            }

            @Override
            public void onClientsChanged(int count) {
                // Could be logged, but stdout is kept clean for the launcher.
            }

            @Override
            public void onWebSocketOpened(LanHttpServer.WebSocketClient client, String codec) {
                if (client.isAudioOnly()) {
                    audioConfigPending = true;
                    return;
                }
                if (rejectWs) {
                    client.sendText("{\"type\":\"error\",\"codec\":\"" + codec + "\",\"message\":\"mock: encoder unavailable\"}");
                    client.close(1011, "encoder unavailable");
                    return;
                }
                if ("hevc".equals(codec)) {
                    if (!rejectHevc && wsHevcConfig != null && !wsHevcPayloads.isEmpty()) {
                        wsCodec = "hevc";
                        activeWsConfig = wsHevcConfig;
                        activeWsPayloads = wsHevcPayloads;
                        activeWsKeys = wsHevcKeys;
                        wsIndex = 0;
                        wsLastSentMs = 0;
                        client.sendText(wsHevcConfig);
                        wsActive = true;
                        return;
                    }
                    // The desktop Chromium cannot decode HEVC: reject so the
                    // page's automatic HEVC -> AVC fallback is exercised.
                    client.sendText("{\"type\":\"error\",\"codec\":\"hevc\",\"message\":\"desktop test: HEVC unavailable\"}");
                    client.close(1011, "hevc unavailable");
                    return;
                }
                if (!wsEnabled || activeWsConfig == null || activeWsPayloads.isEmpty()) {
                    client.sendText("{\"type\":\"error\",\"codec\":\"avc\",\"message\":\"no ws stream\"}");
                    client.close(1011, "no ws stream");
                    return;
                }
                wsCodec = "avc";
                wsIndex = 0;
                client.sendText(activeWsConfig);
                if (audioAsc != null && !audioFrames.isEmpty()) audioConfigPending = true;
                wsActive = true;
            }

            @Override
            public void onWebSocketClosed(LanHttpServer.WebSocketClient client, int remaining) {
                if (remaining <= 0) wsActive = false;
            }

            @Override
            public void onWebSocketMessage(LanHttpServer.WebSocketClient client, String text) {
                if (text != null && text.contains("requestKeyframe")) {
                    wsIndex = 0;
                    wsLastSentMs = 0;
                }
            }
        });

        int port = server.start(preferred, 3);
        if (port != preferred + 1) {
            throw new IllegalStateException("expected fallback port " + (preferred + 1) + ", got " + port);
        }
        System.out.println("PORT=" + port + " fallback=ok");
        System.out.flush();

        Thread publisher = new Thread(() -> {
            int i = 0;
            while (true) {
                String res = resolution;
                int curFps = fps;
                int[] dims = dimsFor(res);
                List<byte[]> current = framesFor(res, dims[0], dims[1]);
                byte[] frame = current.get(i % current.size());
                i++;
                HUB.publish(frame, dims[0], dims[1]);
                try {
                    Thread.sleep(Math.max(16L, 1000L / Math.max(1, Math.min(curFps, 30))));
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "JvmServerTest-Frames");
        publisher.setDaemon(true);
        publisher.start();

        Thread audioPublisher = new Thread(() -> {
            long nextNs = System.nanoTime();
            int idx = 0;
            long ptsUs = 0;
            while (true) {
                try {
                    if (audioAsc == null || audioFrames.isEmpty() || server.getWebSocketCount() == 0) {
                        Thread.sleep(20);
                        nextNs = System.nanoTime();
                        continue;
                    }
                    long now = System.nanoTime();
                    if (now < nextNs) {
                        Thread.sleep(2);
                        continue;
                    }
                    nextNs += 21_333_000L;
                    if (now - nextNs > 200_000_000L) nextNs = now;
                    if (audioConfigPending) {
                        audioConfigPending = false;
                        byte[] cfg = new byte[9 + audioAsc.length];
                        cfg[0] = 3;
                        System.arraycopy(audioAsc, 0, cfg, 9, audioAsc.length);
                        server.broadcastWebSocketBinary(cfg);
                    }
                    long gapUntil = audioGapUntilNs;
                    if (gapUntil > 0 && now < gapUntil) {
                        // Simulate a delivery stall: either lose the audio or queue it (burst).
                        // With "freeze" the capture simply produces nothing (no frames lost).
                        if (audioGapFreeze) continue;
                        byte[] skipped = audioFrames.get(idx % audioFrames.size());
                        idx++;
                        ptsUs += 21_333L;
                        if (audioGapBurst) {
                            synchronized (audioGapBacklog) {
                                if (audioGapBacklog.size() < 60) audioGapBacklog.add(skipped);
                            }
                        }
                        continue;
                    }
                    if (gapUntil > 0 && now >= gapUntil) {
                        audioGapUntilNs = 0L;
                        synchronized (audioGapBacklog) {
                            if (!audioGapBacklog.isEmpty()) {
                                for (byte[] b : audioGapBacklog) {
                                    byte[] p2 = new byte[9 + b.length];
                                    p2[0] = 2;
                                    System.arraycopy(b, 0, p2, 9, b.length);
                                    server.broadcastWebSocketBinary(p2);
                                }
                                audioGapBacklog.clear();
                            }
                        }
                    }
                    byte[] payload = audioFrames.get(idx % audioFrames.size());
                    idx++;
                    byte[] packet = new byte[9 + payload.length];
                    packet[0] = 2;
                    for (int i = 0; i < 8; i++) {
                        packet[1 + i] = (byte) (ptsUs >>> (8 * (7 - i)));
                    }
                    System.arraycopy(payload, 0, packet, 9, payload.length);
                    ptsUs += 21_333L;
                    server.broadcastWebSocketBinary(packet);
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable ignored) {
                }
            }
        }, "JvmServerTest-Audio");
        audioPublisher.setDaemon(true);
        audioPublisher.start();

        Thread wsPublisher = new Thread(() -> {
            while (true) {
                try {
                    List<byte[]> payloadList = activeWsPayloads;
                    List<Boolean> keyList = activeWsKeys;
                    if (wsActive && wsEnabled && server.getWebSocketCount() > 0 && !payloadList.isEmpty()) {
                        long now = System.currentTimeMillis();
                        if (now < wsIdleUntilMs) {
                            Thread.sleep(5);
                            continue;
                        }
                        if (now - wsLastSentMs < 33) {
                            Thread.sleep(4);
                            continue;
                        }
                        wsLastSentMs = now;
                        if (wsIdleResumeKey) {
                            wsIdleResumeKey = false;
                            wsIndex = 0;
                        }
                        int cur = wsIndex % payloadList.size();
                        wsIndex = (cur + 1) % payloadList.size();
                        byte[] payload = payloadList.get(cur);
                        boolean key = keyList.get(cur);
                        byte[] packet = new byte[9 + payload.length];
                        packet[0] = (byte) (key ? 1 : 0);
                        long pts = wsSeq * 33333L + wsPtsGapUs;
                        wsSeq++;
                        for (int i = 0; i < 8; i++) {
                            packet[1 + i] = (byte) (pts >>> (8 * (7 - i)));
                        }
                        System.arraycopy(payload, 0, packet, 9, payload.length);
                        server.broadcastWebSocketBinary(packet);
                    } else {
                        Thread.sleep(10);
                    }
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable ignored) {
                }
            }
        }, "JvmServerTest-WsPublisher");
        wsPublisher.setDaemon(true);
        wsPublisher.start();

        Thread.sleep(Long.MAX_VALUE);
    }

    private static String handle(String path, String body) {
        switch (path) {
            case "/__ws_reject":
                rejectWs = body.contains("\"reject\"") && body.contains("true");
                return "{\"ok\":true}";
            case "/__ws_hevc_reject":
                rejectHevc = body.contains("\"reject\"") && body.contains("true");
                return "{\"ok\":true}";
            case "/__rotate_stream":
                // Emulates a mid-session phone rotation: scrcpy-server restarts
                // its encoder and the server broadcasts a fresh config (new
                // dimensions + codec config) on the existing WebSocket.
                if (wsEnabled && wsHasSecond && wsConfig2 != null && !wsPayloads2.isEmpty()) {
                    boolean toSecond = (activeWsPayloads != wsPayloads2);
                    String nextConfig = toSecond ? wsConfig2 : wsConfigJson;
                    List<byte[]> nextPayloads = toSecond ? wsPayloads2 : wsPayloads;
                    List<Boolean> nextKeys = toSecond ? wsKeys2 : wsKeys;
                    boolean notify = server.getWebSocketCount() > 0;
                    wsActive = false;
                    activeWsConfig = nextConfig;
                    activeWsPayloads = nextPayloads;
                    activeWsKeys = nextKeys;
                    wsIndex = 0;
                    wsLastSentMs = 0;
                    if (notify) {
                        server.broadcastWebSocketText(nextConfig);
                        wsActive = true;
                    }
                    return "{\"ok\":true,\"to\":\"" + (toSecond ? "land" : "port") + "\"}";
                }
                return "{\"ok\":false}";
            case "/__audio_gap": {
                long ms = 1000L;
                try {
                    int p = body.indexOf("\"ms\"");
                    if (p >= 0) {
                        int c = body.indexOf(':', p);
                        int e = c + 1;
                        while (e < body.length() && (Character.isDigit(body.charAt(e)) || body.charAt(e) == ' ')) e++;
                        ms = Long.parseLong(body.substring(c + 1, e).trim());
                    }
                } catch (Throwable ignored) {
                }
                ms = Math.max(50L, Math.min(ms, 5000L));
                audioGapBurst = body.contains("burst");
                audioGapFreeze = body.contains("freeze");
                synchronized (audioGapBacklog) { audioGapBacklog.clear(); }
                audioGapUntilNs = System.nanoTime() + ms * 1_000_000L;
                return "{\"ok\":true}";
            }
            case "/__ws_idle": {
                long ms = 1000L;
                try {
                    int p = body.indexOf("\"ms\"");
                    if (p >= 0) {
                        int c = body.indexOf(':', p);
                        int e = c + 1;
                        while (e < body.length() && (Character.isDigit(body.charAt(e)) || body.charAt(e) == ' ')) e++;
                        ms = Long.parseLong(body.substring(c + 1, e).trim());
                    }
                } catch (Throwable ignored) {
                }
                ms = Math.max(100L, Math.min(ms, 5000L));
                wsIdleUntilMs = System.currentTimeMillis() + ms;
                wsPtsGapUs = ms * 1000L;
                wsIdleResumeKey = true;
                return "{\"ok\":true}";
            }
            case "/__reset":
                synchronized (LOCK) {
                    LOG.clear();
                }
                rejectWs = false;
                rejectHevc = false;
                wsIdleUntilMs = 0;
                wsPtsGapUs = 0;
                wsIdleResumeKey = false;
                resolution = "960";
                fps = 30;
                bitrateMode = "auto";
                manualBitrateKbps = 20000;
                if (wsEnabled) {
                    wsCodec = "avc";
                    activeWsConfig = wsConfigJson;
                    activeWsPayloads = wsPayloads;
                    activeWsKeys = wsKeys;
                    wsIndex = 0;
                    wsLastSentMs = 0;
                    if (wsHasSecond && server.getWebSocketCount() > 0 && wsConfigJson != null) {
                        server.broadcastWebSocketText(wsConfigJson);
                    }
                }
                return "{\"ok\":true}";
            case "/__accessibility":
                accessible = body.contains("\"enabled\"") && body.contains("true");
                return "{\"ok\":true}";
            case "/__requests":
                synchronized (LOCK) {
                    StringBuilder sb = new StringBuilder("{\"requests\":[");
                    for (int i = 0; i < LOG.size(); i++) {
                        if (i > 0) sb.append(',');
                        sb.append(LOG.get(i));
                    }
                    sb.append("]}");
                    return sb.toString();
                }
            case "/api/status": {
                int[] d = dimsFor(resolution);
                int target = targetKbps(d[0], d[1], fps, bitrateMode, manualBitrateKbps);
                int fpsActX10 = Math.round(fps * 0.92f * 10f);
                return String.format(Locale.ROOT,
                        "{\"ok\":true,\"running\":true,\"url\":\"http://127.0.0.1:%d\",\"clients\":%d,"
                                + "\"fps\":%d,\"width\":%d,\"height\":%d,\"realWidth\":%d,\"realHeight\":%d,"
                                + "\"resolution\":\"%s\",\"resolutionLabel\":\"%s\","
                                + "\"bitrateMode\":\"%s\",\"bitrateKbps\":%d,\"bitrateTargetKbps\":%d,"
                                + "\"fpsActual\":%.1f,\"bitrateActualKbps\":%d,\"accessible\":%b,"
                                + "\"transport\":\"%s\",\"ws\":%b,\"wsClients\":%d}",
                        server.getPort(), server.getClientCount(), fps, d[0], d[1], REAL_W, REAL_H,
                        resolution, labelForResolution(resolution), bitrateMode, manualBitrateKbps, target,
                        fpsActX10 / 10.0, Math.round(target * 0.86), accessible,
                        (wsEnabled && wsActive) ? (wsCodec != null ? wsCodec : "avc") : "mjpeg", wsEnabled, server.getWebSocketCount());
            }
            case "/api/config": {
                String newRes = resolution;
                if (hasKey(body, "resolution")) {
                    String r = str(body, "resolution");
                    if (r == null || !isValidResolution(r)) {
                        return "{\"ok\":false,\"error\":\"bad_request\",\"message\":\"不支持的分辨率选项\"}";
                    }
                    newRes = r;
                }
                int newFps = fps;
                if (hasKey(body, "fps")) {
                    double fv = num(body, "fps");
                    if (Double.isNaN(fv)) {
                        return "{\"ok\":false,\"error\":\"bad_request\",\"message\":\"帧率格式不正确\"}";
                    }
                    if (fv != Math.rint(fv) || fv < 5 || fv > 60) {
                        return "{\"ok\":false,\"error\":\"bad_request\",\"message\":\"帧率需在 5–60 FPS 之间\"}";
                    }
                    newFps = (int) fv;
                }
                String newMode = bitrateMode;
                if (hasKey(body, "bitrateMode")) {
                    String m = str(body, "bitrateMode");
                    if (!"auto".equals(m) && !"manual".equals(m)) {
                        return "{\"ok\":false,\"error\":\"bad_request\",\"message\":\"码率模式不正确\"}";
                    }
                    newMode = m;
                }
                int newManual = manualBitrateKbps;
                if (hasKey(body, "bitrateKbps")) {
                    double kv = num(body, "bitrateKbps");
                    if (Double.isNaN(kv)) {
                        return "{\"ok\":false,\"error\":\"bad_request\",\"message\":\"码率格式不正确\"}";
                    }
                    if (kv < 2000 || kv > 100000) {
                        return "{\"ok\":false,\"error\":\"bad_request\",\"message\":\"码率需在 2–100 Mbps 之间\"}";
                    }
                    newManual = (int) Math.round(kv);
                }
                resolution = newRes;
                fps = newFps;
                bitrateMode = newMode;
                manualBitrateKbps = newManual;
                int[] d = dimsFor(newRes);
                int target = targetKbps(d[0], d[1], newFps, newMode, newManual);
                synchronized (LOCK) {
                    LOG.add("{\"type\":\"config\",\"resolution\":\"" + newRes + "\",\"fps\":" + newFps
                            + ",\"bitrateMode\":\"" + newMode + "\",\"bitrateKbps\":" + newManual + "}");
                }
                return String.format(Locale.ROOT,
                        "{\"ok\":true,\"resolution\":\"%s\",\"resolutionLabel\":\"%s\",\"fps\":%d,"
                                + "\"bitrateMode\":\"%s\",\"bitrateKbps\":%d,\"bitrateTargetKbps\":%d,"
                                + "\"width\":%d,\"height\":%d}",
                        newRes, labelForResolution(newRes), newFps, newMode, newManual, target, d[0], d[1]);
            }
            case "/api/tap": {
                double nx = num(body, "nx");
                double ny = num(body, "ny");
                long ms = Math.round(num(body, "ms"));
                if (Double.isNaN(nx) || Double.isNaN(ny)) return "{\"ok\":false,\"error\":\"bad_request\"}";
                if (ms <= 0) ms = 45;
                synchronized (LOCK) {
                    LOG.add(String.format(Locale.ROOT,
                            "{\"type\":\"tap\",\"nx\":%.5f,\"ny\":%.5f,\"ms\":%d}", nx, ny, ms));
                }
                return "{\"ok\":true}";
            }
            case "/api/swipe": {
                double x1 = num(body, "x1"), y1 = num(body, "y1"), x2 = num(body, "x2"), y2 = num(body, "y2");
                long ms = Math.round(num(body, "ms"));
                if (ms <= 0) ms = 300;
                if (Double.isNaN(x1) || Double.isNaN(y1) || Double.isNaN(x2) || Double.isNaN(y2)) {
                    return "{\"ok\":false,\"error\":\"bad_request\"}";
                }
                synchronized (LOCK) {
                    LOG.add(String.format(Locale.ROOT,
                            "{\"type\":\"swipe\",\"x1\":%.5f,\"y1\":%.5f,\"x2\":%.5f,\"y2\":%.5f,\"ms\":%d}",
                            x1, y1, x2, y2, ms));
                }
                return "{\"ok\":true}";
            }
            case "/api/key": {
                String action = str(body, "action");
                if (action == null || action.isEmpty()) return "{\"ok\":false,\"error\":\"bad_request\"}";
                synchronized (LOCK) {
                    LOG.add("{\"type\":\"key\",\"action\":\"" + esc(action) + "\"}");
                }
                return accessible ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"no_accessibility\",\"message\":\"无障碍未开启\"}";
            }
            case "/api/text": {
                String text = str(body, "text");
                if (text == null || text.isEmpty()) return "{\"ok\":false,\"error\":\"bad_request\"}";
                synchronized (LOCK) {
                    LOG.add("{\"type\":\"text\",\"text\":\"" + esc(text) + "\"}");
                }
                return "{\"ok\":true}";
            }
            default:
                return "{\"ok\":false,\"error\":\"not_found\"}";
        }
    }


    private static boolean hasKey(String json, String key) {
        return Pattern.compile("\"" + key + "\"\\s*:").matcher(json).find();
    }

    private static boolean isValidResolution(String r) {
        return "540".equals(r) || "720".equals(r) || "960".equals(r)
                || "1080".equals(r) || "native".equals(r);
    }

    private static String labelForResolution(String r) {
        if ("540".equals(r)) return "流畅 540p";
        if ("720".equals(r)) return "标准 720p";
        if ("1080".equals(r)) return "超清 1080p";
        if ("native".equals(r)) return "原生分辨率";
        return "高清 960p";
    }

    private static int makeEven(int value) {
        int even = Math.max(2, value);
        if ((even & 1) != 0) even += 1;
        return even;
    }

    private static int[] dimsFor(String code) {
        int realShort = Math.min(REAL_W, REAL_H);
        int preset;
        if ("540".equals(code)) preset = 540;
        else if ("720".equals(code)) preset = 720;
        else if ("1080".equals(code)) preset = 1080;
        else if ("native".equals(code)) preset = realShort;
        else preset = 960;
        int targetShort = Math.min(preset, realShort);
        float scale = targetShort / (float) Math.max(1, realShort);
        return new int[]{makeEven(Math.round(REAL_W * scale)), makeEven(Math.round(REAL_H * scale))};
    }

    private static int targetKbps(int w, int h, int targetFps, String mode, int manual) {
        if ("manual".equals(mode)) return manual;
        double bps = (double) w * h * Math.max(1, targetFps) * 0.40;
        long kbps = Math.round(bps / 1000.0 / 100.0) * 100L;
        if (kbps < 2000L) kbps = 2000L;
        if (kbps > 80000L) kbps = 80000L;
        return (int) kbps;
    }

    private static synchronized List<byte[]> framesFor(String res, int w, int h) {
        List<byte[]> cached = FRAME_CACHE.get(res);
        if (cached != null) return cached;
        List<byte[]> out = new ArrayList<>();
        try {
            for (byte[] src : baseFrames) {
                out.add(resizeJpeg(src, w, h));
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        FRAME_CACHE.put(res, out);
        return out;
    }

    private static byte[] resizeJpeg(byte[] src, int w, int h) throws IOException {
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(src));
        BufferedImage scaled = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(img, 0, 0, w, h, null);
        g.dispose();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(scaled, "jpg", bos);
        return bos.toByteArray();
    }

    private static String str(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(json);
        if (!m.find()) return null;
        String raw = m.group(1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char n = raw.charAt(++i);
                switch (n) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 < raw.length()) {
                            sb.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                            i += 4;
                        }
                        break;
                    default: sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static double num(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)").matcher(json);
        if (!m.find()) return Double.NaN;
        try {
            return Double.parseDouble(m.group(1));
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}