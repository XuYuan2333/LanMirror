package com.xuyuan.lanmirror;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import io.github.muntashirakon.adb.AdbStream;

/**
 * Pure-java ADB sync v1 SEND framing to push one file over a sync stream.
 *
 * The whole upload (SEND header + DATA frames + DONE) is assembled into one
 * buffer and handed to AdbStream.write() in a single call. The bundled
 * scrcpy-server is ~90 KB, well below the negotiated max payload (256 KB), so
 * this goes out as ONE WRTE packet: only a single OKAY round-trip is needed,
 * instead of one per header/field/chunk. That avoids the mid-transfer stall
 * seen on ColorOS wireless debugging where later WRTE packets never got
 * acknowledged.
 */
final class AdbSync {
    interface Progress {
        void onStep(String step);
    }

    // Sync IDs are 4 ASCII chars stored as a little-endian uint32 on the wire,
    // i.e. MKID('S','E','N','D') == 'S' | 'E'<<8 | 'N'<<16 | 'D'<<24.
    // (Writing 0x53454e44 instead produced the bytes "DNES", which the device
    // rejected with "sync FAIL: unknown command 53454e44".)
    private static final int ID_SEND = 0x444e4553; // "SEND"
    private static final int ID_DATA = 0x41544144; // "DATA"
    private static final int ID_DONE = 0x454e4f44; // "DONE"

    private static final int CHUNK = 32 * 1024;
    private static final int MAX_FAIL_MSG = 4096;
    private static final int MAX_PATH_BYTES = 1024;
    private static final long RESPONSE_TIMEOUT_MS = 12000L;

    private AdbSync() {
    }

    static long push(AdbStream stream, InputStream src, String remotePath, int mode,
                     int mtimeSec, Progress progress) throws IOException {
        if (remotePath == null || remotePath.isEmpty()
                || remotePath.indexOf(',') >= 0 || remotePath.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("invalid sync path");
        }
        String header = remotePath + "," + mode;
        byte[] hb = header.getBytes(StandardCharsets.UTF_8);
        if (hb.length > MAX_PATH_BYTES) {
            throw new IllegalArgumentException("sync path too long");
        }

        ByteArrayOutputStream payload = new ByteArrayOutputStream(128 * 1024);
        // SEND frame: "SEND" + len(path,mode) + "path,mode"
        byte[] sendHdr = new byte[8];
        putLe32(sendHdr, 0, ID_SEND); // "SEND" as little-endian uint32
        putLe32(sendHdr, 4, hb.length);
        payload.write(sendHdr, 0, 8);
        payload.write(hb, 0, hb.length);

        byte[] chunk = new byte[CHUNK];
        byte[] dataHdr = new byte[8];
        long total = 0;
        int blocks = 0;
        int n;
        while ((n = src.read(chunk)) >= 0) {
            if (n == 0) throw new IOException("sync source made no progress");
            putLe32(dataHdr, 0, ID_DATA); // "DATA" as little-endian uint32
            putLe32(dataHdr, 4, n);
            payload.write(dataHdr, 0, 8);
            payload.write(chunk, 0, n);
            total += n;
            blocks++;
        }

        byte[] done = new byte[8];
        putLe32(done, 0, ID_DONE); // "DONE" as little-endian uint32
        putLe32(done, 4, mtimeSec);
        payload.write(done, 0, 8);

        byte[] data = payload.toByteArray();
        step(progress, "已组装 " + blocks + " 块共 " + total + "B，发送整包 " + data.length + "B");
        stream.write(data, 0, data.length);
        step(progress, "已发出，等待设备确认…");

        InputStream in = stream.openInputStream();
        byte[] resp = new byte[8];
        readBytes(stream, in, resp, RESPONSE_TIMEOUT_MS);
        String code = new String(resp, 0, 4, StandardCharsets.US_ASCII);
        int len = readLe32(resp, 4);
        if ("OKAY".equals(code)) {
            if (len != 0) throw new IOException("sync OKAY length is not zero: " + len);
            return total;
        }
        if (!"FAIL".equals(code)) {
            throw new IOException("unknown sync response: " + describeBytes(resp));
        }
        if (len < 0 || len > MAX_FAIL_MSG) {
            throw new IOException("sync FAIL response length out of range: " + len);
        }
        byte[] msg = new byte[len];
        if (msg.length > 0) readBytes(stream, in, msg, RESPONSE_TIMEOUT_MS);
        throw new IOException("sync FAIL: " + new String(msg, StandardCharsets.UTF_8));
    }

    /**
     * Best-effort read of whatever the device already sent on this sync stream
     * (typically a sync FAIL reply). Used only to enrich error messages.
     */
    static String peekResponse(AdbStream stream) {
        if (stream == null) return "";
        try {
            InputStream in = stream.openInputStream();
            long deadline = System.currentTimeMillis() + 250L;
            int avail = 0;
            while (System.currentTimeMillis() < deadline) {
                avail = in.available();
                if (avail > 0) break;
                Thread.sleep(15L);
            }
            if (avail <= 0) return "";
            byte[] buf = new byte[Math.min(avail, 300)];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            if (off <= 0) return "";
            StringBuilder sb = new StringBuilder(off);
            for (int i = 0; i < off; i++) {
                int c = buf[i] & 0xff;
                sb.append(c >= 32 && c < 127 ? (char) c : '.');
            }
            return "设备响应: " + sb;
        } catch (Throwable t) {
            return "";
        }
    }

    private static String describeBytes(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(b.length, 16); i++) {
            int c = b[i] & 0xff;
            sb.append(c >= 32 && c < 127 ? (char) c : '.');
        }
        return sb.toString();
    }

    private static void step(Progress progress, String text) {
        if (progress == null) return;
        try {
            progress.onStep(text);
        } catch (Throwable ignored) {
        }
    }

    private static void readBytes(AdbStream stream, InputStream in, byte[] buf, long timeoutMs)
            throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        int off = 0;
        while (off < buf.length) {
            int avail = 0;
            try {
                avail = in.available();
            } catch (IOException ignored) {
            }
            if (avail <= 0) {
                if (stream.isClosed()) {
                    throw new IOException("ADB sync 流已被对端关闭（等待响应时）");
                }
                if (System.currentTimeMillis() >= deadline) {
                    throw new IOException("等待 sync 响应超时（" + timeoutMs + "ms 内设备未确认）");
                }
                try {
                    Thread.sleep(15L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待 sync 响应被中断");
                }
                continue;
            }
            int want = Math.min(buf.length - off, avail);
            int n = in.read(buf, off, want);
            if (n < 0) throw new IOException("unexpected EOF（sync 响应）");
            if (n == 0) continue;
            off += n;
        }
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >>> 8) & 0xff);
        b[off + 2] = (byte) ((v >>> 16) & 0xff);
        b[off + 3] = (byte) ((v >>> 24) & 0xff);
    }

    private static int readLe32(byte[] b, int off) {
        return (b[off] & 0xff)
                | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16)
                | ((b[off + 3] & 0xff) << 24);
    }
}
