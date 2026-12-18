package com.xuyuan.lanmirror;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Receives taps / swipes / navigation actions from the local HTTP server and
 * replays them on the phone with the Accessibility API. Nothing leaves the LAN.
 */
public class RemoteControlService extends AccessibilityService {

    private static volatile RemoteControlService instance;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService gestureExecutor;

    public static RemoteControlService get() {
        return instance;
    }

    public static boolean isReady() {
        return instance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        CastState.setAccessibility(true);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) instance = null;
        CastState.setAccessibility(false);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        CastState.setAccessibility(false);
        synchronized (this) {
            if (gestureExecutor != null) {
                gestureExecutor.shutdownNow();
                gestureExecutor = null;
            }
        }
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Not used: gestures are driven explicitly from the browser.
    }

    @Override
    public void onInterrupt() {
    }

    private synchronized ExecutorService ensureExecutor() {
        if (gestureExecutor == null || gestureExecutor.isShutdown()) {
            gestureExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "LanMirror-Gesture");
                t.setDaemon(true);
                return t;
            });
        }
        return gestureExecutor;
    }

    private Point displaySize() {
        Point p = new Point();
        try {
            DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                display.getRealSize(p);
                if (p.x > 0 && p.y > 0) return p;
            }
        } catch (Throwable ignored) {
        }
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        p.set(Math.max(1, metrics.widthPixels), Math.max(1, metrics.heightPixels));
        return p;
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    public boolean tap(float nx, float ny, long durationMs) {
        Point size = displaySize();
        int x = (int) (clamp01(nx) * size.x);
        int y = (int) (clamp01(ny) * size.y);
        x = Math.max(0, Math.min(size.x - 1, x));
        y = Math.max(0, Math.min(size.y - 1, y));
        long duration = Math.max(30L, Math.min(durationMs, 5000L));

        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription description = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration))
                .build();
        return dispatchSync(description, duration + 1800L);
    }

    public boolean swipe(float x1, float y1, float x2, float y2, long durationMs) {
        Point size = displaySize();
        int sx = (int) (clamp01(x1) * size.x);
        int sy = (int) (clamp01(y1) * size.y);
        int ex = (int) (clamp01(x2) * size.x);
        int ey = (int) (clamp01(y2) * size.y);
        sx = Math.max(0, Math.min(size.x - 1, sx));
        sy = Math.max(0, Math.min(size.y - 1, sy));
        ex = Math.max(0, Math.min(size.x - 1, ex));
        ey = Math.max(0, Math.min(size.y - 1, ey));
        long duration = Math.max(24L, Math.min(durationMs, 2000L));

        Path path = new Path();
        path.moveTo(sx, sy);
        path.lineTo(ex, ey);
        GestureDescription description = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration))
                .build();
        return dispatchSync(description, duration + 1800L);
    }

    private boolean dispatchSync(GestureDescription description, long waitMs) {
        try {
            ExecutorService executor = ensureExecutor();
            Future<Boolean> future = executor.submit(() -> {
                final CountDownLatch latch = new CountDownLatch(1);
                final boolean[] accepted = new boolean[]{false};
                final boolean[] completed = new boolean[]{false};
                // Accessibility APIs are safest when invoked on the main thread.
                boolean posted = mainHandler.post(() -> {
                    try {
                        GestureResultCallback callback = new GestureResultCallback() {
                            @Override
                            public void onCompleted(GestureDescription gestureDescription) {
                                completed[0] = true;
                                latch.countDown();
                            }

                            @Override
                            public void onCancelled(GestureDescription gestureDescription) {
                                completed[0] = false;
                                latch.countDown();
                            }
                        };
                        accepted[0] = dispatchGesture(description, callback, mainHandler);
                        if (!accepted[0]) latch.countDown();
                    } catch (Throwable t) {
                        accepted[0] = false;
                        latch.countDown();
                    }
                });
                if (!posted) return false;
                if (!latch.await(waitMs, TimeUnit.MILLISECONDS)) return false;
                return accepted[0] && completed[0];
            });
            // Extra headroom in case an earlier gesture is still queued.
            return future.get(waitMs + 4000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean globalAction(int action, int minApi) {
        if (Build.VERSION.SDK_INT < minApi) return false;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return performGlobalAction(action);
            } catch (Throwable t) {
                return false;
            }
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] result = new boolean[]{false};
        boolean posted = mainHandler.post(() -> {
            try {
                result[0] = performGlobalAction(action);
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        if (!posted) return false;
        try {
            if (latch.await(2500L, TimeUnit.MILLISECONDS)) return result[0];
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /**
     * Appends text to the currently focused editable field on the phone.
     *
     * @return 0 = success, 1 = no focused input field, 2 = failed
     */
    public int inputText(String text) {
        if (text == null || text.isEmpty()) return 2;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return inputTextInternal(text);
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final int[] result = new int[]{2};
        boolean posted = mainHandler.post(() -> {
            try {
                result[0] = inputTextInternal(text);
            } catch (Throwable t) {
                result[0] = 2;
            } finally {
                latch.countDown();
            }
        });
        if (!posted) return 2;
        try {
            if (latch.await(3000L, TimeUnit.MILLISECONDS)) return result[0];
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 2;
    }

    private int inputTextInternal(String text) {
        AccessibilityNodeInfo root;
        try {
            root = getRootInActiveWindow();
        } catch (Throwable t) {
            root = null;
        }
        AccessibilityNodeInfo target = null;
        if (root != null) {
            try {
                target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            } catch (Throwable ignored) {
            }
            if (target == null || !target.isEditable()) {
                target = findEditable(root, 14, 400);
            }
        }
        if (target == null || !target.isEditable()) return 1;

        CharSequence existing;
        try {
            existing = target.getText();
        } catch (Throwable t) {
            existing = null;
        }
        String combined = (existing == null ? "" : existing.toString()) + text;
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined);
        try {
            boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            if (!ok) {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            }
            return ok ? 0 : 2;
        } catch (Throwable t) {
            return 2;
        }
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo root, int maxDepth, int maxNodes) {
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        ArrayDeque<Integer> depths = new ArrayDeque<>();
        queue.add(root);
        depths.add(0);
        int visited = 0;
        while (!queue.isEmpty() && visited < maxNodes) {
            AccessibilityNodeInfo node = queue.poll();
            Integer depthObj = depths.poll();
            int depth = depthObj == null ? 0 : depthObj;
            visited++;
            if (node == null) continue;
            if (node.isEditable()) return node;
            if (depth >= maxDepth) continue;
            int childCount = 0;
            try {
                childCount = node.getChildCount();
            } catch (Throwable ignored) {
            }
            for (int i = 0; i < childCount; i++) {
                AccessibilityNodeInfo child = null;
                try {
                    child = node.getChild(i);
                } catch (Throwable ignored) {
                }
                if (child != null) {
                    queue.add(child);
                    depths.add(depth + 1);
                }
            }
        }
        return null;
    }
}