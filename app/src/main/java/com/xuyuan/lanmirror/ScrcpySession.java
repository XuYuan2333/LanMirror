package com.xuyuan.lanmirror;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import io.github.muntashirakon.adb.AdbStream;

/**
 * Runs scrcpy-server as an adb-shell process through the on-device ADB
 * wireless-debugging connection (no Shizuku). scrcpy-server captures the
 * physical display with SurfaceControl, including status bar, notification
 * shade, control center and navigation bar, and encodes it with MediaCodec.
 */
final class ScrcpySession {
    interface Listener {
        void onConfig(String codecName, int width, int height, byte[] csd);
        void onFrame(boolean keyframe, long ptsUs, byte[] data);
        void onFatal(String message);
        default void onAudioConfig(byte[] csd) {}
        default void onAudioFrame(boolean keyframe, long ptsUs, byte[] data) {}
    }

    interface DimensionProvider {
        int[] currentDims();
    }

    static final String SERVER_PATH = "/data/local/tmp/lanmirror-scrcpy.jar";
    private static final String ASSET_NAME = "scrcpy-server";
    private static final String SCRCPY_VERSION = "3.1";
    private static final int FILE_MODE = 0100644;

    private static final int CODEC_ID_H264 = 0x68323634; // 'h264'
    private static final int CODEC_ID_H265 = 0x68323635; // 'h265'
    private static final int CODEC_ID_AV1 = 0x00617631; // 'av01'
    private static final long PACKET_FLAG_CONFIG = 1L << 63;
    private static final long PACKET_FLAG_KEY_FRAME = 1L << 62;
    private static final long PACKET_PTS_MASK = PACKET_FLAG_KEY_FRAME - 1L;

    private final Context appContext;
    private final AdbClient adb;
    private final String requestedCodec;
    private final int maxSize;
    private final int fps;
    private final int bitrateKbps;
    private final Listener listener;
    private final DimensionProvider dimensionProvider;

    /** A scrcpy channel is normally carried by ADB, but on devices whose
     * SELinux policy permits it, an abstract LocalSocket removes the entire
     * loopback TLS + WRTE/OKAY forwarding layer. */
    private interface Channel extends java.io.Closeable {
        InputStream openInputStream() throws IOException;
        OutputStream openOutputStream() throws IOException;
    }
    private static final class AdbChannel implements Channel {
        final AdbStream stream;
        AdbChannel(AdbStream stream) { this.stream = stream; }
        public InputStream openInputStream() throws IOException { return stream.openInputStream(); }
        public OutputStream openOutputStream() throws IOException { return stream.openOutputStream(); }
        public void close() throws IOException { stream.close(); }
    }
    private static final class LocalChannel implements Channel {
        final LocalSocket socket;
        LocalChannel(LocalSocket socket) { this.socket = socket; }
        public InputStream openInputStream() throws IOException { return socket.getInputStream(); }
        public OutputStream openOutputStream() throws IOException { return socket.getOutputStream(); }
        public void close() throws IOException { socket.close(); }
    }

    private volatile boolean stopped = false;
    private final Object stateLock = new Object();
    private final Object controlLock = new Object();
    private volatile Channel videoStream;
    private volatile Channel audioStream;
    private volatile Channel controlStream;
    private boolean localSocketDenied = false;
    private volatile boolean audioEnabled = false;
    private Thread audioThread;

    void setAudioEnabled(boolean enabled) {
        this.audioEnabled = enabled;
    }
    private volatile AdbStream shellStream;
    private volatile AdbStream pendingSyncStream;
    private volatile InputStream videoIn;
    private volatile OutputStream controlOut;
    private Thread videoThread;
    private volatile int videoW;
    private volatile int videoH;
    /** True once a config packet's SPS gave us the encoder's exact output
     *  size; from then on videoW/videoH outrank the display-size estimate. */
    private volatile boolean videoDimsAuthoritative = false;
    private volatile String activeCodec = "";
    private final StringBuilder shellLog = new StringBuilder();
    private volatile boolean fatalSent = false;
    private static volatile String lastSessionLog = "";
    private static volatile String lastShellLog = "";

    static String getLastSessionLog() {
        return lastSessionLog;
    }

    static String getLastShellLog() {
        return lastShellLog;
    }

    /** Progress marker shown on the phone's /api/status while connecting. */
    private static void setStage(String text) {
        lastSessionLog = text == null ? "" : text;
    }

    ScrcpySession(Context context, AdbClient adb, String codecName, int maxSize, int fps,
                  int bitrateKbps, Listener listener, DimensionProvider dimensionProvider) {
        this.appContext = context.getApplicationContext();
        this.adb = adb;
        if ("av1".equals(codecName)) this.requestedCodec = "av1";
        else if ("hevc".equals(codecName)) this.requestedCodec = "hevc";
        else this.requestedCodec = "avc";
        this.maxSize = maxSize;
        this.fps = Math.max(5, fps);
        this.bitrateKbps = Math.max(200, bitrateKbps);
        this.listener = listener;
        this.dimensionProvider = dimensionProvider;
    }

    int getVideoWidth() {
        return videoW;
    }

    int getVideoHeight() {
        return videoH;
    }

    String getActiveCodec() {
        return activeCodec;
    }

    boolean isControlReady() {
        return !stopped && controlOut != null;
    }

    void start() {
        setStage("准备启动 scrcpy-server…");
        lastShellLog = "";
        Thread starter = new Thread(this::runStart, "LanMirror-ScrcpyStart");
        starter.setDaemon(true);
        starter.start();
    }

    private void runStart() {
        Channel v = null;
        Channel a = null;
        Channel c = null;
        AdbStream sh = null;
        try {
            if (adb == null || !adb.isConnected()) {
                fail("无线调试尚未连接");
                return;
            }
            setStage("正在推送 scrcpy-server：打开 sync 通道…");
            if (!pushServer()) {
                fail("推送 scrcpy-server 失败" + logSuffix());
                return;
            }
            if (stopped) return;
            setStage("scrcpy-server 已推送，正在启动服务进程…");

            int random = new Random().nextInt() & 0x7fffffff;
            if (random == 0) random = 1;
            String scidHex = String.format(Locale.ROOT, "%08x", random);
            String socketName = "scrcpy_" + scidHex;
            String codecArg = "av1".equals(requestedCodec) ? "av1"
                    : ("hevc".equals(requestedCodec) ? "h265" : "h264");
            String cmd = "CLASSPATH=" + SERVER_PATH
                    + " app_process / com.genymobile.scrcpy.Server " + SCRCPY_VERSION
                    + " scid=" + scidHex
                    + " log_level=info video=true audio="
                    + (audioEnabled ? "true audio_codec=aac audio_bit_rate=96000 audio_source=output" : "false")
                    + " control=true"
                    + " tunnel_forward=true cleanup=true power_on=false stay_awake=true"
                    + " send_dummy_byte=false send_device_meta=false"
                    + " send_codec_meta=true send_frame_meta=true"
                    + " video_codec=" + codecArg
                    + " max_size=" + Math.max(0, maxSize)
                    + " max_fps=" + fps
                    + " video_bit_rate=" + (bitrateKbps * 1000)
                    + " video_codec_options=i-frame-interval=1,latency=1,max-bframes=0,bitrate-mode=1";

            sh = adb.openShell(cmd);
            final AdbStream shRef = sh;
            synchronized (stateLock) {
                if (stopped) {
                    closeQuietly(shRef);
                    return;
                }
                shellStream = shRef;
            }
            Thread pump = new Thread(() -> pumpShellLog(shRef), "LanMirror-ScrcpyLog");
            pump.setDaemon(true);
            pump.start();

            setStage("服务进程已启动，等待视频通道…");
            v = openAbstractWithRetry(socketName, 12000);
            if (v == null) {
                if (!stopped) fail("等待 scrcpy 视频通道超时" + logSuffix());
                return;
            }
            if (audioEnabled) {
                setStage("视频通道已打开，等待音频通道…");
                a = openAbstractWithRetry(socketName, 5000);
                if (a == null) {
                    if (!stopped) fail("等待 scrcpy 音频通道超时" + logSuffix());
                    return;
                }
            }
            setStage("视频/音频通道已打开，等待控制通道…");
            c = openAbstractWithRetry(socketName, 5000);
            if (c == null) {
                if (!stopped) fail("等待 scrcpy 控制通道超时" + logSuffix());
                closeQuietly(v);
                return;
            }
            synchronized (stateLock) {
                if (stopped) {
                    closeQuietly(v);
                    closeQuietly(c);
                    return;
                }
                videoStream = v;
                controlStream = c;
                videoIn = v.openInputStream();
                controlOut = c.openOutputStream();
                if (a != null) {
                    audioStream = a;
                }
            }
            v = null;
            c = null;
            a = null;
            setStage("视频/控制通道已就绪，等待视频头…");

            Thread reader = new Thread(this::readVideoLoop, "LanMirror-ScrcpyVideo");
            // Thread.setPriority only accepts 1..10; the -4 constant belongs to
            // Process.setThreadPriority. Mixing them threw "Priority out of range: -4".
            reader.setPriority(Thread.NORM_PRIORITY + 2);
            synchronized (stateLock) {
                if (stopped) {
                    closeQuietly(videoStream);
                    return;
                }
                videoThread = reader;
            }
            reader.start();
            if (audioEnabled) {
                Thread at = new Thread(this::readAudioLoop, "LanMirror-ScrcpyAudio");
                at.setDaemon(true);
                synchronized (stateLock) {
                    audioThread = at;
                }
                at.start();
            }
        } catch (Throwable t) {
            if (!stopped) fail("scrcpy 启动失败：" + safeMessage(t) + logSuffix());
        } finally {
            if (v != null) closeQuietly(v);
            if (a != null) closeQuietly(a);
            if (c != null) closeQuietly(c);
            // Keep shell stream open while session is running; cleanup=true in
            // the server exits when the shell stream closes during stop().
            if (stopped && sh != null) closeQuietly(sh);
        }
    }

    private boolean pushServer() {
        AdbStream sync = null;
        try {
            sync = adb.openSync();
            pendingSyncStream = sync;
            InputStream src = appContext.getAssets().open(ASSET_NAME);
            try {
                int mtime = (int) (System.currentTimeMillis() / 1000L);
                AdbSync.push(sync, src, SERVER_PATH, FILE_MODE, mtime,
                        step -> setStage("推送 scrcpy-server：" + step + "…"));
                setStage("scrcpy-server 推送完成");
                return true;
            } finally {
                try {
                    src.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            String extra = AdbSync.peekResponse(sync);
            synchronized (shellLog) {
                shellLog.setLength(0);
                shellLog.append("push: ").append(safeMessage(t));
                if (!extra.isEmpty()) {
                    shellLog.append(" | ").append(extra);
                }
            }
            return false;
        } finally {
            pendingSyncStream = null;
            closeQuietly(sync);
        }
    }

    private Channel openAbstractWithRetry(String socketName, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Exception last = null;
        while (!stopped && !fatalSent && System.currentTimeMillis() < deadline) {
            if (!localSocketDenied) {
                LocalSocket socket = null;
                try {
                    socket = new LocalSocket();
                    socket.connect(new LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT));
                    setStage("已使用 scrcpy 本机直连通道");
                    return new LocalChannel(socket);
                } catch (SecurityException denied) {
                    localSocketDenied = true;
                } catch (IOException directFailure) {
                    String m = directFailure.getMessage();
                    if (m != null && m.toLowerCase(Locale.ROOT).contains("permission denied")) {
                        localSocketDenied = true;
                    }
                    // Connection refused simply means scrcpy is not ready yet.
                }
                if (socket != null) {
                    try { socket.close(); } catch (Throwable ignored) { }
                }
            }
            try {
                AdbStream stream = adb.openAbstract(socketName);
                if (stream != null) return new AdbChannel(stream);
            } catch (ConnectException e) {
                last = e;
            } catch (IOException e) {
                // Some adb variants wrap "no such socket" in a generic IOException.
                String msg = e.getMessage();
                if (msg != null && (msg.contains("closed") || msg.contains("not found")
                        || msg.contains("refused") || msg.contains("No such"))) {
                    last = e;
                } else {
                    throw e;
                }
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
        }
        if (last != null && shellLog.length() == 0) {
            shellLog.append(safeMessage(last));
        }
        return null;
    }

    private void pumpShellLog(AdbStream stream) {
        boolean ended = false;
        try {
            InputStream in = stream.openInputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                synchronized (shellLog) {
                    if (shellLog.length() > 2000) {
                        shellLog.delete(0, shellLog.length() - 1200);
                    }
                    shellLog.append(chunk);
                }
                updateShellLogSnapshot();
            }
            ended = true;
        } catch (Throwable t) {
            ended = !stopped;
        }
        updateShellLogSnapshot();
        if (ended && !stopped && !fatalSent) {
            // app_process exited on its own before or during streaming. Report
            // immediately with the server's own log instead of waiting for the
            // video-channel timeout (which otherwise hides the real cause).
            fail("scrcpy-server 已退出" + logSuffix());
        }
    }

    private void updateShellLogSnapshot() {
        String text;
        synchronized (shellLog) {
            text = shellLog.toString().trim();
        }
        lastShellLog = text.isEmpty() ? "" : lastLines(text, 260);
    }

    private String logSuffix() {
        String text;
        synchronized (shellLog) {
            text = shellLog.toString().trim();
        }
        if (text.isEmpty()) return "";
        return "：" + lastLines(text, 180);
    }

    private void readAudioLoop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {
        }
        Channel stream;
        synchronized (stateLock) {
            stream = audioStream;
        }
        if (stream == null) return;
        try {
            java.io.DataInputStream in = new java.io.DataInputStream(stream.openInputStream());
            int codecId = in.readInt();
            if (codecId != 0x00616163) {
                fail("scrcpy 音频编码不支持: " + Integer.toHexString(codecId));
                return;
            }
            java.io.ByteArrayOutputStream cfg = new java.io.ByteArrayOutputStream();
            while (!stopped) {
                long ptsAndFlags = in.readLong();
                int size = in.readInt();
                if (size < 0 || size > 4 * 1024 * 1024) return;
                byte[] data = new byte[size];
                in.readFully(data);
                boolean config = (ptsAndFlags & PACKET_FLAG_CONFIG) != 0;
                boolean key = (ptsAndFlags & PACKET_FLAG_KEY_FRAME) != 0;
                long pts = ptsAndFlags & PACKET_PTS_MASK;
                if (config) {
                    cfg.write(data);
                    continue;
                }
                if (cfg.size() > 0) {
                    listener.onAudioConfig(cfg.toByteArray());
                    cfg.reset();
                }
                listener.onAudioFrame(key, pts, data);
            }
        } catch (Throwable t) {
            // Audio is best effort: never kill the video session on audio EOF.
        }
    }

    // Standard HID boot-keyboard report descriptor (8-byte reports).
    static final byte[] HID_KEYBOARD_DESC = new byte[]{
            0x05, 0x01, 0x09, 0x06, (byte) 0xA1, 0x01, 0x05, 0x07,
            0x19, (byte) 0xE0, 0x29, (byte) 0xE7, 0x15, 0x00, 0x25, 0x01,
            0x75, 0x01, (byte) 0x95, 0x08, (byte) 0x81, 0x02, (byte) 0x95, 0x01,
            0x75, 0x08, (byte) 0x81, 0x01, (byte) 0x95, 0x05, 0x75, 0x01,
            0x05, 0x08, 0x19, 0x01, 0x29, 0x05, (byte) 0x91, 0x02,
            (byte) 0x95, 0x01, 0x75, 0x03, (byte) 0x91, 0x01, (byte) 0x95, 0x06,
            0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00,
            0x29, 0x65, (byte) 0x81, 0x00, (byte) 0xC0};

    boolean uhidCreate(int id, String name, byte[] reportDesc) {
        try {
            byte[] nb = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(1 + 2 + 2 + 2 + 1 + nb.length + 2 + reportDesc.length);
            b.put((byte) 12).putShort((short) id).putShort((short) 0x1209).putShort((short) 0x0001);
            b.put((byte) nb.length).put(nb);
            b.putShort((short) reportDesc.length).put(reportDesc);
            return writeControl(b.array());
        } catch (Throwable t) {
            return false;
        }
    }

    boolean uhidInput(int id, byte[] report) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(1 + 2 + 2 + report.length);
        b.put((byte) 13).putShort((short) id).putShort((short) report.length).put(report);
        return writeControl(b.array());
    }

    boolean uhidDestroy(int id) {
        return writeControl(new byte[]{14, (byte) (id >>> 8), (byte) id});
    }

    boolean setDisplayPower(boolean on) {
        return writeControl(new byte[]{10, (byte) (on ? 1 : 0)});
    }

    boolean injectKeycode(int action, int keycode, int meta) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(14);
        b.put((byte) 0).put((byte) action).putInt(keycode).putInt(0).putInt(meta);
        return writeControl(b.array());
    }

    private void readVideoLoop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
        } catch (Throwable ignored) {
            // Best effort: some ROMs refuse negative priorities for app uids.
        }
        try {
            InputStream source;
            synchronized (stateLock) {
                source = videoIn;
            }
            if (source == null) return;
            DataInputStream dis = new DataInputStream(
                    new BufferedInputStream(source, 256 * 1024));
            int codecId = dis.readInt();
            int headerW = dis.readInt();
            int headerH = dis.readInt();
            String codecName;
            if (codecId == CODEC_ID_H264) {
                codecName = "avc";
            } else if (codecId == CODEC_ID_H265) {
                codecName = "hevc";
            } else if (codecId == CODEC_ID_AV1) {
                codecName = "av1";
            } else {
                fail("不支持的视频编码格式 (0x" + Integer.toHexString(codecId) + ")");
                return;
            }
            if (!codecName.equals(requestedCodec)) {
                fail("视频编码不匹配：" + codecName);
                return;
            }
            activeCodec = codecName;
            videoW = Math.max(2, headerW);
            videoH = Math.max(2, headerH);
            setStage("视频头 " + codecName + " " + headerW + "x" + headerH + "，等待编码参数…");
            ByteArrayOutputStream configBuf = new ByteArrayOutputStream(512);
            boolean haveConfig = false;
            boolean firstFrame = false;
            byte[] header = new byte[12];

            while (!stopped) {
                dis.readFully(header);
                long ptsAndFlags = 0;
                for (int i = 0; i < 8; i++) {
                    ptsAndFlags = (ptsAndFlags << 8) | (header[i] & 0xffL);
                }
                int size = ((header[8] & 0xff) << 24)
                        | ((header[9] & 0xff) << 16)
                        | ((header[10] & 0xff) << 8)
                        | (header[11] & 0xff);
                if (size < 0 || size > 64 * 1024 * 1024) {
                    fail("视频数据包异常");
                    return;
                }
                byte[] data = new byte[size];
                dis.readFully(data);
                boolean config = (ptsAndFlags & PACKET_FLAG_CONFIG) != 0;
                boolean keyframe = (ptsAndFlags & PACKET_FLAG_KEY_FRAME) != 0;
                long pts = ptsAndFlags & PACKET_PTS_MASK;

                if (config) {
                    // Collect every codec-config packet and flush them together
                    // right before the next media frame. Some ColorOS/Qualcomm
                    // encoders split SPS/PPS (or VPS/SPS/PPS) across several
                    // config packets; notifying the browser on each partial
                    // packet used to produce an incomplete avcC/hvcC and broke
                    // decoding for both H.265 and H.264.
                    if (configBuf.size() + data.length > 128 * 1024) {
                        configBuf.reset();
                    }
                    configBuf.write(data);
                    haveConfig = true;
                    setStage("已收到编码参数 " + configBuf.size() + "B，等待关键帧…");
                    continue;
                }
                if (!haveConfig) continue;
                if (configBuf.size() > 0) {
                    byte[] csd = configBuf.toByteArray();
                    configBuf.reset();
                    // Keep csd in Annex-B form; the page parses NAL units and
                    // deduplicates repeated SPS/PPS entries.
                    int outW = videoW;
                    int outH = videoH;
                    // The SPS is the ground truth for what the encoder really
                    // outputs. Reading the display size here raced with the
                    // device rotation (our app's display info could still
                    // report the previous orientation while scrcpy-server had
                    // already restarted its encoder), which made the browser
                    // build its container / touch mapping for the opposite
                    // orientation. Parse the coded size from the SPS first;
                    // only fall back to the display-size estimate if the SPS
                    // cannot be parsed.
                    int[] spsDims = SpsInfo.dims(codecName, csd);
                    if (spsDims != null && spsDims[0] > 1 && spsDims[1] > 1) {
                        outW = spsDims[0];
                        outH = spsDims[1];
                        videoW = outW;
                        videoH = outH;
                        videoDimsAuthoritative = true;
                    } else if (dimensionProvider != null) {
                        int[] dims = dimensionProvider.currentDims();
                        if (dims != null && dims.length == 2 && dims[0] > 1 && dims[1] > 1) {
                            outW = dims[0];
                            outH = dims[1];
                            videoW = outW;
                            videoH = outH;
                            videoDimsAuthoritative = false;
                        }
                    }
                    listener.onConfig(codecName, outW, outH, csd);
                    setStage("已发送编码参数 " + csd.length + "B (" + outW + "x" + outH + ")，等待首帧…");
                }
                if (!firstFrame) {
                    firstFrame = true;
                    setStage("已收到首帧 " + codecName + " " + videoW + "x" + videoH
                            + " key=" + keyframe + " " + data.length + "B");
                }
                listener.onFrame(keyframe, pts, data);
            }
        } catch (Throwable t) {
            if (!stopped) {
                fail("scrcpy 采集中断：" + safeMessage(t));
            }
        }
    }

    private void fail(String message) {
        if (stopped || fatalSent) return;
        fatalSent = true;
        lastSessionLog = message == null ? "" : message;
        listener.onFatal(message);
    }

    // ---------------------------------------------------------------------
    // Control channel (scrcpy protocol)
    // ---------------------------------------------------------------------

    boolean resetVideo() {
        return writeControl(new byte[]{17});
    }

    /** Capture size in current display orientation (scrcpy restarts the encoder
     *  on rotation without rewriting the one-time 12-byte header).
     *  The SPS of the latest config packet is the single source of truth once a
     *  config has arrived: scrcpy-server's PositionMapper silently DROPS any
     *  touch whose screenSize differs from the encoder's current videoSize, so
     *  injecting events with our own (possibly lagging) display estimate is
     *  what made taps look "unrecognized" right after a rotation. */
    private int[] activeDims() {
        if (videoDimsAuthoritative) {
            return new int[]{videoW, videoH};
        }
        if (dimensionProvider != null) {
            try {
                int[] d = dimensionProvider.currentDims();
                if (d != null && d.length == 2 && d[0] > 1 && d[1] > 1) {
                    return d;
                }
            } catch (Throwable ignored) {
            }
        }
        return new int[]{videoW, videoH};
    }

    boolean tap(float nx, float ny, long ms) {
        int[] dims = activeDims();
        int w = dims[0];
        int h = dims[1];
        if (!isControlReady() || w <= 1 || h <= 1) return false;
        int x = clampCoord(nx * w, w);
        int y = clampCoord(ny * h, h);
        long duration = Math.max(15, Math.min(1500, ms));
        synchronized (controlLock) {
            try {
                writeTouchLocked(0, x, y, w, h, true);
                Thread.sleep(duration);
                writeTouchLocked(1, x, y, w, h, false);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    boolean touch(int action, float nx, float ny) {
        int[] dims = activeDims();
        int w = dims[0];
        int h = dims[1];
        if (!isControlReady() || w <= 1 || h <= 1) return false;
        if (action != 0 && action != 1 && action != 2) return false;
        // Do not clamp move/up coordinates to the display bounds: Android's
        // touch pipeline explicitly allows coordinates outside the screen
        // once a gesture has started, so dragging can continue after the
        // browser pointer leaves the phone frame. Clamp only to a generous
        // safety range to avoid int overflow.
        float sx = Math.max(-16f, Math.min(16f, nx));
        float sy = Math.max(-16f, Math.min(16f, ny));
        int x = Math.round(sx * w);
        int y = Math.round(sy * h);
        synchronized (controlLock) {
            try {
                writeTouchLocked(action, x, y, w, h, action != 1);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    boolean swipe(float x1, float y1, float x2, float y2, long ms) {
        int[] dims = activeDims();
        int w = dims[0];
        int h = dims[1];
        if (!isControlReady() || w <= 1 || h <= 1) return false;
        long duration = Math.max(20, Math.min(2000, ms));
        int ax = clampCoord(x1 * w, w);
        int ay = clampCoord(y1 * h, h);
        int bx = clampCoord(x2 * w, w);
        int by = clampCoord(y2 * h, h);
        int steps = (int) Math.max(2, Math.min(14, Math.round(duration / 9.0)));
        long stepMs = Math.max(4, duration / steps);
        synchronized (controlLock) {
            try {
                writeTouchLocked(0, ax, ay, w, h, true);
                Thread.sleep(stepMs);
                for (int i = 1; i < steps; i++) {
                    float f = i / (float) steps;
                    int mx = Math.round(ax + (bx - ax) * f);
                    int my = Math.round(ay + (by - ay) * f);
                    writeTouchLocked(2, mx, my, w, h, true);
                    Thread.sleep(stepMs);
                }
                writeTouchLocked(1, bx, by, w, h, false);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    boolean key(String action) {
        if (!isControlReady() || action == null) return false;
        try {
            switch (action) {
                case "notifications":
                    return writeControl(new byte[]{5});
                case "quick_settings":
                    return writeControl(new byte[]{6});
                case "back":
                    return sendKeycode(4);
                case "home":
                    return sendKeycode(3);
                case "recents":
                    return sendKeycode(187);
                case "lock":
                    return sendKeycode(223);
                case "screenshot":
                    return sendKeycode(120);
                case "volume_up":
                    return sendKeycode(24);
                case "volume_down":
                    return sendKeycode(25);
                default:
                    return false;
            }
        } catch (Throwable t) {
            return false;
        }
    }

    boolean sendText(String text) {
        if (!isControlReady() || text == null) return false;
        try {
            byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > 200 * 1024) return false;
            ByteArrayOutputStream out = new ByteArrayOutputStream(16 + utf8.length);
            out.write(9); // TYPE_SET_CLIPBOARD
            for (int i = 0; i < 8; i++) out.write(0); // sequence = SEQUENCE_INVALID
            out.write(1); // paste = true
            out.write((utf8.length >>> 24) & 0xff);
            out.write((utf8.length >>> 16) & 0xff);
            out.write((utf8.length >>> 8) & 0xff);
            out.write(utf8.length & 0xff);
            out.write(utf8);
            return writeControl(out.toByteArray());
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean sendKeycodeLocked(int keycode) throws IOException {
        writeKeycode(0, keycode);
        writeKeycode(1, keycode);
        return true;
    }

    private boolean sendKeycode(int keycode) {
        synchronized (controlLock) {
            try {
                return sendKeycodeLocked(keycode);
            } catch (Throwable t) {
                return false;
            }
        }
    }

    private void writeKeycode(int action, int keycode) throws IOException {
        byte[] msg = new byte[14];
        msg[0] = 0; // TYPE_INJECT_KEYCODE
        msg[1] = (byte) action;
        putInt(msg, 2, keycode);
        putInt(msg, 6, 0);
        putInt(msg, 10, 0);
        writeControlLocked(msg);
    }

    private void writeTouchLocked(int action, int x, int y, int sw, int sh, boolean down)
            throws IOException {
        byte[] msg = new byte[32]; // 1+1+8+4+4+2+2+2+4+4
        int p = 0;
        msg[p++] = 2; // TYPE_INJECT_TOUCH_EVENT
        msg[p++] = (byte) action;
        p = putLong(msg, p, -2L); // POINTER_ID_GENERIC_FINGER
        p = putInt(msg, p, x);
        p = putInt(msg, p, y);
        msg[p++] = (byte) ((sw >>> 8) & 0xff);
        msg[p++] = (byte) (sw & 0xff);
        msg[p++] = (byte) ((sh >>> 8) & 0xff);
        msg[p++] = (byte) (sh & 0xff);
        p = putShort(msg, p, down ? 0xFFFF : 0);
        p = putInt(msg, p, 0); // actionButton
        putInt(msg, p, 0);     // buttons
        writeControlLocked(msg);
    }

    private boolean writeControl(byte[] msg) {
        if (stopped || controlOut == null) return false;
        synchronized (controlLock) {
            try {
                writeControlLocked(msg);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    private void writeControlLocked(byte[] msg) throws IOException {
        OutputStream out = controlOut;
        if (out == null) throw new IOException("control not ready");
        out.write(msg);
        out.flush();
    }

    // ---------------------------------------------------------------------
    // Cleanup
    // ---------------------------------------------------------------------

    void stop() {
        stopped = true;
        Channel v;
        Channel c;
        AdbStream sh;
        AdbStream ps;
        Channel au;
        synchronized (stateLock) {
            v = videoStream;
            c = controlStream;
            sh = shellStream;
            ps = pendingSyncStream;
            au = audioStream;
            pendingSyncStream = null;
            videoStream = null;
            audioStream = null;
            controlStream = null;
            shellStream = null;
            videoIn = null;
            controlOut = null;
        }
        try {
            if (au != null) au.close();
        } catch (Throwable ignored) {
        }
        java.io.Closeable vc = v;
        java.io.Closeable cc = c;
        java.io.Closeable sc = sh;
        java.io.Closeable pc = ps;
        try {
            if (pc != null) pc.close();
        } catch (Throwable ignored) {
        }
        try {
            if (vc != null) vc.close();
        } catch (Throwable ignored) {
        }
        try {
            if (cc != null) cc.close();
        } catch (Throwable ignored) {
        }
        try {
            if (sc != null) sc.close();
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    static int[] scrcpyDims(int rw, int rh, String code) {
        int w = Math.max(2, rw);
        int h = Math.max(2, rh);
        int shortSide = Math.min(w, h);
        int longSide = Math.max(w, h);
        int targetShort = CastService.shortSideForResolution(code, shortSide);
        boolean portrait = h >= w;
        int major;
        int minor;
        if (targetShort >= shortSide || longSide <= 0) {
            major = longSide & ~7;
            minor = (shortSide + 4) & ~7;
        } else {
            int maxSize = scrcpyMaxSize(w, h, code);
            major = maxSize;
            minor = (int) ((long) maxSize * shortSide / longSide);
            minor = (minor + 4) & ~7;
        }
        if (major < 8) major = 8;
        if (minor < 8) minor = 8;
        if (minor > major) minor = major;
        return portrait ? new int[]{minor, major} : new int[]{major, minor};
    }

    static int scrcpyMaxSize(int rw, int rh, String code) {
        int w = Math.max(2, rw);
        int h = Math.max(2, rh);
        int shortSide = Math.min(w, h);
        int longSide = Math.max(w, h);
        int targetShort = CastService.shortSideForResolution(code, shortSide);
        if (targetShort >= shortSide) return 0;
        long raw = Math.round((double) longSide * targetShort / shortSide);
        int maxSize = (int) (((raw + 4) / 8) * 8);
        return Math.max(8, maxSize);
    }

    private static boolean containsSps(byte[] data, String codecName) {
        if (data == null) return false;
        if ("hevc".equals(codecName)) {
            for (int i = 0; i + 4 < data.length; i++) {
                if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                    int type = (data[i + 3] >> 1) & 0x3f;
                    if (type == 33) return true;
                } else if (i + 5 < data.length && data[i] == 0 && data[i + 1] == 0
                        && data[i + 2] == 0 && data[i + 3] == 1) {
                    int type = (data[i + 4] >> 1) & 0x3f;
                    if (type == 33) return true;
                }
            }
        } else {
            for (int i = 0; i + 4 < data.length; i++) {
                if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                    int type = data[i + 3] & 0x1f;
                    if (type == 7) return true;
                } else if (i + 5 < data.length && data[i] == 0 && data[i + 1] == 0
                        && data[i + 2] == 0 && data[i + 3] == 1) {
                    int type = data[i + 4] & 0x1f;
                    if (type == 7) return true;
                }
            }
        }
        return false;
    }

    private static int clampCoord(float v, int limit) {
        int i = Math.round(v);
        if (i < 0) return 0;
        if (i > limit - 1) return limit - 1;
        return i;
    }

    private static int putInt(byte[] b, int p, int v) {
        b[p] = (byte) ((v >>> 24) & 0xff);
        b[p + 1] = (byte) ((v >>> 16) & 0xff);
        b[p + 2] = (byte) ((v >>> 8) & 0xff);
        b[p + 3] = (byte) (v & 0xff);
        return p + 4;
    }

    private static int putLong(byte[] b, int p, long v) {
        for (int i = 7; i >= 0; i--) {
            b[p++] = (byte) ((v >>> (i * 8)) & 0xff);
        }
        return p;
    }

    private static int putShort(byte[] b, int p, int v) {
        b[p] = (byte) ((v >>> 8) & 0xff);
        b[p + 1] = (byte) (v & 0xff);
        return p + 2;
    }

    private static String lastLines(String text, int maxChars) {
        String s = text.replace('\n', ' ').replace('\r', ' ').trim();
        if (s.length() <= maxChars) return s;
        return "…" + s.substring(s.length() - maxChars);
    }

    private static String safeMessage(Throwable t) {
        String m = t == null ? null : t.getMessage();
        return (m == null || m.isEmpty()) ? (t == null ? "unknown" : t.getClass().getSimpleName()) : m;
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            if (c != null) c.close();
        } catch (Throwable ignored) {
        }
    }
}
