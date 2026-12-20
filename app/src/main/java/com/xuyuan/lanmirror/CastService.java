package com.xuyuan.lanmirror;

import io.github.muntashirakon.adb.AdbStream;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioManager;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

/**
 * Foreground service that captures the screen with MediaProjection, encodes
 * downscaled JPEG frames and exposes them to the LAN together with a small
 * JSON control API. No data ever leaves the local network.
 */
public class CastService extends Service {

    public static final String ACTION_START = "com.xuyuan.lanmirror.action.START";
    public static final String ACTION_STOP = "com.xuyuan.lanmirror.action.STOP";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_CAPTURE_MODE = "capture_mode";
    public static final String CAPTURE_MODE_SCRCPY = "scrcpy";
    public static final String CAPTURE_MODE_PROJECTION = "projection";

    private static final int NOTIF_ID = 4101;
    private static final String CHANNEL_ID = "lanmirror_cast";
    private static final String PREFS = "lanmirror_prefs";
    private static final int PORT_START = 8080;
    private static final int PORT_ATTEMPTS = 12;

    private Handler mainHandler;
    private HandlerThread captureThread;
    private Handler captureHandler;
    private HandlerThread controlThread;
    private Handler controlHandler;
    private final Object wsControlLock = new Object();
    private final ArrayDeque<WsControlRequest> wsControlQueue = new ArrayDeque<>();
    private boolean wsControlPumping = false;

    private static final class WsControlRequest {
        final LanHttpServer.WebSocketClient client;
        final String path;
        final String body;
        final long id;
        WsControlRequest(LanHttpServer.WebSocketClient client, String path, String body, long id) {
            this.client = client;
            this.path = path;
            this.body = body;
            this.id = id;
        }
        boolean isMove() {
            return "/api/touch".equals(path) && body.contains("\"phase\":\"move\"");
        }
        boolean isSwipe() {
            return "/api/swipe".equals(path) && id == 0;
        }
    }

    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;

    private PowerManager.WakeLock screenWakeLock;
    private WifiManager.WifiLock wifiLock;

    private FrameHub frameHub;
    private volatile LanHttpServer httpServer;
    private byte[] indexHtml;

    private MediaProjection mediaProjection;
    private MediaProjection.Callback projectionCallback;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;

    // Low-latency hardware encoder pipeline (MediaCodec Surface input).
    private volatile MediaCodec videoEncoder;
    private Surface encoderInputSurface;
    private Thread encoderOutputThread;
    private volatile boolean encoderRunning = false;
    private final AtomicInteger encoderGeneration = new AtomicInteger(0);
    private volatile String encoderCodec = "";
    private volatile String encoderConfigJson = null;
    // Audio codec config (AAC AudioSpecificConfig) is produced only once when the
    // encoder starts; keep the packet so clients that connect later still get it.
    private volatile byte[] lastAudioConfigPacket = null;
    private volatile boolean encoderFormatReady = false;
    private volatile boolean encoderStarting = false;
    private volatile long lastScrcpyResetUptimeMs = 0;
    private volatile String transport = "mjpeg";
    private int encoderW = 0;
    private int encoderH = 0;

    // On-device ADB + scrcpy-server system-level capture mode.
    private volatile boolean scrcpyMode = false;
    private volatile String lastStreamError = "";
    private volatile String pipelineStage = "";
    private volatile ScrcpySession scrcpySession;
    private volatile String captureMode = CAPTURE_MODE_PROJECTION;
    private volatile String audioRoute = "both";
    private volatile String rotateMode = "auto";
    private volatile boolean uhidCreated = false;
    private static final int HID_ID = 1;
    private volatile boolean screenOff = false;
    private PowerManager.WakeLock screenOffLock;
    private Thread projAudioThread;
    private volatile boolean projAudioRunning;
    private static final int SCRCPY_AUTO_BITRATE_CAP_KBPS = 12000;
    private volatile JSONArray cachedEncoders;
    private volatile boolean cachedEncodersScrcpy;

    private volatile boolean stopping = false;
    private volatile boolean started = false;

    private volatile int realW = 0;
    private volatile int realH = 0;
    private volatile int frameW = 0;
    private volatile int frameH = 0;

    private volatile String resolutionCode = "960";
    private volatile String resolutionLabel = "高清 960p";
    private volatile int targetFps = 30;
    private volatile long frameIntervalMs = 33L;
    private volatile String bitrateMode = "auto";
    private volatile int manualBitrateKbps = 20000;
    private volatile int targetBitrateKbps = 24300;

    private volatile String currentUrl = "";
    private volatile String pendingError = null;

    // Capture-thread state only.
    private static final int JPEG_Q_MIN = 35;
    private static final int JPEG_Q_MAX = 92;
    private static final int JPEG_Q_START = 76;

    private final CRC32 crc = new CRC32();
    private int lastCrc = 0;
    private boolean hasLastCrc = false;
    private long lastFrameTime = 0;
    private boolean drainScheduled = false;
    private int jpegQuality = JPEG_Q_START;

    // Bitrate / quality controller state (capture thread only).
    private double tokenBytes = 0;
    private long lastTokenNs = 0;
    private long retryAfterUptimeMs = 0;
    private long bitrateWindowStartNs = 0;
    private long statBytes = 0;
    private int statFrames = 0;
    private long lastPublishNs = 0;
    private double fpsEwma = 0;

    // Published-frame telemetry (capture thread writes, HTTP threads read).
    private volatile int actualFpsX10 = 0;
    private volatile int actualKbps = 0;
    private volatile long lastPublishUptimeMs = 0;

    // Reused frame buffers (capture thread only) to avoid allocating a
    // multi-megabyte bitmap on every frame.
    private Bitmap frameBitmap;
    private int frameBitmapW = 0;
    private int frameBitmapH = 0;
    private byte[] rowScratch = new byte[0];
    private byte[] packedScratch = new byte[0];
    private final ByteArrayOutputStream jpegOut = new ByteArrayOutputStream(128 * 1024);

    private final Runnable rotationCheck = new Runnable() {
        @Override
        public void run() {
            if (stopping) return;
            Point size = currentRealSize();
            if (scrcpyMode) {
                if (size.x == realW && size.y == realH) return;
                realW = size.x;
                realH = size.y;
                // Frame dimensions come from the encoder's SPS (parsed in
                // ScrcpySession when the restarted encoder sends its new
                // config). Do not overwrite them with the display-size guess
                // here: that estimate could still lag the rotation and would
                // fight with the authoritative SPS size until the next config.
                if (!encoderRunning) {
                    int[] dims = ScrcpySession.scrcpyDims(realW, realH, resolutionCode);
                    frameW = dims[0];
                    frameH = dims[1];
                }
                CastState.updateFrameInfo(frameW, frameH, realW, realH);
                pipelineStage = "屏幕方向变化 " + realW + "x" + realH;
                return;
            }
            if (mediaProjection == null) return;
            if (size.x == realW && size.y == realH) return;
            try {
                rebuildVirtualDisplay();
            } catch (Throwable t) {
                failAsync("更新屏幕方向失败：" + safeMessage(t));
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        captureThread = new HandlerThread("LanMirror-Capture",
                android.os.Process.THREAD_PRIORITY_DISPLAY);
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());
        controlThread = new HandlerThread("LanMirror-Control");
        controlThread.start();
        controlHandler = new Handler(controlThread.getLooper());
        displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        connectivityManager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        createNotificationChannel();
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        audioRoute = prefs.getString("audio_route", "both");
        rotateMode = prefs.getString("rotate_mode", "auto");
        // v3.8 and earlier repurposed the browser rotate button to change the
        // phone's system rotation. Remove that preference and undo a leftover
        // portrait/landscape lock once; rotation now only affects presentation.
        if (prefs.contains("rotate_mode")) {
            final boolean restoreAuto = !"auto".equals(rotateMode);
            prefs.edit().remove("rotate_mode").apply();
            rotateMode = "auto";
            if (restoreAuto) restoreAutoRotationOnce();
        }
        loadPrefs(prefs);
        try {
            indexHtml = readAsset("index.html");
        } catch (Exception e) {
            indexHtml = ("<!doctype html><meta charset=utf-8><h2>控制页面加载失败</h2>")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            String requestedMode = intent == null ? null : intent.getStringExtra(EXTRA_CAPTURE_MODE);
            boolean wantScrcpy = CAPTURE_MODE_SCRCPY.equals(requestedMode);
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            // startForegroundService() contract: promote to foreground immediately,
            // before any early return, otherwise Android kills the app with
            // ForegroundServiceDidNotStartInTimeException.
            try {
                Notification notification = buildNotification("正在启动投屏…");
                if (wantScrcpy) {
                    if (Build.VERSION.SDK_INT >= 34) {
                        startForeground(NOTIF_ID, notification,
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                    } else {
                        startForeground(NOTIF_ID, notification);
                    }
                } else if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIF_ID, notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
                } else {
                    startForeground(NOTIF_ID, notification);
                }
            } catch (Throwable t) {
                pendingError = "无法启动前台投屏服务：" + safeMessage(t);
                stopSelf();
                return START_NOT_STICKY;
            }
            if (started || mediaProjection != null) {
                final boolean switchMode = wantScrcpy != scrcpyMode;
                if (switchMode && captureHandler != null) {
                    final int rc = resultCode;
                    final Intent rd = resultData;
                    captureHandler.post(() -> {
                        ScrcpySession old = scrcpySession;
                        if (old != null) old.stop();
                        scrcpySession = null;
                        if (mediaProjection != null) {
                            try {
                                mediaProjection.stop();
                            } catch (Throwable ignored) {
                            }
                            mediaProjection = null;
                        }
                        stopProjectionAudio();
                        started = false;
                        if (wantScrcpy) {
                            scrcpyMode = true;
                            captureMode = CAPTURE_MODE_SCRCPY;
                            try {
                                startCastScrcpy();
                            } catch (Throwable t) {
                                pendingError = "启动投屏失败：" + safeMessage(t);
                            }
                        } else if (rd != null) {
                            scrcpyMode = false;
                            captureMode = CAPTURE_MODE_PROJECTION;
                            try {
                                startCast(rc, rd);
                            } catch (Throwable t) {
                                pendingError = "启动投屏失败：" + safeMessage(t);
                            }
                        }
                    });
                }
                return START_NOT_STICKY;
            }
            if (wantScrcpy) {
                acquireLocks();
                try {
                    startCastScrcpy();
                } catch (Throwable t) {
                    pendingError = "启动无 Shizuku 投屏失败：" + safeMessage(t);
                    stopSelf();
                }
                return START_NOT_STICKY;
            }
            if (resultData == null) {
                pendingError = "未获得屏幕录制授权";
                stopSelf();
                return START_NOT_STICKY;
            }
            acquireLocks();
            try {
                startCast(resultCode, resultData);
            } catch (Throwable t) {
                pendingError = "启动投屏失败：" + safeMessage(t);
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (!started) stopSelf();
        return START_NOT_STICKY;
    }

    private void startCast(int resultCode, Intent resultData) throws Exception {
        frameHub = new FrameHub();
        httpServer = new LanHttpServer(new ServerHandler());
        httpServer.setBackpressureListener(this::requestEncoderSyncFrame);
        int port = httpServer.start(PORT_START, PORT_ATTEMPTS);

        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (manager == null) throw new IllegalStateException("系统不支持屏幕录制");
        MediaProjection projection = manager.getMediaProjection(resultCode, resultData);
        if (projection == null) throw new IllegalStateException("系统未返回屏幕录制会话");
        mediaProjection = projection;
        startProjectionAudio();

        projectionCallback = new MediaProjection.Callback() {
            @Override
            public void onStop() {
                mainHandler.post(() -> {
                    if (stopping) return;
                    pendingError = "屏幕录制已被系统停止";
                    stopSelf();
                });
            }
        };
        projection.registerCallback(projectionCallback, mainHandler);

        registerDisplayListener();
        registerNetworkCallback();

        transport = "mjpeg";
        final CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] failure = new Throwable[1];
        captureHandler.post(() -> {
            try {
                rebuildVirtualDisplay();
            } catch (Throwable t) {
                failure[0] = t;
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(6, TimeUnit.SECONDS)) {
            throw new IllegalStateException("创建屏幕采集超时");
        }
        if (failure[0] != null) {
            throw new IllegalStateException(safeMessage(failure[0]));
        }

        started = true;
        currentUrl = "";
        refreshAddress();
        CastState.setRunning(currentUrl, port, frameW, frameH, realW, realH,
                targetFps, resolutionCode, resolutionLabel,
                bitrateMode, manualBitrateKbps, targetBitrateKbps);
        updateNotification();
    }

    /**
     * scrcpy capture mode: scrcpy-server runs through the on-device ADB
     * wireless-debugging connection (adb-shell uid) and creates
     * a SurfaceControl display mirror, so it captures the real screen
     * including status bar, notification shade, control center and navigation
     * bar (unlike Android 14+ MediaProjection single-app sharing).
     */
    private void startCastScrcpy() throws Exception {
        AdbClient adb = AdbClient.getInstance(this);
        if (!adb.isConnected()) {
            lastStreamError = adb.getConnectionError();
            pipelineStage = "无线调试已断开，正在自动重连…";
            startAdbReconnectAsync(4000L);
        }
        scrcpyMode = true;
        captureMode = CAPTURE_MODE_SCRCPY;
        frameHub = new FrameHub();
        httpServer = new LanHttpServer(new ServerHandler());
        // On WS backpressure, force a fresh encoder start (config + IDR) so a
        // lagging client resyncs in ~150 ms instead of waiting for the next
        // natural keyframe. requestEncoderSyncFrame is throttled to 700 ms.
        httpServer.setBackpressureListener(this::requestEncoderSyncFrame);
        int port = httpServer.start(PORT_START, PORT_ATTEMPTS);

        registerDisplayListener();
        registerNetworkCallback();

        Point real = currentRealSize();
        realW = real.x;
        realH = real.y;
        int[] dims = ScrcpySession.scrcpyDims(realW, realH, resolutionCode);
        frameW = dims[0];
        frameH = dims[1];
        transport = "mjpeg";
        resetEncoderStats();
        targetBitrateKbps = computeTargetBitrateKbps(frameW, frameH, targetFps);
        CastState.updateFrameInfo(frameW, frameH, realW, realH);
        CastState.updateConfig(resolutionCode, resolutionLabel, targetFps,
                bitrateMode, manualBitrateKbps, targetBitrateKbps);

        started = true;
        currentUrl = "";
        refreshAddress();
        CastState.setRunning(currentUrl, port, frameW, frameH, realW, realH,
                targetFps, resolutionCode, resolutionLabel,
                bitrateMode, manualBitrateKbps, targetBitrateKbps);
        updateNotification();
    }

    private int computeTargetBitrateKbps(int w, int h, int fps) {
        if ("manual".equals(bitrateMode)) return manualBitrateKbps;
        int auto = autoBitrateKbps(w, h, fps);
        if (scrcpyMode) auto = Math.min(auto, SCRCPY_AUTO_BITRATE_CAP_KBPS);
        return auto;
    }

    /**
     * Creates the virtual display once, or resizes the existing one together
     * with a fresh ImageReader surface (required on Android 14+, where
     * createVirtualDisplay() may only be called once per MediaProjection).
     * Runs on the capture thread.
     */
    private void rebuildVirtualDisplay() throws Exception {
        if (stopping) return;
        if (videoEncoder != null && encoderRunning) {
            restartEncoderPipeline();
            return;
        }
        MediaProjection projection = mediaProjection;
        if (projection == null) throw new IllegalStateException("屏幕录制会话不存在");

        Point real = currentRealSize();
        int rw = real.x;
        int rh = real.y;
        int realShort = Math.min(rw, rh);
        int targetShort = shortSideForResolution(resolutionCode, realShort);
        float scale = targetShort / (float) Math.max(1, realShort);
        int vw = makeEven(Math.round(rw * scale));
        int vh = makeEven(Math.round(rh * scale));
        int density = Math.max(160,
                Math.round(getResources().getDisplayMetrics().densityDpi * scale));

        if (virtualDisplay != null && imageReader != null
                && vw == frameW && vh == frameH && rw == realW && rh == realH) {
            return;
        }

        releaseFrameBitmap();
        ImageReader newReader = ImageReader.newInstance(vw, vh, PixelFormat.RGBA_8888, 3);
        final int targetW = vw;
        final int targetH = vh;
        newReader.setOnImageAvailableListener(reader -> onImageAvailable(reader, targetW, targetH),
                captureHandler);

        ImageReader oldReader = imageReader;
        if (virtualDisplay == null) {
            VirtualDisplay created = projection.createVirtualDisplay(
                    "LanMirror", vw, vh, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newReader.getSurface(), null, captureHandler);
            if (created == null) {
                try {
                    newReader.close();
                } catch (Throwable ignored) {
                }
                throw new IllegalStateException("创建虚拟屏幕失败");
            }
            virtualDisplay = created;
            imageReader = newReader;
        } else {
            imageReader = newReader;
            try {
                virtualDisplay.resize(vw, vh, density);
                virtualDisplay.setSurface(newReader.getSurface());
            } catch (RuntimeException e) {
                imageReader = oldReader;
                try {
                    newReader.setOnImageAvailableListener(null, null);
                    newReader.close();
                } catch (Throwable ignored) {
                }
                throw e;
            }
            if (oldReader != null) {
                try {
                    oldReader.setOnImageAvailableListener(null, null);
                } catch (Throwable ignored) {
                }
                try {
                    oldReader.close();
                } catch (Throwable ignored) {
                }
            }
        }

        realW = rw;
        realH = rh;
        frameW = vw;
        frameH = vh;
        hasLastCrc = false;
        lastCrc = 0;
        lastFrameTime = 0;
        drainScheduled = false;
        jpegQuality = JPEG_Q_START;
        resetEncoderStats();
        targetBitrateKbps = "manual".equals(bitrateMode)
                ? manualBitrateKbps : autoBitrateKbps(vw, vh, targetFps);
        transport = "mjpeg";
        CastState.updateFrameInfo(vw, vh, rw, rh);
        CastState.updateConfig(resolutionCode, resolutionLabel, targetFps,
                bitrateMode, manualBitrateKbps, targetBitrateKbps);
    }

    // ---------------------------------------------------------------------
    // Low-latency MediaCodec video pipeline (H.265 primary, H.264 fallback)
    // ---------------------------------------------------------------------

    private void startEncoderPipeline(String requestedCodec, LanHttpServer.WebSocketClient requester) {
        if (stopping) return;
        final String codecName;
        if ("av1".equals(requestedCodec)) {
            if (!scrcpyMode) {
                LanHttpServer s0 = httpServer;
                if (requester != null) {
                    sendWsError(requester, "av1", "AV1 仅增强模式支持");
                    requester.close(1011, "av1 unsupported");
                } else if (s0 != null) {
                    s0.broadcastWebSocketText(errorWsJson("av1", "AV1 仅增强模式支持"));
                    s0.closeAllWebSockets(1011, "av1 unsupported");
                }
                return;
            }
            codecName = "av1";
        } else {
            codecName = "hevc".equals(requestedCodec) ? "hevc" : "avc";
        }
        if (scrcpyMode) {
            startScrcpyPipeline(codecName, requester);
            return;
        }
        LanHttpServer srv = httpServer;
        if (srv == null) return;
        if (srv.getWebSocketCount() <= 0) return;

        if (videoEncoder != null && encoderRunning) {
            if (codecName.equals(encoderCodec)) {
                String cfg = encoderConfigJson;
                if (requester != null && requester.isOpen() && cfg != null) {
                    requester.sendText(cfg);
                }
                requestEncoderSyncFrame();
                return;
            }
            // The page switches codecs by closing the old WebSocket and
            // immediately opening the other one; the old close event can
            // arrive after the new connection, so switch here instead of
            // rejecting the fallback codec as "busy".
            stopEncoderInternal();
            srv.closeWebSocketsNotCodec(codecName, 1000, "codec switch");
        }

        MediaProjection projection = mediaProjection;
        if (projection == null || virtualDisplay == null) {
            if (requester != null) {
                sendWsError(requester, codecName, "屏幕采集尚未就绪");
                requester.close(1011, "not ready");
            }
            return;
        }

        Point real = currentRealSize();
        int rw = real.x;
        int rh = real.y;
        int realShort = Math.min(rw, rh);
        int targetShort = shortSideForResolution(resolutionCode, realShort);
        float scale = targetShort / (float) Math.max(1, realShort);
        int vw = makeEven(Math.round(rw * scale));
        int vh = makeEven(Math.round(rh * scale));
        int density = Math.max(160,
                Math.round(getResources().getDisplayMetrics().densityDpi * scale));

        String mime = "hevc".equals(codecName)
                ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        MediaCodec codec = null;
        Surface inputSurface = null;
        try {
            int bitrateBps = Math.max(100000, targetBitrateKbps * 1000);
            codec = createConfiguredEncoder(mime, vw, vh, bitrateBps, targetFps);
            inputSurface = codec.createInputSurface();
            codec.start();

            if (vw != frameW || vh != frameH || rw != realW || rh != realH) {
                virtualDisplay.resize(vw, vh, density);
            }
            virtualDisplay.setSurface(inputSurface);
        } catch (Throwable t) {
            if (inputSurface != null) {
                try {
                    inputSurface.release();
                } catch (Throwable ignored) {
                }
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
            String message = "hevc".equals(codecName) ? "H.265 硬件编码不可用" : "H.264 硬件编码不可用";
            if (requester != null) {
                sendWsError(requester, codecName, message);
                requester.close(1011, "encoder unavailable");
            } else {
                srv.broadcastWebSocketText(errorWsJson(codecName, message));
                srv.closeAllWebSockets(1011, "encoder unavailable");
            }
            // The old ImageReader surface may have been resized before the
            // failure; rebuild it cleanly so MJPEG fallback keeps working.
            try {
                ImageReader old = imageReader;
                imageReader = null;
                if (old != null) {
                    try {
                        old.setOnImageAvailableListener(null, null);
                    } catch (Throwable ignored) {
                    }
                    old.close();
                }
                rebuildVirtualDisplay();
            } catch (Throwable ignored) {
            }
            return;
        }

        // Encoder is running: switch the pipeline over to it.
        ImageReader oldReader = imageReader;
        imageReader = null;
        if (oldReader != null) {
            try {
                oldReader.setOnImageAvailableListener(null, null);
            } catch (Throwable ignored) {
            }
            try {
                oldReader.close();
            } catch (Throwable ignored) {
            }
        }
        releaseFrameBitmap();
        realW = rw;
        realH = rh;
        frameW = vw;
        frameH = vh;
        encoderW = vw;
        encoderH = vh;
        encoderCodec = codecName;
        videoEncoder = codec;
        encoderInputSurface = inputSurface;
        encoderConfigJson = null;
        lastAudioConfigPacket = null;
        encoderFormatReady = false;
        transport = codecName;
        resetEncoderStats();
        hasLastCrc = false;
        lastCrc = 0;
        lastFrameTime = 0;
        drainScheduled = false;
        targetBitrateKbps = "manual".equals(bitrateMode)
                ? manualBitrateKbps : autoBitrateKbps(vw, vh, targetFps);
        CastState.updateFrameInfo(vw, vh, rw, rh);
        CastState.updateConfig(resolutionCode, resolutionLabel, targetFps,
                bitrateMode, manualBitrateKbps, targetBitrateKbps);

        srv.closeMjpegStreams();
        int generation = encoderGeneration.incrementAndGet();
        encoderRunning = true;
        startEncoderOutputThread(codec, codecName, generation, vw, vh);
        requestEncoderSyncFrame();
    }

    /**
     * Configures the hardware surface encoder with scrcpy-style low-latency
     * flags. Variants are tried from richest to plainest so that vendors that
     * reject an optional key (max-bframes, color-range, ...) still get the
     * important latency=1 / repeat-frame / max-fps-to-encoder settings.
     */
    private MediaCodec createConfiguredEncoder(String mime, int width, int height,
                                               int bitrateBps, int fps) throws Exception {
        Throwable firstError = null;
        int[] modes = new int[]{
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        };
        for (int mode : modes) {
            for (int variant = 0; variant < 5; variant++) {
                MediaCodec codec = null;
                try {
                    codec = MediaCodec.createEncoderByType(mime);
                    MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
                    format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                    format.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
                    // Like scrcpy: this is only the nominal rate used to
                    // initialise the codec; real output is capped below.
                    format.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
                    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                    format.setInteger(MediaFormat.KEY_BITRATE_MODE, mode);
                    if (variant <= 3) {
                        // Emit one frame as soon as one frame is queued:
                        // without this many encoders buffer several frames.
                        format.setInteger(MediaFormat.KEY_LATENCY, 1);
                        // Show the first frame immediately and keep the last
                        // frame alive while the screen is static (scrcpy).
                        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L);
                        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    }
                    if (variant <= 4) {
                        try {
                            // Must be a float; an int value is ignored by
                            // Qualcomm/MediaTek surface encoders.
                            format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER,
                                    (float) Math.max(1, fps));
                        } catch (Throwable ignored) {
                        }
                    }
                    if (variant <= 2) {
                        try {
                            format.setInteger(MediaFormat.KEY_COLOR_RANGE,
                                    MediaFormat.COLOR_RANGE_LIMITED);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (variant <= 1) {
                        try {
                            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                        } catch (Throwable ignored) {
                        }
                    }
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    return codec;
                } catch (Throwable t) {
                    if (firstError == null) firstError = t;
                    if (codec != null) {
                        try {
                            codec.release();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }
        if (firstError instanceof Exception) throw (Exception) firstError;
        throw new IllegalStateException(safeMessage(firstError));
    }

    // ---------------------------------------------------------------------
    // ADB + scrcpy-server capture pipeline
    // ---------------------------------------------------------------------

    private volatile boolean adbReconnecting = false;

    private void startAdbReconnectAsync(final long budgetMs) {
        final AdbClient client;
        try {
            client = AdbClient.getInstance(this);
        } catch (Throwable t) {
            return;
        }
        if (client.isConnected() || adbReconnecting) return;
        adbReconnecting = true;
        Thread t = new Thread(() -> {
            boolean ok = false;
            try {
                ok = client.ensureConnected(budgetMs);
            } catch (Throwable ignored) {
            }
            adbReconnecting = false;
            if (captureHandler == null) return;
            final boolean connected = ok && client.isConnected();
            captureHandler.post(() -> {
                if (stopping || !scrcpyMode) return;
                LanHttpServer srv = httpServer;
                if (connected) {
                    pipelineStage = "无线调试已自动重连";
                    lastStreamError = "";
                    // A WebSocket client may already be waiting for this codec.
                    String wanted = srv == null ? "" : srv.getRequestedWebSocketCodec();
                    if (!wanted.isEmpty() && !encoderRunning) {
                        startScrcpyPipeline(wanted, null);
                    } else if (!wanted.isEmpty()) {
                        // Session was set up in a waiting state: restart it.
                        stopScrcpyInternal();
                        startScrcpyPipeline(wanted, null);
                    }
                } else if (encoderRunning) {
                    String reason = "无线调试连接已断开，自动重连失败";
                    String drop = client.getConnectionError();
                    if (drop != null && !drop.isEmpty()) reason += "：" + drop;
                    failScrcpyPipeline(reason);
                }
            });
        }, "LanMirror-AdbReconnect");
        t.setDaemon(true);
        t.start();
    }

    private void startScrcpyPipeline(final String codecName,
                                      LanHttpServer.WebSocketClient requester) {
        if (stopping || !scrcpyMode) return;
        lastStreamError = "";
        pipelineStage = "请求启动 " + codecName;
        LanHttpServer srv = httpServer;
        if (srv == null || srv.getWebSocketCount() <= 0) return;

        if (encoderRunning) {
            if (codecName.equals(encoderCodec)) {
                pipelineStage = "复用已运行的 " + codecName + " 会话";
                String cfg = encoderConfigJson;
                if (requester != null && requester.isOpen() && cfg != null && encoderFormatReady) {
                    requester.sendText(cfg);
                }
                requestEncoderSyncFrame();
                return;
            }
            pipelineStage = "切换编码 " + encoderCodec + " → " + codecName;
            // Fallback from H.265 to H.264 (or vice versa): stop the old
            // session and start the requested one even if the old WebSocket's
            // close callback has not been processed yet.
            stopScrcpyInternal();
            srv.closeWebSocketsNotCodec(codecName, 1000, "codec switch");
        }

        Point real = currentRealSize();
        final int rw = real.x;
        final int rh = real.y;
        final int[] dims = ScrcpySession.scrcpyDims(rw, rh, resolutionCode);
        realW = rw;
        realH = rh;
        frameW = dims[0];
        frameH = dims[1];
        encoderW = dims[0];
        encoderH = dims[1];
        encoderCodec = codecName;
        encoderConfigJson = null;
        lastAudioConfigPacket = null;
        encoderFormatReady = false;
        encoderStarting = true;
        encoderRunning = true;
        transport = codecName;
        resetEncoderStats();
        hasLastCrc = false;
        lastCrc = 0;
        lastFrameTime = 0;
        lastScrcpyResetUptimeMs = SystemClock.uptimeMillis();
        targetBitrateKbps = computeTargetBitrateKbps(frameW, frameH, targetFps);
        CastState.updateFrameInfo(frameW, frameH, realW, realH);
        CastState.updateConfig(resolutionCode, resolutionLabel, targetFps,
                bitrateMode, manualBitrateKbps, targetBitrateKbps);

        AdbClient adbClient;
        try {
            adbClient = AdbClient.getInstance(this);
        } catch (Throwable t) {
            encoderRunning = false;
            encoderStarting = false;
            if (requester != null) {
                sendWsError(requester, codecName, "ADB 客户端初始化失败：" + safeMessage(t));
                requester.close(1011, "adb init failed");
            }
            updateScrcpyIdleState();
            return;
        }
        if (!adbClient.isConnected()) {
            // Wireless debugging connection dropped while idle. Try to
            // re-establish it before giving up; the browser keeps waiting
            // for the codec config for up to 9 seconds.
            pipelineStage = "无线调试已断开，正在自动重连…";
            lastStreamError = adbClient.getConnectionError();
            if (!adbReconnecting) {
                adbReconnecting = true;
                final AdbClient reconnectClient = adbClient;
                final String wantedCodec = codecName;
                new Thread(() -> {
                    boolean ok = false;
                    try {
                        ok = reconnectClient.ensureConnected(5000L);
                    } catch (Throwable ignored) {
                    }
                    adbReconnecting = false;
                    final boolean connected = ok && reconnectClient.isConnected();
                    if (captureHandler == null) return;
                    captureHandler.post(() -> {
                        if (stopping || !scrcpyMode) return;
                        if (connected) {
                            pipelineStage = "无线调试已自动重连，启动 " + wantedCodec;
                            lastStreamError = "";
                            // reset waiting flags so startScrcpyPipeline really starts a session
                            encoderRunning = false;
                            encoderStarting = false;
                            encoderCodec = "";
                            encoderConfigJson = null;
        lastAudioConfigPacket = null;
                            encoderFormatReady = false;
                            LanHttpServer s = httpServer;
                            if (s != null && s.getWebSocketCount() > 0) {
                                String liveCodec = s.getRequestedWebSocketCodec();
                                startScrcpyPipeline(liveCodec.isEmpty() ? wantedCodec : liveCodec, null);
                            }
                        } else {
                            String reason = "无线调试连接已断开，自动重连失败";
                            String drop = reconnectClient.getConnectionError();
                            if (drop != null && !drop.isEmpty()) reason += "：" + drop;
                            failScrcpyPipeline(reason);
                        }
                    });
                }, "LanMirror-AdbReconnect").start();
            }
            return;
        }
        srv.closeMjpegStreams();
        final int generation = encoderGeneration.incrementAndGet();
        final int maxSize = ScrcpySession.scrcpyMaxSize(rw, rh, resolutionCode);
        final int bitrate = targetBitrateKbps;
        final int fps = targetFps;
        final ScrcpySession[] sessionHolder = new ScrcpySession[1];
        final boolean[] gotFirstFrame = new boolean[]{false};
        pipelineStage = "安装/启动 scrcpy-server (" + codecName + ")";
        final ScrcpySession session = new ScrcpySession(this, adbClient, codecName, maxSize, fps, bitrate,
                new ScrcpySession.Listener() {
                    @Override
                    public void onConfig(String configCodec, int width, int height, byte[] csd) {
                        if (stopping || scrcpySession != sessionHolder[0] || !encoderRunning
                                || encoderGeneration.get() != generation) {
                            return;
                        }
                        String json = buildEncoderConfigJson(configCodec, width, height,
                                csd, new byte[0]);
                        if (json == null) return;
                        encoderW = width;
                        encoderH = height;
                        frameW = width;
                        frameH = height;
                        encoderConfigJson = json;
                        encoderFormatReady = true;
                        encoderStarting = false;
                        pipelineStage = "已收到 " + configCodec + " 参数 " + width + "x" + height
                                + "，csd=" + (csd == null ? 0 : csd.length) + "B";
                        LanHttpServer s = httpServer;
                        if (s != null) s.broadcastWebSocketText(json);
                        CastState.updateFrameInfo(width, height, realW, realH);
                        CastState.updateConfig(resolutionCode, resolutionLabel, targetFps,
                                bitrateMode, manualBitrateKbps, targetBitrateKbps);
                    }

                    @Override
                    public void onFrame(boolean keyframe, long ptsUs, byte[] data) {
                        if (stopping || scrcpySession != sessionHolder[0] || !encoderRunning
                                || encoderGeneration.get() != generation) {
                            return;
                        }
                        if (!gotFirstFrame[0]) {
                            gotFirstFrame[0] = true;
                            pipelineStage = "已输出首帧 (" + codecName + "，" + data.length + "B)";
                        }
                        byte[] packet = new byte[9 + data.length];
                        packet[0] = (byte) (keyframe ? 1 : 0);
                        for (int i = 0; i < 8; i++) {
                            packet[1 + i] = (byte) ((ptsUs >>> (56 - i * 8)) & 0xffL);
                        }
                        System.arraycopy(data, 0, packet, 9, data.length);
                        LanHttpServer s = httpServer;
                        if (s != null) s.broadcastWebSocketBinary(packet);
                        recordPublished(data.length);
                    }

                    @Override
                    public void onAudioConfig(byte[] csd) {
                        publishAudioPacket(true, true, 0, csd);
                    }

                    @Override
                    public void onAudioFrame(boolean keyframe, long ptsUs, byte[] data) {
                        if (stopping || scrcpySession != sessionHolder[0]) return;
                        publishAudioPacket(false, keyframe, ptsUs, data);
                    }

                    @Override
                    public void onFatal(String message) {
                        if (captureHandler == null) return;
                        captureHandler.post(() -> {
                            if (!stopping && scrcpySession == sessionHolder[0] && encoderRunning
                                    && encoderGeneration.get() == generation) {
                                failScrcpyPipeline(message);
                            }
                        });
                    }
                },
                () -> {
                    Point p = currentRealSize();
                    return ScrcpySession.scrcpyDims(p.x, p.y, resolutionCode);
                });
        session.setAudioEnabled(!"phone".equals(audioRoute));
        uhidCreated = false;
        sessionHolder[0] = session;
        scrcpySession = session;
        session.start();
    }

    private void stopScrcpyInternal() {
        encoderRunning = false;
        encoderStarting = false;
        encoderGeneration.incrementAndGet();
        ScrcpySession session = scrcpySession;
        scrcpySession = null;
        if (session != null) {
            try {
                session.stop();
            } catch (Throwable ignored) {
            }
        }
        encoderConfigJson = null;
        lastAudioConfigPacket = null;
        encoderFormatReady = false;
        encoderCodec = "";
        encoderW = 0;
        encoderH = 0;
        transport = "mjpeg";
    }

    private void updateScrcpyIdleState() {
        if (!scrcpyMode || stopping) return;
        Point p = currentRealSize();
        realW = p.x;
        realH = p.y;
        int[] dims = ScrcpySession.scrcpyDims(realW, realH, resolutionCode);
        frameW = dims[0];
        frameH = dims[1];
        transport = "mjpeg";
        targetBitrateKbps = computeTargetBitrateKbps(frameW, frameH, targetFps);
        CastState.updateFrameInfo(frameW, frameH, realW, realH);
        CastState.updateConfig(resolutionCode, resolutionLabel, targetFps,
                bitrateMode, manualBitrateKbps, targetBitrateKbps);
    }

    private void failScrcpyPipeline(String message) {
        if (stopping || !scrcpyMode) return;
        lastStreamError = message == null ? "" : message;
        pipelineStage = "失败：" + lastStreamError;
        String codecName = encoderCodec;
        LanHttpServer srv = httpServer;
        if (srv != null) {
            srv.broadcastWebSocketText(errorWsJson(codecName, message));
            srv.closeAllWebSockets(1011, "scrcpy failed");
        }
        stopEncoderInternal();
        updateScrcpyIdleState();
    }

    private void startEncoderOutputThread(final MediaCodec codec, final String codecName,
                                          final int generation, final int width, final int height) {
        Thread t = new Thread(() -> encoderOutputLoop(codec, codecName, generation, width, height),
                "LanMirror-VideoOut");
        t.setDaemon(true);
        encoderOutputThread = t;
        t.start();
    }

    private void encoderOutputLoop(MediaCodec codec, String codecName, int generation,
                                   int width, int height) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        } catch (Throwable ignored) {
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!stopping && encoderRunning && encoderGeneration.get() == generation
                && videoEncoder == codec) {
            int index;
            try {
                index = codec.dequeueOutputBuffer(info, 10000);
            } catch (Throwable t) {
                break;
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                try {
                    MediaFormat fmt = codec.getOutputFormat();
                    byte[] csd0 = bytesFromBuffer(fmt.getByteBuffer("csd-0"));
                    byte[] csd1 = bytesFromBuffer(fmt.getByteBuffer("csd-1"));
                    String configJson = buildEncoderConfigJson(codecName, width, height, csd0, csd1);
                    if (configJson != null && encoderRunning
                            && encoderGeneration.get() == generation) {
                        encoderConfigJson = configJson;
                        encoderFormatReady = true;
                        LanHttpServer srv = httpServer;
                        if (srv != null) srv.broadcastWebSocketText(configJson);
                    }
                } catch (Throwable ignored) {
                }
                continue;
            }
            if (index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue;
            if (index < 0) continue;
            try {
                ByteBuffer out = codec.getOutputBuffer(index);
                if (out != null && info.size > 0
                        && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    out.position(info.offset);
                    out.limit(info.offset + info.size);
                    byte[] data = new byte[info.size];
                    out.get(data);
                    data = ensureAnnexB(data);
                    boolean keyframe = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            || containsKeyframeNal(data, codecName);
                    byte[] packet = new byte[9 + data.length];
                    packet[0] = (byte) (keyframe ? 1 : 0);
                    long ptsUs = info.presentationTimeUs;
                    for (int i = 0; i < 8; i++) {
                        packet[1 + i] = (byte) (ptsUs >>> (8 * (7 - i)));
                    }
                    System.arraycopy(data, 0, packet, 9, data.length);
                    LanHttpServer srv = httpServer;
                    if (srv != null) srv.broadcastWebSocketBinary(packet);
                    recordPublished(data.length);
                }
            } catch (Throwable ignored) {
            } finally {
                try {
                    codec.releaseOutputBuffer(index, false);
                } catch (Throwable ignored) {
                }
            }
        }
        // Unexpected encoder death while still active: restore the fallback
        // pipeline and let browsers reconnect automatically.
        if (!stopping && encoderRunning && encoderGeneration.get() == generation
                && videoEncoder == codec && captureHandler != null) {
            captureHandler.post(() -> {
                if (!stopping && encoderRunning && encoderGeneration.get() == generation
                        && videoEncoder == codec) {
                    failEncoderAndRestore("视频编码意外中断");
                }
            });
        }
    }

    private static byte[] bytesFromBuffer(ByteBuffer buffer) {
        if (buffer == null) return null;
        try {
            ByteBuffer dup = buffer.duplicate();
            dup.rewind();
            int remaining = dup.remaining();
            if (remaining <= 0) return null;
            byte[] out = new byte[remaining];
            dup.get(out);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private String buildEncoderConfigJson(String codecName, int width, int height,
                                          byte[] csd0, byte[] csd1) {
        try {
            JSONObject json = new JSONObject();
            json.put("type", "config");
            json.put("codec", codecName);
            json.put("width", width);
            json.put("height", height);
            json.put("fps", targetFps);
            if (csd0 != null && csd0.length > 0) {
                json.put("csd0", Base64.encodeToString(csd0, Base64.NO_WRAP));
            }
            if (csd1 != null && csd1.length > 0) {
                json.put("csd1", Base64.encodeToString(csd1, Base64.NO_WRAP));
            }
            return json.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String errorWsJson(String codecName, String message) {
        try {
            JSONObject json = new JSONObject();
            json.put("type", "error");
            json.put("codec", codecName);
            json.put("message", message);
            return json.toString();
        } catch (Throwable t) {
            return "{\"type\":\"error\"}";
        }
    }

    private void sendWsError(LanHttpServer.WebSocketClient client, String codecName, String message) {
        if (message != null) lastStreamError = message;
        if (client == null || !client.isOpen()) return;
        try {
            client.sendText(errorWsJson(codecName, message));
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasAnnexBStartCode(byte[] data) {
        if (data == null || data.length < 3) return false;
        for (int i = 0; i + 2 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) return true;
        }
        return false;
    }

    private static byte[] ensureAnnexB(byte[] data) {
        if (data == null || data.length == 0) return data;
        if (hasAnnexBStartCode(data)) return data;
        // Some codec implementations emit 4-byte length-prefixed NAL units;
        // convert those to Annex-B so the browser demuxer can parse them.
        int n = data.length;
        int pos = 0;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(n + 16);
        boolean parsedAny = false;
        boolean ok = true;
        while (pos < n) {
            if (pos + 4 > n) {
                ok = false;
                break;
            }
            int len = ((data[pos] & 0xFF) << 24)
                    | ((data[pos + 1] & 0xFF) << 16)
                    | ((data[pos + 2] & 0xFF) << 8)
                    | (data[pos + 3] & 0xFF);
            if (len <= 0 || pos + 4 + len > n) {
                ok = false;
                break;
            }
            out.write(0);
            out.write(0);
            out.write(0);
            out.write(1);
            out.write(data, pos + 4, len);
            pos += 4 + len;
            parsedAny = true;
        }
        if (ok && parsedAny && pos == n) {
            return out.toByteArray();
        }
        byte[] withStartCode = new byte[n + 4];
        withStartCode[0] = 0;
        withStartCode[1] = 0;
        withStartCode[2] = 0;
        withStartCode[3] = 1;
        System.arraycopy(data, 0, withStartCode, 4, n);
        return withStartCode;
    }

    private static boolean containsKeyframeNal(byte[] data, String codecName) {
        if (data == null) return false;
        int n = data.length;
        int i = 0;
        while (i + 3 < n) {
            int scLen = 0;
            if (data[i] == 0 && data[i + 1] == 0) {
                if (data[i + 2] == 1) {
                    scLen = 3;
                } else if (i + 3 < n && data[i + 2] == 0 && data[i + 3] == 1) {
                    scLen = 4;
                }
            }
            if (scLen > 0) {
                int headerPos = i + scLen;
                if (headerPos < n) {
                    int header = data[headerPos] & 0xFF;
                    if ("hevc".equals(codecName)) {
                        int type = (header >>> 1) & 0x3F;
                        if (type >= 16 && type <= 21) return true;
                    } else {
                        int type = header & 0x1F;
                        if (type == 5) return true;
                    }
                }
                i = headerPos + 1;
            } else {
                i++;
            }
        }
        return false;
    }

    private void requestEncoderSyncFrame() {
        if (scrcpyMode) {
            if (!encoderRunning || encoderConfigJson == null) return;
            ScrcpySession session = scrcpySession;
            if (session == null) return;
            long now = SystemClock.uptimeMillis();
            long throttleMs = 450;
            if (now - lastScrcpyResetUptimeMs < throttleMs) return;
            lastScrcpyResetUptimeMs = now;
            try {
                session.resetVideo();
            } catch (Throwable ignored) {
            }
            return;
        }
        MediaCodec codec = videoEncoder;
        if (codec == null || !encoderRunning) return;
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(params);
        } catch (Throwable ignored) {
        }
    }

    private void applyEncoderBitrate(int kbps) {
        if (scrcpyMode) return;
        MediaCodec codec = videoEncoder;
        if (codec == null || !encoderRunning) return;
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, Math.max(100000, kbps * 1000));
            codec.setParameters(params);
        } catch (Throwable ignored) {
        }
    }

    private void stopEncoderInternal() {
        if (scrcpyMode) {
            stopScrcpyInternal();
            return;
        }
        encoderRunning = false;
        encoderStarting = false;
        encoderGeneration.incrementAndGet();
        MediaCodec codec = videoEncoder;
        videoEncoder = null;
        Thread output = encoderOutputThread;
        encoderOutputThread = null;
        if (output != null && output != Thread.currentThread()) {
            try {
                output.join(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (codec != null) {
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
        }
        Surface surface = encoderInputSurface;
        encoderInputSurface = null;
        if (surface != null) {
            try {
                surface.release();
            } catch (Throwable ignored) {
            }
        }
        encoderConfigJson = null;
        lastAudioConfigPacket = null;
        encoderFormatReady = false;
        encoderCodec = "";
        encoderW = 0;
        encoderH = 0;
    }

    private void restartEncoderPipeline() {
        if (stopping) return;
        if (scrcpyMode) {
            String codecForRestart = encoderCodec;
            LanHttpServer s = httpServer;
            if (codecForRestart == null || codecForRestart.isEmpty()
                    || s == null || s.getWebSocketCount() <= 0) {
                stopEncoderInternal();
                updateScrcpyIdleState();
                return;
            }
            stopEncoderInternal();
            startEncoderPipeline(codecForRestart, null);
            return;
        }
        String codecName = encoderCodec;
        LanHttpServer srv = httpServer;
        if (codecName == null || codecName.isEmpty() || videoEncoder == null
                || srv == null || srv.getWebSocketCount() <= 0) {
            stopEncoderInternal();
            try {
                rebuildVirtualDisplay();
            } catch (Throwable t) {
                failAsync("切回兼容画面失败：" + safeMessage(t));
            }
            return;
        }
        stopEncoderInternal();
        startEncoderPipeline(codecName, null);
    }

    private void failEncoderAndRestore(String message) {
        if (stopping) return;
        if (scrcpyMode) {
            failScrcpyPipeline(message);
            return;
        }
        String codecName = encoderCodec;
        LanHttpServer srv = httpServer;
        if (srv != null) {
            srv.broadcastWebSocketText(errorWsJson(codecName, message));
            srv.closeAllWebSockets(1011, "encoder failed");
        }
        stopEncoderInternal();
        try {
            rebuildVirtualDisplay();
        } catch (Throwable t) {
            failAsync("恢复兼容画面失败：" + safeMessage(t));
        }
    }

    private void handleWebSocketClosed(int remaining) {
        if (stopping) return;
        if (scrcpyMode) {
            if (remaining <= 0 && encoderRunning) {
                stopEncoderInternal();
                updateScrcpyIdleState();
            }
            return;
        }
        if (remaining <= 0 && videoEncoder != null && encoderRunning) {
            stopEncoderInternal();
            try {
                rebuildVirtualDisplay();
            } catch (Throwable t) {
                failAsync("切回兼容画面失败：" + safeMessage(t));
            }
        }
    }

    private void requestRebuild() {
        if (captureHandler == null) return;
        captureHandler.post(() -> {
            if (stopping) return;
            if (scrcpyMode) {
                if (encoderRunning) {
                    restartEncoderPipeline();
                } else {
                    updateScrcpyIdleState();
                }
                return;
            }
            try {
                rebuildVirtualDisplay();
            } catch (Throwable t) {
                failAsync("更新画面尺寸失败：" + safeMessage(t));
            }
        });
    }

    private void failAsync(String message) {
        mainHandler.post(() -> {
            if (stopping) return;
            pendingError = message;
            stopSelf();
        });
    }

    private void onImageAvailable(ImageReader reader, int width, int height) {
        if (stopping || reader != imageReader) return;
        long now = SystemClock.uptimeMillis();
        long wait = (lastFrameTime == 0) ? 0 : frameIntervalMs - (now - lastFrameTime);
        if (wait > 2) {
            if (!drainScheduled) {
                drainScheduled = true;
                captureHandler.postDelayed(() -> {
                    drainScheduled = false;
                    if (stopping || reader != imageReader) return;
                    processLatestFrame(reader, width, height);
                }, wait);
            }
            return;
        }
        processLatestFrame(reader, width, height);
    }

    private void processLatestFrame(ImageReader reader, int width, int height) {
        if (stopping || reader != imageReader) return;
        Image image = null;
        try {
            image = reader.acquireLatestImage();
        } catch (Throwable ignored) {
            return;
        }
        if (image == null) return;
        lastFrameTime = SystemClock.uptimeMillis();
        if (lastFrameTime < retryAfterUptimeMs) {
            return; // Waiting for bitrate budget to refill after a dropped frame.
        }
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            if (pixelStride != 4 || rowStride <= 0) return;

            buffer.rewind();
            int limit = Math.min(buffer.limit(), buffer.capacity());
            int rowBytes = width * 4;
            int needed = rowBytes * height;
            boolean tight = rowStride == rowBytes && limit >= needed;

            if (tight) {
                ByteBuffer crcView = buffer.duplicate();
                crcView.position(0);
                crcView.limit(needed);
                crc.reset();
                crc.update(crcView);
                buffer.position(0);
            } else {
                // The graphics buffer can be padded to a wider row stride.
                // Repack only the visible pixels so row padding never affects
                // the change-detection checksum or leaks into the bitmap.
                if (rowStride < rowBytes || (long) rowStride * (height - 1) + rowBytes > limit) {
                    return;
                }
                if (rowScratch.length < rowBytes) rowScratch = new byte[rowBytes];
                if (packedScratch.length < needed) packedScratch = new byte[needed];
                for (int y = 0; y < height; y++) {
                    buffer.position(y * rowStride);
                    buffer.get(rowScratch, 0, rowBytes);
                    System.arraycopy(rowScratch, 0, packedScratch, y * rowBytes, rowBytes);
                }
                crc.reset();
                crc.update(packedScratch, 0, needed);
            }

            int signature = (int) crc.getValue();
            if (hasLastCrc && signature == lastCrc) {
                return; // Static screen: do not spend CPU or LAN bandwidth re-encoding.
            }
            hasLastCrc = true;
            lastCrc = signature;

            Bitmap bitmap = ensureFrameBitmap(width, height);
            if (bitmap == null) return;
            if (tight) {
                buffer.position(0);
                bitmap.copyPixelsFromBuffer(buffer);
            } else {
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packedScratch, 0, needed));
            }

            jpegOut.reset();
            boolean ok = bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpegOut);
            if (!ok) return;
            byte[] jpeg = jpegOut.toByteArray();
            int frameBytes = jpeg.length;

            int targetKbps = targetBitrateKbps;
            int fps = Math.max(1, targetFps);
            double rateBytesPerSec = targetKbps * 1000.0 / 8.0;
            double targetBytes = rateBytesPerSec / fps;

            // Move JPEG quality toward the frame size that fits the bitrate
            // budget (auto mode) or the user's manual cap.
            adaptJpegQuality(frameBytes, targetBytes);

            if (!consumeBitrateBudget(frameBytes, rateBytesPerSec, targetBytes)) {
                // Over budget: retry once enough tokens have been refilled.
                double deficit = Math.max(0.0, frameBytes - tokenBytes);
                long waitMs = (long) Math.ceil(deficit / Math.max(1.0, rateBytesPerSec) * 1000.0);
                retryAfterUptimeMs = SystemClock.uptimeMillis()
                        + Math.max(20L, Math.min(waitMs, 800L));
                hasLastCrc = false;
                lastCrc = 0;
                return;
            }

            FrameHub hub = frameHub;
            if (hub == null || stopping) return;
            hub.publish(jpeg, width, height);
            recordPublished(frameBytes);
        } catch (Throwable ignored) {
        } finally {
            try {
                image.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void adaptJpegQuality(int frameBytes, double targetBytes) {
        if (targetBytes <= 0) return;
        double ratio = frameBytes / targetBytes;
        int q = jpegQuality;
        if (ratio > 1.12) {
            int step = ratio > 1.8 ? 7 : (ratio > 1.4 ? 4 : 2);
            q -= step;
        } else if (ratio < 0.80) {
            int step = ratio < 0.50 ? 6 : (ratio < 0.65 ? 4 : 2);
            q += step;
        }
        jpegQuality = Math.max(JPEG_Q_MIN, Math.min(JPEG_Q_MAX, q));
    }

    /**
     * Token bucket that keeps the average published bitrate at or below the
     * target. Idle credit is capped so the first frame after a static period
     * is always sent immediately.
     */
    private boolean consumeBitrateBudget(int frameBytes, double rateBytesPerSec, double targetBytes) {
        long now = System.nanoTime();
        double burstCap = Math.max(200_000.0,
                Math.max(rateBytesPerSec * 0.30, targetBytes * 3.0));
        if (lastTokenNs == 0) {
            lastTokenNs = now;
            tokenBytes = burstCap;
        } else {
            double elapsed = Math.max(0.0, (now - lastTokenNs) / 1_000_000_000.0);
            lastTokenNs = now;
            tokenBytes = Math.min(burstCap, tokenBytes + rateBytesPerSec * elapsed);
        }
        if (frameBytes <= tokenBytes) {
            tokenBytes -= frameBytes;
            return true;
        }
        return false;
    }

    private void recordPublished(int frameBytes) {
        long nowNs = System.nanoTime();
        long nowMs = SystemClock.uptimeMillis();
        if (lastPublishNs != 0) {
            double dt = (nowNs - lastPublishNs) / 1_000_000_000.0;
            if (dt >= 0.002 && dt < 1.0) {
                double inst = 1.0 / dt;
                fpsEwma = fpsEwma <= 0 ? inst : (fpsEwma * 0.8 + inst * 0.2);
            } else if (dt >= 1.0) {
                fpsEwma = 0;
            }
        }
        lastPublishNs = nowNs;
        lastPublishUptimeMs = nowMs;
        if (bitrateWindowStartNs == 0) {
            bitrateWindowStartNs = nowNs;
            statBytes = 0;
            statFrames = 0;
        }
        statBytes += frameBytes;
        statFrames++;
        double elapsed = (nowNs - bitrateWindowStartNs) / 1_000_000_000.0;
        if (elapsed >= 0.8) {
            actualKbps = (int) Math.round(statBytes * 8.0 / 1000.0 / elapsed);
            statBytes = 0;
            statFrames = 0;
            bitrateWindowStartNs = nowNs;
        }
        actualFpsX10 = (int) Math.round(Math.max(0.0, Math.min(120.0, fpsEwma)) * 10.0);
    }

    private void resetEncoderStats() {
        tokenBytes = 0;
        lastTokenNs = 0;
        retryAfterUptimeMs = 0;
        bitrateWindowStartNs = 0;
        statBytes = 0;
        statFrames = 0;
        lastPublishNs = 0;
        fpsEwma = 0;
        actualFpsX10 = 0;
        actualKbps = 0;
        lastPublishUptimeMs = 0;
    }

    private Bitmap ensureFrameBitmap(int width, int height) {
        if (frameBitmap != null && !frameBitmap.isRecycled()
                && frameBitmapW == width && frameBitmapH == height) {
            return frameBitmap;
        }
        releaseFrameBitmap();
        Bitmap created = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        frameBitmap = created;
        frameBitmapW = width;
        frameBitmapH = height;
        return created;
    }

    private void releaseFrameBitmap() {
        if (frameBitmap != null) {
            try {
                frameBitmap.recycle();
            } catch (Throwable ignored) {
            }
            frameBitmap = null;
        }
        frameBitmapW = 0;
        frameBitmapH = 0;
    }

    private Point currentRealSize() {
        Point p = new Point();
        try {
            Display display = displayManager == null ? null
                    : displayManager.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                display.getRealSize(p);
            }
        } catch (Throwable ignored) {
        }
        if (p.x <= 0 || p.y <= 0) {
            DisplayMetrics metrics = getResources().getDisplayMetrics();
            p.set(Math.max(1, metrics.widthPixels), Math.max(1, metrics.heightPixels));
        }
        return p;
    }

    private void registerDisplayListener() {
        if (displayManager == null) return;
        displayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {
            }

            @Override
            public void onDisplayRemoved(int displayId) {
            }

            @Override
            public void onDisplayChanged(int displayId) {
                if (displayId == Display.DEFAULT_DISPLAY && captureHandler != null) {
                    captureHandler.removeCallbacks(rotationCheck);
                    captureHandler.postDelayed(rotationCheck, 180);
                }
            }
        };
        try {
            displayManager.registerDisplayListener(displayListener, mainHandler);
        } catch (Throwable ignored) {
        }
    }

    private void registerNetworkCallback() {
        if (connectivityManager == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                mainHandler.postDelayed(CastService.this::refreshAddress, 500);
                mainHandler.postDelayed(CastService.this::refreshAddress, 2000);
            }

            @Override
            public void onLost(Network network) {
                mainHandler.postDelayed(CastService.this::refreshAddress, 400);
            }
        };
        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback);
        } catch (Throwable t) {
            networkCallback = null;
        }
    }

    private void refreshAddress() {
        int port = httpServer == null ? 0 : httpServer.getPort();
        String ip = findLanIp();
        String next = (ip.isEmpty() || port <= 0) ? "" : "http://" + ip + ":" + port;
        boolean changed = !next.equals(currentUrl);
        currentUrl = next;
        if (started && !stopping) {
            CastState.updateAddress(currentUrl);
            if (changed) updateNotification();
        }
    }

    private static String findLanIp() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) return "";
            String bestIp = "";
            int bestScore = Integer.MIN_VALUE;
            while (interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                try {
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    String name = nif.getName() == null ? ""
                            : nif.getName().toLowerCase(Locale.ROOT);
                    if (name.startsWith("rmnet") || name.startsWith("ccmni")
                            || name.startsWith("pdp") || name.startsWith("tun")
                            || name.startsWith("dummy") || name.startsWith("sit")
                            || name.startsWith("ip6tnl") || name.startsWith("v4-")
                            || name.startsWith("clat")) {
                        continue; // Cellular / tunnel interfaces are not reachable from the LAN.
                    }
                    int score;
                    if (name.startsWith("wlan") || name.startsWith("wifi")) {
                        score = 100;
                    } else if (name.startsWith("swlan") || name.startsWith("softap")
                            || name.startsWith("ap")) {
                        score = 92;
                    } else if (name.startsWith("eth")) {
                        score = 70;
                    } else if (name.startsWith("rndis") || name.startsWith("usb")) {
                        score = 60;
                    } else {
                        score = 10;
                    }
                    Enumeration<InetAddress> addresses = nif.getInetAddresses();
                    while (addresses.hasMoreElements()) {
                        InetAddress address = addresses.nextElement();
                        if (!(address instanceof Inet4Address)) continue;
                        if (address.isLoopbackAddress() || address.isLinkLocalAddress()) continue;
                        if (!address.isSiteLocalAddress()) continue;
                        String ip = address.getHostAddress();
                        if (ip != null && !ip.isEmpty() && score > bestScore) {
                            bestScore = score;
                            bestIp = ip;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            return bestIp;
        } catch (Throwable t) {
            return "";
        }
    }

    static final String DEFAULT_RESOLUTION = "960";
    static final int DEFAULT_FPS = 30;
    static final String DEFAULT_BITRATE_MODE = "auto";
    static final int DEFAULT_MANUAL_BITRATE_KBPS = 20000;
    static final int MIN_FPS = 5;
    static final int MAX_FPS = 60;
    static final int MIN_MANUAL_BITRATE_KBPS = 2000;
    static final int MAX_MANUAL_BITRATE_KBPS = 100000;

    private void loadPrefs(SharedPreferences prefs) {
        String res = prefs.getString("resolution", DEFAULT_RESOLUTION);
        if (!isValidResolution(res)) res = DEFAULT_RESOLUTION;
        resolutionCode = res;
        resolutionLabel = labelForResolution(res);
        int fps = prefs.getInt("fps", DEFAULT_FPS);
        if (fps < MIN_FPS || fps > MAX_FPS) fps = DEFAULT_FPS;
        targetFps = fps;
        frameIntervalMs = frameIntervalForFps(fps);
        String mode = prefs.getString("bitrate_mode", DEFAULT_BITRATE_MODE);
        bitrateMode = "manual".equals(mode) ? "manual" : "auto";
        int kbps = prefs.getInt("bitrate_kbps", DEFAULT_MANUAL_BITRATE_KBPS);
        if (kbps < MIN_MANUAL_BITRATE_KBPS || kbps > MAX_MANUAL_BITRATE_KBPS) {
            kbps = DEFAULT_MANUAL_BITRATE_KBPS;
        }
        manualBitrateKbps = kbps;
        int[] est = computeFrameDims(1264, 2780, resolutionCode);
        targetBitrateKbps = "manual".equals(bitrateMode)
                ? manualBitrateKbps : autoBitrateKbps(est[0], est[1], targetFps);
    }

    static boolean isValidResolution(String code) {
        return "540".equals(code) || "720".equals(code) || "960".equals(code)
                || "1080".equals(code) || "native".equals(code);
    }

    static String labelForResolution(String code) {
        if ("540".equals(code)) return "流畅 540p";
        if ("720".equals(code)) return "标准 720p";
        if ("960".equals(code)) return "高清 960p";
        if ("1080".equals(code)) return "超清 1080p";
        if ("native".equals(code)) return "原生分辨率";
        return "高清 960p";
    }

    static int shortSideForResolution(String code, int realShort) {
        int real = Math.max(2, realShort);
        int preset;
        if ("540".equals(code)) {
            preset = 540;
        } else if ("720".equals(code)) {
            preset = 720;
        } else if ("1080".equals(code)) {
            preset = 1080;
        } else if ("native".equals(code)) {
            preset = real;
        } else {
            preset = 960;
        }
        return Math.min(preset, real);
    }

    static int[] computeFrameDims(int rw, int rh, String code) {
        int safeW = rw > 0 ? rw : 1264;
        int safeH = rh > 0 ? rh : 2780;
        int realShort = Math.min(safeW, safeH);
        int targetShort = shortSideForResolution(code, realShort);
        float scale = targetShort / (float) Math.max(1, realShort);
        return new int[]{makeEven(Math.round(safeW * scale)), makeEven(Math.round(safeH * scale))};
    }

    /**
     * Auto bitrate hint: 0.22 bit per pixel per frame, rounded to 100 kbps and
     * clamped to 2–20 Mbps. For 960×2112 at 30 fps this gives 13.4 Mbps.
     * Lower default keeps whole-GOP queues from overflowing on Wi-Fi bursts.
     */
    static int autoBitrateKbps(int w, int h, int fps) {
        double bps = (double) w * h * Math.max(1, fps) * 0.22;
        long kbps = Math.round(bps / 1000.0 / 100.0) * 100L;
        if (kbps < 2000L) kbps = 2000L;
        if (kbps > 20000L) kbps = 20000L;
        return (int) kbps;
    }

    static long frameIntervalForFps(int fps) {
        int safe = Math.max(1, fps);
        return Math.max(8L, (long) Math.floor(1000.0 / safe));
    }

    private static int makeEven(int value) {
        int even = Math.max(2, value);
        if ((even & 1) != 0) even += 1;
        return even;
    }

    // ---------------------------------------------------------------------
    // HTTP API
    // ---------------------------------------------------------------------

    private final class ServerHandler implements LanHttpServer.Handler {
        @Override
        public byte[] indexHtml() {
            return indexHtml;
        }

        @Override
        public FrameHub hub() {
            return frameHub;
        }

        @Override
        public String handleApi(String path, String body) {
            return CastService.this.handleApi(path, body);
        }

        @Override
        public void onClientsChanged(int count) {
            if (stopping) return;
            CastState.updateClients(count);
            mainHandler.post(CastService.this::updateNotification);
        }

        @Override
        public void onWebSocketOpened(LanHttpServer.WebSocketClient client, String codec) {
            if (stopping || captureHandler == null) {
                try {
                    client.close(1012, "service stopping");
                } catch (Throwable ignored) {
                }
                return;
            }
            if (client != null && client.isAudioOnly()) {
                // Dedicated audio socket of the browser page: no video config,
                // no encoder start; just replay the cached AAC config.
                captureHandler.post(() -> {
                    byte[] cfg = lastAudioConfigPacket;
                    if (cfg == null || "phone".equals(audioRoute)) return;
                    try {
                        if (client.isOpen()) client.sendBinary(cfg);
                    } catch (Throwable ignored) {
                    }
                });
                return;
            }
            captureHandler.post(() -> startEncoderPipeline(codec, client));
            if (!scrcpyMode) captureHandler.post(CastService.this::startProjectionAudio);
            // Replay the cached audio config: a client joining an already running
            // session would otherwise receive audio frames it cannot decode.
            captureHandler.post(() -> {
                byte[] cfg = lastAudioConfigPacket;
                if (cfg == null || "phone".equals(audioRoute)) return;
                try {
                    if (client.isOpen()) client.sendBinary(cfg);
                } catch (Throwable ignored) {
                }
            });
        }

        @Override
        public void onWebSocketClosed(LanHttpServer.WebSocketClient client, int remaining) {
            if (stopping || captureHandler == null) return;
            captureHandler.post(() -> handleWebSocketClosed(remaining));
        }

        @Override
        public void onWebSocketMessage(LanHttpServer.WebSocketClient client, String text) {
            if (stopping || text == null) return;
            if (text.indexOf("requestKeyframe") >= 0) {
                if (captureHandler != null) captureHandler.post(CastService.this::requestEncoderSyncFrame);
                return;
            }
            if (text.indexOf("\"type\":\"api\"") < 0) return;
            try {
                JSONObject msg = new JSONObject(text);
                String path = msg.optString("path", "");
                JSONObject bodyObj = msg.optJSONObject("body");
                String body = bodyObj == null ? "{}" : bodyObj.toString();
                long id = msg.optLong("id", 0);
                if (path.startsWith("/api/")) enqueueWsControl(client, path, body, id);
            } catch (Throwable ignored) {
            }
        }
    }

    private void enqueueWsControl(LanHttpServer.WebSocketClient client, String path, String body, long id) {
        Handler ch = controlHandler;
        if (ch == null || stopping) return;
        synchronized (wsControlLock) {
            WsControlRequest request = new WsControlRequest(client, path, body, id);
            // Coalesce stale drag positions before they reach the control socket.
            if (request.isMove() && !wsControlQueue.isEmpty()
                    && wsControlQueue.peekLast().isMove()) {
                wsControlQueue.pollLast();
            }
            // Compatibility mode drags arrive as many short accessibility
            // swipes. Merge queued swipes so slow dispatchGesture callbacks
            // never build a backlog (keep first start point + latest end point).
            if (request.isSwipe() && !wsControlQueue.isEmpty()) {
                WsControlRequest last = wsControlQueue.peekLast();
                if (last != null && last.isSwipe() && last.client == client) {
                    try {
                        JSONObject a = new JSONObject(last.body);
                        JSONObject b = new JSONObject(request.body);
                        double ax2 = a.optDouble("x2", Double.NaN);
                        double ay2 = a.optDouble("y2", Double.NaN);
                        double bx1 = b.optDouble("x1", Double.NaN);
                        double by1 = b.optDouble("y1", Double.NaN);
                        // Only merge strictly continuous segments. Edge-wrap
                        // drags outside the phone frame repeat short strokes
                        // that must each be delivered, not collapsed.
                        boolean chain = !Double.isNaN(ax2) && !Double.isNaN(bx1)
                                && Math.abs(ax2 - bx1) < 0.004
                                && Math.abs(ay2 - by1) < 0.004;
                        if (chain) {
                            JSONObject merged = new JSONObject();
                            merged.put("x1", a.optDouble("x1", 0.5));
                            merged.put("y1", a.optDouble("y1", 0.5));
                            merged.put("x2", b.optDouble("x2", 0.5));
                            merged.put("y2", b.optDouble("y2", 0.5));
                            merged.put("ms", Math.max(28L, Math.min(70L, b.optLong("ms", 40L))));
                            wsControlQueue.pollLast();
                            request = new WsControlRequest(client, request.path, merged.toString(), 0L);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            while (wsControlQueue.size() >= 8) {
                WsControlRequest first = wsControlQueue.peekFirst();
                if (first != null && (first.isMove() || first.isSwipe())) wsControlQueue.pollFirst();
                else break;
            }
            wsControlQueue.addLast(request);
            if (wsControlPumping) return;
            wsControlPumping = true;
        }
        ch.post(this::pumpWsControl);
    }

    private void pumpWsControl() {
        while (!stopping) {
            WsControlRequest request;
            synchronized (wsControlLock) {
                request = wsControlQueue.pollFirst();
                if (request == null) {
                    wsControlPumping = false;
                    return;
                }
            }
            if (!request.client.isOpen()) continue;
            String result;
            try {
                result = handleApi(request.path, request.body);
            } catch (Throwable t) {
                result = errorJson("server_error", safeMessage(t)).toString();
            }
            if (request.id > 0 && request.client.isOpen()) {
                request.client.sendText("{\"type\":\"apiResult\",\"id\":" + request.id
                        + ",\"result\":" + result + "}");
            }
        }
        synchronized (wsControlLock) {
            wsControlQueue.clear();
            wsControlPumping = false;
        }
    }

    private void restoreAutoRotationOnce() {
        new Thread(() -> {
            try {
                AdbClient a = AdbClient.getInstance(this);
                if (a.isConnected()) {
                    AdbStream sh = a.openShell("settings put system accelerometer_rotation 1");
                    try { sh.openInputStream().read(); } catch (Throwable ignored) { }
                    sh.close();
                }
            } catch (Throwable ignored) {
            }
        }, "LanMirror-RotationRestore").start();
    }

    private String handleApi(String path, String body) {
        if ("/api/status".equals(path)) {
            return buildStatusJson().toString();
        }
        if ("/api/ping".equals(path)) {
            return "{\"ok\":true}";
        }
        JSONObject request;
        try {
            request = new JSONObject(body == null || body.isEmpty() ? "{}" : body);
        } catch (Throwable t) {
            return errorJson("bad_request", "请求格式错误").toString();
        }
        try {
            switch (path) {
                case "/api/tap":
                    return apiTap(request).toString();
                case "/api/swipe":
                    return apiSwipe(request).toString();
                case "/api/touch":
                    return apiTouch(request).toString();
                case "/api/key":
                    return apiKey(request).toString();
                case "/api/text":
                    return apiText(request).toString();
                case "/api/hid":
                    return apiHid(request).toString();
                case "/api/config":
                    return apiConfig(request).toString();
                default:
                    return errorJson("not_found", "未知接口").toString();
            }
        } catch (Throwable t) {
            return errorJson("server_error", "手机端处理失败：" + safeMessage(t)).toString();
        }
    }

    private JSONArray getHardwareVideoEncoders() {
        boolean wantScrcpy = scrcpyMode;
        JSONArray cached = cachedEncoders;
        if (cached != null && cachedEncodersScrcpy == wantScrcpy) return cached;
        boolean hasAv1 = false;
        boolean hasHevc = false;
        boolean hasAvc = false;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            MediaCodecInfo[] infos = list.getCodecInfos();
            if (infos != null) {
                for (MediaCodecInfo info : infos) {
                    if (info == null || !info.isEncoder()) continue;
                    boolean hardware;
                    if (Build.VERSION.SDK_INT >= 29) {
                        hardware = info.isHardwareAccelerated();
                    } else {
                        String name = info.getName() == null ? "" : info.getName().toLowerCase(Locale.ROOT);
                        hardware = !name.startsWith("omx.google.") && !name.startsWith("c2.android.");
                    }
                    if (!hardware) continue;
                    String[] types = info.getSupportedTypes();
                    if (types == null) continue;
                    for (String type : types) {
                        if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) {
                            hasAvc = true;
                        } else if (MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(type)) {
                            hasHevc = true;
                        } else if (Build.VERSION.SDK_INT >= 29
                                && MediaFormat.MIMETYPE_VIDEO_AV1.equalsIgnoreCase(type)) {
                            hasAv1 = true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        JSONArray arr = new JSONArray();
        if (hasAv1 && wantScrcpy) arr.put("av1");
        if (hasHevc) arr.put("hevc");
        if (hasAvc) arr.put("avc");
        cachedEncoders = arr;
        cachedEncodersScrcpy = wantScrcpy;
        return arr;
    }

    private JSONObject buildStatusJson() {
        CastState.Snapshot s = CastState.get();
        LanHttpServer hs = httpServer;
        if (hs != null) {
            // ~0.9s of stream at the current target bitrate (legacy MSE
            // budget). Low-latency WebSocket clients scale this down to a
            // ~250 ms jitter-tolerant window inside LanHttpServer.
            hs.setVideoBudgetBytes(Math.max(450_000L, (long) targetBitrateKbps * 112L));
        }
        JSONObject json = new JSONObject();
        try {
            json.put("ok", true);
            json.put("running", s.running);
            json.put("url", s.url);
            json.put("clients", s.clients);
            json.put("fps", s.fps);
            json.put("width", s.frameW);
            json.put("height", s.frameH);
            json.put("realWidth", s.realW);
            json.put("realHeight", s.realH);
            json.put("resolution", s.resolution);
            json.put("resolutionLabel", s.resolutionLabel);
            json.put("bitrateMode", s.bitrateMode);
            json.put("bitrateKbps", s.bitrateKbps);
            json.put("bitrateTargetKbps", s.bitrateTargetKbps);
            json.put("audioRoute", audioRoute);
            json.put("screenOff", screenOff);
            json.put("rotateMode", rotateMode);
            json.put("transport", transport);
            try {
                json.put("encoders", getHardwareVideoEncoders());
            } catch (Throwable ignored) {
            }
            json.put("ws", true);
            json.put("wsOnly", scrcpyMode);
            json.put("lastError", lastStreamError == null ? "" : lastStreamError);
            json.put("pipeline", pipelineStage == null ? "" : pipelineStage);
            String slog = ScrcpySession.getLastSessionLog();
            String shlog = ScrcpySession.getLastShellLog();
            json.put("scrcpyLog", ((slog == null ? "" : slog) + (shlog == null || shlog.isEmpty() ? "" : " | " + shlog)).trim());
            boolean adbOk = false;
            try {
                AdbClient ac = AdbClient.getInstance(this);
                adbOk = ac != null && ac.isConnected();
            } catch (Throwable ignored) {
            }
            json.put("adbConnected", adbOk);
            String adbErr = "";
            try {
                AdbClient ac2 = AdbClient.getInstance(this);
                adbErr = ac2 == null ? "" : ac2.getConnectionError();
            } catch (Throwable ignored) {
            }
            json.put("adbCloseReason", adbErr);
            json.put("adbLog", AdbClient.getDiagnostics());
            json.put("captureMode", captureMode);
            json.put("wsClients", httpServer == null ? 0 : httpServer.getWebSocketCount());
            int fpsActX10 = 0;
            int actKbps = 0;
            long lastMs = lastPublishUptimeMs;
            if (lastMs > 0 && SystemClock.uptimeMillis() - lastMs < 2500L) {
                fpsActX10 = actualFpsX10;
                actKbps = actualKbps;
            }
            json.put("fpsActual", fpsActX10 / 10.0);
            json.put("bitrateActualKbps", actKbps);
            ScrcpySession scrcpy = scrcpySession;
            boolean remoteReady = scrcpyMode || RemoteControlService.isReady()
                    || (scrcpy != null && scrcpy.isControlReady());
            json.put("accessible", remoteReady);
        } catch (Throwable ignored) {
        }
        return json;
    }

    private JSONObject apiTap(JSONObject request) {
        double nx = request.optDouble("nx", Double.NaN);
        double ny = request.optDouble("ny", Double.NaN);
        if (Double.isNaN(nx) || Double.isNaN(ny)) {
            return errorJson("bad_request", "缺少点击坐标");
        }
        long ms = Math.max(30L, Math.min(request.optLong("ms", 45L), 1500L));
        ScrcpySession scrcpy = scrcpySession;
        if (scrcpyMode) {
            if (scrcpy != null && scrcpy.tap((float) nx, (float) ny, ms)) {
                return okJson();
            }
            return errorJson("scrcpy_not_ready", "画面控制通道尚未就绪，请稍后再试");
        }
        RemoteControlService service = RemoteControlService.get();
        if (service == null) {
            return errorJson("no_accessibility", "请先在手机上开启「远程控制」无障碍服务");
        }
        boolean ok = service.tap((float) nx, (float) ny, ms);
        return ok ? okJson() : errorJson("gesture_failed", "手机没有响应这次点击，请重试");
    }

    private JSONObject apiSwipe(JSONObject request) {
        double x1 = request.optDouble("x1", Double.NaN);
        double y1 = request.optDouble("y1", Double.NaN);
        double x2 = request.optDouble("x2", Double.NaN);
        double y2 = request.optDouble("y2", Double.NaN);
        if (Double.isNaN(x1) || Double.isNaN(y1) || Double.isNaN(x2) || Double.isNaN(y2)) {
            return errorJson("bad_request", "缺少滑动坐标");
        }
        long ms = Math.max(24L, Math.min(request.optLong("ms", 260L), 2000L));
        ScrcpySession scrcpy = scrcpySession;
        if (scrcpyMode) {
            if (scrcpy != null && scrcpy.swipe((float) x1, (float) y1, (float) x2, (float) y2, ms)) {
                return okJson();
            }
            return errorJson("scrcpy_not_ready", "画面控制通道尚未就绪，请稍后再试");
        }
        RemoteControlService service = RemoteControlService.get();
        if (service == null) {
            return errorJson("no_accessibility", "请先在手机上开启「远程控制」无障碍服务");
        }
        boolean ok = service.swipe((float) x1, (float) y1, (float) x2, (float) y2, ms);
        return ok ? okJson() : errorJson("gesture_failed", "手机没有响应这次滑动，请重试");
    }

    private JSONObject apiTouch(JSONObject request) {
        String phase = request.optString("phase", "");
        int action;
        if ("down".equals(phase)) action = 0;
        else if ("move".equals(phase)) action = 2;
        else if ("up".equals(phase)) action = 1;
        else return errorJson("bad_request", "触控阶段不正确");
        double nx = request.optDouble("nx", Double.NaN);
        double ny = request.optDouble("ny", Double.NaN);
        if (Double.isNaN(nx) || Double.isNaN(ny)) {
            return errorJson("bad_request", "缺少触控坐标");
        }
        ScrcpySession scrcpy = scrcpySession;
        if (scrcpyMode) {
            if (scrcpy != null && scrcpy.touch(action, (float) nx, (float) ny)) {
                return okJson();
            }
            return errorJson("scrcpy_not_ready", "画面控制通道尚未就绪，请稍后再试");
        }
        return errorJson("unsupported", "连续触控仅在增强全屏模式下可用");
    }

    private JSONObject apiKey(JSONObject request) {
        String action = request.optString("action", "");
        if ("volume_up".equals(action) || "volume_down".equals(action)) {
            AudioManager audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (audio == null) return errorJson("unsupported", "当前手机无法调节音量");
            int direction = "volume_up".equals(action)
                    ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction,
                    AudioManager.FLAG_SHOW_UI);
            return okJson();
        }
        if (request.has("keycode")) {
            int kc = request.optInt("keycode", 0);
            String act = request.optString("action", "press");
            int meta = request.optInt("meta", 0);
            ScrcpySession s0 = scrcpySession;
            if (scrcpyMode && s0 != null) {
                boolean ok = "up".equals(act) ? s0.injectKeycode(1, kc, meta)
                        : "down".equals(act) ? s0.injectKeycode(0, kc, meta)
                        : s0.injectKeycode(0, kc, meta) && s0.injectKeycode(1, kc, meta);
                return ok ? okJson() : errorJson("scrcpy_not_ready", "控制通道尚未就绪");
            }
            return errorJson("unsupported", "兼容模式不支持该按键，请改用增强模式");
        }
        if ("screen_off".equals(action)) {
            if (captureHandler != null) captureHandler.post(() -> setScreenOff(true));
            return okJson();
        }
        if ("screen_on".equals(action)) {
            if (captureHandler != null) captureHandler.post(() -> setScreenOff(false));
            return okJson();
        }
        ScrcpySession scrcpy = scrcpySession;
        boolean preferAccessibility = "lock".equals(action) || "screenshot".equals(action);
        RemoteControlService service = RemoteControlService.get();
        if (scrcpyMode) {
            if (scrcpy != null && (!preferAccessibility || service == null) && scrcpy.key(action)) {
                return okJson();
            }
            if (scrcpy != null && preferAccessibility && service == null) {
                return errorJson("scrcpy_not_ready", "这个快捷操作暂不可用，请稍后再试");
            }
            return errorJson("scrcpy_not_ready", "画面控制通道尚未就绪，请稍后再试");
        }
        if (service == null) {
            return errorJson("no_accessibility", "请先在手机上开启「远程控制」无障碍服务");
        }
        int globalAction;
        int minApi;
        switch (action) {
            case "back":
                globalAction = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK;
                minApi = 16;
                break;
            case "home":
                globalAction = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME;
                minApi = 16;
                break;
            case "recents":
                globalAction = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS;
                minApi = 16;
                break;
            case "notifications":
                globalAction = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS;
                minApi = 16;
                break;
            case "quick_settings":
                globalAction = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS;
                minApi = 16;
                break;
            case "lock":
                globalAction = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN;
                minApi = 28;
                break;
            case "screenshot":
                globalAction = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT;
                minApi = 28;
                break;
            default:
                return errorJson("bad_request", "未知快捷操作");
        }
        if (Build.VERSION.SDK_INT < minApi) {
            return errorJson("unsupported", "当前系统版本不支持这个快捷操作");
        }
        boolean ok = service.globalAction(globalAction, minApi);
        return ok ? okJson() : errorJson("gesture_failed", "手机没有响应这个操作，请重试");
    }

    private JSONObject apiText(JSONObject request) {
        String text = request.optString("text", "");
        if (text.isEmpty()) return errorJson("bad_request", "请输入要发送的文字");
        if (text.length() > 2000) return errorJson("bad_request", "一次最多发送 2000 个字");
        ScrcpySession scrcpy = scrcpySession;
        if (scrcpyMode) {
            if (scrcpy != null && scrcpy.sendText(text)) {
                return okJson();
            }
            return errorJson("scrcpy_not_ready", "画面控制通道尚未就绪，请稍后再试");
        }
        RemoteControlService service = RemoteControlService.get();
        if (service == null) {
            return errorJson("no_accessibility", "请先在手机上开启「远程控制」无障碍服务");
        }
        int result = service.inputText(text);
        if (result == 0) return okJson();
        if (result == 1) {
            return errorJson("no_input_focus", "请先在手机画面上点开一个输入框，再发送文字");
        }
        return errorJson("input_failed", "这个输入框不接受远程写入，请直接在手机上输入");
    }

    private void publishAudioPacket(boolean config, boolean key, long ptsUs, byte[] data) {
        if (data == null || data.length == 0) return;
        byte[] packet = new byte[9 + data.length];
        // Bit0 means "codec config" for audio packets (bit1 marks audio). Audio
        // keyframes must NOT set it, otherwise clients rebuild the decoder with
        // a media payload as AudioSpecificConfig and playback dies.
        packet[0] = (byte) (2 | (config ? 1 : 0));
        for (int i = 0; i < 8; i++) {
            packet[1 + i] = (byte) ((ptsUs >>> (56 - i * 8)) & 0xffL);
        }
        System.arraycopy(data, 0, packet, 9, data.length);
        if (config) lastAudioConfigPacket = packet;
        LanHttpServer s = httpServer;
        if (s != null) s.broadcastWebSocketBinary(packet);
    }

    private void applyAudioMute() {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        try {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    "pc".equals(audioRoute) ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
        } catch (Throwable ignored) {
        }
    }

    private void applyAudioRouteLive() {
        applyAudioMute();
        if (scrcpyMode) {
            ScrcpySession old = scrcpySession;
            if (old != null) old.stop();
            String wanted = "hevc";
            startScrcpyPipeline(wanted, null);
        } else if ("phone".equals(audioRoute)) {
            stopProjectionAudio();
        } else {
            startProjectionAudio();
        }
    }

    private void setScreenOff(boolean off) {
        screenOff = off;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (off) {
            if (pm != null && screenOffLock == null) {
                screenOffLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lanmirror:screenoff");
                screenOffLock.setReferenceCounted(false);
                screenOffLock.acquire();
            }
        } else if (screenOffLock != null) {
            try {
                screenOffLock.release();
            } catch (Throwable ignored) {
            }
            screenOffLock = null;
        }
        ScrcpySession s = scrcpySession;
        if (scrcpyMode && s != null) {
            s.setDisplayPower(!off);
        } else {
            Intent i = new Intent(this, ScreenOffActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (!off) i.putExtra("finish", true);
            try {
                startActivity(i);
            } catch (Throwable ignored) {
            }
        }
    }

    private void startProjectionAudio() {
        stopProjectionAudio();
        final MediaProjection projection = mediaProjection;
        if (projection == null || "phone".equals(audioRoute)
                || android.os.Build.VERSION.SDK_INT < 29) return;
        projAudioRunning = true;
        projAudioThread = new Thread(() -> {
            android.media.AudioRecord rec = null;
            MediaCodec enc = null;
            try {
                android.media.AudioPlaybackCaptureConfiguration cfg =
                        new android.media.AudioPlaybackCaptureConfiguration.Builder(projection)
                                .addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .addMatchingUsage(android.media.AudioAttributes.USAGE_GAME)
                                .addMatchingUsage(android.media.AudioAttributes.USAGE_UNKNOWN)
                                .build();
                int sr = 48000;
                int chan = android.media.AudioFormat.CHANNEL_IN_STEREO;
                int fmt = android.media.AudioFormat.ENCODING_PCM_16BIT;
                int minBuf = android.media.AudioRecord.getMinBufferSize(sr, chan, fmt);
                rec = new android.media.AudioRecord.Builder()
                        .setAudioPlaybackCaptureConfig(cfg)
                        .setAudioFormat(new android.media.AudioFormat.Builder()
                                .setSampleRate(sr).setChannelMask(chan).setEncoding(fmt).build())
                        .setBufferSizeInBytes(Math.max(minBuf, 8192))
                        .build();
                enc = MediaCodec.createEncoderByType("audio/mp4a-latm");
                MediaFormat af = MediaFormat.createAudioFormat("audio/mp4a-latm", sr, 2);
                af.setInteger(MediaFormat.KEY_AAC_PROFILE, 2);
                af.setInteger(MediaFormat.KEY_BIT_RATE, 96000);
                af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
                enc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                enc.start();
                rec.startRecording();
                byte[] buf = new byte[4096];
                long pts = 0;
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                while (projAudioRunning && !stopping) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n > 0) {
                        int ii = enc.dequeueInputBuffer(10000);
                        if (ii >= 0) {
                            java.nio.ByteBuffer ib = enc.getInputBuffer(ii);
                            ib.clear();
                            ib.put(buf, 0, n);
                            enc.queueInputBuffer(ii, 0, n, pts, 0);
                            pts += (long) (n / 4) * 1000000L / sr;
                        }
                    }
                    int oi = enc.dequeueOutputBuffer(bi, 10000);
                    while (oi >= 0) {
                        java.nio.ByteBuffer ob = enc.getOutputBuffer(oi);
                        byte[] d = new byte[bi.size];
                        ob.position(bi.offset);
                        ob.get(d);
                        boolean config = (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        publishAudioPacket(config, true, bi.presentationTimeUs, d);
                        enc.releaseOutputBuffer(oi, false);
                        oi = enc.dequeueOutputBuffer(bi, 0);
                    }
                }
            } catch (Throwable ignored) {
                // Audio capture is best effort (user may deny audio sharing).
            } finally {
                try {
                    if (rec != null) rec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    if (rec != null) rec.release();
                } catch (Throwable ignored) {
                }
                try {
                    if (enc != null) enc.stop();
                } catch (Throwable ignored) {
                }
                try {
                    if (enc != null) enc.release();
                } catch (Throwable ignored) {
                }
            }
        }, "LanMirror-ProjAudio");
        projAudioThread.setDaemon(true);
        projAudioThread.start();
    }

    private void stopProjectionAudio() {
        projAudioRunning = false;
        Thread t = projAudioThread;
        projAudioThread = null;
        if (t != null) t.interrupt();
    }

    private JSONObject apiHid(JSONObject request) {
        ScrcpySession s = scrcpySession;
        if (!scrcpyMode || s == null) {
            return errorJson("unsupported", "兼容模式不支持硬件键盘，请改用增强模式");
        }
        if (!uhidCreated) {
            if (!s.uhidCreate(HID_ID, "LanMirror Keyboard", ScrcpySession.HID_KEYBOARD_DESC)) {
                return errorJson("scrcpy_not_ready", "控制通道尚未就绪");
            }
            uhidCreated = true;
            // Treat the UHID keyboard as a physical keyboard: hide the soft IME.
            new Thread(() -> {
                try {
                    AdbClient a = AdbClient.getInstance(this);
                    if (a.isConnected()) {
                        AdbStream sh = a.openShell("settings put secure show_ime_with_hard_keyboard 0");
                        try {
                            sh.openInputStream().read();
                        } catch (Throwable ignored) {
                        }
                        sh.close();
                    }
                } catch (Throwable ignored) {
                }
            }, "LanMirror-ImeCfg").start();
        }
        int mods = request.optInt("mods", 0);
        org.json.JSONArray keys = request.optJSONArray("keys");
        byte[] report = new byte[8];
        report[0] = (byte) mods;
        int n = keys == null ? 0 : Math.min(6, keys.length());
        for (int i = 0; i < n; i++) report[2 + i] = (byte) keys.optInt(i, 0);
        return s.uhidInput(HID_ID, report) ? okJson()
                : errorJson("scrcpy_not_ready", "控制通道尚未就绪");
    }



    private JSONObject apiConfig(JSONObject request) {
        if (request.has("audioRoute")) {
            String ar = request.optString("audioRoute", "");
            if (!"phone".equals(ar) && !"pc".equals(ar) && !"both".equals(ar)) {
                return errorJson("bad_request", "音频路由不正确");
            }
            if (!ar.equals(audioRoute)) {
                audioRoute = ar;
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("audio_route", ar).apply();
                if (captureHandler != null) captureHandler.post(this::applyAudioRouteLive);
            }
        }
        String newRes = request.has("resolution") ? request.optString("resolution", "") : resolutionCode;
        if (!isValidResolution(newRes)) {
            return errorJson("bad_request", "不支持的分辨率选项");
        }
        int newFps;
        if (request.has("fps")) {
            Object rawFps = request.opt("fps");
            if (!(rawFps instanceof Number)) {
                return errorJson("bad_request", "帧率格式不正确");
            }
            double fv = ((Number) rawFps).doubleValue();
            if (Double.isNaN(fv) || fv != Math.rint(fv) || fv < MIN_FPS || fv > MAX_FPS) {
                return errorJson("bad_request", "帧率需在 5–60 FPS 之间");
            }
            newFps = (int) fv;
        } else {
            newFps = targetFps;
        }
        String newMode = request.has("bitrateMode") ? request.optString("bitrateMode", "") : bitrateMode;
        if (!"auto".equals(newMode) && !"manual".equals(newMode)) {
            return errorJson("bad_request", "码率模式不正确");
        }
        int newManual = manualBitrateKbps;
        if (request.has("bitrateKbps")) {
            Object rawKbps = request.opt("bitrateKbps");
            if (!(rawKbps instanceof Number)) {
                return errorJson("bad_request", "码率格式不正确");
            }
            double kv = ((Number) rawKbps).doubleValue();
            if (Double.isNaN(kv) || kv < MIN_MANUAL_BITRATE_KBPS || kv > MAX_MANUAL_BITRATE_KBPS) {
                return errorJson("bad_request", "码率需在 2–100 Mbps 之间");
            }
            newManual = (int) Math.round(kv);
        }

        boolean resolutionChanged = !newRes.equals(resolutionCode);
        int oldFps = targetFps;
        String oldMode = bitrateMode;
        int oldManual = manualBitrateKbps;
        resolutionCode = newRes;
        resolutionLabel = labelForResolution(newRes);
        targetFps = newFps;
        frameIntervalMs = frameIntervalForFps(newFps);
        bitrateMode = newMode;
        manualBitrateKbps = newManual;

        int rw = realW > 0 ? realW : 1264;
        int rh = realH > 0 ? realH : 2780;
        int[] dims = scrcpyMode
                ? ScrcpySession.scrcpyDims(rw, rh, newRes)
                : computeFrameDims(rw, rh, newRes);
        targetBitrateKbps = computeTargetBitrateKbps(dims[0], dims[1], targetFps);

        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("resolution", resolutionCode)
                .putInt("fps", targetFps)
                .putString("bitrate_mode", bitrateMode)
                .putInt("bitrate_kbps", manualBitrateKbps)
                .apply();

        CastState.updateConfig(resolutionCode, resolutionLabel, targetFps,
                bitrateMode, manualBitrateKbps, targetBitrateKbps);
        if (realW > 0 && realH > 0) {
            CastState.updateFrameInfo(dims[0], dims[1], realW, realH);
        }
        if (scrcpyMode) {
            boolean configChanged = resolutionChanged || newFps != oldFps
                    || !newMode.equals(oldMode) || newManual != oldManual;
            if (captureHandler != null) {
                captureHandler.post(() -> {
                    if (stopping) return;
                    if (encoderRunning) {
                        if (configChanged) restartEncoderPipeline();
                    } else {
                        updateScrcpyIdleState();
                        resetEncoderStats();
                    }
                });
            }
        } else if (resolutionChanged) {
            requestRebuild();
        } else if (captureHandler != null) {
            if (videoEncoder != null && encoderRunning) {
                if (newFps != oldFps) {
                    captureHandler.post(this::restartEncoderPipeline);
                } else {
                    final int kbps = targetBitrateKbps;
                    captureHandler.post(() -> applyEncoderBitrate(kbps));
                }
            } else {
                captureHandler.post(this::resetEncoderStats);
            }
        }

        JSONObject response = okJson();
        try {
            response.put("resolution", resolutionCode);
            response.put("resolutionLabel", resolutionLabel);
            response.put("fps", targetFps);
            response.put("bitrateMode", bitrateMode);
            response.put("bitrateKbps", manualBitrateKbps);
            response.put("bitrateTargetKbps", targetBitrateKbps);
            response.put("width", dims[0]);
            response.put("height", dims[1]);
        } catch (Throwable ignored) {
        }
        return response;
    }

    private static JSONObject okJson() {
        JSONObject json = new JSONObject();
        try {
            json.put("ok", true);
        } catch (Throwable ignored) {
        }
        return json;
    }

    private static JSONObject errorJson(String code, String message) {
        JSONObject json = new JSONObject();
        try {
            json.put("ok", false);
            json.put("error", code);
            json.put("message", message);
        } catch (Throwable ignored) {
        }
        return json;
    }

    // ---------------------------------------------------------------------
    // Notification, locks & lifecycle
    // ---------------------------------------------------------------------

    private void createNotificationChannel() {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "投屏运行状态", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("局域网投屏运行时的常驻通知");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private String notificationText() {
        int clients = CastState.get().clients;
        if (currentUrl == null || currentUrl.isEmpty()) {
            return "等待连接 Wi-Fi 后显示访问地址";
        }
        if (clients > 0) {
            return "电脑访问 " + currentUrl + " · 已连接 " + clients + " 台";
        }
        return "电脑浏览器打开 " + currentUrl;
    }

    private Notification buildNotification(String overrideText) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, CastService.class).setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 2, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String text = overrideText != null ? overrideText : notificationText();
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_cast)
                .setContentTitle("局域网投屏运行中")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(contentIntent)
                .addAction(0, "停止投屏", stopPending);
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return builder.build();
    }

    private void updateNotification() {
        if (stopping || !started) return;
        try {
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) manager.notify(NOTIF_ID, buildNotification(null));
        } catch (Throwable ignored) {
        }
    }

    private void acquireLocks() {
        try {
            PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
            if (power != null) {
                screenWakeLock = power.newWakeLock(
                        PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "LanMirror:Screen");
                screenWakeLock.setReferenceCounted(false);
                screenWakeLock.acquire();
            }
        } catch (Throwable t) {
            screenWakeLock = null;
        }
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifi != null) {
                wifiLock = wifi.createWifiLock(
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LanMirror:Wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Throwable t) {
            wifiLock = null;
        }
    }

    private void releaseLocks() {
        if (screenWakeLock != null) {
            try {
                if (screenWakeLock.isHeld()) screenWakeLock.release();
            } catch (Throwable ignored) {
            }
            screenWakeLock = null;
        }
        if (wifiLock != null) {
            try {
                if (wifiLock.isHeld()) wifiLock.release();
            } catch (Throwable ignored) {
            }
            wifiLock = null;
        }
    }

    private byte[] readAsset(String name) throws IOException {
        try (InputStream in = getAssets().open(name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "未知错误";
        String message = t.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return t.getClass().getSimpleName();
        }
        return message;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        stopProjectionAudio();
        if (screenOffLock != null) {
            try {
                screenOffLock.release();
            } catch (Throwable ignored) {
            }
            screenOffLock = null;
        }
        screenOff = false;
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
        } catch (Throwable ignored) {
        }
        try {
            Intent i = new Intent(this, ScreenOffActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            i.putExtra("finish", true);
            startActivity(i);
        } catch (Throwable ignored) {
        }
        if (displayManager != null && displayListener != null) {
            try {
                displayManager.unregisterDisplayListener(displayListener);
            } catch (Throwable ignored) {
            }
        }
        if (connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (Throwable ignored) {
            }
        }
        if (mediaProjection != null) {
            try {
                if (projectionCallback != null) {
                    mediaProjection.unregisterCallback(projectionCallback);
                }
                mediaProjection.stop();
            } catch (Throwable ignored) {
            }
            mediaProjection = null;
        }
        if (httpServer != null) {
            try {
                httpServer.stop();
            } catch (Throwable ignored) {
            }
            httpServer = null;
        }
        if (frameHub != null) {
            frameHub.close();
        }
        ScrcpySession session = scrcpySession;
        scrcpySession = null;
        if (session != null) {
            try {
                session.stop();
            } catch (Throwable ignored) {
            }
        }
        Handler capture = captureHandler;
        if (capture != null) {
            capture.removeCallbacksAndMessages(null);
            capture.post(() -> {
                stopEncoderInternal();
                if (imageReader != null) {
                    try {
                        imageReader.setOnImageAvailableListener(null, null);
                        imageReader.close();
                    } catch (Throwable ignored) {
                    }
                    imageReader = null;
                }
                releaseFrameBitmap();
                    if (virtualDisplay != null) {
                        try {
                            virtualDisplay.release();
                        } catch (Throwable ignored) {
                        }
                        virtualDisplay = null;
                    }
                });
        }
        synchronized (wsControlLock) {
            wsControlQueue.clear();
            wsControlPumping = false;
        }
        if (controlThread != null) {
            controlThread.quitSafely();
            controlThread = null;
            controlHandler = null;
        }
        if (captureThread != null) {
            captureThread.quitSafely();
            try {
                captureThread.join(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        releaseLocks();
        if (mainHandler != null) {
            mainHandler.removeCallbacksAndMessages(null);
        }
        started = false;
        CastState.markStopped(pendingError);
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
        try {
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) manager.cancel(NOTIF_ID);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}