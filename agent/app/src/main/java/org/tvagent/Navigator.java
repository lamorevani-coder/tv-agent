package org.tvagent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Display;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Navigation inside OTHER apps (v0.2.6): the operator's eyes and hands
 *  over the agent's AccessibilityService.
 *
 *  Eyes: ui.tree dumps the active window's node tree (text/desc/class/
 *  state/bounds) — the operator reads the screen as data, no screenshot.
 *  Hands: focus movement is done PROPERLY first — findFocus +
 *  focusSearch along the view hierarchy, which is how the platform
 *  itself moves focus. Only when the hierarchy offers no focus target
 *  (canvas-drawn UIs, some players) does the navigator fall back to
 *  dispatchGesture swipes/taps. Every gesture waits for its result
 *  callback (up to 1.5 s) and reports ok/fail honestly.
 *
 *  All commands require the accessibility service; without it the
 *  caller gets the honest error "accessibility_off". */
public class Navigator {

    /** Error whose message is the protocol error code. */
    public static class NavError extends Exception {
        NavError(String code) { super(code); }
    }

    private static final int TREE_MAX_DEPTH = 12;
    private static final int TREE_MAX_NODES = 400;
    private static final int TREE_MAX_VISITED = 6000;
    private static final long GESTURE_TIMEOUT_MS = 1500;

    // Gesture callbacks arrive on this dedicated thread, so a command
    // thread may block on the latch without starving the main looper.
    private static Handler gestureHandler;
    private static synchronized Handler gestureHandler() {
        if (gestureHandler == null) {
            HandlerThread ht = new HandlerThread("tvagent-gestures");
            ht.start();
            gestureHandler = new Handler(ht.getLooper());
        }
        return gestureHandler;
    }

    private static TvAccessibilityService svc() throws NavError {
        TvAccessibilityService s = TvAccessibilityService.instance;
        if (s == null) throw new NavError("accessibility_off");
        return s;
    }

    private static AccessibilityNodeInfo root(TvAccessibilityService s) throws NavError {
        AccessibilityNodeInfo r = s.getRootInActiveWindow();
        if (r != null) return r;
        // On Android TV, overlays/dialogs/quick-settings live in separate interactive windows.
        try {
            List<AccessibilityWindowInfo> windows = s.getWindows();
            if (windows != null) {
                AccessibilityWindowInfo best = null;
                for (AccessibilityWindowInfo w : windows) {
                    if (w == null) continue;
                    AccessibilityNodeInfo wr = w.getRoot();
                    if (wr == null) continue;
                    if (w.isFocused() || w.isActive()) {
                        return wr;
                    }
                    if (best == null || w.getLayer() > best.getLayer()) {
                        best = w;
                    }
                    wr.recycle();
                }
                if (best != null) {
                    AccessibilityNodeInfo wr = best.getRoot();
                    if (wr != null) return wr;
                }
            }
        } catch (Exception ignored) { }
        throw new NavError("no_active_window");
    }

    // ---------------- ui.shot ----------------

    /** A captured screenshot, JPEG-encoded, with its pixel size. */
    public static class Shot {
        public final byte[] jpeg;
        public final int width;
        public final int height;
        Shot(byte[] jpeg, int width, int height) {
            this.jpeg = jpeg;
            this.width = width;
            this.height = height;
        }
    }

    private static final long SHOT_TIMEOUT_MS = 6000;
    private static final int DEFAULT_SHOT_MAX_WIDTH = 1280;
    private static final int DEFAULT_SHOT_QUALITY = 72;

    public static Shot capture() throws Exception {
        return capture(null);
    }

    /** Screenshot of the whole display (v0.2.9+), downscaled to max_width
     *  (default 1280 px; 0 = native) to avoid 33 MB 4K ARGB copies on
     *  low-RAM Android TVs. Honest failure on DRM/FLAG_SECURE/rate-limit. */
    public static Shot capture(JSONObject args) throws Exception {
        TvAccessibilityService s = svc();
        if (android.os.Build.VERSION.SDK_INT < 30) {
            throw new NavError("screenshot_failed:api_below_30");
        }
        final int maxWidth = args != null ? Math.max(0, args.optInt("max_width", DEFAULT_SHOT_MAX_WIDTH)) : DEFAULT_SHOT_MAX_WIDTH;
        final int quality = args != null ? Math.max(30, Math.min(95, args.optInt("quality", DEFAULT_SHOT_QUALITY))) : DEFAULT_SHOT_QUALITY;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Shot> okRef = new AtomicReference<>();
        final AtomicReference<String> errRef = new AtomicReference<>();
        try {
            s.takeScreenshot(Display.DEFAULT_DISPLAY,
                    command -> gestureHandler().post(command),
                    new AccessibilityService.TakeScreenshotCallback() {
                        @Override public void onSuccess(AccessibilityService.ScreenshotResult result) {
                            HardwareBuffer buffer = null;
                            Bitmap hw = null;
                            Bitmap soft = null;
                            Bitmap outBmp = null;
                            try {
                                buffer = result.getHardwareBuffer();
                                hw = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                                if (hw == null) { errRef.set("wrap_failed"); return; }
                                soft = hw.copy(Bitmap.Config.ARGB_8888, false);
                                if (soft == null) { errRef.set("copy_failed"); return; }
                                outBmp = soft;
                                if (maxWidth > 0 && soft.getWidth() > maxWidth) {
                                    int targetH = Math.max(1, Math.round((float) soft.getHeight() * maxWidth / soft.getWidth()));
                                    Bitmap scaled = Bitmap.createScaledBitmap(soft, maxWidth, targetH, true);
                                    if (scaled != null) outBmp = scaled;
                                }
                                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                                outBmp.compress(Bitmap.CompressFormat.JPEG, quality, bos);
                                okRef.set(new Shot(bos.toByteArray(), outBmp.getWidth(), outBmp.getHeight()));
                            } catch (Exception | OutOfMemoryError e) {
                                errRef.set("encode_failed");
                            } finally {
                                if (outBmp != null && outBmp != soft) outBmp.recycle();
                                if (soft != null) soft.recycle();
                                if (hw != null) hw.recycle();
                                if (buffer != null) buffer.close();
                                latch.countDown();
                            }
                        }
                        @Override public void onFailure(int errorCode) {
                            if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                                errRef.set("rate_limited");
                            } else {
                                errRef.set("error_code_" + errorCode);
                            }
                            latch.countDown();
                        }
                    });
        } catch (Exception e) {
            throw new NavError("screenshot_failed:call_failed");
        }
        if (!latch.await(SHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new NavError("screenshot_failed:timeout");
        }
        if (errRef.get() != null) throw new NavError("screenshot_failed:" + errRef.get());
        Shot shot = okRef.get();
        if (shot == null) throw new NavError("screenshot_failed:empty_result");
        return shot;
    }

    // ---------------- ui.tree ----------------

    public static JSONObject tree() throws Exception {
        TvAccessibilityService s = svc();
        AccessibilityNodeInfo r = root(s);
        try {
            JSONObject out = new JSONObject();
            CharSequence pkg = r.getPackageName();
            out.put("package", pkg != null ? pkg.toString()
                    : (TvAccessibilityService.foregroundPackage != null
                            ? TvAccessibilityService.foregroundPackage : JSONObject.NULL));
            JSONArray nodes = new JSONArray();
            int[] counters = {0, 0}; // emitted, visited
            walk(r, 0, nodes, counters);
            out.put("nodes", nodes);
            out.put("truncated", counters[0] >= TREE_MAX_NODES || counters[1] >= TREE_MAX_VISITED);
            return out;
        } finally {
            r.recycle();
        }
    }

    private static void walk(AccessibilityNodeInfo n, int depth, JSONArray out, int[] counters) {
        if (n == null || depth > TREE_MAX_DEPTH) return;
        if (counters[0] >= TREE_MAX_NODES || counters[1] >= TREE_MAX_VISITED) return;
        counters[1]++;
        if (isSignificant(n)) {
            try { out.put(describe(n, depth)); } catch (Exception ignored) { }
            counters[0]++;
        }
        int kids = n.getChildCount();
        for (int i = 0; i < kids; i++) {
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
                if (c != null) walk(c, depth + 1, out, counters);
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.recycle();
            }
        }
    }

    /** A node is worth reporting if it carries text/a description or is
     *  interactive/stateful/scrollable. Empty containers are skipped. */
    private static boolean isSignificant(AccessibilityNodeInfo n) {
        CharSequence t = n.getText();
        if (t != null && t.length() > 0) return true;
        CharSequence d = n.getContentDescription();
        if (d != null && d.length() > 0) return true;
        return n.isClickable() || n.isFocusable() || n.isEditable()
                || n.isScrollable() || n.isCheckable() || n.isSelected()
                || n.isFocused() || n.isAccessibilityFocused() || n.isLongClickable();
    }

    private static JSONObject describe(AccessibilityNodeInfo n, int depth) throws Exception {
        JSONObject o = new JSONObject();
        CharSequence t = n.getText();
        o.put("text", t != null ? t.toString() : "");
        CharSequence d = n.getContentDescription();
        o.put("desc", d != null ? d.toString() : "");
        CharSequence c = n.getClassName();
        o.put("class", c != null ? c.toString() : "");
        String vid = n.getViewIdResourceName();
        if (vid != null && !vid.isEmpty()) o.put("id", vid);
        o.put("clickable", n.isClickable());
        o.put("long_clickable", n.isLongClickable());
        o.put("scrollable", n.isScrollable());
        o.put("focusable", n.isFocusable());
        o.put("focused", n.isFocused());
        o.put("afocused", n.isAccessibilityFocused());
        o.put("selected", n.isSelected());
        o.put("checkable", n.isCheckable());
        o.put("checked", n.isChecked());
        o.put("enabled", n.isEnabled());
        o.put("visible", n.isVisibleToUser());
        o.put("editable", n.isEditable());
        o.put("depth", depth);
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        JSONArray bounds = new JSONArray();
        bounds.put(b.left); bounds.put(b.top); bounds.put(b.right); bounds.put(b.bottom);
        o.put("bounds", bounds);
        return o;
    }

    /** Short identity of a node for move/click answers. */
    private static JSONObject identity(AccessibilityNodeInfo n) throws Exception {
        JSONObject o = new JSONObject();
        CharSequence t = n.getText();
        o.put("text", t != null ? t.toString() : "");
        CharSequence d = n.getContentDescription();
        o.put("desc", d != null ? d.toString() : "");
        CharSequence c = n.getClassName();
        o.put("class", c != null ? c.toString() : "");
        return o;
    }

    // ---------------- focus helpers ----------------

    private static AccessibilityNodeInfo focusedNode(AccessibilityNodeInfo r) {
        AccessibilityNodeInfo f = null;
        try { f = r.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY); } catch (Exception ignored) { }
        if (f == null) {
            try { f = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT); } catch (Exception ignored) { }
        }
        return f;
    }

    private static AccessibilityNodeInfo firstFocusable(AccessibilityNodeInfo n) {
        if (n == null) return null;
        if (n.isFocusable()) return AccessibilityNodeInfo.obtain(n);
        int kids = n.getChildCount();
        for (int i = 0; i < kids; i++) {
            AccessibilityNodeInfo c = null;
            try { c = n.getChild(i); } catch (Exception ignored) { }
            if (c != null) {
                AccessibilityNodeInfo hit = firstFocusable(c);
                c.recycle();
                if (hit != null) return hit;
            }
        }
        return null;
    }

    // ---------------- gestures ----------------

    /** Dispatch a gesture and wait (<=1.5 s) for its result callback.
     *  Returns true only if Android reports the gesture completed. */
    private static boolean gesture(TvAccessibilityService s, GestureDescription g) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean completed = new AtomicBoolean(false);
        boolean dispatched;
        try {
            dispatched = s.dispatchGesture(g,
                    new AccessibilityService.GestureResultCallback() {
                        @Override public void onCompleted(GestureDescription gd) {
                            completed.set(true); latch.countDown();
                        }
                        @Override public void onCancelled(GestureDescription gd) {
                            completed.set(false); latch.countDown();
                        }
                    }, gestureHandler());
        } catch (Exception e) {
            return false;
        }
        if (!dispatched) return false;
        try { latch.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { return false; }
        return completed.get();
    }

    private static boolean tapAt(TvAccessibilityService s, float x, float y) {
        // A zero-length stroke (moveTo only, 80 ms) is cancelled by some
        // firmwares (observed on TCL): give the path a 1px lineTo and a
        // 120 ms stroke so the gesture registers as a real tap.
        Path p = new Path();
        p.moveTo(x, y);
        p.lineTo(x + 1, y + 1);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 120))
                .build();
        return gesture(s, g);
    }

    private static boolean swipe(TvAccessibilityService s, float x1, float y1, float x2, float y2) {
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 300))
                .build();
        return gesture(s, g);
    }

    private static Rect screenBounds(AccessibilityNodeInfo r, TvAccessibilityService s) {
        Rect b = new Rect();
        r.getBoundsInScreen(b);
        if (b.width() <= 0 || b.height() <= 0) {
            android.util.DisplayMetrics dm = s.getResources().getDisplayMetrics();
            b.set(0, 0, dm.widthPixels, dm.heightPixels);
        }
        return b;
    }

    // ---------------- nav.* ----------------

    public static JSONObject move(String action) throws Exception {
        TvAccessibilityService s = svc();
        AccessibilityNodeInfo r = root(s);
        final int direction;
        switch (action) {
            case "nav.up": direction = View.FOCUS_UP; break;
            case "nav.down": direction = View.FOCUS_DOWN; break;
            case "nav.left": direction = View.FOCUS_LEFT; break;
            default: direction = View.FOCUS_RIGHT; break;
        }
        AccessibilityNodeInfo focus = focusedNode(r);
        if (focus == null) {
            AccessibilityNodeInfo first = firstFocusable(r);
            if (first != null) {
                boolean okF = first.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                boolean okA = first.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS);
                JSONObject out = new JSONObject();
                out.put("moved", okF || okA);
                out.put("to", identity(first));
                out.put("via", "first_focusable");
                first.recycle();
                return out;
            }
            return swipeFallback(s, r, action, "no_focus");
        }
        AccessibilityNodeInfo target = null;
        try { target = focus.focusSearch(direction); } catch (Exception ignored) { }
        if (target != null && !target.equals(focus)) {
            boolean okA = target.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS);
            boolean okF = target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            JSONObject out = new JSONObject();
            out.put("moved", okA || okF);
            out.put("to", identity(target));
            out.put("via", "focus_search");
            target.recycle();
            focus.recycle();
            return out;
        }
        if (target != null) target.recycle();
        focus.recycle();
        return swipeFallback(s, r, action, "focus_search_empty");
    }

    /** No focus target in the hierarchy: swipe the content the way a
     *  finger would to reveal what's in the requested direction. */
    private static JSONObject swipeFallback(TvAccessibilityService s, AccessibilityNodeInfo r,
                                            String action, String reason) throws Exception {
        Rect b = screenBounds(r, s);
        float cx = b.exactCenterX(), cy = b.exactCenterY();
        float dx = b.width() * 0.15f, dy = b.height() * 0.15f;
        boolean ok;
        switch (action) {
            case "nav.down": ok = swipe(s, cx, cy + dy, cx, cy - dy); break;
            case "nav.up": ok = swipe(s, cx, cy - dy, cx, cy + dy); break;
            case "nav.right": ok = swipe(s, cx + dx, cy, cx - dx, cy); break;
            default: ok = swipe(s, cx - dx, cy, cx + dx, cy); break;
        }
        JSONObject out = new JSONObject();
        out.put("moved", false);
        out.put("gesture", "swipe");
        out.put("gesture_ok", ok);
        out.put("reason", reason);
        return out;
    }

    public static JSONObject ok() throws Exception {
        TvAccessibilityService s = svc();
        AccessibilityNodeInfo r = root(s);
        AccessibilityNodeInfo focus = focusedNode(r);
        if (focus != null) {
            AccessibilityNodeInfo n = focus;
            for (int level = 0; level <= 4 && n != null; level++) {
                if (n.isClickable()) {
                    boolean clicked = n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    JSONObject out = new JSONObject();
                    out.put("clicked", identity(n));
                    out.put("click_ok", clicked);
                    out.put("via", level == 0 ? "focus" : "focus_parent_" + level);
                    if (n != focus) n.recycle();
                    focus.recycle();
                    return out;
                }
                AccessibilityNodeInfo parent = null;
                if (level < 4) {
                    try { parent = n.getParent(); } catch (Exception ignored) { }
                }
                if (n != focus) n.recycle();
                n = parent;
            }
            focus.recycle();
        }
        Rect b = screenBounds(r, s);
        boolean tapped = tapAt(s, b.exactCenterX(), b.exactCenterY());
        JSONObject out = new JSONObject();
        out.put("clicked", JSONObject.NULL);
        out.put("gesture", "tap_center");
        out.put("gesture_ok", tapped);
        return out;
    }

    // ---------------- ui.click ----------------

    /** Click a node found by its visible text (v0.2.7; strengthened in
     *  v0.2.8). List rows (search suggestions and the like) often never
     *  take focus, so focusSearch + nav.ok cannot reach them; this finds
     *  the node by substring directly in the window tree and
     *  ACTION_CLICKs its nearest clickable ancestor.
     *
     *  Matching: args {text} and/or {desc} are case-insensitive
     *  substrings matched against a node's text / contentDescription
     *  (either given criterion may match). A node matches in one of two
     *  ways: "own" — its own text/desc contains the substring; or
     *  "subtree" — the substring appears in the text/desc of one of its
     *  descendants up to 4 levels down. (Nested folder rows in apps
     *  like Filmix bury the label several levels below the row
     *  container, and the container itself carries no text.) {nth}
     *  (default 0) picks among all matches: own matches first, then
     *  subtree matches, tree order inside each group. The answer
     *  carries match_via for the picked node.
     *
     *  From the picked node the command climbs to the nearest clickable
     *  ancestor — up to 15 levels or the root of the window tree,
     *  whichever comes first (v0.2.7 stopped at 5 levels, which nested
     *  season/voice rows exceeded). No clickable ancestor up to the
     *  root — node_not_clickable. */
    public static JSONObject click(JSONObject args) throws Exception {
        return clickInternal(args, false);
    }

    public static JSONObject longClick(JSONObject args) throws Exception {
        return clickInternal(args, true);
    }

    private static JSONObject clickInternal(JSONObject args, boolean longAction) throws Exception {
        TvAccessibilityService s = svc();
        AccessibilityNodeInfo r = root(s);
        try {
            String textNeedle = args.optString("text", "").toLowerCase(Locale.ROOT);
            String descNeedle = args.optString("desc", "").toLowerCase(Locale.ROOT);
            String idNeedle = args.optString("id", "").toLowerCase(Locale.ROOT);
            boolean visibleOnly = args.optBoolean("visible_only", true);
            int nth = Math.max(0, args.optInt("nth", 0));
            List<ClickMatch> own = new ArrayList<>();
            List<ClickMatch> subtree = new ArrayList<>();
            Set<Integer> subtreeMarked = new HashSet<>();
            List<PathFrame> path = new ArrayList<>();
            int[] visited = {0};
            int[] order = {0};
            collectClickMatches(r, 0, textNeedle, descNeedle, idNeedle, visibleOnly,
                    own, subtree, subtreeMarked, path, visited, order);
            Collections.sort(subtree, (a, b) -> Integer.compare(a.order, b.order));
            List<ClickMatch> all = new ArrayList<>(own);
            all.addAll(subtree);
            int matched = all.size();
            if (nth >= matched) {
                for (ClickMatch m : all) m.node.recycle();
                throw new NavError("node_not_found");
            }
            ClickMatch pick = all.get(nth);
            AccessibilityNodeInfo node = pick.node;
            String matchVia = pick.via;
            for (int i = 0; i < matched; i++) {
                if (i != nth) all.get(i).node.recycle();
            }
            int action = longAction ? AccessibilityNodeInfo.ACTION_LONG_CLICK : AccessibilityNodeInfo.ACTION_CLICK;
            AccessibilityNodeInfo n = node;
            for (int level = 0; level < 15 && n != null; level++) {
                boolean eligible = longAction ? n.isLongClickable() : n.isClickable();
                if (eligible) {
                    boolean clickedOk = n.performAction(action);
                    JSONObject out = new JSONObject();
                    out.put("clicked", describe(n, 0));
                    out.put("click_ok", clickedOk);
                    out.put("long_click", longAction);
                    out.put("matched", matched);
                    out.put("match_via", matchVia);
                    if (n != node) n.recycle();
                    node.recycle();
                    return out;
                }
                AccessibilityNodeInfo parent = null;
                if (level < 14) {
                    try { parent = n.getParent(); } catch (Exception ignored) { }
                }
                if (n != node) n.recycle();
                n = parent;
            }
            if (n != null && n != node) n.recycle();
            node.recycle();
            throw new NavError("node_not_clickable");
        } finally {
            r.recycle();
        }
    }

    /** One ui.click match: an obtained node plus how it matched. */
    private static class ClickMatch {
        final AccessibilityNodeInfo node;
        final int order;
        final String via;
        ClickMatch(AccessibilityNodeInfo node, int order, String via) {
            this.node = node;
            this.order = order;
            this.via = via;
        }
    }

    /** A node on the current traversal path, kept so that a matching
     *  descendant can mark its ancestors as subtree matches. The frame
     *  owns one obtained copy, recycled when the frame is popped;
     *  matches marked from it obtain their own copies. */
    private static class PathFrame {
        final AccessibilityNodeInfo node;
        final int depth;
        final int order;
        final boolean ownHit;
        PathFrame(AccessibilityNodeInfo node, int depth, int order, boolean ownHit) {
            this.node = node;
            this.depth = depth;
            this.order = order;
            this.ownHit = ownHit;
        }
    }

    private static boolean matchesNeedle(AccessibilityNodeInfo n,
                                         String textNeedle, String descNeedle,
                                         String idNeedle, boolean visibleOnly) {
        if (visibleOnly && !n.isVisibleToUser()) return false;
        if (!textNeedle.isEmpty()) {
            CharSequence t = n.getText();
            if (t != null && t.toString().toLowerCase(Locale.ROOT).contains(textNeedle)) return true;
        }
        if (!descNeedle.isEmpty()) {
            CharSequence d = n.getContentDescription();
            if (d != null && d.toString().toLowerCase(Locale.ROOT).contains(descNeedle)) return true;
        }
        if (!idNeedle.isEmpty()) {
            String vid = n.getViewIdResourceName();
            if (vid != null && vid.toLowerCase(Locale.ROOT).contains(idNeedle)) return true;
        }
        return false;
    }

    private static void collectClickMatches(AccessibilityNodeInfo n, int depth,
                                            String textNeedle, String descNeedle,
                                            String idNeedle, boolean visibleOnly,
                                            List<ClickMatch> own, List<ClickMatch> subtree,
                                            Set<Integer> subtreeMarked, List<PathFrame> path,
                                            int[] visited, int[] order) {
        if (n == null || depth > TREE_MAX_DEPTH) return;
        if (visited[0] >= TREE_MAX_VISITED) return;
        visited[0]++;
        int myOrder = order[0]++;
        boolean ownHit = matchesNeedle(n, textNeedle, descNeedle, idNeedle, visibleOnly);
        if (ownHit) {
            own.add(new ClickMatch(AccessibilityNodeInfo.obtain(n), myOrder, "own"));
            // Ancestors up to 4 levels above a matching node match by
            // subtree — unless they match on their own, in which case
            // the own group already has them and takes precedence.
            for (PathFrame f : path) {
                if (f.ownHit) continue;
                if (depth - f.depth > 4) continue;
                if (subtreeMarked.add(f.order)) {
                    subtree.add(new ClickMatch(
                            AccessibilityNodeInfo.obtain(f.node), f.order, "subtree"));
                }
            }
        }
        PathFrame frame = new PathFrame(
                AccessibilityNodeInfo.obtain(n), depth, myOrder, ownHit);
        path.add(frame);
        int kids = n.getChildCount();
        for (int i = 0; i < kids; i++) {
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
                if (c != null) {
                    collectClickMatches(c, depth + 1, textNeedle, descNeedle, idNeedle, visibleOnly,
                            own, subtree, subtreeMarked, path, visited, order);
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.recycle();
            }
        }
        path.remove(path.size() - 1);
        frame.node.recycle();
    }

    // ---------------- ui.scroll ----------------

    /** One scrollable node found in the active window, with the area
     *  of its on-screen bounds (the primary selection criterion). */
    private static class ScrollCandidate {
        final AccessibilityNodeInfo node;
        final long area;
        ScrollCandidate(AccessibilityNodeInfo node, long area) {
            this.node = node;
            this.area = area;
        }
    }

    private static JSONObject scrollNode(AccessibilityNodeInfo n) throws Exception {
        JSONObject o = new JSONObject();
        CharSequence c = n.getClassName();
        o.put("class", c != null ? c.toString() : "");
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        JSONArray bounds = new JSONArray();
        bounds.put(b.left); bounds.put(b.top); bounds.put(b.right); bounds.put(b.bottom);
        o.put("bounds", bounds);
        return o;
    }

    private static void collectScrollable(AccessibilityNodeInfo n, int depth,
                                          List<ScrollCandidate> out, int[] visited) {
        if (n == null || depth > TREE_MAX_DEPTH) return;
        if (visited[0] >= TREE_MAX_VISITED) return;
        visited[0]++;
        if (n.isScrollable()) {
            Rect b = new Rect();
            n.getBoundsInScreen(b);
            long area = (long) Math.max(0, b.width()) * (long) Math.max(0, b.height());
            out.add(new ScrollCandidate(AccessibilityNodeInfo.obtain(n), area));
        }
        int kids = n.getChildCount();
        for (int i = 0; i < kids; i++) {
            AccessibilityNodeInfo c = null;
            try { c = n.getChild(i); } catch (Exception ignored) { }
            if (c != null) {
                collectScrollable(c, depth + 1, out, visited);
                c.recycle();
            }
        }
    }

    private static String classNameOf(AccessibilityNodeInfo n) {
        CharSequence c = n.getClassName();
        return c != null ? c.toString() : "";
    }

    private static boolean isPager(AccessibilityNodeInfo n) {
        return classNameOf(n).contains("ViewPager");
    }

    /** Scroll a scrollable container in the active window (v0.2.10;
     *  candidate priority fixed in v0.2.11). Some lists never take focus
     *  and gestures are cancelled by some firmwares, so neither nav.* nor
     *  nav.tap can move them; the platform's own ACTION_SCROLL_FORWARD /
     *  ACTION_SCROLL_BACKWARD on the scrollable node is the remaining
     *  honest mechanism.
     *
     *  Args: {dir: "down"|"up"} — "down" (the default) scrolls forward,
     *  "up" scrolls backward. Optional {class_contains: "ListView"}
     *  restricts candidates to nodes whose class name contains the
     *  substring (case-insensitive); the group priority below applies
     *  within the filtered set. Candidates are tried in this order:
     *  first the non-ViewPager scrollables, largest-first by bounds
     *  area, then the ViewPager scrollables, largest-first — up to 3
     *  attempts total, until one performAction returns true. The pager
     *  goes last on purpose: on tabbed screens (Filmix) it is usually
     *  the largest scrollable, but scrolling it flips tabs instead of
     *  scrolling the list inside the current page. The answer names the
     *  node that was used and whether it was a pager ("pager"). No
     *  (matching) scrollable node in the window — the honest error
     *  no_scrollable_node. */
    public static JSONObject scroll(JSONObject args) throws Exception {
        TvAccessibilityService s = svc();
        AccessibilityNodeInfo r = root(s);
        List<ScrollCandidate> candidates = new ArrayList<>();
        try {
            String dir = args != null ? args.optString("dir", "down") : "down";
            dir = dir.toLowerCase(Locale.ROOT);
            final int primaryAction;
            final int fallbackAction;
            if (dir.isEmpty() || "down".equals(dir)) {
                primaryAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.getId();
                fallbackAction = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
            } else if ("up".equals(dir)) {
                primaryAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.getId();
                fallbackAction = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
            } else if ("right".equals(dir)) {
                primaryAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.getId();
                fallbackAction = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
            } else if ("left".equals(dir)) {
                primaryAction = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.getId();
                fallbackAction = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
            } else {
                throw new NavError("bad_direction");
            }
            String classContains = args != null ? args.optString("class_contains", "").trim().toLowerCase(Locale.ROOT) : "";
            String idNeedle = args != null ? args.optString("id", "").trim().toLowerCase(Locale.ROOT) : "";
            List<ScrollCandidate> collected = new ArrayList<>();
            int[] visited = {0};
            collectScrollable(r, 0, collected, visited);
            for (ScrollCandidate c : collected) {
                String vid = c.node.getViewIdResourceName();
                boolean classOk = classContains.isEmpty()
                        || classNameOf(c.node).toLowerCase(Locale.ROOT).contains(classContains);
                boolean idOk = idNeedle.isEmpty()
                        || (vid != null && vid.toLowerCase(Locale.ROOT).contains(idNeedle));
                if (classOk && idOk) {
                    candidates.add(c);
                } else {
                    c.node.recycle();
                }
            }
            if (candidates.isEmpty()) throw new NavError("no_scrollable_node");
            Collections.sort(candidates, (a, b) -> Long.compare(b.area, a.area));
            List<ScrollCandidate> order = new ArrayList<>();
            for (ScrollCandidate c : candidates) if (!isPager(c.node)) order.add(c);
            for (ScrollCandidate c : candidates) if (isPager(c.node)) order.add(c);
            boolean scrolled = false;
            JSONObject used = null;
            boolean usedPager = false;
            int tries = Math.min(3, order.size());
            for (int i = 0; i < tries; i++) {
                ScrollCandidate cand = order.get(i);
                boolean okAction = false;
                try { okAction = cand.node.performAction(primaryAction); } catch (Exception ignored) { }
                if (!okAction) {
                    try { okAction = cand.node.performAction(fallbackAction); } catch (Exception ignored) { }
                }
                if (okAction) {
                    scrolled = true;
                    used = scrollNode(cand.node);
                    usedPager = isPager(cand.node);
                    break;
                }
            }
            if (used == null) {
                used = scrollNode(order.get(0).node);
                usedPager = isPager(order.get(0).node);
            }
            JSONObject out = new JSONObject();
            out.put("scrolled", scrolled);
            out.put("dir", dir.isEmpty() ? "down" : dir);
            out.put("node", used);
            out.put("pager", usedPager);
            return out;
        } finally {
            for (ScrollCandidate c : candidates) c.node.recycle();
            r.recycle();
        }
    }

    public static JSONObject tap(JSONObject args) throws Exception {
        TvAccessibilityService s = svc();
        AccessibilityNodeInfo r = root(s);
        int nx = args.optInt("x", -1);
        int ny = args.optInt("y", -1);
        if (nx < 0 || nx > 1000 || ny < 0 || ny > 1000) throw new NavError("bad_coordinates");
        Rect b = screenBounds(r, s);
        float px = b.left + (nx / 1000f) * b.width();
        float py = b.top + (ny / 1000f) * b.height();
        boolean okTap = tapAt(s, px, py);
        JSONObject out = new JSONObject();
        JSONArray tapped = new JSONArray();
        tapped.put(nx); tapped.put(ny);
        out.put("tapped", tapped);
        out.put("gesture_ok", okTap);
        return out;
    }

    // ---------------- ui.type ----------------

    public static JSONObject type(JSONObject args) throws Exception {
        TvAccessibilityService s = svc();
        AccessibilityNodeInfo r = root(s);
        AccessibilityNodeInfo field = null;
        try {
            String text = args.optString("text", "");
            boolean submit = args.optBoolean("submit", false);
            AccessibilityNodeInfo focus = focusedNode(r);
            if (focus != null) {
                if (focus.isEditable()) {
                    field = focus;
                } else {
                    focus.recycle();
                }
            }
            if (field == null) field = firstEditable(r);
            if (field == null) throw new NavError("field_not_found");
            field.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            Bundle b = new Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            boolean set = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
            boolean submitted = false;
            if (submit && set && android.os.Build.VERSION.SDK_INT >= 30) {
                submitted = field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
            }
            JSONObject out = new JSONObject();
            out.put("typed", set);
            if (submit) out.put("submitted", submitted);
            out.put("field", identity(field));
            return out;
        } finally {
            if (field != null) field.recycle();
            r.recycle();
        }
    }

    private static AccessibilityNodeInfo firstEditable(AccessibilityNodeInfo n) {
        if (n == null) return null;
        if (n.isEditable()) return AccessibilityNodeInfo.obtain(n);
        int kids = n.getChildCount();
        for (int i = 0; i < kids; i++) {
            AccessibilityNodeInfo c = null;
            try { c = n.getChild(i); } catch (Exception ignored) { }
            if (c != null) {
                AccessibilityNodeInfo hit = firstEditable(c);
                c.recycle();
                if (hit != null) return hit;
            }
        }
        return null;
    }
}
