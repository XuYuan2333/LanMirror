package com.xuyuan.lanmirror;

import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal, dependency-free HTTP/1.1 + WebSocket server:
 *   GET  /         -> embedded controller page
 *   GET  /stream   -> multipart/x-mixed-replace MJPEG stream (compatibility fallback)
 *   GET  /ws/av1   -> WebSocket AV1 OBU stream (modern hardware path)
 *   GET  /ws/hevc  -> WebSocket H.265 Annex-B stream (low latency primary)
 *   GET  /ws/avc   -> WebSocket H.264 Annex-B stream (low latency fallback)
 *   /api/*         -> JSON control endpoints handled by the service
 */
public final class LanHttpServer {

    public interface Handler {
        byte[] indexHtml();

        FrameHub hub();

        String handleApi(String path, String body);

        void onClientsChanged(int count);

        void onWebSocketOpened(WebSocketClient client, String codec);

        void onWebSocketClosed(WebSocketClient client, int remaining);

        void onWebSocketMessage(WebSocketClient client, String text);
    }

    /**
     * A connected browser WebSocket with its own non-blocking writer.
     *
     * Control messages (config / errors) are queued reliably, while video
     * frames are kept in a tiny queue. If the browser cannot keep up, stale
     * frames are dropped and the client waits for the next key frame (a sync
     * frame is requested from the encoder) instead of blocking the encoder
     * output loop and letting latency grow without bound.
     */
    public static final class WebSocketClient {
        private static final int MAX_CONTROL_QUEUE = 64;
        // Audio rides in its own tiny queue: it must never be counted as a video
        // key frame, never be dropped by the video GOP trimming, and never wait
        // behind a large video backlog. ~16 AAC frames (~340 ms at 48 kHz).
        private static final int MAX_AUDIO_PACKETS = 16;
        private static final long AUDIO_BUDGET_BYTES = 24 * 1024L;

        private static final class Outgoing {
            final byte[] frame;
            final boolean closeAfter;
            final boolean key;

            Outgoing(byte[] frame, boolean closeAfter) {
                this(frame, closeAfter, false);
            }

            Outgoing(byte[] frame, boolean closeAfter, boolean key) {
                this.frame = frame;
                this.closeAfter = closeAfter;
                this.key = key;
            }
        }

        private final Socket socket;
        private final OutputStream out;
        private final String codec;
        private final Runnable onBackpressure;
        private final Object lock = new Object();
        private final ArrayDeque<Outgoing> controlQueue = new ArrayDeque<>();
        private final ArrayDeque<Outgoing> videoQueue = new ArrayDeque<>();
        private final ArrayDeque<Outgoing> audioQueue = new ArrayDeque<>();
        private final Thread writerThread;
        private volatile boolean open = true;
        private boolean writerDone = false;
        private boolean waitingForKey = false;
        private long videoBytes = 0;
        private int videoKeys = 0;
        private long audioBytes = 0;
        private volatile long baseBudgetBytes = 4_000_000L;
        private volatile long budgetBytes = 4_000_000L;
        // WebCodecs clients decode with zero internal buffering: keep at most
        // one short window of video in flight and resync at the newest keyframe
        // instead of building a lag.
        private final boolean lowLatency;
        private volatile boolean lowProfile;
        // Dedicated audio socket: receives audio packets only (no video, so a
        // large video frame can never block audio delivery behind it in TCP).
        private final boolean audioOnly;
        // Video socket of the browser page: media sockets are split, so audio
        // is not duplicated onto the video stream.
        private final boolean audioDisabled;

        void setBudgetBytes(long bytes) {
            if (bytes <= 0) return;
            baseBudgetBytes = bytes;
            updateBudget();
        }

        void setLowProfile(boolean low) {
            lowProfile = low;
            updateBudget();
        }

        private void updateBudget() {
            // baseBudgetBytes is expressed in "legacy MSE" terms (~0.9-1.2 s of
            // stream). Low-latency clients get a jitter-tolerant ~250 ms window:
            // tight enough for low delay, wide enough that a short Wi-Fi stall
            // does not immediately drop a whole GOP and stall waiting for an IDR.
            if (!lowLatency) {
                budgetBytes = baseBudgetBytes;
            } else if (lowProfile) {
                budgetBytes = Math.max(80_000L, Math.round(baseBudgetBytes * 0.2));
            } else {
                budgetBytes = Math.max(120_000L, Math.round(baseBudgetBytes * 0.3));
            }
        }

        WebSocketClient(Socket socket, OutputStream out, String codec, Runnable onBackpressure,
                        boolean lowLatency, boolean lowProfile, boolean audioOnly, boolean audioDisabled) {
            this.socket = socket;
            this.out = out;
            this.codec = codec;
            this.onBackpressure = onBackpressure;
            this.lowLatency = lowLatency;
            this.lowProfile = lowProfile;
            this.audioOnly = audioOnly;
            this.audioDisabled = audioDisabled;
            this.writerThread = new Thread(this::writeLoop, "LanMirror-WsOut");
            this.writerThread.setDaemon(true);
            this.writerThread.start();
        }

        public String getCodec() {
            return codec;
        }

        public boolean isAudioOnly() {
            return audioOnly;
        }

        boolean acceptsAudio() {
            return !audioDisabled;
        }

        boolean acceptsVideo() {
            return !audioOnly;
        }

        public boolean isOpen() {
            return open && !socket.isClosed();
        }

        public void sendText(String text) {
            if (!open || text == null) return;
            byte[] bytes = text.getBytes(UTF8);
            enqueueControlFrame(encodeFrame(0x1, bytes, 0, bytes.length));
        }

        public void sendBinary(byte[] payload) {
            if (!isOpen() || payload == null || payload.length == 0) return;
            byte[] frame = encodeFrame(0x2, payload, 0, payload.length);
            if ((payload[0] & 2) != 0) {
                if (!audioDisabled) enqueueAudioFrame(frame);
                return;
            }
            if (audioOnly) return;
            boolean keyframe = (payload[0] & 1) != 0;
            enqueueVideoFrame(frame, keyframe);
        }

        void enqueueAudioFrame(byte[] frame) {
            synchronized (lock) {
                if (!open) return;
                audioQueue.addLast(new Outgoing(frame, false));
                audioBytes += frame.length;
                while (audioQueue.size() > MAX_AUDIO_PACKETS || audioBytes > AUDIO_BUDGET_BYTES) {
                    Outgoing old = audioQueue.pollFirst();
                    if (old == null) break;
                    audioBytes -= old.frame.length;
                }
                lock.notifyAll();
            }
        }

        void enqueueControlFrame(byte[] frame) {
            synchronized (lock) {
                if (!open) return;
                if (controlQueue.size() >= MAX_CONTROL_QUEUE) {
                    controlQueue.pollFirst();
                }
                controlQueue.addLast(new Outgoing(frame, false));
                lock.notifyAll();
            }
        }

        void enqueueVideoFrame(byte[] frame, boolean keyframe) {
            boolean requestKey = false;
            synchronized (lock) {
                if (!open) return;
                if (waitingForKey) {
                    if (!keyframe) return;
                    waitingForKey = false;
                }
                videoQueue.addLast(new Outgoing(frame, false, keyframe));
                videoBytes += frame.length;
                if (keyframe) videoKeys++;
                if (lowLatency) {
                    // Keep only the freshest GOP. "backlog" excludes the frame
                    // that was just encoded: a large IDR on its own is normal
                    // output, not client backpressure (counting it used to
                    // trigger resetVideo -> new IDR -> resetVideo loops).
                    long backlog = videoBytes - frame.length;
                    while (videoKeys >= 2 && backlog > budgetBytes) {
                        Outgoing first = videoQueue.pollFirst();
                        if (first == null) break;
                        videoBytes -= first.frame.length;
                        if (first.key) videoKeys--;
                        while (!videoQueue.isEmpty() && !videoQueue.peekFirst().key) {
                            Outgoing o = videoQueue.pollFirst();
                            videoBytes -= o.frame.length;
                        }
                        // Never drop the newest frame (the one just added).
                        if (videoQueue.size() <= 1) break;
                        backlog = videoBytes - frame.length;
                    }
                    // Still behind with a single GOP: ask for a fresh IDR so the
                    // next key frame lets us jump forward without a mid-GOP hole.
                    backlog = videoBytes - frame.length;
                    if (backlog > budgetBytes) requestKey = true;
                    long hardLimit = lowProfile
                            ? Math.max(260_000L, budgetBytes * 2)
                            : Math.max(480_000L, budgetBytes * 3);
                    if (backlog > hardLimit) {
                        if (keyframe) {
                            // Never discard the only/newest IDR merely because it
                            // is larger than the budget: drop everything older.
                            Outgoing keep = videoQueue.peekLast();
                            videoQueue.clear();
                            if (keep != null) videoQueue.addLast(keep);
                            videoBytes = keep == null ? 0 : keep.frame.length;
                            videoKeys = keep == null ? 0 : 1;
                        } else {
                            videoQueue.clear();
                            videoBytes = 0;
                            videoKeys = 0;
                            waitingForKey = true;
                            requestKey = true;
                        }
                    }
                    lock.notifyAll();
                } else {
                // Byte-budget trim that only removes WHOLE leading GOPs, so the
                // browser decoder never sees a hole mid-GOP (scrcpy 3.1 cannot
                // force an IDR on demand; a mid-GOP hole costs up to 1s freeze).
                while (videoBytes > budgetBytes && videoKeys >= 2) {
                    Outgoing first = videoQueue.pollFirst();
                    videoBytes -= first.frame.length;
                    if (first.key) videoKeys--;
                    while (!videoQueue.isEmpty() && !videoQueue.peekFirst().key) {
                        Outgoing o = videoQueue.pollFirst();
                        videoBytes -= o.frame.length;
                    }
                }
                if (videoBytes > budgetBytes) {
                    // A single GOP exceeds the budget: resync at the next key.
                    videoQueue.clear();
                    videoBytes = 0;
                    videoKeys = 0;
                    if (keyframe) {
                        videoQueue.addLast(new Outgoing(frame, false, true));
                        videoBytes = frame.length;
                        videoKeys = 1;
                    } else {
                        waitingForKey = true;
                        requestKey = true;
                    }
                }
                }
                lock.notifyAll();
            }
            if (requestKey && onBackpressure != null) {
                try {
                    onBackpressure.run();
                } catch (Throwable ignored) {
                }
            }
        }

        void sendControl(int opcode, byte[] payload, int offset, int length) {
            byte[] frame = encodeFrame(opcode, payload, offset, length);
            enqueueControlFrame(frame);
        }

        public void close(int code, String reason) {
            byte[] reasonBytes = reason == null ? new byte[0] : reason.getBytes(UTF8);
            int copy = Math.min(reasonBytes.length, 120);
            byte[] payload = new byte[2 + copy];
            payload[0] = (byte) ((code >>> 8) & 0xFF);
            payload[1] = (byte) (code & 0xFF);
            if (copy > 0) System.arraycopy(reasonBytes, 0, payload, 2, copy);
            byte[] frame = encodeFrame(0x8, payload, 0, payload.length);
            synchronized (lock) {
                if (!open) return;
                open = false;
                videoQueue.clear();
                audioQueue.clear();
                videoBytes = 0;
                videoKeys = 0;
                audioBytes = 0;
                // Let queued config/error text reach the browser first.
                controlQueue.addLast(new Outgoing(frame, true));
                lock.notifyAll();
            }
        }

        void closeQuietly() {
            synchronized (lock) {
                open = false;
                controlQueue.clear();
                videoQueue.clear();
                audioQueue.clear();
                videoBytes = 0;
                videoKeys = 0;
                audioBytes = 0;
                lock.notifyAll();
            }
            closeSocketQuietly();
        }

        void awaitWriter(long maxMs) {
            if (writerThread == null || writerThread == Thread.currentThread()) return;
            try {
                writerThread.join(maxMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void writeLoop() {
            try {
                while (true) {
                    Outgoing item;
                    synchronized (lock) {
                        while (controlQueue.isEmpty() && audioQueue.isEmpty() && videoQueue.isEmpty()) {
                            if (!open) return;
                            lock.wait();
                        }
                        // Control first, then audio (tiny, time-critical), then video.
                        if (!controlQueue.isEmpty()) {
                            item = controlQueue.pollFirst();
                        } else if (!audioQueue.isEmpty()) {
                            item = audioQueue.pollFirst();
                            if (item != null) audioBytes -= item.frame.length;
                        } else {
                            item = videoQueue.pollFirst();
                            if (item != null) {
                                videoBytes -= item.frame.length;
                                if (item.key) videoKeys--;
                            }
                        }
                    }
                    if (item == null) continue;
                    out.write(item.frame);
                    out.flush();
                    if (item.closeAfter) break;
                }
            } catch (Throwable ignored) {
            } finally {
                synchronized (lock) {
                    open = false;
                    writerDone = true;
                    controlQueue.clear();
                    videoQueue.clear();
                    audioQueue.clear();
                    videoBytes = 0;
                    videoKeys = 0;
                    audioBytes = 0;
                    lock.notifyAll();
                }
                closeSocketQuietly();
            }
        }

        private void closeSocketQuietly() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_WS_CONTROL_PAYLOAD = 64 * 1024;

    private final Handler handler;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Set<WebSocketClient> wsClients = ConcurrentHashMap.newKeySet();
    private final Set<Socket> mjpegSockets = ConcurrentHashMap.newKeySet();
    private final AtomicInteger streamClients = new AtomicInteger(0);

    private volatile boolean running;
    private volatile long videoBudgetBytes = 4_000_000L;
    private volatile Runnable backpressureListener;
    private long lastBackpressureNs = 0L;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService pool;
    private int port;

    public LanHttpServer(Handler handler) {
        this.handler = handler;
    }

    /** Per-client queued-video byte budget (~1.2s of stream); trims whole GOPs only. */
    public void setVideoBudgetBytes(long bytes) {
        if (bytes <= 0) return;
        videoBudgetBytes = bytes;
        for (WebSocketClient c : wsClients) c.setBudgetBytes(bytes);
    }

    /** Applies the browser latency profile without reconnecting the stream. */
    public void setLowLatencyProfile(boolean low) {
        for (WebSocketClient c : wsClients) c.setLowProfile(low);
    }

    /** Called (throttled) when a WebSocket client had to drop frames and needs a key frame. */
    public void setBackpressureListener(Runnable listener) {
        this.backpressureListener = listener;
    }

    private void notifyBackpressure() {
        long now = System.nanoTime();
        synchronized (this) {
            if (now - lastBackpressureNs < 250_000_000L) return;
            lastBackpressureNs = now;
        }
        Runnable listener = backpressureListener;
        if (listener != null) {
            try {
                listener.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public int getPort() {
        return port;
    }

    public int getClientCount() {
        return Math.max(0, streamClients.get()) + wsClients.size();
    }

    public int getWebSocketCount() {
        return wsClients.size();
    }

    /** Codec requested by a currently open WebSocket client, or "" if none. */
    public String getRequestedWebSocketCodec() {
        for (WebSocketClient c : wsClients) {
            if (c != null && c.isOpen()) {
                String cdc = c.getCodec();
                if (cdc != null && !cdc.isEmpty()) return cdc;
            }
        }
        return "";
    }

    public int start(int preferredPort, int attempts) throws IOException {
        IOException lastError = null;
        for (int p = preferredPort; p < preferredPort + attempts; p++) {
            ServerSocket candidate = new ServerSocket();
            try {
                candidate.setReuseAddress(true);
                candidate.bind(new InetSocketAddress("0.0.0.0", p), 50);
            } catch (IOException e) {
                lastError = e;
                try {
                    candidate.close();
                } catch (IOException ignored) {
                }
                continue;
            }
            serverSocket = candidate;
            port = p;
            running = true;
            pool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "LanMirror-Http");
                t.setDaemon(true);
                return t;
            });
            acceptThread = new Thread(this::acceptLoop, "LanMirror-Accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            return p;
        }
        throw lastError != null ? lastError : new IOException("没有可用端口");
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        for (WebSocketClient client : wsClients) {
            client.closeQuietly();
        }
        wsClients.clear();
        for (Socket socket : sockets) {
            closeQuietly(socket);
        }
        sockets.clear();
        FrameHub hub = handler.hub();
        if (hub != null) hub.close();
        if (pool != null) pool.shutdownNow();
        if (acceptThread != null) acceptThread.interrupt();
    }

    public void broadcastWebSocketText(String text) {
        if (text == null || wsClients.isEmpty()) return;
        byte[] payload = text.getBytes(UTF8);
        byte[] frame = encodeFrame(0x1, payload, 0, payload.length);
        for (WebSocketClient client : wsClients) {
            if (client.acceptsVideo()) client.enqueueControlFrame(frame);
        }
    }

    public void broadcastWebSocketBinary(byte[] payload) {
        if (payload == null || payload.length == 0 || wsClients.isEmpty()) return;
        byte[] frame = encodeFrame(0x2, payload, 0, payload.length);
        if ((payload[0] & 2) != 0) {
            // Audio packets (bit1) have their own queue: they are never
            // treated as video key frames and never trimmed with video GOPs.
            for (WebSocketClient client : wsClients) {
                if (client.acceptsAudio()) client.enqueueAudioFrame(frame);
            }
            return;
        }
        boolean keyframe = (payload[0] & 1) != 0;
        for (WebSocketClient client : wsClients) {
            if (client.acceptsVideo()) client.enqueueVideoFrame(frame, keyframe);
        }
    }

    public void closeAllWebSockets(int code, String reason) {
        for (WebSocketClient client : wsClients) {
            client.close(code, reason);
        }
    }

    /** Closes clients subscribed to other codecs after switching encoder codec. */
    public void closeWebSocketsNotCodec(String keepCodec, int code, String reason) {
        for (WebSocketClient client : wsClients) {
            if (client.isAudioOnly()) continue;
            if (keepCodec != null && keepCodec.equals(client.getCodec())) continue;
            try {
                client.close(code, reason);
            } catch (Throwable ignored) {
            }
        }
    }

    public void closeMjpegStreams() {
        for (Socket socket : mjpegSockets) {
            closeQuietly(socket);
        }
        mjpegSockets.clear();
    }

    private void acceptLoop() {
        while (running) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                if (!running) break;
                continue;
            }
            try {
                socket.setTcpNoDelay(true);
                socket.setReceiveBufferSize(32 * 1024);
                socket.setSendBufferSize(64 * 1024);
                socket.setSoTimeout(15000);
            } catch (IOException ignored) {
            }
            sockets.add(socket);
            ExecutorService p = pool;
            if (p == null) {
                closeQuietly(socket);
                sockets.remove(socket);
                break;
            }
            try {
                p.execute(() -> handleConnection(socket));
            } catch (RuntimeException rejected) {
                closeQuietly(socket);
                sockets.remove(socket);
            }
        }
    }

    private static final class Request {
        String method;
        String path;
        String body;
        String wsKey;
        boolean upgradeWebSocket;
        boolean lowLatency;
        boolean lowProfile;
        boolean audioOnly;
        boolean audioDisabled;
    }

    private void handleConnection(Socket socket) {
        try {
            InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
            OutputStream out = socket.getOutputStream();
            Request req = readRequest(in);
            if (req == null) {
                return;
            }
            if ("GET".equals(req.method) && ("/".equals(req.path) || "/index.html".equals(req.path))) {
                sendResponse(out, 200, "OK", "text/html; charset=utf-8", handler.indexHtml());
            } else if ("GET".equals(req.method) && "/stream".equals(req.path)) {
                streamMjpeg(socket, out);
            } else if ("GET".equals(req.method) && ("/ws/hevc".equals(req.path)
                    || "/ws/avc".equals(req.path) || "/ws/av1".equals(req.path)
                    || "/ws/audio".equals(req.path))) {
                if (!req.upgradeWebSocket || req.wsKey == null || req.wsKey.isEmpty()) {
                    sendResponse(out, 426, "Upgrade Required", "text/plain; charset=utf-8",
                            "WebSocket upgrade required".getBytes(UTF8));
                    return;
                }
                String codec = "/ws/audio".equals(req.path) ? ""
                        : ("/ws/hevc".equals(req.path) ? "hevc"
                        : ("/ws/av1".equals(req.path) ? "av1" : "avc"));
                handleWebSocket(socket, in, out, req.wsKey, codec, req.lowLatency, req.lowProfile,
                        req.audioOnly, req.audioDisabled);
            } else if ("/api/status".equals(req.path) || "/api/ping".equals(req.path)) {
                sendJson(out, handler.handleApi(req.path, req.body));
            } else if ("GET".equals(req.method) && "/api/speed".equals(req.path)) {
                streamSpeed(out);
            } else if ("POST".equals(req.method)) {
                sendJson(out, handler.handleApi(req.path, req.body));
            } else if ("GET".equals(req.method) && "/favicon.ico".equals(req.path)) {
                sendResponse(out, 204, "No Content", "image/x-icon", new byte[0]);
            } else {
                sendResponse(out, 404, "Not Found", "text/plain; charset=utf-8",
                        "404 Not Found".getBytes(UTF8));
            }
        } catch (Exception ignored) {
            // Client disconnects and malformed requests are not interesting.
        } finally {
            sockets.remove(socket);
            closeQuietly(socket);
        }
    }

    private Request readRequest(InputStream in) throws IOException {
        byte[] buffer = new byte[32768];
        int size = 0;
        while (size < buffer.length) {
            int b = in.read();
            if (b < 0) break;
            buffer[size++] = (byte) b;
            if (size >= 4 && buffer[size - 4] == '\r' && buffer[size - 3] == '\n'
                    && buffer[size - 2] == '\r' && buffer[size - 1] == '\n') {
                break;
            }
        }
        if (size < 4) return null;
        String head = new String(buffer, 0, size - 4, UTF8);
        String[] lines = head.split("\r\n");
        if (lines.length == 0) return null;
        String[] first = lines[0].split(" ");
        if (first.length < 2) return null;

        Request req = new Request();
        req.method = first[0].toUpperCase(Locale.ROOT);
        String target = first[1];
        int query = target.indexOf('?');
        req.path = query >= 0 ? target.substring(0, query) : target;
        if (query >= 0) {
            String q = target.substring(query + 1);
            req.lowLatency = q.contains("ll=1");
            req.lowProfile = q.contains("lat=low");
            req.audioDisabled = q.contains("audio=0");
        }
        if ("/ws/audio".equals(req.path)) req.audioOnly = true;
        if (!req.path.startsWith("/")) {
            req.path = "/" + req.path;
        }

        int contentLength = 0;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if ("content-length".equals(name)) {
                try {
                    contentLength = Integer.parseInt(value);
                } catch (NumberFormatException e) {
                    return null;
                }
            } else if ("upgrade".equals(name) && value.toLowerCase(Locale.ROOT).contains("websocket")) {
                req.upgradeWebSocket = true;
            } else if ("sec-websocket-key".equals(name)) {
                req.wsKey = value;
            }
        }
        if (contentLength < 0 || contentLength > 65536) return null;
        if (contentLength > 0) {
            byte[] body = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = in.read(body, read, contentLength - read);
                if (n < 0) return null;
                read += n;
            }
            req.body = new String(body, UTF8);
        } else {
            req.body = "";
        }
        return req;
    }

    private void handleWebSocket(Socket socket, InputStream in, OutputStream out, String key, String codec,
                                 boolean lowLatency, boolean lowProfile, boolean audioOnly, boolean audioDisabled) {
        WebSocketClient client = null;
        try {
            String accept = computeWsAccept(key);
            String handshake = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(handshake.getBytes(UTF8));
            out.flush();
            try {
                socket.setSoTimeout(0);
            } catch (IOException ignored) {
            }

            if (audioOnly) {
                try {
                    socket.setSendBufferSize(128 * 1024);
                } catch (IOException ignored) {
                }
            }
            client = new WebSocketClient(socket, out, codec, this::notifyBackpressure, lowLatency, lowProfile,
                    audioOnly, audioDisabled);
            client.setBudgetBytes(videoBudgetBytes);
            wsClients.add(client);
            handler.onClientsChanged(getClientCount());
            handler.onWebSocketOpened(client, codec);
            readWebSocketLoop(client, in);
        } catch (Exception ignored) {
            // Handshake failure, client disconnect, or server shutdown.
        } finally {
            if (client != null) {
                // Give a graceful close frame / queued error text a moment to flush.
                client.awaitWriter(150);
                client.closeQuietly();
                if (wsClients.remove(client)) {
                    handler.onClientsChanged(getClientCount());
                    handler.onWebSocketClosed(client, getClientCount());
                }
            }
        }
    }

    private void readWebSocketLoop(WebSocketClient client, InputStream in) throws IOException {
        while (running && client.isOpen()) {
            int b0 = in.read();
            if (b0 < 0) break;
            int b1 = in.read();
            if (b1 < 0) break;
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long length = b1 & 0x7F;
            if (length == 126) {
                int hi = in.read();
                int lo = in.read();
                if (hi < 0 || lo < 0) break;
                length = ((long) hi << 8) | lo;
            } else if (length == 127) {
                length = 0;
                for (int i = 0; i < 8; i++) {
                    int v = in.read();
                    if (v < 0) return;
                    length = (length << 8) | v;
                }
            }
            if (length < 0 || length > MAX_WS_CONTROL_PAYLOAD) {
                client.close(1009, "message too big");
                break;
            }
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                readFully(in, mask, 0, 4);
            }
            byte[] payload = new byte[(int) length];
            if (length > 0) readFully(in, payload, 0, (int) length);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] = (byte) (payload[i] ^ mask[i & 3]);
                }
            }
            if (opcode == 0x8) {
                // Client close: echo close and end.
                client.close(1000, "");
                break;
            } else if (opcode == 0x9) {
                client.sendControl(0xA, payload, 0, payload.length);
            } else if (opcode == 0xA) {
                // Pong; ignore.
            } else if (opcode == 0x1 && fin) {
                try {
                    handler.onWebSocketMessage(client, new String(payload, UTF8));
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void readFully(InputStream in, byte[] buffer, int offset, int length) throws IOException {
        int read = 0;
        while (read < length) {
            int n = in.read(buffer, offset + read, length - read);
            if (n < 0) throw new IOException("eof");
            read += n;
        }
    }

    private static String computeWsAccept(String key) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] digest = md.digest((key + WS_GUID).getBytes(UTF8));
        return Base64.getEncoder().encodeToString(digest);
    }

    static byte[] encodeFrame(int opcode, byte[] payload, int offset, int length) {
        int headerLen = 2;
        if (length > 125 && length <= 65535) {
            headerLen += 2;
        } else if (length > 65535) {
            headerLen += 8;
        }
        byte[] frame = new byte[headerLen + length];
        frame[0] = (byte) (0x80 | (opcode & 0x0F));
        if (length <= 125) {
            frame[1] = (byte) length;
        } else if (length <= 65535) {
            frame[1] = 126;
            frame[2] = (byte) ((length >>> 8) & 0xFF);
            frame[3] = (byte) (length & 0xFF);
        } else {
            frame[1] = 127;
            frame[6] = (byte) ((length >>> 24) & 0xFF);
            frame[7] = (byte) ((length >>> 16) & 0xFF);
            frame[8] = (byte) ((length >>> 8) & 0xFF);
            frame[9] = (byte) (length & 0xFF);
        }
        if (length > 0) {
            System.arraycopy(payload, offset, frame, headerLen, length);
        }
        return frame;
    }

    /** Tiny zero-filled download used by the browser to estimate LAN throughput. */
    private void streamSpeed(OutputStream out) throws IOException {
        final int totalBytes = 2 * 1024 * 1024;
        String headers = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + totalBytes + "\r\n"
                + "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n"
                + "Pragma: no-cache\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(UTF8));
        byte[] chunk = new byte[64 * 1024];
        int remaining = totalBytes;
        while (remaining > 0) {
            int n = Math.min(chunk.length, remaining);
            out.write(chunk, 0, n);
            remaining -= n;
        }
        out.flush();
    }

    private void sendJson(OutputStream out, String json) throws IOException {
        byte[] data = (json == null ? "{\"ok\":false}" : json).getBytes(UTF8);
        sendResponse(out, 200, "OK", "application/json; charset=utf-8", data);
    }

    private void sendResponse(OutputStream out, int code, String reason, String contentType,
                              byte[] body) throws IOException {
        String headers = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n"
                + "Pragma: no-cache\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(UTF8));
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private void streamMjpeg(Socket socket, OutputStream out) throws IOException {
        int count = streamClients.incrementAndGet();
        mjpegSockets.add(socket);
        handler.onClientsChanged(getClientCount());
        FrameHub hub = handler.hub();
        try {
            String headers = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n"
                    + "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n"
                    + "Pragma: no-cache\r\n"
                    + "Expires: 0\r\n"
                    + "X-Accel-Buffering: no\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(UTF8));
            out.flush();

            long lastId = -1;
            long lastWrite = 0;
            while (running && !hub.isClosed()) {
                FrameHub.Frame frame = hub.awaitAfter(lastId, 5000);
                if (frame == null) {
                    if (!running || hub.isClosed()) break;
                    frame = hub.getLatest();
                    if (frame == null) continue;
                    long sinceWrite = System.nanoTime() - lastWrite;
                    if (frame.id == lastId && sinceWrite < 4_500_000_000L) continue;
                }
                String partHead = "--frame\r\n"
                        + "Content-Type: image/jpeg\r\n"
                        + "Content-Length: " + frame.jpeg.length + "\r\n"
                        + "X-Frame-Id: " + frame.id + "\r\n"
                        + "X-Frame-Width: " + frame.width + "\r\n"
                        + "X-Frame-Height: " + frame.height + "\r\n\r\n";
                out.write(partHead.getBytes(UTF8));
                out.write(frame.jpeg);
                out.write(CRLF);
                out.flush();
                lastId = frame.id;
                lastWrite = System.nanoTime();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // Browser closed the stream.
        } finally {
            mjpegSockets.remove(socket);
            int remaining = streamClients.decrementAndGet();
            handler.onClientsChanged(getClientCount());
            try {
                socket.setSoTimeout(0);
            } catch (Exception ignored) {
            }
        }
    }

    private static final byte[] CRLF = "\r\n".getBytes(UTF8);

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}