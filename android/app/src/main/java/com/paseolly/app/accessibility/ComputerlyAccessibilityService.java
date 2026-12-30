package com.paseolly.app.accessibility;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.net.Uri;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Embedded Computerly Android AccessibilityService inside Paseolly.
 *
 * Exposes a strictly loopback-only JSONL bridge on 127.0.0.1:17421 so Paseolly's
 * local Paseo daemon and all 6 AI providers can observe and act on any app via
 * TalkBack's native AccessibilityService API (with API 33+ prefetch batching) —
 * zero extra APK, zero root, zero Shizuku, zero USB.
 */
public final class ComputerlyAccessibilityService extends AccessibilityService {
    public static final int DEFAULT_PORT = 17421;
    private static volatile boolean running = false;

    private AccessibilityEngine engine;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService workerPool;

    public static boolean isRunning() {
        return running;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        engine = new AccessibilityEngine(new ServiceProvider());
        workerPool = Executors.newCachedThreadPool();
        startLoopbackServer();
        running = true;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (engine != null) {
            engine.onAccessibilityEvent(event);
        }
    }

    @Override
    public void onInterrupt() {
        // Stateless per-request JSONL handling; nothing to interrupt.
    }

    @Override
    public void onDestroy() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (Throwable ignored) {
            }
            serverSocket = null;
        }
        if (workerPool != null) {
            workerPool.shutdownNow();
            workerPool = null;
        }
        super.onDestroy();
    }

    private void startLoopbackServer() {
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ServerSocket server = new ServerSocket(DEFAULT_PORT, 16, InetAddress.getByName("127.0.0.1"));
                    server.setReuseAddress(true);
                    serverSocket = server;
                    while (!server.isClosed()) {
                        final Socket client = server.accept();
                        ExecutorService pool = workerPool;
                        if (pool == null || pool.isShutdown()) {
                            client.close();
                            break;
                        }
                        pool.execute(new Runnable() {
                            @Override
                            public void run() {
                                handleClient(client);
                            }
                        });
                    }
                } catch (Throwable ignored) {
                }
            }
        }, "paseolly-computerly-server");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void handleClient(Socket client) {
        try (Socket s = client;
             BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                JSONObject response = engine.handleRequestLine(trimmed);
                writer.write(response.toString());
                writer.newLine();
                writer.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    private final class ServiceProvider implements AccessibilityEngine.PlatformProvider {
        @Override
        public String backendName() {
            return "paseolly-accessibility-service";
        }

        @Override
        public List<AccessibilityWindowInfo> getWindows() {
            return ComputerlyAccessibilityService.this.getWindows();
        }

        @Override
        public AccessibilityNodeInfo getRootInActiveWindow(int prefetchFlags) {
            if (Build.VERSION.SDK_INT >= 33 && prefetchFlags != 0) {
                return ComputerlyAccessibilityService.this.getRootInActiveWindow(prefetchFlags);
            }
            return ComputerlyAccessibilityService.this.getRootInActiveWindow();
        }

        @Override
        public Bitmap takeScreenshot() {
            if (Build.VERSION.SDK_INT < 30) return null;
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<Bitmap> captured = new AtomicReference<>();
            try {
                ComputerlyAccessibilityService.this.takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        workerPool != null ? workerPool : Executors.newSingleThreadExecutor(),
                        new TakeScreenshotCallback() {
                            @Override
                            public void onSuccess(ScreenshotResult screenshot) {
                                HardwareBuffer buffer = screenshot.getHardwareBuffer();
                                try {
                                    Bitmap hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.getColorSpace());
                                    if (hw != null) {
                                        captured.set(hw.copy(Bitmap.Config.ARGB_8888, false));
                                        hw.recycle();
                                    }
                                } finally {
                                    buffer.close();
                                    latch.countDown();
                                }
                            }

                            @Override
                            public void onFailure(int errorCode) {
                                latch.countDown();
                            }
                        });
                latch.await(3, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
            return captured.get();
        }

        @Override
        public boolean performGlobalAction(int globalAction) {
            return ComputerlyAccessibilityService.this.performGlobalAction(globalAction);
        }

        @Override
        public boolean tap(float x, float y, int clickCount, boolean longPress) {
            for (int i = 0; i < Math.max(1, clickCount); i++) {
                Path path = new Path();
                path.moveTo(x, y);
                GestureDescription gesture = new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(path, 0L, longPress ? 600L : 40L))
                        .build();
                if (!runGesture(gesture)) return false;
            }
            return true;
        }

        @Override
        public boolean swipe(float x1, float y1, float x2, float y2, long durationMs) {
            Path path = new Path();
            path.moveTo(x1, y1);
            path.lineTo(x2, y2);
            GestureDescription gesture = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0L, Math.max(50L, durationMs)))
                    .build();
            return runGesture(gesture);
        }

        @Override
        public boolean dragPath(List<float[]> points, long durationMs) {
            if (points.size() < 2) return false;
            Path path = new Path();
            path.moveTo(points.get(0)[0], points.get(0)[1]);
            for (int i = 1; i < points.size(); i++) {
                path.lineTo(points.get(i)[0], points.get(i)[1]);
            }
            GestureDescription gesture = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0L, Math.max(80L, durationMs)))
                    .build();
            return runGesture(gesture);
        }

        private boolean runGesture(GestureDescription gesture) {
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicBoolean ok = new AtomicBoolean(false);
            boolean dispatched = ComputerlyAccessibilityService.this.dispatchGesture(gesture, new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription gestureDescription) {
                    ok.set(true);
                    latch.countDown();
                }

                @Override
                public void onCancelled(GestureDescription gestureDescription) {
                    latch.countDown();
                }
            }, null);
            if (!dispatched) return false;
            try {
                latch.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            return ok.get();
        }

        @Override
        public boolean sendKey(String keyName) {
            return false;
        }

        @Override
        public boolean openUrl(String url) {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ComputerlyAccessibilityService.this.startActivity(intent);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        @Override
        public String resolveAppLabel(String packageName) {
            if (packageName == null || packageName.isEmpty()) return "";
            try {
                PackageManager pm = ComputerlyAccessibilityService.this.getPackageManager();
                ApplicationInfo info = pm.getApplicationInfo(packageName, 0);
                CharSequence label = pm.getApplicationLabel(info);
                return label != null ? label.toString() : packageName;
            } catch (Throwable ignored) {
                int dot = packageName.lastIndexOf('.');
                return dot >= 0 && dot + 1 < packageName.length() ? packageName.substring(dot + 1) : packageName;
            }
        }

        @Override
        public Rect displayBounds() {
            DisplayMetrics dm = ComputerlyAccessibilityService.this.getResources().getDisplayMetrics();
            return new Rect(0, 0, Math.max(1, dm.widthPixels), Math.max(1, dm.heightPixels));
        }

        @Override
        public float displayDensity() {
            DisplayMetrics dm = ComputerlyAccessibilityService.this.getResources().getDisplayMetrics();
            return Math.max(1.0f, dm.density);
        }
    }
}
