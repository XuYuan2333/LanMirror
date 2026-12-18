package com.xuyuan.lanmirror;

/**
 * A tiny single-slot publish / subscribe hub carrying the newest JPEG frame.
 * MJPEG clients wait for a newer frame id instead of polling.
 */
public final class FrameHub {

    public static final class Frame {
        public final long id;
        public final byte[] jpeg;
        public final int width;
        public final int height;

        Frame(long id, byte[] jpeg, int width, int height) {
            this.id = id;
            this.jpeg = jpeg;
            this.width = width;
            this.height = height;
        }
    }

    private final Object lock = new Object();
    private Frame latest;
    private long nextId = 1;
    private boolean closed;

    public void publish(byte[] jpeg, int width, int height) {
        synchronized (lock) {
            if (closed) return;
            latest = new Frame(nextId++, jpeg, width, height);
            lock.notifyAll();
        }
    }

    public Frame getLatest() {
        synchronized (lock) {
            return latest;
        }
    }

    /**
     * Blocks until a frame newer than {@code lastSeenId} exists, the hub closes,
     * or the timeout elapses. Returns null on timeout / close.
     */
    public Frame awaitAfter(long lastSeenId, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        synchronized (lock) {
            while (!closed && (latest == null || latest.id <= lastSeenId)) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return null;
                long millis = remaining / 1_000_000L;
                int nanos = (int) (remaining % 1_000_000L);
                lock.wait(millis, nanos);
            }
            if (closed) return null;
            return latest;
        }
    }

    public boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    public void close() {
        synchronized (lock) {
            closed = true;
            lock.notifyAll();
        }
    }
}