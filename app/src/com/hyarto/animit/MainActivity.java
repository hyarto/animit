package com.hyarto.animit;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {
    private static final int PREFETCH = 8, KEEP_BITMAPS = 90;
    private static final int BG = 0xFF0c0c11, SURFACE = 0xFF16161e, SURFACE2 = 0xFF22222d, ACCENT = 0xFFff6fa5, TEXT = 0xFFeeedf6, MUTED = 0xFF8b8ba3;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayList<Generator.Item> items = new ArrayList<>();
    private Schema schema; private Taste taste;
    private SharedPreferences prefs;
    private int modelIdx, styleIdx, cols;            // styleIdx 0 = random
    private Generator gen; private GenListener genLis;
    private boolean generating = false, failed = false;

    private FrameLayout rootFrame;
    private ListView list; private FeedAdapter adapter;
    private TextView status, modelChip, styleChip, tasteChip, layoutBtn;
    private LinearLayout setupPanel; private TextView setupText; private ProgressBar setupBar; private TextView setupBtn;
    private FrameLayout settingsLayer, viewerLayer; private LinearLayout settingsBody; private ScrollView settingsScroll;
    private AspectImageView viewerImg; private TextView viewerCap, viewerLike; private Generator.Item viewerItem;
    private final AtomicBoolean cancelDl = new AtomicBoolean(false), cancelTest = new AtomicBoolean(false);
    private boolean downloading = false, testing = false; private int testDone, testTotal;
    private final HashMap<String, String> mirrorErr = new HashMap<>();
    private ScaleGestureDetector pinch; private float pinchAcc = 1f;

    private float dp;
    private int dp(float v) { return Math.round(v * dp); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        prefs = getSharedPreferences("animit", MODE_PRIVATE);
        modelIdx = Math.min(prefs.getInt("model", 0), ModelStore.ALL.length - 1);
        styleIdx = prefs.getInt("style", 0);
        cols = Math.max(1, Math.min(3, prefs.getInt("cols", 2)));
        try { schema = new Schema(readAsset("attributes-anime.json")); } catch (Exception e) { throw new RuntimeException(e); }
        taste = new Taste(schema, prefs);
        if (styleIdx > schema.styles().length) styleIdx = 0;
        getWindow().setStatusBarColor(BG); getWindow().setNavigationBarColor(BG);
        pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { pinchAcc = 1f; return true; }
            @Override public boolean onScale(ScaleGestureDetector d) { pinchAcc *= d.getScaleFactor(); return true; }
            @Override public void onScaleEnd(ScaleGestureDetector d) {
                if (pinchAcc < 0.82f && cols < 3) setCols(cols + 1); else if (pinchAcc > 1.22f && cols > 1) setCols(cols - 1);
            }
        });
        buildUi();
        startOrSetup();
    }

    private String readAsset(String n) throws Exception {
        try (InputStream is = getAssets().open(n)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int k; while ((k = is.read(buf)) > 0) bo.write(buf, 0, k);
            return bo.toString("UTF-8");
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (viewerLayer.getVisibility() != View.VISIBLE && settingsLayer.getVisibility() != View.VISIBLE) pinch.onTouchEvent(ev);
        return super.dispatchTouchEvent(ev);
    }

    // ---------------------------------------------------------------- small view helpers
    private GradientDrawable rounded(int color, float r) { GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(r)); return g; }

    private TextView tv(String t, float sp, int color) { TextView x = new TextView(this); x.setText(t); x.setTextSize(sp); x.setTextColor(color); return x; }

    private TextView pill(String t, int bg, int fg, Runnable r) {
        TextView x = tv(t, 13, fg); x.setGravity(Gravity.CENTER); x.setBackground(rounded(bg, 20)); x.setPadding(dp(16), dp(9), dp(16), dp(9));
        if (r != null) x.setOnClickListener(v -> r.run());
        return x;
    }

    private void roundClip(View v, float r) {
        v.setOutlineProvider(new ViewOutlineProvider() { @Override public void getOutline(View x, Outline o) { o.setRoundRect(0, 0, x.getWidth(), x.getHeight(), dp(r)); } });
        v.setClipToOutline(true);
    }

    private LinearLayout.LayoutParams lp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h); p.setMargins(dp(l), dp(t), dp(r), dp(b)); return p;
    }

    // ---------------------------------------------------------------- UI
    private void buildUi() {
        rootFrame = new FrameLayout(this); rootFrame.setBackgroundColor(BG); rootFrame.setFitsSystemWindows(true);
        LinearLayout col = new LinearLayout(this); col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this); bar.setGravity(Gravity.CENTER_VERTICAL); bar.setPadding(dp(16), dp(8), dp(10), dp(2));
        TextView title = tv("Animit", 24, TEXT); title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD)); title.setLetterSpacing(0.02f);
        TextView dot = tv("\u2022", 24, ACCENT); dot.setPadding(dp(2), 0, 0, 0);
        bar.addView(title); bar.addView(dot);
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        layoutBtn = pill("", SURFACE2, TEXT, () -> setCols(cols % 3 + 1)); layoutBtn.setTextSize(13);
        bar.addView(layoutBtn, lp(-2, dp(36), 0, 0, 8, 0));
        TextView gear = pill("\u2699", SURFACE2, TEXT, this::showSettings); gear.setTextSize(17); gear.setPadding(dp(13), dp(4), dp(13), dp(4));
        bar.addView(gear, lp(-2, dp(36), 0, 0, 4, 0));
        col.addView(bar);

        HorizontalScrollView hs = new HorizontalScrollView(this); hs.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this); chips.setPadding(dp(12), dp(6), dp(12), dp(6)); chips.setGravity(Gravity.CENTER_VERTICAL);
        modelChip = pill("", SURFACE, TEXT, this::chooseModel); styleChip = pill("", SURFACE, TEXT, this::chooseStyle); tasteChip = pill("", SURFACE, ACCENT, this::showSettings);
        for (TextView c : new TextView[]{modelChip, styleChip, tasteChip}) { c.setTextSize(12); c.setPadding(dp(13), dp(6), dp(13), dp(6)); chips.addView(c, lp(-2, -2, 0, 0, 8, 0)); }
        hs.addView(chips); col.addView(hs);

        status = tv("", 10.5f, MUTED); status.setPadding(dp(16), 0, dp(16), dp(4)); status.setSingleLine(true); status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(status);

        FrameLayout body = new FrameLayout(this);
        list = new ListView(this); list.setDivider(null); list.setBackgroundColor(BG); list.setSelector(android.R.color.transparent); list.setVerticalScrollBarEnabled(false);
        list.setClipToPadding(false); list.setPadding(dp(6), dp(2), dp(6), dp(24));
        adapter = new FeedAdapter(); list.setAdapter(adapter);
        body.addView(list, new FrameLayout.LayoutParams(-1, -1));

        setupPanel = new LinearLayout(this); setupPanel.setOrientation(LinearLayout.VERTICAL); setupPanel.setGravity(Gravity.CENTER);
        setupPanel.setBackgroundColor(BG); setupPanel.setPadding(dp(28), dp(28), dp(28), dp(28)); setupPanel.setClickable(true);
        setupText = tv("", 15, TEXT); setupText.setGravity(Gravity.CENTER);
        setupBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); setupBar.setMax(1000);
        setupBtn = pill("Download", ACCENT, Color.WHITE, null); setupBtn.setTextSize(15);
        TextView setupSet = pill("Settings \u00b7 download mirror", SURFACE2, TEXT, this::showSettings);
        setupPanel.addView(setupText, new LinearLayout.LayoutParams(-1, -2));
        setupPanel.addView(setupBar, lp(-1, dp(10), 0, 18, 0, 18));
        setupPanel.addView(setupBtn, lp(-2, -2, 0, 0, 0, 10));
        setupPanel.addView(setupSet, lp(-2, -2, 0, 0, 0, 0));
        body.addView(setupPanel, new FrameLayout.LayoutParams(-1, -1));
        col.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        rootFrame.addView(col, new FrameLayout.LayoutParams(-1, -1));

        buildViewer(); buildSettingsLayer();
        setContentView(rootFrame);
        refreshChips();
    }

    private void refreshChips() {
        modelChip.setText("\u25c8 " + ModelStore.ALL[modelIdx].label.split(" \u00b7 ")[0]);
        styleChip.setText(styleIdx == 0 ? "\u2726 any style" : "\u2726 " + schema.styles()[styleIdx - 1].replace('_', ' '));
        int n = taste.likes();
        tasteChip.setText(!taste.enabled() ? "\u2661 taste off" : n == 0 ? "\u2661 like to teach me" : "\u2665 " + n + (taste.active() ? " \u00b7 learning" : " likes"));
        layoutBtn.setText("\u25a6  x" + cols);
    }

    private void setCols(int c) {
        if (c == cols) return;
        int first = list.getFirstVisiblePosition() * cols;
        cols = c; prefs.edit().putInt("cols", c).apply(); refreshChips();
        adapter = new FeedAdapter(); list.setAdapter(adapter); list.setSelection(first / cols);
        if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings();
    }

    private void chooseModel() {
        String[] names = new String[ModelStore.ALL.length];
        for (int i = 0; i < names.length; i++) names[i] = ModelStore.ALL[i].label + (ModelStore.ready(this, ModelStore.ALL[i]) ? "" : "  (download)");
        new AlertDialog.Builder(this).setTitle("Model").setSingleChoiceItems(names, modelIdx, (d, w) -> { d.dismiss(); selectModel(w); }).show();
    }

    private void selectModel(int w) {
        if (w == modelIdx) return;
        modelIdx = w; prefs.edit().putInt("model", w).apply(); refreshChips(); startOrSetup();
    }

    private void chooseStyle() {
        String[] st = schema.styles(); String[] names = new String[st.length + 1];
        names[0] = "Any style (random)"; for (int i = 0; i < st.length; i++) names[i + 1] = st[i].replace('_', ' ');
        new AlertDialog.Builder(this).setTitle("Style").setSingleChoiceItems(names, styleIdx, (d, w) -> {
            d.dismiss();
            if (w != styleIdx) { styleIdx = w; prefs.edit().putInt("style", w).apply(); refreshChips(); startOrSetup(); if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings(); }
        }).show();
    }

    // ---------------------------------------------------------------- generator / setup flow
    private void stopGenerator() {
        if (genLis != null) genLis.dead = true;
        if (gen != null) gen.shutdown();
    }

    private void startOrSetup() {
        ModelStore.Spec spec = ModelStore.ALL[modelIdx];
        stopGenerator();
        items.clear(); adapter.notifyDataSetChanged(); failed = false; status.setTextColor(MUTED);
        if (!ModelStore.ready(this, spec)) {
            generating = false; gen = null; genLis = null; adapter.notifyDataSetChanged();
            showSetup(spec);
            return;
        }
        setupPanel.setVisibility(View.GONE);
        generating = true;
        genLis = new GenListener();
        gen = new Generator(this, spec, schema, taste, styleIdx, genLis, gen);
        gen.start(); gen.want(PREFETCH);
        list.setSelection(0);
    }

    private void showSetup(ModelStore.Spec spec) {
        setupPanel.setVisibility(View.VISIBLE);
        status.setText("");
        long mb = spec.totalBytes() / 1048576;
        setupText.setText("Animit needs the " + spec.label.split(" \u00b7 ")[0] + " NPU model (\u2248" + mb + " MB, one-time download from the Legit-DiT-LiteRT prerelease).\n\n"
                + "Qualcomm Snapdragon 8 Gen 3 (Hexagon V75) required.\nMirror: " + Mirrors.label(prefs) + "\nYou can also adb-push the files to:\n" + ModelStore.dir(this));
        setupBar.setProgress(0);
        setupBtn.setEnabled(!downloading);
        setupBtn.setText(downloading ? "Downloading\u2026" : "Download " + spec.label.split(" \u00b7 ")[0]);
        setupBtn.setOnClickListener(v -> startDownload(spec));
    }

    private void startDownload(ModelStore.Spec spec) {
        if (downloading) return;
        downloading = true; cancelDl.set(false); setupBtn.setEnabled(false); setupBtn.setText("Downloading\u2026");
        new Thread(() -> {
            try {
                if (Mirrors.mode(prefs).equals("auto") && !Mirrors.tested(prefs)) {
                    ui.post(() -> setupText.setText("Testing download mirrors\u2026"));
                    Mirrors.test(prefs, ModelStore.BASE + ModelStore.CFG6.cond.name, (r, d, t) -> ui.post(() ->
                            setupText.setText("Testing download mirrors\u2026 " + d + "/" + t + "\n" + Mirrors.name(r.prefix) + (r.err == null ? String.format("  %.0f KB/s", r.kbps) : "  \u2715"))), cancelDl);
                }
                List<String> cands = Mirrors.candidates(prefs);
                ModelStore.download(this, spec, cands, (done, total) -> ui.post(() -> {
                    setupBar.setProgress((int) (done * 1000 / total));
                    setupText.setText(String.format("Downloading %s\n%d / %d MB\nvia %s", spec.label.split(" \u00b7 ")[0], done >> 20, total >> 20, Mirrors.name(cands.get(0))));
                }), cancelDl);
                ui.post(() -> { downloading = false; startOrSetup(); });
            } catch (Exception e) {
                ui.post(() -> { downloading = false; showSetup(spec); setupText.append("\n\nDownload failed: " + e.getMessage() + "\n(tap to retry/resume, or pick another mirror in Settings)"); });
            }
        }, "animit-dl").start();
    }

    private final class GenListener implements Generator.Listener {
        volatile boolean dead;
        @Override public void onStatus(String s) { ui.post(() -> { if (!dead) status.setText(s); }); }
        @Override public void onItem(Generator.Item it) {
            ui.post(() -> {
                if (dead) return;
                items.add(it);
                int old = items.size() - 1 - KEEP_BITMAPS; if (old >= 0) items.get(old).bmp = null;
                status.setText(it.info);
                adapter.notifyDataSetChanged();
            });
        }
        @Override public void onError(String e) {
            ui.post(() -> { if (dead) return; failed = true; generating = false; status.setTextColor(0xFFff6b6b); status.setText(e); adapter.notifyDataSetChanged(); });
        }
    }

    @Override protected void onStart() { super.onStart(); if (gen != null) gen.pause(false); }
    @Override protected void onStop() { super.onStop(); if (gen != null) gen.pause(true); }
    @Override protected void onDestroy() { super.onDestroy(); cancelDl.set(true); cancelTest.set(true); stopGenerator(); }

    @Override public void onBackPressed() {
        if (viewerLayer.getVisibility() == View.VISIBLE) viewerLayer.setVisibility(View.GONE);
        else if (settingsLayer.getVisibility() == View.VISIBLE) settingsLayer.setVisibility(View.GONE);
        else super.onBackPressed();
    }

    // ---------------------------------------------------------------- likes / saving
    private void toggleLike(Generator.Item it) {
        it.liked = !it.liked;
        taste.like(it.g, it.l, it.liked);
        refreshChips();
        if (it.liked && taste.enabled() && taste.likes() == 2) Toast.makeText(this, "Learning your taste \u2014 new images will lean towards what you like", Toast.LENGTH_SHORT).show();
        adapter.notifyDataSetChanged();
        if (viewerItem == it) viewerLike.setText(it.liked ? "\u2665  Liked" : "\u2661  Like");
    }

    private void save(Generator.Item it) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Images.Media.DISPLAY_NAME, "animit_" + it.seed + ".jpg");
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Animit");
            Uri u = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            try (InputStream is = new FileInputStream(it.file); OutputStream os = getContentResolver().openOutputStream(u)) {
                byte[] buf = new byte[1 << 16]; int k; while ((k = is.read(buf)) > 0) os.write(buf, 0, k);
            }
            Toast.makeText(this, "Saved to Pictures/Animit", Toast.LENGTH_SHORT).show();
        } catch (Exception e) { Toast.makeText(this, "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show(); }
    }

    private Bitmap bitmapOf(Generator.Item it) { return it.bmp != null ? it.bmp : BitmapFactory.decodeFile(it.file.getPath()); }

    // ---------------------------------------------------------------- feed (rows of 1..3 cells)
    private final class FeedAdapter extends BaseAdapter {
        final int c = cols;
        private int total() { return items.size() + (generating ? c : 0); }
        @Override public int getCount() { return (total() + c - 1) / c; }
        @Override public Object getItem(int i) { return null; }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int pos, View cv, ViewGroup parent) {
            if (gen != null) gen.want(pos * c + c + PREFETCH);
            Row r;
            if (cv == null) { r = new Row(c); cv = r.root; cv.setTag(r); } else r = (Row) cv.getTag();
            for (int k = 0; k < c; k++) {
                int idx = pos * c + k;
                r.cells[k].bind(idx < items.size() ? items.get(idx) : null, idx < total());
            }
            return cv;
        }
    }

    private final class Row {
        final LinearLayout root; final Cell[] cells;
        Row(int c) {
            root = new LinearLayout(MainActivity.this); root.setOrientation(LinearLayout.HORIZONTAL); root.setBaselineAligned(false);
            cells = new Cell[c];
            for (int k = 0; k < c; k++) {
                cells[k] = new Cell(c);
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1); p.setMargins(dp(5), dp(5), dp(5), dp(5)); p.gravity = Gravity.TOP;
                root.addView(cells[k].root, p);
            }
            root.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, -2));
        }
    }

    private final class Cell {
        final LinearLayout root; final FrameLayout frame; final AspectImageView img; final TextView heart, cap, info, save;
        final View captionBox; final int c; boolean skeleton = true; ObjectAnimator pulse; long lastTap;
        Generator.Item cur;

        Cell(int c) {
            this.c = c;
            root = new LinearLayout(MainActivity.this); root.setOrientation(LinearLayout.VERTICAL);
            root.setBackground(rounded(SURFACE, c == 1 ? 18 : c == 2 ? 14 : 10)); roundClip(root, c == 1 ? 18 : c == 2 ? 14 : 10);
            frame = new FrameLayout(MainActivity.this);
            img = new AspectImageView(MainActivity.this); frame.addView(img, new FrameLayout.LayoutParams(-1, -2));
            int hs = c == 3 ? 30 : 38;
            heart = tv("\u2661", c == 3 ? 15 : 19, Color.WHITE); heart.setGravity(Gravity.CENTER); heart.setBackground(rounded(0x66000000, hs / 2f));
            FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(dp(hs), dp(hs), Gravity.BOTTOM | Gravity.END); hp.setMargins(0, 0, dp(8), dp(8));
            frame.addView(heart, hp);
            root.addView(frame, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout box = new LinearLayout(MainActivity.this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(dp(14), dp(10), dp(8), dp(10));
            cap = tv("", c == 1 ? 13 : 11, TEXT); info = tv("", 10, MUTED); info.setPadding(0, dp(3), 0, 0);
            LinearLayout row = new LinearLayout(MainActivity.this); row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout txt = new LinearLayout(MainActivity.this); txt.setOrientation(LinearLayout.VERTICAL); txt.addView(cap); txt.addView(info);
            row.addView(txt, new LinearLayout.LayoutParams(0, -2, 1));
            save = tv("Save", 13, MUTED); save.setPadding(dp(12), dp(8), dp(12), dp(8)); row.addView(save);
            box.addView(row); captionBox = box;
            root.addView(box, new LinearLayout.LayoutParams(-1, -2));
            captionBox.setVisibility(c == 1 ? View.VISIBLE : View.GONE);

            img.setOnClickListener(v -> {
                if (cur == null) return;
                long now = System.currentTimeMillis();
                if (now - lastTap < 320) { lastTap = 0; if (!cur.liked) { toggleLike(cur); } pop(heart); }
                else { lastTap = now; final Generator.Item it = cur; ui.postDelayed(() -> { if (lastTap != 0 && cur == it && System.currentTimeMillis() - lastTap >= 300) { lastTap = 0; openViewer(it); } }, 330); }
            });
            heart.setOnClickListener(v -> { if (cur != null) { toggleLike(cur); pop(heart); } });
        }

        void pop(View v) { v.animate().cancel(); v.animate().scaleX(1.35f).scaleY(1.35f).setDuration(110).withEndAction(() -> v.animate().scaleX(1f).scaleY(1f).setDuration(120)); }

        void bind(Generator.Item it, boolean visible) {
            root.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
            cur = it;
            if (!visible) return;
            if (it == null) {      // skeleton
                if (!skeleton || pulse == null) {
                    img.setImageDrawable(null); img.setBackgroundColor(SURFACE2); img.setRatio(1.5f); heart.setVisibility(View.GONE); captionBox.setVisibility(View.GONE);
                    if (pulse != null) pulse.cancel();
                    pulse = ObjectAnimator.ofFloat(frame, "alpha", 0.35f, 0.85f); pulse.setDuration(900); pulse.setRepeatCount(ObjectAnimator.INFINITE); pulse.setRepeatMode(ObjectAnimator.REVERSE); pulse.start();
                    skeleton = true;
                }
                return;
            }
            boolean reveal = skeleton;
            if (pulse != null) { pulse.cancel(); pulse = null; }
            skeleton = false; heart.setVisibility(View.VISIBLE); img.setBackground(null);
            captionBox.setVisibility(c == 1 ? View.VISIBLE : View.GONE);
            Bitmap bmp = bitmapOf(it);
            if (bmp != null) { img.setRatio((float) bmp.getHeight() / bmp.getWidth()); img.setImageBitmap(bmp); }
            frame.setAlpha(reveal ? 0f : 1f); if (reveal) frame.animate().alpha(1f).setDuration(280);
            heart.setText(it.liked ? "\u2665" : "\u2661"); heart.setTextColor(it.liked ? ACCENT : Color.WHITE);
            if (c == 1) {
                cap.setText(it.caption); info.setText(it.info);
                save.setOnClickListener(v -> save(it));
            }
        }
    }

    // ---------------------------------------------------------------- full-screen viewer
    private void buildViewer() {
        viewerLayer = new FrameLayout(this); viewerLayer.setBackgroundColor(0xF2050508); viewerLayer.setVisibility(View.GONE); viewerLayer.setClickable(true);
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setGravity(Gravity.CENTER); box.setPadding(dp(14), dp(14), dp(14), dp(14));
        viewerImg = new AspectImageView(this); roundClip(viewerImg, 16);
        viewerImg.setOnClickListener(v -> { if (viewerItem != null && !viewerItem.liked) { toggleLike(viewerItem); } });
        box.addView(viewerImg, new LinearLayout.LayoutParams(-1, -2));
        viewerCap = tv("", 13, TEXT); viewerCap.setGravity(Gravity.CENTER); viewerCap.setPadding(dp(8), dp(14), dp(8), dp(12));
        box.addView(viewerCap);
        LinearLayout btns = new LinearLayout(this); btns.setGravity(Gravity.CENTER);
        viewerLike = pill("\u2661  Like", SURFACE2, ACCENT, () -> { if (viewerItem != null) toggleLike(viewerItem); });
        TextView sv = pill("Save", SURFACE2, TEXT, () -> { if (viewerItem != null) save(viewerItem); });
        TextView cl = pill("Close", SURFACE2, MUTED, () -> viewerLayer.setVisibility(View.GONE));
        btns.addView(viewerLike, lp(-2, -2, 4, 0, 4, 0)); btns.addView(sv, lp(-2, -2, 4, 0, 4, 0)); btns.addView(cl, lp(-2, -2, 4, 0, 4, 0));
        box.addView(btns);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        viewerLayer.addView(box, bp);
        viewerLayer.setOnClickListener(v -> viewerLayer.setVisibility(View.GONE));
        rootFrame.addView(viewerLayer, new FrameLayout.LayoutParams(-1, -1));
    }

    private void openViewer(Generator.Item it) {
        viewerItem = it;
        Bitmap b = bitmapOf(it); if (b == null) return;
        viewerImg.setRatio((float) b.getHeight() / b.getWidth());
        // keep it fully on screen: limit the width so that the image height <= ~68 % of the window
        int maxH = (int) (rootFrame.getHeight() * 0.68f), w = rootFrame.getWidth() - dp(28);
        int wanted = Math.min(w, (int) (maxH / ((float) b.getHeight() / b.getWidth())));
        viewerImg.setFixedWidth(wanted);
        viewerImg.setImageBitmap(b);
        viewerCap.setText(it.caption + "\n\n" + it.info);
        viewerLike.setText(it.liked ? "\u2665  Liked" : "\u2661  Like");
        viewerLayer.setVisibility(View.VISIBLE);
    }

    // ---------------------------------------------------------------- settings
    private void buildSettingsLayer() {
        settingsLayer = new FrameLayout(this); settingsLayer.setBackgroundColor(BG); settingsLayer.setVisibility(View.GONE); settingsLayer.setClickable(true);
        LinearLayout col = new LinearLayout(this); col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar = new LinearLayout(this); bar.setGravity(Gravity.CENTER_VERTICAL); bar.setPadding(dp(18), dp(10), dp(10), dp(6));
        TextView t = tv("Settings", 22, TEXT); t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        bar.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(pill("Done", ACCENT, Color.WHITE, () -> settingsLayer.setVisibility(View.GONE)));
        col.addView(bar);
        settingsScroll = new ScrollView(this); settingsScroll.setVerticalScrollBarEnabled(false);
        settingsBody = new LinearLayout(this); settingsBody.setOrientation(LinearLayout.VERTICAL); settingsBody.setPadding(dp(14), dp(6), dp(14), dp(40));
        settingsScroll.addView(settingsBody);
        col.addView(settingsScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        settingsLayer.addView(col, new FrameLayout.LayoutParams(-1, -1));
        rootFrame.addView(settingsLayer, new FrameLayout.LayoutParams(-1, -1));
    }

    private void showSettings() { settingsLayer.setVisibility(View.VISIBLE); renderSettings(); }

    private LinearLayout card(String title, String sub) {
        LinearLayout c = new LinearLayout(this); c.setOrientation(LinearLayout.VERTICAL); c.setBackground(rounded(SURFACE, 18)); c.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView t = tv(title, 15, TEXT); t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD)); c.addView(t);
        if (sub != null) { TextView s = tv(sub, 12, MUTED); s.setPadding(0, dp(3), 0, dp(8)); c.addView(s); }
        settingsBody.addView(c, lp(-1, -2, 0, 6, 0, 6));
        return c;
    }

    private TextView optionRow(boolean on, String text, String right, Runnable r) {
        TextView x = tv((on ? "\u25c9  " : "\u25cb  ") + text + (right == null ? "" : "   " + right), 13.5f, on ? TEXT : 0xFFb5b5c8);
        x.setPadding(dp(4), dp(9), dp(4), dp(9)); if (r != null) x.setOnClickListener(v -> r.run());
        return x;
    }

    private void renderSettings() {
        final int y = settingsScroll.getScrollY();
        settingsBody.removeAllViews();

        // --- model / style
        LinearLayout m = card("Model", "Both run fully on the Hexagon NPU (DiT + TAEF2 VAE).");
        for (int i = 0; i < ModelStore.ALL.length; i++) {
            final int k = i; ModelStore.Spec s = ModelStore.ALL[i];
            m.addView(optionRow(i == modelIdx, s.label, ModelStore.ready(this, s) ? null : "\u2193 " + (s.totalBytes() >> 20) + " MB", () -> { selectModel(k); renderSettings(); }));
        }
        m.addView(optionRow(false, "Style: " + (styleIdx == 0 ? "any (random)" : schema.styles()[styleIdx - 1].replace('_', ' ')), "change", this::chooseStyle));

        // --- layout
        LinearLayout l = card("Feed layout", "Columns of the feed. You can also pinch the feed in / out.");
        LinearLayout seg = new LinearLayout(this);
        for (int i = 1; i <= 3; i++) { final int k = i; seg.addView(pill("x" + i, cols == i ? ACCENT : SURFACE2, cols == i ? Color.WHITE : TEXT, () -> setCols(k)), lp(0, -2, 0, 0, 8, 0)); ((LinearLayout.LayoutParams) seg.getChildAt(i - 1).getLayoutParams()).weight = 1; }
        l.addView(seg);

        // --- taste
        LinearLayout t = card("Taste learning", "Tap \u2665 (or double-tap an image) to like it. The feed then leans towards the attributes you like; 25 % stays random.");
        Switch sw = new Switch(this); sw.setText("Learn from my likes"); sw.setTextColor(TEXT); sw.setTextSize(13.5f); sw.setChecked(taste.enabled());
        sw.setOnCheckedChangeListener((b, on) -> { taste.setEnabled(on); refreshChips(); renderSettings(); });
        t.addView(sw);
        String sum = taste.summary(10);
        TextView st = tv(taste.likes() + " likes" + (sum.isEmpty() ? "" : "\nFavourites: " + sum), 12, MUTED); st.setPadding(0, dp(8), 0, dp(8)); t.addView(st);
        t.addView(pill("Clear learned preferences", SURFACE2, 0xFFff8a8a, () -> new AlertDialog.Builder(this).setTitle("Clear preferences?")
                .setMessage("This forgets everything learned from your likes.").setNegativeButton("Cancel", null)
                .setPositiveButton("Clear", (d, w) -> { taste.clear(); for (Generator.Item it : items) it.liked = false; refreshChips(); adapter.notifyDataSetChanged(); renderSettings(); }).show()));

        // --- mirrors
        LinearLayout mi = card("Download mirror", "GitHub accelerators (gh-proxy style) for the model download. \"Auto\" uses the fastest measured one and falls back to the others.");
        final JSONObject sp = Mirrors.speeds(prefs); String mode = Mirrors.mode(prefs);
        mi.addView(pill(testing ? "Testing\u2026 " + testDone + "/" + testTotal + "  (tap to stop)" : "Test speed", testing ? SURFACE2 : ACCENT, Color.WHITE, () -> { if (testing) cancelTest.set(true); else runMirrorTest(); }));
        mi.addView(optionRow(mode.equals("auto"), "Auto (fastest)", Mirrors.tested(prefs) ? "\u2192 " + Mirrors.name(Mirrors.candidates(prefs).get(0)) : "not tested", () -> { prefs.edit().putString("mirror", "auto").apply(); renderSettings(); }));
        ArrayList<String> all = new ArrayList<>(); all.add(Mirrors.DIRECT); for (String x : Mirrors.LIST) all.add(x);
        all.sort((a, b) -> Double.compare(sp.optDouble(b, -1), sp.optDouble(a, -1)));
        for (String p : all) {
            double v = sp.optDouble(p, -1); String right = v < 0 ? "" : v == 0 ? "\u2715 " + (mirrorErr.containsKey(p) ? mirrorErr.get(p) : "failed") : String.format("%.0f KB/s", v);
            mi.addView(optionRow(mode.equals(p.isEmpty() ? "direct" : p), Mirrors.name(p), right, () -> { prefs.edit().putString("mirror", p.isEmpty() ? "direct" : p).apply(); renderSettings(); }));
        }

        // --- about
        LinearLayout ab = card("About", null);
        TextView a = tv("Animit 0.2 \u00b7 on-device anime feed\nDiT: Oleander student (QNN HTP V75, fp16)   VAE: TAEF2 decoder on NPU (~3 ms)\nModels \u00b7 Legit-DiT-LiteRT prerelease\nSource \u00b7 github.com/hyarto/animit", 12, MUTED);
        ab.addView(a);
        settingsScroll.post(() -> settingsScroll.scrollTo(0, y));
    }

    private void runMirrorTest() {
        testing = true; testDone = 0; testTotal = Mirrors.LIST.length + 1; cancelTest.set(false); mirrorErr.clear(); renderSettings();
        new Thread(() -> {
            Mirrors.test(prefs, ModelStore.BASE + ModelStore.CFG6.cond.name, (r, d, t) -> ui.post(() -> {
                testDone = d; testTotal = t; if (r.err != null) mirrorErr.put(r.prefix, r.err);
                if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings();
            }), cancelTest);
            ui.post(() -> { testing = false; if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings(); if (setupPanel.getVisibility() == View.VISIBLE && !downloading) showSetup(ModelStore.ALL[modelIdx]); });
        }, "animit-mirror").start();
    }
}
