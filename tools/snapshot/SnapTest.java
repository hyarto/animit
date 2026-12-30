package com.hyarto.animit.remote;

import android.app.Activity;
import android.graphics.*;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.robolectric.Shadows.shadowOf;

/** Renders real screens with seeded fake data to PNGs ($SNAP_OUT). Not part of the APK. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, application = AnimitApp.class, qualifiers = "w411dp-h891dp-xhdpi")
public class SnapTest {
    static final String OUT = System.getenv("SNAP_OUT");
    static final java.util.concurrent.atomic.AtomicInteger PINGS = new java.util.concurrent.atomic.AtomicInteger();

    static Bitmap art(int w, int h, int seed) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float hue = (seed * 57) % 360;
        p.setShader(new LinearGradient(0, 0, w, h, Color.HSVToColor(new float[]{hue, .45f, .85f}),
                Color.HSVToColor(new float[]{(hue + 70) % 360, .6f, .35f}), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        p.setColor(0x55ffffff);
        c.drawCircle(w * .5f, h * .34f, w * .18f, p);
        c.drawRoundRect(w * .25f, h * .52f, w * .75f, h * 1.1f, w * .2f, w * .2f, p);
        return b;
    }

    static void write(File f, String s) throws Exception {
        f.getParentFile().mkdirs();
        try (OutputStream o = new FileOutputStream(f)) { o.write(s.getBytes(StandardCharsets.UTF_8)); }
    }

    static void webp(File f, Bitmap b) throws Exception {
        f.getParentFile().mkdirs();
        try (OutputStream o = new FileOutputStream(f)) { b.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, o); }
    }

    static AnimitApp seed() throws Exception {
        AnimitApp app = (AnimitApp) RuntimeEnvironment.getApplication();
        File feed = app.getExternalFilesDir("feed");
        int[][] sizes = {{768, 1024}, {768, 1024}, {1024, 768}, {768, 1152}, {1024, 1024}, {768, 1024}, {768, 1344}, {1344, 768}};
        JSONArray idx = new JSONArray();
        for (int i = 0; i < 24; i++) {
            int[] s = sizes[i % sizes.length];
            webp(new File(feed, "webp/i" + i + ".webp"), art(s[0] / 3, s[1] / 3, i));
            idx.put(new JSONObject().put("id", "i" + i).put("seq", 100 + i).put("webp_name", "i" + i + ".webp")
                    .put("width", s[0]).put("height", s[1]).put("marked", i % 4 == 1).put("model", "sdxl")
                    .put("attrs_summary", "black stockings · sitting · window light").put("keep_score", 0.8));
        }
        write(new File(feed, "index.json"), idx.toString());
        for (int e = 0; e < 5; e++) {
            File dir = new File(app.getFilesDir(), "story_bundles/ep" + e);
            JSONArray panels = new JSONArray();
            for (int i = 1; i <= 5; i++) {
                webp(new File(dir, "panel_0" + i + ".webp"), art(384, 576, e * 5 + i));
                panels.put(new JSONObject().put("idx", i).put("speaker", "Lyra").put("status", "ready")
                        .put("image_file", "panel_0" + i + ".webp").put("width", 1536).put("height", 2304)
                        .put("dialogue", "我们总以为自己在选择，其实多半是在解释已经做出的选择。")
                        .put("speech", "We rarely choose; we narrate the choice afterwards.").put("sr_applied", true));
            }
            write(new File(dir, "episode.json"), new JSONObject().put("id", "ep" + e)
                    .put("title", new String[]{"海德格尔：常人与本真", "猫为什么总能四脚落地", "星夜书房", "镜像阶段", "阳光衣橱"}[e])
                    .put("summary", "一次关于日常、沉沦与呼唤的深夜漫谈。").put("takeaway", "本真不是逃离日常，而是重新认领它。")
                    .put("status", "ready").put("ready_panels", 5).put("panel_count", 5).put("author", "Lyra")
                    .put("created_at", 1000 + e).put("panels", panels).toString());
            write(new File(dir, ".ready"), "");
        }
        com.sun.net.httpserver.HttpServer srv = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        JSONArray wishes = new JSONArray();
        for (int i = 0; i < 6; i++) {
            wishes.put(new JSONObject().put("id", "w" + i).put("series_id", "salon_inbox").put("title", "愿望选题 #" + i + " 拉康的镜像阶段")
                    .put("angle", "从自拍谈起").put("priority", i == 0 ? 1 : 0).put("status", i < 4 ? "queued" : "done"));
        }
        byte[] wl = new JSONObject().put("ok", true).put("items", wishes)
                .put("series", new JSONArray().put(new JSONObject().put("id", "salon_inbox").put("title", "沙龙信箱").put("total", 6)))
                .toString().getBytes(StandardCharsets.UTF_8);
        srv.createContext("/", x -> {
            if (x.getRequestURI().getPath().endsWith("/api/ping")) PINGS.incrementAndGet();
            boolean ok = x.getRequestURI().getPath().contains("wish");
            x.sendResponseHeaders(ok ? 200 : 404, ok ? wl.length : -1);
            if (ok) x.getResponseBody().write(wl);
            x.close();
        });
        srv.start();
        app.prefs.setServerUrl("http://127.0.0.1:" + srv.getAddress().getPort());
        app.onCreate(); // reload stores from the seeded files
        return app;
    }

    static void settle(int ms) throws Exception {
        for (int t = 0; t < ms; t += 32) {
            Thread.sleep(8);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32));
        }
    }

    static void shot(Activity a, String name) throws Exception {
        shot(a.getWindow().getDecorView(), name);
    }

    static void shot(View v, String name) throws Exception {
        Bitmap b = Bitmap.createBitmap(v.getWidth(), v.getHeight(), Bitmap.Config.ARGB_8888);
        // Manual draws don't advance the drawing clock, so view (layout) animations would stay on
        // frame 0. Start them, drop them, and capture the end state.
        v.draw(new Canvas(b));
        clearAnimations(v);
        b.eraseColor(0);
        v.draw(new Canvas(b));
        Bitmap small = Bitmap.createScaledBitmap(b, v.getWidth() / 2, v.getHeight() / 2, true);
        try (OutputStream o = new FileOutputStream(new File(OUT, name + ".png"))) {
            small.compress(Bitmap.CompressFormat.PNG, 100, o);
        } catch (IOException e) { throw new RuntimeException(e); }
    }

    static void clearAnimations(View v) {
        v.clearAnimation();
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) clearAnimations(g.getChildAt(i));
        }
    }

    static View find(View v, String text) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof TextView && ((TextView) v).getText().toString().contains(text)) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = find(g.getChildAt(i), text);
                if (r != null) return r;
            }
        }
        return null;
    }

    static void click(Activity a, String text) throws Exception {
        View v = find(a.getWindow().getDecorView(), text);
        if (v == null) { System.out.println("NOT FOUND " + text); return; }
        while (!v.hasOnClickListeners() && v.getParent() instanceof View) v = (View) v.getParent();
        v.performClick();
        settle(700);
    }

    static void tab(Activity a, String label) throws Exception {
        View v = find(findNav(a.getWindow().getDecorView()), label);
        check(v != null, "tab exists");
        ((View) v.getParent()).performClick();
        settle(700);
    }

    static View findNav(View v) {
        if (v instanceof BottomNav) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findNav(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    static <T extends Activity> T launch(Class<T> c, android.content.Intent in) throws Exception {
        T a = (in == null ? Robolectric.buildActivity(c) : Robolectric.buildActivity(c, in)).setup().visible().get();
        settle(1200);
        return a;
    }

    @Test public void screens() throws Exception {
        seed();
        MainActivity m = launch(MainActivity.class, null);
        shot(m, "01_feed");
        click(m, "筛选"); shot(m, "03_filter");
        sheetGestures(m);
        click(m, "筛选");
        m.onBackPressed(); settle(600);
        ViewGroup list = findList(m.getWindow().getDecorView());
        if (list != null && list.getChildCount() > 0) {
            ((ViewGroup) list.getChildAt(0)).getChildAt(0).performClick();
            settle(900); shot(m, "04_viewer");
            markStaysQuiet(m);
            gestures(m, list);
        }
        tabs(m);
        StoryReaderActivity r = launch(StoryReaderActivity.class,
                new android.content.Intent().putExtra(StoryReaderActivity.EXTRA_EPISODE_ID, "ep0"));
        shot(r, "07_reader");
        View stage = r.getWindow().getDecorView();
        float sx = stage.getWidth() / 2f, sy = stage.getHeight() * 0.3f;
        swipe(r, sx + 40, sy, sx - 40, sy); // ~20dp: too short to count, must not act as a tap
        settle(500);
        check(findAny(stage, "1 / 5"), "short drag does nothing");
        swipe(r, sx + 250, sy, sx - 250, sy);
        settle(700);
        check(findAny(stage, "2 / 5"), "reader swipe turns the panel");
        swipe(r, sx - 250, sy, sx + 250, sy);
        settle(700);
        for (int i = 0; i < 4; i++) click(r, "下一格");
        shot(r, "08_finale");
        shot(launch(WishlistActivity.class, null), "09_wishlist");
    }

    static int pingsAfter(int seconds) throws Exception {
        settle(300);
        int before = PINGS.get();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds));
        for (int i = 0; i < 100 && PINGS.get() == before; i++) Thread.sleep(10);
        return PINGS.get() - before;
    }

    /** New content keeps arriving while only a non-Main screen is visible, and stops in background. */
    @Test public void foregroundPull() throws Exception {
        seed();
        org.robolectric.android.controller.ActivityController<WishlistActivity> other =
                Robolectric.buildActivity(WishlistActivity.class).setup();
        check(pingsAfter(31) > 0, "pulls while a non-Main screen is visible");
        other.pause().stop();
        check(pingsAfter(95) == 0, "no polling once every screen is stopped");
        int before = PINGS.get();
        other.restart().start().resume();
        settle(600); // far less than the 30 s interval
        check(PINGS.get() > before, "pulls immediately on return");
    }

    @Test public void tabSurvivesRecreate() throws Exception {
        seed();
        org.robolectric.android.controller.ActivityController<MainActivity> c =
                Robolectric.buildActivity(MainActivity.class).setup().visible();
        settle(800);
        for (String label : new String[]{"沙龙", "设置", "收藏"}) {
            tab(c.get(), label);
            c.recreate().visible();
            settle(800);
            String marker = label.equals("沙龙") ? "Lyra 思维沙龙" : label.equals("设置") ? "同步与服务器" : "收藏 · ";
            check(find(c.get().getWindow().getDecorView(), marker) != null, "recreate keeps tab #" + java.util.Arrays.asList("沙龙", "设置", "收藏").indexOf(label));
        }
        tab(c.get(), "图流");
        check(findAny(c.get().getWindow().getDecorView(), "Animit Remote"), "feed after recreate");
    }

    /** Unfolded foldable: settings content is width-capped and centred. */
    @Test @Config(sdk = 34, application = AnimitApp.class, qualifiers = "w884dp-h1000dp-xhdpi")
    public void unfolded() throws Exception {
        seed();
        MainActivity m = launch(MainActivity.class, null);
        shot(m, "12_unfolded_feed");
        tab(m, "设置");
        shot(m, "13_unfolded_settings");
    }

    /** Bottom navigation: every destination renders, and the feed keeps its content and position. */
    static void tabs(MainActivity m) throws Exception {
        View root = m.getWindow().getDecorView();
        m.onBackPressed(); // leave the viewer if the gesture run left it open
        settle(600);
        ViewGroup list = findList(root);
        int rows = ((android.widget.ListView) list).getAdapter().getCount();
        tab(m, "收藏");
        shot(m, "11_marked");
        check(findAny(root, "收藏 · "), "marked tab shows favourites");
        tab(m, "图流");
        check(((android.widget.ListView) list).getAdapter().getCount() == rows, "feed survives a visit to marked");
        tab(m, "沙龙"); shot(m, "05_theater");
        actionSheet(m);
        clickDesc(m, "手动开拍"); shot(m, "06_composer");
        check(findAny(root, "开拍一集") && find(root, "开拍一集") != null, "composer expands");
        tab(m, "实验室"); shot(m, "10_srlab");
        tab(m, "设置"); shot(m, "02_settings");
        settingsScroll(m);
        m.onBackPressed(); settle(600);
        check(findAny(root, "Animit Remote"), "back returns to the feed tab");
    }

    /** Scrolls the settings page in steps and exercises a toggle and the segmented control. */
    static void settingsScroll(MainActivity m) throws Exception {
        View root = m.getWindow().getDecorView();
        AnimitApp app = (AnimitApp) m.getApplication();
        boolean before = app.prefs.isAutoSaveOnMark();
        click(m, "收藏时自动存原图");
        check(app.prefs.isAutoSaveOnMark() != before, "settings toggle persists");
        click(m, "收藏时自动存原图");
        click(m, "强");
        check(app.prefs.getHapticLevel() == 2, "segmented control persists");
        android.widget.ScrollView sv = (android.widget.ScrollView) scrollerOf(find(root, "同步与服务器"));
        for (int i = 1; i <= 2; i++) {
            sv.scrollTo(0, i * (sv.getHeight() - 80));
            settle(200);
            shot(m, "02_settings_" + i);
        }
    }

    static View scrollerOf(View v) {
        while (!(v instanceof android.widget.ScrollView)) v = (View) v.getParent();
        return v;
    }

    /** Episode long-press opens our bottom sheet; delete needs a second tap; back closes it. */
    static void actionSheet(MainActivity m) throws Exception {
        View card = find(m.getWindow().getDecorView(), "镜像阶段");
        while (!card.isLongClickable()) card = (View) card.getParent();
        card.performLongClick();
        settle(900);
        android.app.Dialog d = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        check(d != null && d.isShowing(), "action sheet opens");
        View sheet = d.getWindow().getDecorView();
        TextView del = (TextView) find(sheet, "从服务器彻底删除");
        del.performClick();
        settle(200);
        check(d.isShowing() && del.getText().toString().startsWith("再点一次确认"), "delete asks twice");
        shot(sheet, "05b_action_sheet");
        d.onBackPressed();
        settle(700);
        check(!d.isShowing(), "back closes the sheet");
    }

    /** Marking may restyle the button and badge, but must never drop anything on top of the photo. */
    static void markStaysQuiet(MainActivity m) throws Exception {
        View root = m.getWindow().getDecorView();
        ViewGroup layer = (ViewGroup) findZoom(root).getParent().getParent();
        int children = layer.getChildCount();
        boolean wasMarked = find(root, "Marked") != null;
        click(m, "Mark");
        check(wasMarked != (find(root, "Marked") != null), "mark button toggles");
        check(layer.getChildCount() == children, "no overlay over the photo");
        shot(m, "04c_viewer_marked");
        click(m, "Mark"); // restore the seeded state
    }

    static void clickDesc(Activity a, String desc) throws Exception {
        View v = findDesc(a.getWindow().getDecorView(), desc);
        check(v != null, "button exists: " + desc);
        v.performClick();
        settle(700);
    }

    static View findDesc(View v, String desc) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (desc.contentEquals(String.valueOf(v.getContentDescription()))) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findDesc(g.getChildAt(i), desc);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** Drives real touch events through the Activity: swipe, interrupted swipe, drag-dismiss. */
    static void gestures(MainActivity m, ViewGroup list) throws Exception {
        View root = m.getWindow().getDecorView();
        ZoomImageView img = findZoom(root);
        float cx = root.getWidth() / 2f, cy = root.getHeight() / 2f;
        swipe(m, cx + 300, cy, cx - 300, cy);
        settle(700);
        check(find(root, "2/24") != null, "swipe turns the page");
        swipe(m, cx + 300, cy, cx - 300, cy);
        swipe(m, cx, cy, cx + 2, cy); // tap during the exit animation
        settle(900);
        shot(m, "04b_after_interrupt");
        check(findAny(root, "3/24"), "interrupted swipe still lands");
        check(img.getAlpha() == 1f && img.getTranslationX() == 0f && img.getScaleX() == 1f, "image restored");
        swipe(m, cx, cy - 300, cx, cy + 400);
        settle(900);
        check(!img.isShown(), "drag down dismisses");
        for (int r = 0; r < list.getChildCount(); r++) {
            ViewGroup row = (ViewGroup) list.getChildAt(r);
            for (int c = 0; c < row.getChildCount(); c++) check(row.getChildAt(c).getAlpha() == 1f, "cell visible again");
        }
    }

    static boolean findAny(View v, String text) {
        if (v instanceof TextView && ((TextView) v).getText().toString().contains(text)) return true;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) if (findAny(g.getChildAt(i), text)) return true;
        }
        return false;
    }

    static void sheetGestures(MainActivity m) throws Exception {
        View root = m.getWindow().getDecorView();
        TextView title = (TextView) find(root, "筛选与关键词搜索");
        int[] loc = new int[2];
        title.getLocationOnScreen(loc);
        float x = loc[0] + 40, y = loc[1] + 20;
        swipeSlow(m, x, y, x, y + 120);
        settle(700);
        View sheet = (View) title.getParent().getParent();
        check(title.isShown() && sheet.getTranslationY() == 0f, "small drag springs back");
        swipe(m, x, y, x, y + 900);
        settle(700);
        check(!title.isShown(), "drag down dismisses the sheet");
    }

    /** Same as swipe() but too slow to register as a fling. */
    static void swipeSlow(Activity a, float x0, float y0, float x1, float y1) {
        long t = android.os.SystemClock.uptimeMillis();
        for (int i = 0; i <= 8; i++) {
            float f = Math.min(1f, i / 7f);
            android.view.MotionEvent e = android.view.MotionEvent.obtain(t, t + i * 120,
                    i == 0 ? 0 : (i == 8 ? 1 : 2), x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, 0);
            a.dispatchTouchEvent(e);
            e.recycle();
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    static void swipe(Activity a, float x0, float y0, float x1, float y1) throws Exception {
        long t = android.os.SystemClock.uptimeMillis();
        for (int i = 0; i <= 8; i++) {
            int action = i == 0 ? 0 : (i == 8 ? 1 : 2);
            float f = Math.min(1f, i / 7f);
            android.view.MotionEvent e = android.view.MotionEvent.obtain(t, t + i * 8, action,
                    x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, 0);
            a.dispatchTouchEvent(e);
            e.recycle();
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
    }

    static ZoomImageView findZoom(View v) {
        if (v instanceof ZoomImageView) return (ZoomImageView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                ZoomImageView r = findZoom(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    static ViewGroup findList(View v) {
        if (v instanceof android.widget.ListView) return (ViewGroup) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                ViewGroup r = findList(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }
}
