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

    static void shot(Activity a, String name) {
        View v = a.getWindow().getDecorView();
        Bitmap b = Bitmap.createBitmap(v.getWidth(), v.getHeight(), Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(b));
        Bitmap small = Bitmap.createScaledBitmap(b, v.getWidth() / 2, v.getHeight() / 2, true);
        try (OutputStream o = new FileOutputStream(new File(OUT, name + ".png"))) {
            small.compress(Bitmap.CompressFormat.PNG, 100, o);
        } catch (IOException e) { throw new RuntimeException(e); }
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
        v.performClick();
        settle(700);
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
        click(m, "⚙"); shot(m, "02_settings");
        m.onBackPressed(); settle(600);
        click(m, "筛选"); shot(m, "03_filter");
        m.onBackPressed(); settle(600);
        ViewGroup list = findList(m.getWindow().getDecorView());
        if (list != null && list.getChildCount() > 0) {
            ((ViewGroup) list.getChildAt(0)).getChildAt(0).performClick();
            settle(900); shot(m, "04_viewer");
        }
        StoryTheaterActivity t = launch(StoryTheaterActivity.class, null);
        shot(t, "05_theater");
        click(t, "＋"); shot(t, "06_composer");
        StoryReaderActivity r = launch(StoryReaderActivity.class,
                new android.content.Intent().putExtra(StoryReaderActivity.EXTRA_EPISODE_ID, "ep0"));
        shot(r, "07_reader");
        for (int i = 0; i < 4; i++) click(r, "下一格");
        shot(r, "08_finale");
        shot(launch(WishlistActivity.class, null), "09_wishlist");
        shot(launch(SrLabActivity.class, null), "10_srlab");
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
