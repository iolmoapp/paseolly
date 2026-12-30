package com.paseolly.app.accessibility;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Base64;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared Android accessibility engine backing both:
 *  - ComputerlyAccessibilityService (on-device APK for Paseolly, zero ADB/Shizuku)
 *  - UiAutomationMain (persistent app_process DEX over ADB or Shizuku rish)
 *
 * Uses Android's TalkBack prefetch batching API (API 33+ FLAG_PREFETCH_DESCENDANTS_BREADTH_FIRST
 * | FLAG_PREFETCH_SIBLINGS) and in-process findAccessibilityNodeInfosByText for low-latency
 * semantic observation and event-driven waitFor.
 */
public final class AccessibilityEngine {
    public static final int PROTOCOL_VERSION = 1;
    public static final int ARCHITECTURE_VERSION = 1;
    private static final int MAX_LOOKS = 8;
    private static final int DEFAULT_MAX_NODES = 1200;
    private static final int DEFAULT_MAX_DEPTH = 32;
    private static final long DESCRIBE_DEADLINE_MS = 10_000L;

    public interface PlatformProvider {
        String backendName();
        List<AccessibilityWindowInfo> getWindows();
        AccessibilityNodeInfo getRootInActiveWindow(int prefetchFlags);
        Bitmap takeScreenshot();
        boolean performGlobalAction(int globalAction);
        boolean tap(float x, float y, int clickCount, boolean longPress);
        boolean swipe(float x1, float y1, float x2, float y2, long durationMs);
        boolean dragPath(List<float[]> points, long durationMs);
        boolean sendKey(String keyName);
        boolean openUrl(String url);
        String resolveAppLabel(String packageName);
        Rect displayBounds();
        float displayDensity();
    }

    private static final class StoredNode {
        final String ref;
        final AccessibilityNodeInfo node;
        final Rect screenBounds;
        final String role;
        final String title;
        final String description;
        final String value;
        final String identifier;
        final boolean isPassword;
        final boolean canPress;
        final boolean canFocus;
        final boolean canSetValue;
        final boolean canScroll;
        final boolean isTextInput;
        final boolean focused;
        final boolean offscreen;

        StoredNode(
                String ref,
                AccessibilityNodeInfo node,
                Rect screenBounds,
                String role,
                String title,
                String description,
                String value,
                String identifier,
                boolean isPassword,
                boolean canPress,
                boolean canFocus,
                boolean canSetValue,
                boolean canScroll,
                boolean isTextInput,
                boolean focused,
                boolean offscreen) {
            this.ref = ref;
            this.node = node;
            this.screenBounds = screenBounds;
            this.role = role;
            this.title = title;
            this.description = description;
            this.value = value;
            this.identifier = identifier;
            this.isPassword = isPassword;
            this.canPress = canPress;
            this.canFocus = canFocus;
            this.canSetValue = canSetValue;
            this.canScroll = canScroll;
            this.isTextInput = isTextInput;
            this.focused = focused;
            this.offscreen = offscreen;
        }
    }

    private static final class LookRecord {
        final String lookId;
        final int windowId;
        final Rect windowFrame;
        final int imageWidth;
        final int imageHeight;
        final boolean hasImage;
        final Map<String, StoredNode> nodes;

        LookRecord(
                String lookId,
                int windowId,
                Rect windowFrame,
                int imageWidth,
                int imageHeight,
                boolean hasImage,
                Map<String, StoredNode> nodes) {
            this.lookId = lookId;
            this.windowId = windowId;
            this.windowFrame = windowFrame;
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
            this.hasImage = hasImage;
            this.nodes = nodes;
        }
    }

    private final PlatformProvider provider;
    private final Object stateLock = new Object();
    private final Object actionLock = new Object();
    private final Object eventLock = new Object();
    private long eventGeneration = 0L;
    private long nextLookId = 0L;
    private long nextNodeId = 0L;
    private final LinkedHashMap<String, LookRecord> looks = new LinkedHashMap<>();

    public AccessibilityEngine(PlatformProvider provider) {
        this.provider = provider;
    }

    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        synchronized (eventLock) {
            eventGeneration++;
            eventLock.notifyAll();
        }
    }

    private int prefetchFlags() {
        if (Build.VERSION.SDK_INT >= 33) {
            return AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_BREADTH_FIRST
                    | AccessibilityNodeInfo.FLAG_PREFETCH_SIBLINGS;
        }
        return 0;
    }

    public JSONObject handleRequestLine(String line) {
        String id = "unknown";
        try {
            JSONObject req = new JSONObject(line);
            id = req.optString("id", "unknown");
            int proto = req.optInt("protocolVersion", PROTOCOL_VERSION);
            if (proto != PROTOCOL_VERSION) {
                return errorResponse(id, "protocol_mismatch",
                        "Unsupported Android helper protocol " + proto + "; expected " + PROTOCOL_VERSION);
            }
            String cmd = req.optString("cmd", "");
            JSONObject args = req.optJSONObject("args");
            if (args == null) args = req;
            Object result = dispatch(cmd, args);
            JSONObject resp = new JSONObject();
            resp.put("protocolVersion", PROTOCOL_VERSION);
            resp.put("id", id);
            resp.put("ok", true);
            resp.put("result", result);
            return resp;
        } catch (BridgeException e) {
            return errorResponse(id, e.code, e.getMessage());
        } catch (Throwable t) {
            return errorResponse(id, "internal_error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private JSONObject errorResponse(String id, String code, String message) {
        JSONObject resp = new JSONObject();
        try {
            resp.put("protocolVersion", PROTOCOL_VERSION);
            resp.put("id", id);
            resp.put("ok", false);
            JSONObject err = new JSONObject();
            err.put("code", code);
            err.put("message", message != null ? message : "Android helper command failed");
            resp.put("error", err);
        } catch (JSONException ignored) {
        }
        return resp;
    }

    private Object dispatch(String cmd, JSONObject args) throws Exception {
        switch (cmd) {
            case "diagnostics":
                return diagnostics();
            case "listApps":
                return listApps();
            case "listRoots":
            case "listWindows":
                return listRoots(args);
            case "getFrontmost":
                return getFrontmost();
            case "focusWindow":
                return focusWindow(args);
            case "look":
            case "screenshot":
                return look(args);
            case "act":
                synchronized (actionLock) {
                    return act(args);
                }
            case "actBatch":
                synchronized (actionLock) {
                    return actBatch(args);
                }
            case "axReadText":
            case "androidReadText":
                return readText(args);
            case "axWaitFor":
            case "androidWaitFor":
                return waitFor(args);
            case "openBrowserLocation":
                return openBrowserLocation(args);
            case "shutdown":
                JSONObject out = new JSONObject();
                out.put("shutdown", true);
                return out;
            default:
                throw new BridgeException("unsupported_command", "Unknown Android helper command: " + cmd);
        }
    }

    private JSONObject diagnostics() throws JSONException {
        JSONObject diag = new JSONObject();
        diag.put("protocolVersion", PROTOCOL_VERSION);
        diag.put("architectureVersion", ARCHITECTURE_VERSION);
        JSONArray invariants = new JSONArray();
        invariants.put("state-scoped-observations");
        invariants.put("bounded-observation-history");
        invariants.put("multi-root-forest");
        invariants.put("progressive-disclosure");
        invariants.put("atomic-physical-input");
        invariants.put("concurrent-requests");
        invariants.put("transactional-batching");
        diag.put("invariants", invariants);
        diag.put("pid", android.os.Process.myPid());
        diag.put("os", "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        diag.put("arch", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "arm64-v8a");
        diag.put("backend", provider.backendName());
        diag.put("prefetchBatching", Build.VERSION.SDK_INT >= 33);
        diag.put("accessibility", true);
        diag.put("screenRecording", true);
        return diag;
    }

    private static int syntheticPid(String packageName) {
        if (packageName == null || packageName.isEmpty()) return 1000;
        int hash = packageName.hashCode() & 0x3fffffff;
        return 1000 + (hash % 900_000);
    }

    private List<JSONObject> collectRootObjects(Integer filterPid, String filterTitle) throws JSONException {
        List<AccessibilityWindowInfo> windows = provider.getWindows();
        List<JSONObject> results = new ArrayList<>();
        Rect display = provider.displayBounds();
        float density = Math.max(1.0f, provider.displayDensity());

        if (windows != null && !windows.isEmpty()) {
            List<AccessibilityWindowInfo> sorted = new ArrayList<>(windows);
            Collections.sort(sorted, new Comparator<AccessibilityWindowInfo>() {
                @Override
                public int compare(AccessibilityWindowInfo a, AccessibilityWindowInfo b) {
                    return Integer.compare(b.getLayer(), a.getLayer());
                }
            });
            int zOrder = 0;
            for (AccessibilityWindowInfo win : sorted) {
                Rect bounds = new Rect();
                win.getBoundsInScreen(bounds);
                if (bounds.width() <= 0 || bounds.height() <= 0) continue;

                AccessibilityNodeInfo root = getWindowRoot(win, 0);
                String pkg = root != null && root.getPackageName() != null
                        ? root.getPackageName().toString()
                        : "";
                int pid = syntheticPid(pkg);
                if (filterPid != null && filterPid.intValue() != pid) continue;

                CharSequence rawTitle = win.getTitle();
                String title = rawTitle != null ? rawTitle.toString().trim() : "";
                String appLabel = provider.resolveAppLabel(pkg);
                if (title.isEmpty()) title = !appLabel.isEmpty() ? appLabel : pkg;
                if (filterTitle != null && !filterTitle.isEmpty()
                        && !title.toLowerCase(Locale.US).contains(filterTitle.toLowerCase(Locale.US))) {
                    continue;
                }

                String kind = windowKind(win, bounds, display);
                JSONObject obj = new JSONObject();
                obj.put("kind", kind);
                obj.put("rootRef", "w" + win.getId());
                obj.put("windowRef", "w" + win.getId());
                obj.put("windowId", win.getId());
                obj.put("pid", pid);
                obj.put("appName", !appLabel.isEmpty() ? appLabel : (pkg.isEmpty() ? "Android" : pkg));
                obj.put("bundleId", pkg);
                obj.put("title", title);
                obj.put("role", windowRole(win));
                obj.put("subrole", "");
                obj.put("zOrder", zOrder++);
                obj.put("framePoints", rectJson(bounds));
                obj.put("scaleFactor", density);
                obj.put("isOnscreen", true);
                obj.put("isFocused", win.isFocused() || win.isActive());
                obj.put("isMinimized", false);
                obj.put("isMain", win.isActive());
                obj.put("isModal", "dialog".equals(kind));
                JSONObject meta = new JSONObject();
                meta.put("backend", provider.backendName());
                meta.put("windowType", win.getType());
                meta.put("layer", win.getLayer());
                meta.put("packageName", pkg);
                obj.put("metadata", meta);
                results.add(obj);
            }
        }

        if (results.isEmpty()) {
            AccessibilityNodeInfo root = provider.getRootInActiveWindow(0);
            if (root != null) {
                Rect bounds = new Rect();
                root.getBoundsInScreen(bounds);
                if (bounds.width() <= 0 || bounds.height() <= 0) bounds = display;
                String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "";
                String appLabel = provider.resolveAppLabel(pkg);
                int pid = syntheticPid(pkg);
                int winId = root.getWindowId();
                JSONObject obj = new JSONObject();
                obj.put("kind", "window");
                obj.put("rootRef", "w" + winId);
                obj.put("windowRef", "w" + winId);
                obj.put("windowId", winId);
                obj.put("pid", pid);
                obj.put("appName", !appLabel.isEmpty() ? appLabel : (pkg.isEmpty() ? "Android" : pkg));
                obj.put("bundleId", pkg);
                obj.put("title", !appLabel.isEmpty() ? appLabel : pkg);
                obj.put("role", "window");
                obj.put("subrole", "");
                obj.put("zOrder", 0);
                obj.put("framePoints", rectJson(bounds));
                obj.put("scaleFactor", density);
                obj.put("isOnscreen", true);
                obj.put("isFocused", true);
                obj.put("isMinimized", false);
                obj.put("isMain", true);
                obj.put("isModal", false);
                JSONObject meta = new JSONObject();
                meta.put("backend", provider.backendName());
                meta.put("packageName", pkg);
                obj.put("metadata", meta);
                results.add(obj);
            }
        }
        return results;
    }

    private JSONObject listRoots(JSONObject args) throws JSONException {
        Integer filterPid = args.has("pid") && !args.isNull("pid") ? args.optInt("pid") : null;
        String filterTitle = args.optString("title", "").trim();
        List<JSONObject> roots = collectRootObjects(filterPid, filterTitle);
        JSONArray arr = new JSONArray();
        for (JSONObject r : roots) arr.put(r);
        JSONObject resp = new JSONObject();
        resp.put("roots", arr);
        resp.put("windows", arr);
        return resp;
    }

    private JSONObject listApps() throws JSONException {
        List<JSONObject> roots = collectRootObjects(null, "");
        Set<Integer> seen = new HashSet<>();
        JSONArray apps = new JSONArray();
        for (JSONObject r : roots) {
            int pid = r.optInt("pid", 0);
            if (pid <= 0 || !seen.add(pid)) continue;
            JSONObject app = new JSONObject();
            app.put("appName", r.optString("appName", "Android"));
            app.put("bundleId", r.optString("bundleId", ""));
            app.put("pid", pid);
            app.put("isFrontmost", r.optBoolean("isFocused", false));
            apps.put(app);
        }
        JSONObject resp = new JSONObject();
        resp.put("apps", apps);
        return resp;
    }

    private JSONObject getFrontmost() throws Exception {
        List<JSONObject> roots = collectRootObjects(null, "");
        if (roots.isEmpty()) {
            throw new BridgeException("root_not_found", "No active Android window is available");
        }
        JSONObject chosen = null;
        for (JSONObject r : roots) {
            if ("window".equals(r.optString("kind")) && r.optBoolean("isFocused", false)) {
                chosen = r;
                break;
            }
        }
        if (chosen == null) {
            for (JSONObject r : roots) {
                if ("window".equals(r.optString("kind"))) {
                    chosen = r;
                    break;
                }
            }
        }
        if (chosen == null) chosen = roots.get(0);
        JSONObject out = new JSONObject();
        out.put("appName", chosen.optString("appName", "Android"));
        out.put("bundleId", chosen.optString("bundleId", ""));
        out.put("pid", chosen.optInt("pid", 1000));
        out.put("windowTitle", chosen.optString("title", ""));
        out.put("windowId", chosen.optInt("windowId", 0));
        out.put("rootRef", chosen.optString("rootRef", ""));
        return out;
    }

    private JSONObject focusWindow(JSONObject args) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("focused", true);
        out.put("alreadyFocused", true);
        return out;
    }

    private AccessibilityNodeInfo getWindowRoot(AccessibilityWindowInfo win, int flags) {
        if (win == null) return null;
        if (Build.VERSION.SDK_INT >= 33 && flags != 0) {
            try {
                AccessibilityNodeInfo node = win.getRoot(flags);
                if (node != null) return node;
            } catch (Throwable ignored) {
            }
        }
        return win.getRoot();
    }

    private AccessibilityNodeInfo getChildBatched(AccessibilityNodeInfo parent, int index, int flags) {
        if (Build.VERSION.SDK_INT >= 33 && flags != 0) {
            try {
                return parent.getChild(index, flags);
            } catch (Throwable ignored) {
            }
        }
        return parent.getChild(index);
    }

    private static final class ResolvedRoot {
        final AccessibilityNodeInfo node;
        final int windowId;
        final Rect frame;
        final String kind;
        final String role;
        final String packageName;
        final boolean isModal;

        ResolvedRoot(AccessibilityNodeInfo node, int windowId, Rect frame, String kind, String role, String packageName, boolean isModal) {
            this.node = node;
            this.windowId = windowId;
            this.frame = frame;
            this.kind = kind;
            this.role = role;
            this.packageName = packageName;
            this.isModal = isModal;
        }
    }

    private ResolvedRoot resolveWindowRoot(JSONObject args, int flags) throws BridgeException {
        Integer requestedWinId = null;
        if (args.has("windowId") && !args.isNull("windowId")) {
            requestedWinId = args.optInt("windowId");
        } else {
            String ref = args.optString("rootRef", args.optString("windowRef", "")).trim();
            if (ref.startsWith("w") && ref.length() > 1) {
                try {
                    requestedWinId = Integer.parseInt(ref.substring(1));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        Integer requestedPid = args.has("pid") && !args.isNull("pid") ? args.optInt("pid") : null;
        Rect display = provider.displayBounds();

        List<AccessibilityWindowInfo> windows = provider.getWindows();
        if (windows != null && !windows.isEmpty()) {
            AccessibilityWindowInfo fallbackApp = null;
            for (AccessibilityWindowInfo win : windows) {
                if (requestedWinId != null && win.getId() == requestedWinId.intValue()) {
                    AccessibilityNodeInfo root = getWindowRoot(win, flags);
                    if (root != null) {
                        Rect frame = new Rect();
                        win.getBoundsInScreen(frame);
                        if (frame.width() <= 0 || frame.height() <= 0) frame = display;
                        String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "";
                        String kind = windowKind(win, frame, display);
                        return new ResolvedRoot(root, win.getId(), frame, kind, windowRole(win), pkg, "dialog".equals(kind));
                    }
                }
                if (requestedWinId == null && requestedPid != null) {
                    AccessibilityNodeInfo root = getWindowRoot(win, flags);
                    if (root != null) {
                        String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "";
                        if (syntheticPid(pkg) == requestedPid.intValue()) {
                            Rect frame = new Rect();
                            win.getBoundsInScreen(frame);
                            if (frame.width() <= 0 || frame.height() <= 0) frame = display;
                            String kind = windowKind(win, frame, display);
                            return new ResolvedRoot(root, win.getId(), frame, kind, windowRole(win), pkg, "dialog".equals(kind));
                        }
                    }
                }
                if (win.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && (win.isActive() || win.isFocused())) {
                    fallbackApp = win;
                } else if (fallbackApp == null && win.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    fallbackApp = win;
                }
            }
            if (requestedWinId == null && fallbackApp != null) {
                AccessibilityNodeInfo root = getWindowRoot(fallbackApp, flags);
                if (root != null) {
                    Rect frame = new Rect();
                    fallbackApp.getBoundsInScreen(frame);
                    if (frame.width() <= 0 || frame.height() <= 0) frame = display;
                    String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "";
                    String kind = windowKind(fallbackApp, frame, display);
                    return new ResolvedRoot(root, fallbackApp.getId(), frame, kind, windowRole(fallbackApp), pkg, "dialog".equals(kind));
                }
            }
        }

        AccessibilityNodeInfo active = provider.getRootInActiveWindow(flags);
        if (active == null) {
            throw new BridgeException("root_not_found", "Root is not available through Android Accessibility");
        }
        Rect frame = new Rect();
        active.getBoundsInScreen(frame);
        if (frame.width() <= 0 || frame.height() <= 0) frame = display;
        String pkg = active.getPackageName() != null ? active.getPackageName().toString() : "";
        return new ResolvedRoot(active, active.getWindowId(), frame, "window", "window", pkg, false);
    }

    private JSONObject look(JSONObject args) throws Exception {
        long totalStart = SystemClock.elapsedRealtime();
        int flags = prefetchFlags();
        String baseLookId = args.optString("baseLookId", "").trim();
        String scopeRef = args.optString("scopeRef", "").trim();
        boolean includeImage = !args.has("includeImage") || args.optBoolean("includeImage", true);
        int maxDimension = Math.max(256, Math.min(4096, args.optInt("maxDimension", 1280)));
        int maxNodes = Math.max(1, Math.min(4096, args.optInt("maxNodes", DEFAULT_MAX_NODES)));
        int maxDepth = Math.max(1, Math.min(64, args.optInt("maxDepth", DEFAULT_MAX_DEPTH)));
        String readTextMode = args.optString("readText", "auto");

        ResolvedRoot resolved = resolveWindowRoot(args, flags);
        AccessibilityNodeInfo rootNode = resolved.node;
        LookRecord baseRecord = null;
        if (!baseLookId.isEmpty()) {
            synchronized (stateLock) {
                baseRecord = looks.get(baseLookId);
            }
        }
        if (!scopeRef.isEmpty()) {
            StoredNode scoped = findStoredNode(scopeRef, baseLookId);
            if (scoped == null || scoped.node == null) {
                throw new BridgeException("element_ref_invalid", "Scope ref is stale or unavailable: " + scopeRef);
            }
            scoped.node.refresh();
            rootNode = scoped.node;
        }

        long captureStart = SystemClock.elapsedRealtime();
        JSONObject imagePayload = null;
        int imageWidth = Math.max(1, resolved.frame.width());
        int imageHeight = Math.max(1, resolved.frame.height());
        if (includeImage) {
            Bitmap full = provider.takeScreenshot();
            if (full != null) {
                Bitmap cropped = cropToFrame(full, resolved.frame);
                Bitmap scaled = downscaleBitmap(cropped, maxDimension);
                imageWidth = scaled.getWidth();
                imageHeight = scaled.getHeight();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, baos);
                imagePayload = new JSONObject();
                imagePayload.put("jpegBase64", Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP));
                imagePayload.put("mimeType", "image/jpeg");
                imagePayload.put("width", imageWidth);
                imagePayload.put("height", imageHeight);
                if (scaled != cropped) scaled.recycle();
                if (cropped != full) cropped.recycle();
                full.recycle();
            }
        } else if (baseRecord != null) {
            imageWidth = baseRecord.imageWidth;
            imageHeight = baseRecord.imageHeight;
        }
        long captureMs = SystemClock.elapsedRealtime() - captureStart;

        long describeStart = SystemClock.elapsedRealtime();
        Map<String, StoredNode> storedNodes = new HashMap<>();
        double sx = resolved.frame.width() > 0 ? (double) imageWidth / resolved.frame.width() : 1.0;
        double sy = resolved.frame.height() > 0 ? (double) imageHeight / resolved.frame.height() : 1.0;
        JSONObject outline = buildOutline(rootNode, resolved.frame, sx, sy, flags, maxNodes, maxDepth, storedNodes);
        long describeMs = SystemClock.elapsedRealtime() - describeStart;

        String lookId;
        synchronized (stateLock) {
            lookId = "look_" + (++nextLookId);
            if (baseRecord != null) {
                for (Map.Entry<String, StoredNode> entry : baseRecord.nodes.entrySet()) {
                    if (!storedNodes.containsKey(entry.getKey())) {
                        storedNodes.put(entry.getKey(), entry.getValue());
                    }
                }
            }
            looks.put(lookId, new LookRecord(
                    lookId,
                    resolved.windowId,
                    new Rect(resolved.frame),
                    imageWidth,
                    imageHeight,
                    imagePayload != null || (baseRecord != null && baseRecord.hasImage),
                    storedNodes));
            while (looks.size() > MAX_LOOKS) {
                Iterator<String> it = looks.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                } else {
                    break;
                }
            }
        }

        JSONObject windowJson = new JSONObject();
        windowJson.put("windowId", resolved.windowId);
        windowJson.put("rootRef", "w" + resolved.windowId);
        windowJson.put("kind", resolved.kind);
        windowJson.put("framePoints", rectJson(resolved.frame));
        windowJson.put("scaleFactor", sx);
        windowJson.put("isModal", resolved.isModal);
        windowJson.put("role", resolved.role);
        windowJson.put("subrole", "");
        JSONObject winMeta = new JSONObject();
        winMeta.put("backend", provider.backendName());
        winMeta.put("packageName", resolved.packageName);
        winMeta.put("prefetchBatching", flags != 0);
        windowJson.put("metadata", winMeta);

        JSONObject timings = new JSONObject();
        timings.put("captureMs", captureMs);
        timings.put("describeMs", describeMs);
        timings.put("readTextMs", 0);
        timings.put("totalMs", SystemClock.elapsedRealtime() - totalStart);

        JSONObject readTextObj = new JSONObject();
        readTextObj.put("requested", readTextMode);
        readTextObj.put("executed", false);

        JSONObject response = new JSONObject();
        response.put("lookId", lookId);
        response.put("capturedAt", System.currentTimeMillis() / 1000.0);
        response.put("window", windowJson);
        response.put("outline", outline);
        response.put("timings", timings);
        response.put("readText", readTextObj);
        if (imagePayload != null) {
            response.put("image", imagePayload);
        }
        return response;
    }

    private static final class QueueItem {
        final AccessibilityNodeInfo node;
        final JSONObject payload;
        final int depth;

        QueueItem(AccessibilityNodeInfo node, JSONObject payload, int depth) {
            this.node = node;
            this.payload = payload;
            this.depth = depth;
        }
    }

    private JSONObject buildOutline(
            AccessibilityNodeInfo root,
            Rect windowFrame,
            double sx,
            double sy,
            int prefetchFlags,
            int maxNodes,
            int maxDepth,
            Map<String, StoredNode> storedNodes) throws JSONException {
        long deadline = SystemClock.elapsedRealtime() + DESCRIBE_DEADLINE_MS;
        JSONObject rootPayload = serializeNode(root, windowFrame, sx, sy, storedNodes);
        ArrayDeque<QueueItem> queue = new ArrayDeque<>();
        queue.add(new QueueItem(root, rootPayload, 0));
        int walked = 1;

        while (!queue.isEmpty()) {
            QueueItem current = queue.poll();
            int childCount = current.node.getChildCount();
            if (childCount <= 0) continue;
            if (current.depth >= maxDepth || walked >= maxNodes || SystemClock.elapsedRealtime() >= deadline) {
                current.payload.put("truncated", true);
                continue;
            }
            JSONArray childrenArr = current.payload.getJSONArray("children");
            for (int i = 0; i < childCount; i++) {
                if (walked >= maxNodes || SystemClock.elapsedRealtime() >= deadline) {
                    current.payload.put("truncated", true);
                    break;
                }
                AccessibilityNodeInfo child = getChildBatched(current.node, i, prefetchFlags);
                if (child == null) continue;
                JSONObject childPayload = serializeNode(child, windowFrame, sx, sy, storedNodes);
                childrenArr.put(childPayload);
                queue.add(new QueueItem(child, childPayload, current.depth + 1));
                walked++;
            }
        }
        return rootPayload;
    }

    private JSONObject serializeNode(
            AccessibilityNodeInfo node,
            Rect windowFrame,
            double sx,
            double sy,
            Map<String, StoredNode> storedNodes) throws JSONException {
        String ref;
        synchronized (stateLock) {
            ref = "e" + (++nextNodeId);
        }
        Rect screenRect = new Rect();
        node.getBoundsInScreen(screenRect);

        boolean isPassword = node.isPassword();
        String className = node.getClassName() != null ? node.getClassName().toString() : "";
        String role = roleForClassName(className, node);
        String identifier = node.getViewIdResourceName() != null ? node.getViewIdResourceName() : "";
        String rawText = isPassword ? "" : charSeqToString(node.getText());
        String contentDesc = charSeqToString(node.getContentDescription());
        String hintText = Build.VERSION.SDK_INT >= 26 ? charSeqToString(node.getHintText()) : "";
        String stateDesc = Build.VERSION.SDK_INT >= 30 ? charSeqToString(node.getStateDescription()) : "";

        String title = !contentDesc.isEmpty() ? contentDesc : (!rawText.isEmpty() ? rawText : hintText);
        String description = stateDesc;
        if (!contentDesc.isEmpty() && !rawText.isEmpty() && !contentDesc.equals(rawText)) {
            description = description.isEmpty() ? contentDesc : (contentDesc + " (" + description + ")");
        }
        String value = isPassword ? "" : rawText;
        if (value.isEmpty() && node.isCheckable()) {
            value = node.isChecked() ? "checked" : "unchecked";
        }

        Set<Integer> actionIds = new HashSet<>();
        List<AccessibilityNodeInfo.AccessibilityAction> actionList = node.getActionList();
        if (actionList != null) {
            for (AccessibilityNodeInfo.AccessibilityAction a : actionList) {
                actionIds.add(a.getId());
            }
        }

        boolean canPress = node.isClickable() || actionIds.contains(AccessibilityNodeInfo.ACTION_CLICK);
        boolean canLongPress = node.isLongClickable() || actionIds.contains(AccessibilityNodeInfo.ACTION_LONG_CLICK);
        boolean canFocus = node.isFocusable() || actionIds.contains(AccessibilityNodeInfo.ACTION_FOCUS);
        boolean canSetValue = node.isEditable() || actionIds.contains(AccessibilityNodeInfo.ACTION_SET_TEXT);
        boolean canScroll = node.isScrollable()
                || actionIds.contains(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                || actionIds.contains(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                || actionIds.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.getId())
                || actionIds.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.getId())
                || actionIds.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.getId())
                || actionIds.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.getId());
        boolean isTextInput = node.isEditable() || "textField".equals(role);
        boolean focused = node.isFocused();
        boolean offscreen = !node.isVisibleToUser() || screenRect.width() <= 0 || screenRect.height() <= 0;

        JSONArray actions = new JSONArray();
        if (canPress) actions.put("press");
        if (canLongPress) actions.put("longPress");
        if (canSetValue) actions.put("setValue");
        if (canScroll) actions.put("scroll");
        if (canFocus) actions.put("focus");

        double rx = Math.max(0.0, (screenRect.left - windowFrame.left) * sx);
        double ry = Math.max(0.0, (screenRect.top - windowFrame.top) * sy);
        double rw = Math.max(0.0, screenRect.width() * sx);
        double rh = Math.max(0.0, screenRect.height() * sy);

        JSONObject rectJson = new JSONObject();
        rectJson.put("x", rx);
        rectJson.put("y", ry);
        rectJson.put("w", rw);
        rectJson.put("h", rh);

        StoredNode stored = new StoredNode(
                ref, node, screenRect, role, title, description, value, identifier,
                isPassword, canPress, canFocus, canSetValue, canScroll, isTextInput, focused, offscreen);
        storedNodes.put(ref, stored);

        JSONObject payload = new JSONObject();
        payload.put("ref", ref);
        payload.put("role", role);
        payload.put("subrole", simpleClassName(className));
        payload.put("identifier", identifier);
        payload.put("title", title);
        payload.put("description", description);
        payload.put("value", value);
        payload.put("actions", actions);
        payload.put("canPress", canPress);
        payload.put("canFocus", canFocus);
        payload.put("canSetValue", canSetValue);
        payload.put("canScroll", canScroll);
        payload.put("canIncrement", false);
        payload.put("canDecrement", false);
        payload.put("isTextInput", isTextInput);
        payload.put("rect", rectJson);
        if (focused) payload.put("focused", true);
        if (offscreen) payload.put("offscreen", true);
        payload.put("children", new JSONArray());
        return payload;
    }

    private JSONObject act(JSONObject args) throws Exception {
        String lookId = args.optString("lookId", "").trim();
        String action = args.optString("action", "").trim();
        JSONObject target = args.optJSONObject("target");
        JSONObject params = args.optJSONObject("params");
        if (params == null) params = new JSONObject();

        LookRecord record;
        synchronized (stateLock) {
            record = looks.get(lookId);
        }
        if (record == null) {
            throw new BridgeException("stale_look", "Owning look is no longer available: " + lookId);
        }

        if (target != null && target.has("ref") && !target.isNull("ref")) {
            String ref = target.optString("ref", "").trim();
            StoredNode stored = record.nodes.get(ref);
            if (stored == null) {
                throw new BridgeException("element_ref_invalid", "Element reference is stale: " + ref);
            }
            return actOnNode(record, stored, action, params);
        }

        if ("keypress".equals(action)) {
            return performKeypress(params);
        }

        if (target == null || !target.has("x") || !target.has("y")) {
            throw new BridgeException("invalid_args", "Action '" + action + "' requires ref or x/y target");
        }
        float[] pt = imageToScreen(record, target.optDouble("x"), target.optDouble("y"));
        return actOnPoint(record, pt[0], pt[1], action, params);
    }

    private JSONObject actOnNode(LookRecord record, StoredNode stored, String action, JSONObject params) throws Exception {
        AccessibilityNodeInfo node = stored.node;
        node.refresh();

        switch (action) {
            case "press":
            case "click": {
                int clickCount = Math.max(1, params.optInt("clickCount", 1));
                String button = params.optString("button", "left");
                boolean longPress = "right".equals(button);
                if (clickCount == 1) {
                    int axAction = longPress
                            ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                            : AccessibilityNodeInfo.ACTION_CLICK;
                    AccessibilityNodeInfo clickable = findActionableNode(node, axAction);
                    if (clickable != null && clickable.performAction(axAction)) {
                        return actOk("description", "ax", null);
                    }
                }
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                if (bounds.width() <= 0 || bounds.height() <= 0) bounds = stored.screenBounds;
                boolean tapped = provider.tap(bounds.exactCenterX(), bounds.exactCenterY(), clickCount, longPress);
                return actResult(tapped, "coordinates", "hid", null);
            }
            case "setText":
            case "typeText": {
                String text = params.optString("text", "");
                String finalText = text;
                if ("typeText".equals(action) && !stored.isPassword) {
                    String existing = charSeqToString(node.getText());
                    if (!existing.isEmpty()) finalText = existing + text;
                }
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                Bundle bundle = new Bundle();
                bundle.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
                if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) {
                    JSONObject ev = new JSONObject();
                    ev.put("value", stored.isPassword ? "" : finalText);
                    return actOk("description", "ax", ev);
                }
                // Fallback: tap to focus and try setText on focused editable child/ancestor.
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                if (bounds.width() > 0 && bounds.height() > 0) {
                    provider.tap(bounds.exactCenterX(), bounds.exactCenterY(), 1, false);
                    SystemClock.sleep(120);
                    node.refresh();
                    if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) {
                        JSONObject ev = new JSONObject();
                        ev.put("value", stored.isPassword ? "" : finalText);
                        return actOk("description", "ax", ev);
                    }
                }
                return actResult(false, "description", "ax", null);
            }
            case "scroll": {
                double dx = params.optDouble("scrollX", 0.0);
                double dy = params.optDouble("scrollY", 0.0);
                int scrollAction = resolveScrollAction(dx, dy);
                AccessibilityNodeInfo scrollable = findActionableNode(node, scrollAction);
                if (scrollable != null && scrollable.performAction(scrollAction)) {
                    return actOk("description", "ax", null);
                }
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                if (bounds.width() <= 0 || bounds.height() <= 0) bounds = record.windowFrame;
                return swipeScroll(bounds.exactCenterX(), bounds.exactCenterY(), bounds, dx, dy);
            }
            case "keypress": {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                return performKeypress(params);
            }
            default: {
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                if (bounds.width() <= 0 || bounds.height() <= 0) bounds = stored.screenBounds;
                return actOnPoint(record, bounds.exactCenterX(), bounds.exactCenterY(), action, params);
            }
        }
    }

    private JSONObject actOnPoint(LookRecord record, float x, float y, String action, JSONObject params) throws Exception {
        switch (action) {
            case "press":
            case "click": {
                int clickCount = Math.max(1, params.optInt("clickCount", 1));
                boolean longPress = "right".equals(params.optString("button", "left"));
                boolean ok = provider.tap(x, y, clickCount, longPress);
                return actResult(ok, "coordinates", "hid", null);
            }
            case "scroll": {
                double dx = params.optDouble("scrollX", 0.0);
                double dy = params.optDouble("scrollY", 0.0);
                return swipeScroll(x, y, record.windowFrame, dx, dy);
            }
            case "drag": {
                JSONArray rawPath = params.optJSONArray("path");
                if (rawPath == null || rawPath.length() < 2) {
                    throw new BridgeException("invalid_args", "drag requires path with at least 2 points");
                }
                List<float[]> pts = new ArrayList<>();
                for (int i = 0; i < rawPath.length(); i++) {
                    JSONObject p = rawPath.getJSONObject(i);
                    pts.add(imageToScreen(record, p.optDouble("x"), p.optDouble("y")));
                }
                boolean ok = provider.dragPath(pts, 350L);
                return actResult(ok, "coordinates", "hid", null);
            }
            case "moveMouse": {
                return actOk("coordinates", "hid", null);
            }
            case "typeText":
            case "setText": {
                AccessibilityNodeInfo root = provider.getRootInActiveWindow(0);
                AccessibilityNodeInfo focused = root != null ? root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) : null;
                if (focused != null) {
                    String text = params.optString("text", "");
                    String finalText = "typeText".equals(action) && !focused.isPassword()
                            ? charSeqToString(focused.getText()) + text
                            : text;
                    Bundle b = new Bundle();
                    b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
                    boolean ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
                    return actResult(ok, "description", "ax", null);
                }
                return actResult(false, "keyboard-events", "hid", null);
            }
            case "keypress":
                return performKeypress(params);
            default:
                throw new BridgeException("unsupported_action", "Unsupported action: " + action);
        }
    }

    private JSONObject swipeScroll(float cx, float cy, Rect bounds, double dx, double dy) throws JSONException {
        float distY = Math.max(120f, Math.min(bounds.height() * 0.5f, (float) Math.abs(dy) * 80f));
        float distX = Math.max(120f, Math.min(bounds.width() * 0.5f, (float) Math.abs(dx) * 80f));
        float x1 = cx;
        float y1 = cy;
        float x2 = cx + (dx > 0 ? -distX : (dx < 0 ? distX : 0f));
        float y2 = cy + (dy > 0 ? -distY : (dy < 0 ? distY : 0f));
        boolean ok = provider.swipe(x1, y1, x2, y2, 260L);
        return actResult(ok, "coordinates", "hid", null);
    }

    private JSONObject performKeypress(JSONObject params) throws JSONException {
        JSONArray keys = params.optJSONArray("keys");
        if (keys == null || keys.length() == 0) {
            return actResult(false, "keyboard-events", "ax", null);
        }
        boolean allOk = true;
        for (int i = 0; i < keys.length(); i++) {
            String key = keys.optString(i, "").trim().toLowerCase(Locale.US);
            if (key.isEmpty()) continue;
            boolean ok;
            switch (key) {
                case "back":
                case "escape":
                case "esc":
                    ok = provider.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
                    break;
                case "home":
                    ok = provider.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
                    break;
                case "recents":
                case "overview":
                case "app_switch":
                    ok = provider.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS);
                    break;
                case "notifications":
                    ok = provider.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS);
                    break;
                case "quicksettings":
                    ok = provider.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS);
                    break;
                case "enter":
                case "return": {
                    boolean imeSent = false;
                    if (Build.VERSION.SDK_INT >= 30) {
                        AccessibilityNodeInfo root = provider.getRootInActiveWindow(0);
                        AccessibilityNodeInfo focused = root != null ? root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) : null;
                        if (focused != null) {
                            imeSent = focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                        }
                    }
                    ok = imeSent || provider.sendKey(key);
                    break;
                }
                default:
                    ok = provider.sendKey(key);
                    break;
            }
            if (!ok) allOk = false;
        }
        return actResult(allOk, "keyboard-events", "ax", null);
    }

    private JSONObject actBatch(JSONObject args) throws Exception {
        JSONArray actions = args.optJSONArray("actions");
        if (actions == null || actions.length() == 0) {
            throw new BridgeException("invalid_args", "actBatch requires a non-empty actions array");
        }
        JSONArray steps = new JSONArray();
        String finalOutcome = "worked";
        int stoppedAt = -1;
        for (int i = 0; i < actions.length(); i++) {
            JSONObject stepRes = act(actions.getJSONObject(i));
            steps.put(stepRes);
            if (!"worked".equals(stepRes.optString("outcome"))) {
                finalOutcome = stepRes.optString("outcome", "didnt");
                stoppedAt = i;
                break;
            }
        }
        JSONObject performed = new JSONObject();
        performed.put("transaction", true);
        performed.put("actionCount", steps.length());
        performed.put("delivery", "ax");
        JSONObject out = new JSONObject();
        out.put("outcome", finalOutcome);
        out.put("performed", performed);
        out.put("steps", steps);
        if (stoppedAt >= 0) out.put("stoppedAt", stoppedAt);
        return out;
    }

    private JSONObject readText(JSONObject args) throws Exception {
        String lookId = args.optString("lookId", "").trim();
        String elementRef = args.optString("elementRef", "").trim();
        int offset = Math.max(0, args.optInt("offset", 0));
        int limit = Math.max(1, Math.min(100_000, args.optInt("limit", 4_000)));
        StoredNode stored = findStoredNode(elementRef, lookId);
        if (stored == null) {
            throw new BridgeException("element_ref_invalid", "Element reference is stale: " + elementRef);
        }
        if (stored.isPassword) {
            throw new BridgeException("secure_text_unreadable", "Refers to a password field; refusing to read value");
        }
        stored.node.refresh();
        String full = charSeqToString(stored.node.getText());
        if (full.isEmpty()) full = charSeqToString(stored.node.getContentDescription());
        if (full.isEmpty()) full = stored.value;
        int total = full.length();
        int start = Math.min(offset, total);
        int end = Math.min(total, start + limit);
        JSONObject out = new JSONObject();
        out.put("text", full.substring(start, end));
        out.put("offset", offset);
        out.put("limit", limit);
        out.put("totalChars", total);
        out.put("hasMore", end < total);
        return out;
    }

    private JSONObject waitFor(JSONObject args) throws Exception {
        String text = args.optString("text", "").trim().toLowerCase(Locale.US);
        String role = args.optString("role", "").trim().toLowerCase(Locale.US);
        String value = args.optString("value", "").trim().toLowerCase(Locale.US);
        boolean gone = args.optBoolean("gone", false);
        boolean scopeExact = args.optBoolean("scopeExact", false);
        long timeoutMs = Math.max(100L, Math.min(60_000L, args.optLong("timeoutMs", 10_000L)));
        if (text.isEmpty() && role.isEmpty() && value.isEmpty()) {
            throw new BridgeException("invalid_args", "waitFor requires text, role, or value");
        }
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        int lastCount = 0;

        while (true) {
            long gen;
            synchronized (eventLock) {
                gen = eventGeneration;
            }
            ResolvedRoot resolved = resolveWindowRoot(args, prefetchFlags());
            AccessibilityNodeInfo root = resolved.node;
            boolean matched = false;

            // Fast path: Android's native in-process findAccessibilityNodeInfosByText
            if (!text.isEmpty() && !scopeExact) {
                List<AccessibilityNodeInfo> fast = root.findAccessibilityNodeInfosByText(text);
                if (fast != null && !fast.isEmpty()) {
                    lastCount = fast.size();
                    for (AccessibilityNodeInfo candidate : fast) {
                        if (nodeMatches(candidate, text, role, value)) {
                            matched = true;
                            break;
                        }
                    }
                }
            }
            if (!matched) {
                int[] scanned = new int[] { 0 };
                matched = searchTree(root, text, role, value, scopeExact, prefetchFlags(), scanned);
                lastCount = scanned[0];
            }

            if (!gone && matched) {
                JSONObject out = new JSONObject();
                out.put("found", true);
                out.put("nodeCount", lastCount);
                return out;
            }
            if (gone && !matched) {
                JSONObject out = new JSONObject();
                out.put("found", true);
                out.put("gone", true);
                out.put("nodeCount", lastCount);
                return out;
            }
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) break;
            synchronized (eventLock) {
                if (eventGeneration == gen) {
                    eventLock.wait(Math.min(remaining, 250L));
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("found", false);
        out.put("timedOut", true);
        out.put("nodeCount", lastCount);
        return out;
    }

    private boolean searchTree(
            AccessibilityNodeInfo root,
            String text,
            String role,
            String value,
            boolean scopeExact,
            int prefetchFlags,
            int[] scanned) {
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty() && scanned[0] < DEFAULT_MAX_NODES) {
            AccessibilityNodeInfo node = queue.poll();
            scanned[0]++;
            if (nodeMatches(node, text, role, value)) return true;
            if (scopeExact) return false;
            int count = node.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo child = getChildBatched(node, i, prefetchFlags);
                if (child != null) queue.add(child);
            }
        }
        return false;
    }

    private boolean nodeMatches(AccessibilityNodeInfo node, String text, String role, String value) {
        if (node == null) return false;
        String className = node.getClassName() != null ? node.getClassName().toString() : "";
        String nodeRole = roleForClassName(className, node).toLowerCase(Locale.US);
        if (!role.isEmpty() && !nodeRole.equals(role) && !className.toLowerCase(Locale.US).contains(role)) {
            return false;
        }
        boolean secure = node.isPassword();
        String nodeText = secure ? "" : charSeqToString(node.getText());
        String desc = charSeqToString(node.getContentDescription());
        if (!text.isEmpty()) {
            String hay = (nodeText + "\n" + desc).toLowerCase(Locale.US);
            if (!hay.contains(text)) return false;
        }
        if (!value.isEmpty()) {
            if (!nodeText.trim().toLowerCase(Locale.US).equals(value)) return false;
        }
        return true;
    }

    private JSONObject openBrowserLocation(JSONObject args) throws Exception {
        String url = args.optString("url", "").trim();
        if (url.isEmpty()) throw new BridgeException("invalid_args", "openBrowserLocation requires url");
        boolean ok = provider.openUrl(url);
        JSONObject out = new JSONObject();
        out.put("opened", ok);
        out.put("delivery", "android-intent");
        return out;
    }

    private StoredNode findStoredNode(String ref, String lookId) {
        synchronized (stateLock) {
            if (!lookId.isEmpty()) {
                LookRecord rec = looks.get(lookId);
                return rec != null ? rec.nodes.get(ref) : null;
            }
            List<LookRecord> all = new ArrayList<>(looks.values());
            for (int i = all.size() - 1; i >= 0; i--) {
                StoredNode found = all.get(i).nodes.get(ref);
                if (found != null) return found;
            }
            return null;
        }
    }

    private AccessibilityNodeInfo findActionableNode(AccessibilityNodeInfo start, int actionId) {
        AccessibilityNodeInfo cur = start;
        for (int depth = 0; depth < 8 && cur != null; depth++) {
            List<AccessibilityNodeInfo.AccessibilityAction> list = cur.getActionList();
            if (list != null) {
                for (AccessibilityNodeInfo.AccessibilityAction a : list) {
                    if (a.getId() == actionId) return cur;
                }
            }
            if (actionId == AccessibilityNodeInfo.ACTION_CLICK && cur.isClickable()) return cur;
            if (actionId == AccessibilityNodeInfo.ACTION_LONG_CLICK && cur.isLongClickable()) return cur;
            if ((actionId == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    || actionId == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) && cur.isScrollable()) {
                return cur;
            }
            cur = cur.getParent();
        }
        return null;
    }

    private static int resolveScrollAction(double dx, double dy) {
        if (Math.abs(dy) >= Math.abs(dx)) {
            if (dy > 0) return AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.getId();
            if (dy < 0) return AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.getId();
        } else {
            if (dx > 0) return AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.getId();
            if (dx < 0) return AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.getId();
        }
        return AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
    }

    private static float[] imageToScreen(LookRecord record, double x, double y) {
        float relX = (float) Math.max(0.0, Math.min(1.0, x / Math.max(1.0, record.imageWidth)));
        float relY = (float) Math.max(0.0, Math.min(1.0, y / Math.max(1.0, record.imageHeight)));
        return new float[] {
                record.windowFrame.left + record.windowFrame.width() * relX,
                record.windowFrame.top + record.windowFrame.height() * relY,
        };
    }

    private static JSONObject actOk(String grounding, String delivery, JSONObject evidence) throws JSONException {
        return actResult(true, grounding, delivery, evidence);
    }

    private static JSONObject actResult(boolean ok, String grounding, String delivery, JSONObject evidence) throws JSONException {
        JSONObject performed = new JSONObject();
        performed.put("grounding", grounding);
        performed.put("delivery", delivery);
        JSONObject out = new JSONObject();
        out.put("outcome", ok ? "worked" : "didnt");
        out.put("performed", performed);
        if (evidence != null) out.put("evidence", evidence);
        return out;
    }

    private static Bitmap cropToFrame(Bitmap src, Rect frame) {
        int left = Math.max(0, Math.min(src.getWidth() - 1, frame.left));
        int top = Math.max(0, Math.min(src.getHeight() - 1, frame.top));
        int width = Math.max(1, Math.min(src.getWidth() - left, frame.width()));
        int height = Math.max(1, Math.min(src.getHeight() - top, frame.height()));
        if (left == 0 && top == 0 && width == src.getWidth() && height == src.getHeight()) {
            return src;
        }
        return Bitmap.createBitmap(src, left, top, width, height);
    }

    private static Bitmap downscaleBitmap(Bitmap src, int maxDim) {
        int w = src.getWidth();
        int h = src.getHeight();
        int longest = Math.max(w, h);
        if (longest <= maxDim) return src;
        double ratio = (double) maxDim / longest;
        int tw = Math.max(1, (int) Math.round(w * ratio));
        int th = Math.max(1, (int) Math.round(h * ratio));
        return Bitmap.createScaledBitmap(src, tw, th, true);
    }

    private static JSONObject rectJson(Rect r) throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("x", r.left);
        obj.put("y", r.top);
        obj.put("w", Math.max(1, r.width()));
        obj.put("h", Math.max(1, r.height()));
        return obj;
    }

    private static String windowKind(AccessibilityWindowInfo win, Rect bounds, Rect display) {
        switch (win.getType()) {
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
            case AccessibilityWindowInfo.TYPE_SYSTEM:
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY:
                return "popover";
            default:
                if (display.width() > 0 && display.height() > 0
                        && bounds.width() < display.width() * 0.92
                        && bounds.height() < display.height() * 0.85) {
                    return "dialog";
                }
                return "window";
        }
    }

    private static String windowRole(AccessibilityWindowInfo win) {
        switch (win.getType()) {
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
                return "inputMethod";
            case AccessibilityWindowInfo.TYPE_SYSTEM:
                return "systemBar";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY:
                return "overlay";
            default:
                return "window";
        }
    }

    private static String roleForClassName(String className, AccessibilityNodeInfo node) {
        if (node.isEditable()) return "textField";
        String simple = simpleClassName(className).toLowerCase(Locale.US);
        if (simple.contains("edittext") || simple.contains("autocompletetextview")) return "textField";
        if (simple.contains("checkbox") || simple.contains("checkedtextview")) return "checkbox";
        if (simple.contains("switch") || simple.contains("togglebutton")) return "switch";
        if (simple.contains("radiobutton")) return "radio";
        if (simple.contains("imagebutton") || simple.contains("button") || simple.contains("floatingactionbutton")) return "button";
        if (simple.contains("seekbar")) return "slider";
        if (simple.contains("progressbar")) return "progressBar";
        if (simple.contains("spinner")) return "comboBox";
        if (simple.contains("webview")) return "webArea";
        if (simple.contains("recyclerview") || simple.contains("listview") || simple.contains("gridview")) return "list";
        if (simple.contains("scrollview")) return "scrollArea";
        if (simple.contains("tabwidget") || simple.contains("tablayout")) return "tabGroup";
        if (simple.contains("imageview")) return "image";
        if (simple.contains("textview")) return node.isClickable() ? "button" : "text";
        if (node.isClickable()) return "button";
        if (node.isScrollable()) return "scrollArea";
        return "group";
    }

    private static String simpleClassName(String className) {
        if (className == null) return "";
        int dot = className.lastIndexOf('.');
        return dot >= 0 ? className.substring(dot + 1) : className;
    }

    private static String charSeqToString(CharSequence cs) {
        return cs != null ? cs.toString() : "";
    }

    public static final class BridgeException extends Exception {
        public final String code;

        public BridgeException(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
