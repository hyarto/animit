package com.hyarto.animit;

import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.graphics.LinearGradient;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.RippleDrawable;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.ImageView;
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
    private static final int BG = 0xFF0c0c11, SURFACE = 0xFF16161e, SURFACE2 = 0xFF22222d, ACCENT = 0xFFff6fa5, ACCENT2 = 0xFF8f7bff, TEXT = 0xFFeeedf6, MUTED = 0xFF8b8ba3;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayList<Generator.Item> items = new ArrayList<>();
    private ModelStore.Feed feed;
    private Schema schema; private Taste taste;
    private SharedPreferences prefs;
    private int modelIdx, styleIdx, cols;            // styleIdx 0 = random
    private boolean vaeGan = false;
    private Generator gen; private GenListener genLis;
    private boolean generating = false, failed = false;

    private FrameLayout rootFrame;
    private ListView list; private FeedAdapter adapter;
    private TextView status, feedChip, modelChip, vaeChip, styleChip, poseChip, tasteChip, layoutBtn, titleView, subView; private PulseDot statusDot;
    private int legitPoseMode, portraitPoseMode, portraitSrMode; private boolean legitRounder, legitCoherent, portraitInDistRepose;
    private LegRig.Spec customPose;
    private PortraitRig.Spec customPortraitPose;
    private TextView viewerRepose;
    private final ExecutorService decodePool = Executors.newFixedThreadPool(2);
    private static final Object PLACEHOLDER = new Object();
    private LinearLayout setupPanel; private TextView setupText; private GradientBar setupBar; private TextView setupBtn; private OrbView orb;
    private FrameLayout settingsLayer, viewerLayer; private LinearLayout settingsBody; private ScrollView settingsScroll;
    private LinearLayout viewerBox; private float dragY0; private boolean dragging, dragActive; private AspectImageView viewerImg; private TextView viewerCap, viewerLike; private Generator.Item viewerItem;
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
        cols = Math.max(1, Math.min(3, prefs.getInt("cols", 2)));
        legitPoseMode = prefs.getInt("legit_pose_mode", 0);
        legitRounder = prefs.getBoolean("legit_rig_rounder", true);
        legitCoherent = prefs.getBoolean("legit_coherent", false);
        customPose = new LegRig.Spec(prefs.getInt("lp_pose", 0), prefs.getInt("lp_build", 1), prefs.getInt("lp_shoe", 0),
                prefs.getInt("lp_yaw", 0), prefs.getInt("lp_pitch", 0), 0, legitRounder);
        portraitPoseMode = prefs.getInt("portrait_pose_mode", 0);
        portraitInDistRepose = prefs.getBoolean("portrait_indist_repose", false);
        portraitSrMode = prefs.getInt("portrait_sr_mode", 0);
        customPortraitPose = new PortraitRig.Spec(prefs.getInt("pp_hy", 0), prefs.getInt("pp_hp", 0), prefs.getInt("pp_hr", 0),
                prefs.getInt("pp_ty", 0), prefs.getInt("pp_st", 0), prefs.getInt("pp_arm", 0), prefs.getBoolean("pp_mir", false),
                prefs.getFloat("pp_hx", 0.50f), prefs.getFloat("pp_hyf", 0.28f), prefs.getFloat("pp_sc", 0.150f));
        loadFeedState(ModelStore.feedById(prefs.getString("feed", "anime")));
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

    private String modelPrefKey(ModelStore.Feed f) { return "anime".equals(f.id) ? "model" : "model_" + f.id; }
    private String stylePrefKey(ModelStore.Feed f) { return "anime".equals(f.id) ? "style" : "style_" + f.id; }

    private void loadFeedState(ModelStore.Feed f) {
        feed = f;
        modelIdx = Math.max(0, Math.min(prefs.getInt(modelPrefKey(f), 0), f.specs.length - 1));
        styleIdx = prefs.getInt(stylePrefKey(f), 0);
        vaeGan = f.hasGanVae() && prefs.getBoolean("vae_gan_" + f.id, true);
        try {
            schema = new Schema(readAsset(f.attrAsset), f.styleField);
            if ("legit".equals(f.id)) schema.loadRecipes(readAssetBytes("recipes-legit.bin"));
            if ("portrait".equals(f.id)) PortraitRig.loadBank(readAssetBytes("portrait-poses.bin"));
        } catch (Exception e) { throw new RuntimeException(e); }
        taste = new Taste(schema, prefs, f.id);
        if (!schema.hasStyles() || styleIdx > schema.styles().length) styleIdx = 0;
    }

    private byte[] readAssetBytes(String n) throws Exception {
        try (InputStream is = getAssets().open(n)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int k; while ((k = is.read(buf)) > 0) bo.write(buf, 0, k);
            return bo.toByteArray();
        }
    }

    private String readAsset(String n) throws Exception {
        try (InputStream is = getAssets().open(n)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int k; while ((k = is.read(buf)) > 0) bo.write(buf, 0, k);
            return bo.toString("UTF-8");
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (viewerLayer.getVisibility() == View.VISIBLE) { if (viewerDrag(ev)) return true; }
        else if (settingsLayer.getVisibility() != View.VISIBLE) pinch.onTouchEvent(ev);
        return super.dispatchTouchEvent(ev);
    }

    // ---------------------------------------------------------------- small view helpers
    private GradientDrawable rounded(int color, float r) { GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(r)); return g; }

    private TextView tv(String t, float sp, int color) { TextView x = new TextView(this); x.setText(t); x.setTextSize(sp); x.setTextColor(color); return x; }

    private GradientDrawable gradient(float r, int... colors) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors); g.setCornerRadius(dp(r)); return g;
    }

    private Drawable ripple(Drawable bg, float r) { return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, rounded(Color.WHITE, r)); }

    /** Springy press feedback (scale down on touch, overshoot back on release). Does not consume the touch. */
    private void pressable(View v) {
        v.setOnTouchListener((x, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: x.animate().cancel(); x.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).setInterpolator(new DecelerateInterpolator()).start(); break;
                case MotionEvent.ACTION_UP: case MotionEvent.ACTION_CANCEL: x.animate().cancel(); x.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(new OvershootInterpolator(3f)).start(); break;
                default: break;
            }
            return false;
        });
    }

    private TextView pill(String t, int bg, int fg, Runnable r) {
        TextView x = tv(t, 13, fg); x.setGravity(Gravity.CENTER);
        Drawable d = bg == ACCENT ? gradient(22, ACCENT, ACCENT2) : rounded(bg, 22);
        x.setBackground(ripple(d, 22)); x.setPadding(dp(16), dp(9), dp(16), dp(9));
        if (r != null) x.setOnClickListener(v -> r.run());
        pressable(x);
        return x;
    }

    /** Fade + rise-in used for the staggered intro of the header. */
    private void intro(View v, long delay) {
        v.setAlpha(0f); v.setTranslationY(dp(-12));
        v.animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(420).setInterpolator(new DecelerateInterpolator(2f)).start();
    }

    private void fadeIn(View v) {
        v.animate().cancel();
        if (v.getVisibility() != View.VISIBLE) { v.setAlpha(0f); v.setVisibility(View.VISIBLE); }
        v.animate().alpha(1f).setDuration(260).start();
    }

    private void fadeOut(View v) {
        if (v.getVisibility() != View.VISIBLE) return;
        v.animate().cancel();
        v.animate().alpha(0f).setDuration(260).withEndAction(() -> v.setVisibility(View.GONE)).start();
    }

    private void setStatus(String s, int state) {   // 0 idle/busy (amber), 1 ok (green), 2 error (red)
        status.setText(s);
        status.setTextColor(state == 2 ? 0xFFff8a8a : MUTED);
        if (state == 2) statusDot.set(0xFFff5c5c, false, 1400);
        else if (state == 1) statusDot.set(0xFF5be3a0, true, 2200);
        else statusDot.set(0xFFffc14d, true, 900);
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
        rootFrame = new FrameLayout(this); rootFrame.setFitsSystemWindows(true);
        GradientDrawable bgd = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF0c0c11, 0xFF110f19, 0xFF0c0c11});
        rootFrame.setBackground(bgd);
        LinearLayout col = new LinearLayout(this); col.setOrientation(LinearLayout.VERTICAL);

        // --- header: gradient wordmark + layout / settings buttons
        LinearLayout bar = new LinearLayout(this); bar.setGravity(Gravity.CENTER_VERTICAL); bar.setPadding(dp(18), dp(8), dp(10), dp(2));
        LinearLayout titles = new LinearLayout(this); titles.setOrientation(LinearLayout.VERTICAL);
        titleView = tv("Animit", 26, TEXT); titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD)); titleView.setLetterSpacing(0.02f);
        subView = tv(feed.subtitle, 10.5f, MUTED); subView.setLetterSpacing(0.04f);
        titles.addView(titleView); titles.addView(subView);
        bar.addView(titles, new LinearLayout.LayoutParams(0, -2, 1));
        layoutBtn = pill("", SURFACE2, TEXT, () -> setCols(cols % 3 + 1)); layoutBtn.setTextSize(13);
        bar.addView(layoutBtn, lp(-2, dp(36), 0, 0, 8, 0));
        TextView gear = pill("\u2699", SURFACE2, TEXT, this::showSettings); gear.setTextSize(17); gear.setPadding(dp(13), dp(4), dp(13), dp(4));
        bar.addView(gear, lp(-2, dp(36), 0, 0, 4, 0));
        col.addView(bar);
        titleView.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> { if (r - l != or - ol) startTitleShine(); });

        HorizontalScrollView hs = new HorizontalScrollView(this); hs.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this); chips.setPadding(dp(12), dp(8), dp(12), dp(6)); chips.setGravity(Gravity.CENTER_VERTICAL);
        feedChip = pill("", SURFACE, TEXT, this::chooseFeed);
        modelChip = pill("", SURFACE, TEXT, this::chooseModel);
        vaeChip = pill("", SURFACE, TEXT, () -> setVaeGan(!vaeGan));
        styleChip = pill("", SURFACE, TEXT, this::chooseStyle);
        poseChip = pill("", SURFACE, TEXT, () -> { if ("portrait".equals(feed.id)) showPortraitPoseEditor(); else showPoseEditor(); });
        tasteChip = pill("", SURFACE, ACCENT, this::showSettings);
        for (TextView c : new TextView[]{feedChip, modelChip, vaeChip, styleChip, poseChip, tasteChip}) {
            c.setTextSize(12); c.setPadding(dp(13), dp(6), dp(13), dp(6));
            GradientDrawable g = rounded(SURFACE, 22); g.setStroke(dp(1), 0x22FFFFFF); c.setBackground(ripple(g, 22));
            chips.addView(c, lp(-2, -2, 0, 0, 8, 0));
        }
        hs.addView(chips); col.addView(hs);

        LinearLayout statusRow = new LinearLayout(this); statusRow.setGravity(Gravity.CENTER_VERTICAL); statusRow.setPadding(dp(18), 0, dp(16), dp(6));
        statusDot = new PulseDot(this); statusRow.addView(statusDot, lp(dp(12), dp(12), 0, 0, 8, 0));
        status = tv("", 10.5f, MUTED); status.setSingleLine(true); status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        statusRow.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        col.addView(statusRow);
        statusDot.set(0xFFffc14d, true, 900);

        FrameLayout body = new FrameLayout(this);
        list = new ListView(this); list.setDivider(null); list.setBackgroundColor(Color.TRANSPARENT); list.setSelector(android.R.color.transparent); list.setVerticalScrollBarEnabled(false);
        list.setOverScrollMode(View.OVER_SCROLL_NEVER); list.setCacheColorHint(Color.TRANSPARENT);
        list.setClipToPadding(false); list.setPadding(dp(6), dp(2), dp(6), dp(24));
        adapter = new FeedAdapter(); list.setAdapter(adapter);
        body.addView(list, new FrameLayout.LayoutParams(-1, -1));

        setupPanel = new LinearLayout(this); setupPanel.setOrientation(LinearLayout.VERTICAL); setupPanel.setGravity(Gravity.CENTER);
        setupPanel.setBackgroundColor(0xFF0e0d14); setupPanel.setPadding(dp(28), dp(28), dp(28), dp(28)); setupPanel.setClickable(true);
        orb = new OrbView(this);
        setupText = tv("", 14.5f, TEXT); setupText.setGravity(Gravity.CENTER); setupText.setLineSpacing(0, 1.18f);
        setupBar = new GradientBar(this);
        setupBtn = pill("Download", ACCENT, Color.WHITE, null); setupBtn.setTextSize(15); setupBtn.setPadding(dp(26), dp(12), dp(26), dp(12));
        TextView setupSet = pill("Settings \u00b7 download mirror", SURFACE2, TEXT, this::showSettings);
        setupPanel.addView(orb, lp(dp(190), dp(190), 0, 0, 0, 12));
        setupPanel.addView(setupText, new LinearLayout.LayoutParams(-1, -2));
        setupPanel.addView(setupBar, lp(-1, dp(8), 0, 20, 0, 20));
        setupPanel.addView(setupBtn, lp(-2, -2, 0, 0, 0, 10));
        setupPanel.addView(setupSet, lp(-2, -2, 0, 0, 0, 0));
        body.addView(setupPanel, new FrameLayout.LayoutParams(-1, -1));
        col.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        rootFrame.addView(col, new FrameLayout.LayoutParams(-1, -1));

        buildViewer(); buildSettingsLayer();
        setContentView(rootFrame);
        refreshChips();
        // staggered intro
        intro(titles, 0); intro(layoutBtn, 60); intro(gear, 120); intro(hs, 180); intro(statusRow, 240);
    }

    private ValueAnimator titleAnim;
    private void startTitleShine() {
        if (titleView == null || titleView.getWidth() == 0) return;
        if (titleAnim != null) titleAnim.cancel();
        final float span = dp(150);
        final LinearGradient lg = new LinearGradient(0, 0, span, 0, new int[]{ACCENT, ACCENT2, 0xFF4cc9f0, ACCENT2, ACCENT}, null, Shader.TileMode.REPEAT);
        final android.graphics.Matrix m = new android.graphics.Matrix();
        titleView.getPaint().setShader(lg);
        titleAnim = ValueAnimator.ofFloat(0f, 1f); titleAnim.setDuration(5200); titleAnim.setRepeatCount(ValueAnimator.INFINITE); titleAnim.setInterpolator(new android.view.animation.LinearInterpolator());
        titleAnim.addUpdateListener(a -> { m.setTranslate(span * (float) a.getAnimatedValue(), 0); lg.setLocalMatrix(m); titleView.invalidate(); });
        titleAnim.start();
    }

    private void refreshChips() {
        subView.setText(feed.subtitle);
        feedChip.setText("\u25c9 " + feed.label);
        modelChip.setText("\u25c8 " + feed.specs[modelIdx].label.split(" \u00b7 ")[0]);
        if (feed.hasGanVae()) {
            vaeChip.setVisibility(View.VISIBLE);
            vaeChip.setText(vaeGan ? "\u2728 GAN VAE" : "\u25cb Raw VAE");
            vaeChip.setTextColor(vaeGan ? ACCENT : MUTED);
        } else {
            vaeChip.setVisibility(View.GONE);
        }
        if (schema.hasStyles()) {
            styleChip.setVisibility(View.VISIBLE);
            styleChip.setText(styleIdx == 0 ? "\u2726 any style" : "\u2726 " + schema.styles()[styleIdx - 1].replace('_', ' '));
        } else {
            styleChip.setVisibility(View.GONE);
        }
        if ("legit".equals(feed.id)) {
            poseChip.setVisibility(View.VISIBLE);
            String pTxt = legitPoseMode == 2 ? "pose off" : legitPoseMode == 1 ? LegRig.POSE_NAMES[customPose.poseIdx] + " " + customPose.yaw + "\u00b0" : "random pose";
            poseChip.setText("\u2b21 " + pTxt);
        } else if ("portrait".equals(feed.id)) {
            poseChip.setVisibility(View.VISIBLE);
            String pTxt = portraitPoseMode == 2 ? "pose off" : portraitPoseMode == 1 ? PortraitRig.ARM_NAMES[customPortraitPose.armMode].replace('_', ' ') + " " + customPortraitPose.torsoYaw + "\u00b0" : "random pose";
            poseChip.setText("\u2b21 " + pTxt);
        } else poseChip.setVisibility(View.GONE);
        int n = taste.likes();
        tasteChip.setText(!taste.enabled() ? "\u2661 taste off" : n == 0 ? "\u2661 like to teach me" : "\u2665 " + n + (taste.active() ? " \u00b7 learning" : " likes"));
        layoutBtn.setText("\u25a6  x" + cols);
    }

    private void chooseFeed() {
        String[] names = new String[ModelStore.FEEDS.length]; int cur = 0;
        for (int i = 0; i < names.length; i++) {
            ModelStore.Feed f = ModelStore.FEEDS[i];
            if (f == feed) cur = i;
            names[i] = f.label + "  (" + f.dimsNote + ")";
        }
        new AlertDialog.Builder(this).setTitle("Feed").setSingleChoiceItems(names, cur, (d, w) -> { d.dismiss(); selectFeed(ModelStore.FEEDS[w]); }).show();
    }

    private void selectFeed(ModelStore.Feed f) {
        if (f == feed) return;
        if (downloading) { cancelDl.set(true); downloading = false; }
        prefs.edit().putString("feed", f.id).apply();
        loadFeedState(f);
        refreshChips();
        adapter = new FeedAdapter(); list.setAdapter(adapter);
        startOrSetup();
        if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings();
    }

    private void setCols(int c) {
        if (c == cols) return;
        int first = list.getFirstVisiblePosition() * cols;
        cols = c; prefs.edit().putInt("cols", c).apply(); refreshChips();
        list.animate().cancel(); list.setAlpha(0f); list.setScaleX(0.965f); list.setScaleY(0.965f);
        adapter = new FeedAdapter(); list.setAdapter(adapter); list.setSelection(first / cols);
        list.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(new DecelerateInterpolator(2f)).start();
        if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings();
    }

    private void chooseModel() {
        String[] names = new String[feed.specs.length];
        for (int i = 0; i < names.length; i++) names[i] = feed.specs[i].label + (ModelStore.ready(this, feed.specs[i]) ? "" : "  (download)");
        new AlertDialog.Builder(this).setTitle(feed.label + " model").setSingleChoiceItems(names, modelIdx, (d, w) -> { d.dismiss(); selectModel(w); }).show();
    }

    private void selectModel(int w) {
        if (w == modelIdx) return;
        modelIdx = w; prefs.edit().putInt(modelPrefKey(feed), w).apply(); refreshChips(); startOrSetup();
    }

    private void setVaeGan(boolean on) {
        if (!feed.hasGanVae() || on == vaeGan) return;
        vaeGan = on; prefs.edit().putBoolean("vae_gan_" + feed.id, on).apply();
        refreshChips(); startOrSetup();
        if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings();
    }

    private void chooseStyle() {
        if (!schema.hasStyles()) return;
        String[] st = schema.styles(); String[] names = new String[st.length + 1];
        names[0] = "Any style (random)"; for (int i = 0; i < st.length; i++) names[i + 1] = st[i].replace('_', ' ');
        new AlertDialog.Builder(this).setTitle("Style").setSingleChoiceItems(names, styleIdx, (d, w) -> {
            d.dismiss();
            if (w != styleIdx) { styleIdx = w; prefs.edit().putInt(stylePrefKey(feed), w).apply(); refreshChips(); startOrSetup(); if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings(); }
        }).show();
    }

    // ---------------------------------------------------------------- generator / setup flow
    private void stopGenerator() {
        if (genLis != null) genLis.dead = true;
        if (gen != null) gen.shutdown();
    }

    private void startOrSetup() {
        ModelStore.Spec spec = feed.specs[modelIdx];
        stopGenerator();
        items.clear(); adapter.notifyDataSetChanged(); failed = false; setStatus("", 0);
        if (!ModelStore.ready(this, spec)) {
            generating = false; gen = null; genLis = null; adapter.notifyDataSetChanged();
            showSetup(spec);
            return;
        }
        fadeOut(setupPanel);
        generating = true;
        genLis = new GenListener();
        gen = new Generator(this, feed, spec, schema, taste, styleIdx, vaeGan, legitPoseMode, customPose, legitRounder, legitCoherent, portraitPoseMode, customPortraitPose, portraitInDistRepose, portraitSrMode, genLis, gen);
        gen.start(); gen.want(PREFETCH);
        list.setSelection(0);
    }

    private void showSetup(ModelStore.Spec spec) {
        fadeIn(setupPanel);
        setStatus("", 0); orb.setSpinning(downloading);
        long mb = spec.totalBytes() / 1048576;
        setupText.setText("Animit needs the " + feed.label + " " + spec.label.split(" \u00b7 ")[0] + " NPU model (\u2248" + mb + " MB, one-time download from the " + spec.sourceNote + ").\n\n"
                + "Qualcomm Snapdragon 8 Gen 3 (Hexagon V75) required.\nMirror: " + Mirrors.label(prefs) + "\nYou can also adb-push the files to:\n" + ModelStore.dir(this));
        setupBar.setProgress(0);
        setupBtn.setEnabled(!downloading);
        setupBtn.setText(downloading ? "Downloading\u2026" : "Download " + feed.label + " " + spec.label.split(" \u00b7 ")[0]);
        setupBtn.setOnClickListener(v -> startDownload(spec));
    }

    private void startDownload(ModelStore.Spec spec) {
        if (downloading) return;
        downloading = true; orb.setSpinning(true); cancelDl.set(false); setupBtn.setEnabled(false); setupBtn.setText("Downloading\u2026");
        new Thread(() -> {
            try {
                if (Mirrors.mode(prefs).equals("auto") && !Mirrors.tested(prefs)) {
                    ui.post(() -> { setupBar.setProgress(-1); setupText.setText("Testing download mirrors\u2026"); });
                    Mirrors.test(prefs, spec.baseUrl + spec.cond.name, (r, d, t) -> ui.post(() ->
                            setupText.setText("Testing download mirrors\u2026 " + d + "/" + t + "\n" + Mirrors.name(r.prefix) + (r.err == null ? String.format("  %.0f KB/s", r.kbps) : "  \u2715"))), cancelDl);
                }
                List<String> cands = Mirrors.candidates(prefs);
                ModelStore.download(this, spec, cands, (done, total) -> ui.post(() -> {
                    setupBar.setProgress(done / (float) total); orb.setSpinning(true);
                    setupText.setText(String.format("Downloading %s\n%d / %d MB\nvia %s", spec.label.split(" \u00b7 ")[0], done >> 20, total >> 20, Mirrors.name(cands.get(0))));
                }), cancelDl);
                ui.post(() -> { downloading = false; startOrSetup(); });
            } catch (Exception e) {
                ui.post(() -> { downloading = false; showSetup(spec); orb.setSpinning(false); setupText.append("\n\nDownload failed: " + e.getMessage() + "\n(tap to retry/resume, or pick another mirror in Settings)"); });
            }
        }, "animit-dl").start();
    }

    private final class GenListener implements Generator.Listener {
        volatile boolean dead;
        @Override public void onStatus(String s) { ui.post(() -> { if (!dead) setStatus(s, s.contains("ready") ? 1 : 0); }); }
        @Override public void onItem(Generator.Item it) {
            ui.post(() -> {
                if (dead) return;
                items.add(it);
                int old = items.size() - 1 - KEEP_BITMAPS; if (old >= 0) items.get(old).bmp = null;
                setStatus(it.info, 1);
                adapter.notifyDataSetChanged();
            });
        }
        @Override public void onError(String e) {
            ui.post(() -> { if (dead) return; failed = true; generating = false; setStatus(e, 2); adapter.notifyDataSetChanged(); });
        }
    }

    @Override protected void onStart() { super.onStart(); if (gen != null) gen.pause(false); startTitleShine(); }
    @Override protected void onStop() { super.onStop(); if (gen != null) gen.pause(true); if (titleAnim != null) titleAnim.cancel(); }
    @Override protected void onDestroy() { super.onDestroy(); decodePool.shutdownNow(); if (titleAnim != null) titleAnim.cancel(); cancelDl.set(true); cancelTest.set(true); stopGenerator(); }

    @Override public void onBackPressed() {
        if (viewerLayer.getVisibility() == View.VISIBLE) closeViewer();
        else if (settingsLayer.getVisibility() == View.VISIBLE) hideSettings();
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
                r.cells[k].bind(idx < items.size() ? items.get(idx) : null, idx, idx < total());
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

    /**
     * One feed tile.  Binding is IDEMPOTENT: re-binding the same item (which happens on every notifyDataSetChanged,
     * i.e. whenever any image arrives or a heart is toggled) touches nothing but the heart glyph.  The skeleton is a
     * clock-driven Shimmer drawable (no per-view animator state), and the reveal fade only runs when the very tile
     * that was showing the skeleton for index N receives item N.  This is what fixed the "everything flashes" bug of 0.2.
     */
    private final class Cell {
        final LinearLayout root; final FrameLayout frame; final AspectImageView img; final TextView heart, cap, info, save;
        final View captionBox; final int c; long lastTap;
        Generator.Item cur; Object boundKey; int boundIdx = -1; int loadToken;

        Cell(int c) {
            this.c = c;
            float rad = c == 1 ? 22 : c == 2 ? 18 : 12;
            root = new LinearLayout(MainActivity.this); root.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable cardBg = rounded(SURFACE, rad); cardBg.setStroke(dp(1), 0x14FFFFFF);
            root.setBackground(cardBg); roundClip(root, rad);
            frame = new FrameLayout(MainActivity.this); roundClip(frame, 0);     // the reveal zoom must not spill onto the caption
            img = new AspectImageView(MainActivity.this); frame.addView(img, new FrameLayout.LayoutParams(-1, -2));
            int hs = c == 3 ? 30 : 38;
            heart = tv("\u2661", c == 3 ? 15 : 19, Color.WHITE); heart.setGravity(Gravity.CENTER); heart.setBackground(rounded(0x73000000, hs / 2f));
            FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(dp(hs), dp(hs), Gravity.BOTTOM | Gravity.END); hp.setMargins(0, 0, dp(8), dp(8));
            frame.addView(heart, hp);
            root.addView(frame, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout box = new LinearLayout(MainActivity.this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(dp(14), dp(10), dp(8), dp(10));
            cap = tv("", c == 1 ? 13 : 11, TEXT); info = tv("", 10, MUTED); info.setPadding(0, dp(3), 0, 0);
            LinearLayout row = new LinearLayout(MainActivity.this); row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout txt = new LinearLayout(MainActivity.this); txt.setOrientation(LinearLayout.VERTICAL); txt.addView(cap); txt.addView(info);
            row.addView(txt, new LinearLayout.LayoutParams(0, -2, 1));
            save = tv("Save", 13, ACCENT); save.setPadding(dp(12), dp(8), dp(12), dp(8)); pressable(save); row.addView(save);
            box.addView(row); captionBox = box;
            root.addView(box, new LinearLayout.LayoutParams(-1, -2));
            captionBox.setVisibility(View.GONE);
            pressable(heart);

            img.setOnClickListener(v -> {
                final Generator.Item now0 = cur; if (now0 == null) return;
                long now = System.currentTimeMillis();
                if (now - lastTap < 320) { lastTap = 0; if (!now0.liked) toggleLike(now0); burst(); }
                else { lastTap = now; ui.postDelayed(() -> { if (lastTap != 0 && cur == now0 && System.currentTimeMillis() - lastTap >= 300) { lastTap = 0; openViewer(now0); } }, 330); }
            });
            heart.setOnClickListener(v -> { if (cur != null) { boolean wasLiked = cur.liked; toggleLike(cur); if (!wasLiked) burst(); } });
        }

        void pop(View v) { v.animate().cancel(); v.setScaleX(0.6f); v.setScaleY(0.6f); v.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(new OvershootInterpolator(4f)).start(); }

        /** Big heart + confetti of small hearts / sparkles flying out of the tile centre. */
        void burst() {
            if (frame.getWidth() == 0) return;
            final TextView big = tv("\u2665", c == 3 ? 44 : 76, ACCENT); big.setIncludeFontPadding(false); big.setShadowLayer(dp(14), 0, 0, 0xAAff6fa5);
            frame.addView(big, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
            big.setAlpha(0f); big.setScaleX(0.3f); big.setScaleY(0.3f);
            big.animate().alpha(1f).scaleX(1.1f).scaleY(1.1f).setDuration(240).setInterpolator(new OvershootInterpolator(2.8f)).withEndAction(() ->
                big.animate().alpha(0f).scaleX(1.45f).scaleY(1.45f).translationY(-dp(26)).setDuration(340).setInterpolator(new AccelerateInterpolator()).withEndAction(() -> frame.removeView(big)).start()).start();
            for (int i = 0; i < 8; i++) {
                final TextView sp = tv(i % 2 == 0 ? "\u2665" : "\u2726", 11 + (i % 3) * 5, i % 2 == 0 ? ACCENT : 0xFFffe0ee);
                frame.addView(sp, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
                double ang = -Math.PI / 2 + (i - 3.5) * 0.62; float d = dp((c == 3 ? 34 : 62) + (i % 3) * 18);
                sp.setScaleX(0.4f); sp.setScaleY(0.4f);
                sp.animate().translationX((float) Math.cos(ang) * d).translationY((float) Math.sin(ang) * d).scaleX(1.1f).scaleY(1.1f).alpha(0f)
                    .setStartDelay(60).setDuration(640).setInterpolator(new DecelerateInterpolator(1.6f)).withEndAction(() -> frame.removeView(sp)).start();
            }
        }

        void syncHeart(Generator.Item it) {
            heart.setText(it.liked ? "\u2665" : "\u2661"); heart.setTextColor(it.liked ? ACCENT : Color.WHITE);
            if (it.liked != likedShown) { likedShown = it.liked; if (it.liked) pop(heart); }
        }
        boolean likedShown; int boundRev = -1;

        void showPlaceholder(int idx) {
            loadToken++;
            img.animate().cancel(); img.setAlpha(1f); img.setScaleX(1f); img.setScaleY(1f);
            boundKey = PLACEHOLDER; likedShown = false;
            img.setImageDrawable(null); img.setRatio(feed.aspect());
            img.setBackground(new Shimmer(SURFACE2, 0x38FFFFFF, (idx % 6) * 190L));
            heart.setVisibility(View.GONE); captionBox.setVisibility(View.GONE);
        }

        void bind(Generator.Item it, int idx, boolean visible) {
            if (!visible) { root.setVisibility(View.INVISIBLE); boundKey = null; boundIdx = -1; cur = null; loadToken++; return; }
            root.setVisibility(View.VISIBLE);
            cur = it;
            if (it == null) {
                if (boundKey != PLACEHOLDER) showPlaceholder(idx);
                boundIdx = idx;
                return;
            }
            if (boundKey == it && boundRev == it.rev) { syncHeart(it); return; }       // nothing changed -> touch nothing (no flicker)
            boolean reveal = boundKey == PLACEHOLDER && boundIdx == idx;
            boundKey = it; boundIdx = idx; boundRev = it.rev;
            show(it, reveal);
        }

        private void show(final Generator.Item it, final boolean reveal) {
            final int token = ++loadToken;
            img.animate().cancel();
            heart.setVisibility(View.VISIBLE);
            likedShown = it.liked; syncHeart(it);
            if (c == 1) {
                captionBox.setVisibility(View.VISIBLE); cap.setText(it.caption); info.setText(it.info);
                save.setOnClickListener(v -> save(it));
            } else captionBox.setVisibility(View.GONE);
            if (it.bmp != null) { apply(it, it.bmp, reveal); return; }
            // evicted from memory: decode from the cache file off the UI thread, keep a skeleton meanwhile
            img.setImageDrawable(null); img.setRatio(feed.aspect());
            if (!(img.getBackground() instanceof Shimmer)) img.setBackground(new Shimmer(SURFACE2, 0x38FFFFFF, (boundIdx % 6) * 190L));
            decodePool.execute(() -> {
                final Bitmap b = BitmapFactory.decodeFile(it.file.getPath());
                ui.post(() -> { if (token == loadToken && boundKey == it && b != null) apply(it, b, true); });
            });
        }

        private void apply(final Generator.Item it, Bitmap bmp, boolean animate) {
            img.setRatio((float) bmp.getHeight() / bmp.getWidth()); img.setImageBitmap(bmp);
            if (animate) {
                // the Shimmer (if any) stays underneath while the picture fades + settles in, then is dropped
                img.setAlpha(0f); img.setScaleX(1.08f); img.setScaleY(1.08f);
                img.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(460).setStartDelay(0).setInterpolator(new DecelerateInterpolator(1.8f))
                    .withEndAction(() -> { if (boundKey == it) img.setBackground(null); }).start();
            } else { img.setBackground(null); img.setAlpha(1f); img.setScaleX(1f); img.setScaleY(1f); }
        }
    }

    // ---------------------------------------------------------------- full-screen viewer
    private void buildViewer() {
        viewerLayer = new FrameLayout(this); viewerLayer.setBackgroundColor(0xF2050508); viewerLayer.setVisibility(View.GONE); viewerLayer.setClickable(true);
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setGravity(Gravity.CENTER); box.setPadding(dp(14), dp(14), dp(14), dp(14));
        viewerBox = box;
        viewerImg = new AspectImageView(this); roundClip(viewerImg, 22);
        viewerImg.setOnClickListener(v -> { if (viewerItem != null && !viewerItem.liked) { toggleLike(viewerItem); } });
        box.addView(viewerImg, new LinearLayout.LayoutParams(-1, -2));
        viewerCap = tv("", 13, TEXT); viewerCap.setGravity(Gravity.CENTER); viewerCap.setPadding(dp(8), dp(14), dp(8), dp(12));
        box.addView(viewerCap);
        LinearLayout btns = new LinearLayout(this); btns.setGravity(Gravity.CENTER);
        viewerLike = pill("\u2661  Like", SURFACE2, ACCENT, () -> { if (viewerItem != null) toggleLike(viewerItem); });
        viewerRepose = pill("\u21bb  Repose", ACCENT, Color.WHITE, this::reposeViewerItem);
        TextView sv = pill("Save", SURFACE2, TEXT, () -> { if (viewerItem != null) save(viewerItem); });
        TextView cl = pill("Close", SURFACE2, MUTED, this::closeViewer);
        btns.addView(viewerLike, lp(-2, -2, 3, 0, 3, 0)); btns.addView(viewerRepose, lp(-2, -2, 3, 0, 3, 0));
        btns.addView(sv, lp(-2, -2, 3, 0, 3, 0)); btns.addView(cl, lp(-2, -2, 3, 0, 3, 0));
        box.addView(btns);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        viewerLayer.addView(box, bp);
        viewerLayer.setOnClickListener(v -> closeViewer());
        rootFrame.addView(viewerLayer, new FrameLayout.LayoutParams(-1, -1));
    }

    private void openViewer(Generator.Item it) {
        viewerItem = it;
        Bitmap b = it.hdBmp != null ? it.hdBmp : bitmapOf(it); if (b == null) return;
        viewerImg.setRatio((float) b.getHeight() / b.getWidth());
        // keep it fully on screen: limit the width so that the image height <= ~68 % of the window
        int maxH = (int) (rootFrame.getHeight() * 0.68f), w = rootFrame.getWidth() - dp(28);
        int wanted = Math.min(w, (int) (maxH / ((float) b.getHeight() / b.getWidth())));
        viewerImg.setFixedWidth(wanted);
        viewerImg.setImageBitmap(b);
        String hdTag = it.hdBmp != null ? String.format(" \u00b7 HD %d\u00d7%d (SR %.0f ms)", it.hdBmp.getWidth(), it.hdBmp.getHeight(), it.hdMs) : "";
        viewerCap.setText(it.caption + "\n\n" + it.info + hdTag);
        viewerLike.setText(it.liked ? "\u2665  Liked" : "\u2661  Like");
        boolean canRepose = ("legit".equals(feed.id) || "portrait".equals(feed.id)) && gen != null;
        viewerRepose.setVisibility(canRepose ? View.VISIBLE : View.GONE);
        viewerRepose.setEnabled(true); viewerRepose.setText("\u21bb  Repose");
        if ("portrait".equals(feed.id) && portraitSrMode != 2 && it.hdBmp == null && gen != null) upscaleViewerItem(it);
        viewerLayer.animate().cancel(); viewerBox.animate().cancel();
        viewerLayer.setAlpha(0f); viewerLayer.setVisibility(View.VISIBLE);
        viewerBox.setScaleX(0.86f); viewerBox.setScaleY(0.86f); viewerBox.setTranslationY(dp(36)); viewerBox.setAlpha(0f);
        viewerLayer.animate().alpha(1f).setDuration(220).start();
        viewerBox.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(420).setInterpolator(new OvershootInterpolator(1.05f)).start();
    }

    private void closeViewer() {
        if (viewerLayer.getVisibility() != View.VISIBLE) return;
        viewerLayer.animate().cancel(); viewerBox.animate().cancel();
        float dir = viewerBox.getTranslationY() < 0 ? -1f : 1f;
        viewerLayer.animate().alpha(0f).setDuration(200).withEndAction(() -> {
            viewerLayer.setVisibility(View.GONE); viewerBox.setTranslationY(0f); viewerBox.setScaleX(1f); viewerBox.setScaleY(1f); viewerBox.setAlpha(1f);
        }).start();
        viewerBox.animate().scaleX(0.9f).scaleY(0.9f).translationY(viewerBox.getTranslationY() + dir * dp(60)).alpha(0f).setDuration(200).setInterpolator(new AccelerateInterpolator()).start();
    }

    /** Drag the open viewer up/down to dismiss it. Returns true when the event stream is being consumed. */
    private boolean viewerDrag(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: dragY0 = ev.getRawY(); dragging = false; dragActive = true; return false;
            case MotionEvent.ACTION_POINTER_DOWN: dragActive = false; return false;
            case MotionEvent.ACTION_MOVE: {
                if (!dragActive) return false;
                float dy = ev.getRawY() - dragY0;
                if (!dragging && Math.abs(dy) > dp(18)) {
                    dragging = true; viewerBox.animate().cancel(); viewerLayer.animate().cancel();
                    MotionEvent c = MotionEvent.obtain(ev); c.setAction(MotionEvent.ACTION_CANCEL); super.dispatchTouchEvent(c); c.recycle();
                }
                if (dragging) {
                    float f = Math.min(1f, Math.abs(dy) / dp(320));
                    viewerBox.setTranslationY(dy); viewerBox.setScaleX(1f - 0.12f * f); viewerBox.setScaleY(1f - 0.12f * f); viewerLayer.setAlpha(1f - 0.75f * f);
                    return true;
                }
                return false;
            }
            case MotionEvent.ACTION_UP: case MotionEvent.ACTION_CANCEL: {
                boolean was = dragging; dragging = false; dragActive = false;
                if (!was) return false;
                if (Math.abs(viewerBox.getTranslationY()) > dp(110)) closeViewer();
                else {
                    viewerLayer.animate().alpha(1f).setDuration(200).start();
                    viewerBox.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(new OvershootInterpolator(1.6f)).start();
                }
                return true;
            }
            default: return false;
        }
    }

    // ---------------------------------------------------------------- settings
    private void buildSettingsLayer() {
        settingsLayer = new FrameLayout(this); settingsLayer.setBackgroundColor(BG); settingsLayer.setVisibility(View.GONE); settingsLayer.setClickable(true);
        LinearLayout col = new LinearLayout(this); col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar = new LinearLayout(this); bar.setGravity(Gravity.CENTER_VERTICAL); bar.setPadding(dp(18), dp(10), dp(10), dp(6));
        TextView t = tv("Settings", 22, TEXT); t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        bar.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(pill("Done", ACCENT, Color.WHITE, this::hideSettings));
        col.addView(bar);
        settingsScroll = new ScrollView(this); settingsScroll.setVerticalScrollBarEnabled(false);
        settingsBody = new LinearLayout(this); settingsBody.setOrientation(LinearLayout.VERTICAL); settingsBody.setPadding(dp(14), dp(6), dp(14), dp(40));
        settingsScroll.addView(settingsBody);
        col.addView(settingsScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        settingsLayer.addView(col, new FrameLayout.LayoutParams(-1, -1));
        rootFrame.addView(settingsLayer, new FrameLayout.LayoutParams(-1, -1));
    }

    private void showSettings() {
        settingsLayer.animate().cancel();
        boolean opening = settingsLayer.getVisibility() != View.VISIBLE;
        renderSettings();
        if (!opening) return;
        settingsLayer.setAlpha(0f); settingsLayer.setTranslationY(dp(56)); settingsLayer.setVisibility(View.VISIBLE);
        settingsLayer.animate().alpha(1f).translationY(0f).setDuration(320).setInterpolator(new DecelerateInterpolator(2f)).start();
        for (int i = 0; i < settingsBody.getChildCount(); i++) {       // staggered cards
            View v = settingsBody.getChildAt(i); v.setAlpha(0f); v.setTranslationY(dp(26));
            v.animate().alpha(1f).translationY(0f).setStartDelay(60 + 55L * i).setDuration(380).setInterpolator(new DecelerateInterpolator(2f)).start();
        }
    }

    private void hideSettings() {
        if (settingsLayer.getVisibility() != View.VISIBLE) return;
        settingsLayer.animate().cancel();
        settingsLayer.animate().alpha(0f).translationY(dp(40)).setDuration(220).setInterpolator(new AccelerateInterpolator()).withEndAction(() -> { settingsLayer.setVisibility(View.GONE); settingsLayer.setTranslationY(0f); }).start();
    }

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

        // --- feed
        LinearLayout fd = card("Endless feed", "Each feed has its own TAEF2 NPU VAE, DiT model, and learned taste.");
        for (ModelStore.Feed f : ModelStore.FEEDS) {
            final ModelStore.Feed target = f;
            fd.addView(optionRow(f == feed, f.label, f.dimsNote, () -> selectFeed(target)));
        }

        // --- model / style
        LinearLayout m = card(feed.label + " model", "Runs fully on the Hexagon NPU (DiT + TAEF2 VAE).");
        for (int i = 0; i < feed.specs.length; i++) {
            final int k = i; ModelStore.Spec s = feed.specs[i];
            m.addView(optionRow(i == modelIdx, s.label, ModelStore.ready(this, s) ? null : "\u2193 " + (s.totalBytes() >> 20) + " MB", () -> { selectModel(k); renderSettings(); }));
        }
        if (feed.hasGanVae()) {
            Switch vsw = new Switch(this);
            vsw.setText("GAN Refine VAE (cleaner skin & eyes)");
            vsw.setTextColor(TEXT); vsw.setTextSize(13.5f); vsw.setPadding(dp(4), dp(8), dp(4), dp(4));
            vsw.setChecked(vaeGan);
            vsw.setOnCheckedChangeListener((b, on) -> setVaeGan(on));
            m.addView(vsw);
        }
        if (schema.hasStyles()) {
            m.addView(optionRow(false, "Style: " + (styleIdx == 0 ? "any (random)" : schema.styles()[styleIdx - 1].replace('_', ' ')), "change", this::chooseStyle));
        }

        // --- legit pose & sampling
        if ("legit".equals(feed.id)) {
            LinearLayout lpCard = card("Legit pose & sampling", "Pose guidance anchors leg geometry. Randomize poses automatically or customize your own.");
            String pMode = legitPoseMode == 2 ? "Off" : legitPoseMode == 1 ? "Custom (" + LegRig.POSE_NAMES[customPose.poseIdx] + ", " + customPose.yaw + "\u00b0)" : "Random";
            lpCard.addView(optionRow(legitPoseMode != 2, "Pose: " + pMode + " \u00b7 " + (legitRounder ? "Rounder v2" : "Training v1"), "edit", this::showPoseEditor));
            Switch swCoh = new Switch(this); swCoh.setText("Coherent recipes first (\u8fde\u8d2f\u914d\u65b9\u4f18\u5148)"); swCoh.setTextColor(TEXT); swCoh.setTextSize(13.5f); swCoh.setChecked(legitCoherent);
            swCoh.setOnCheckedChangeListener((b, on) -> { legitCoherent = on; prefs.edit().putBoolean("legit_coherent", on).apply(); startOrSetup(); });
            lpCard.addView(swCoh);
        }

        // --- portrait pose
        if ("portrait".equals(feed.id)) {
            LinearLayout ppCard = card("Portrait pose guidance", "3D hairless upper-body mannequin guidance. Randomizes every portrait or customize your own.");
            String pMode = portraitPoseMode == 2 ? "Off" : portraitPoseMode == 1 ? "Custom (" + PortraitRig.ARM_NAMES[customPortraitPose.armMode].replace('_', ' ') + ", " + customPortraitPose.torsoYaw + "\u00b0)" : "Random";
            ppCard.addView(optionRow(portraitPoseMode != 2, "Pose: " + pMode, "edit", this::showPortraitPoseEditor));
            Switch swIdr = new Switch(this); swIdr.setText("In-distribution repose (\u771f\u5b9e\u5206\u5e03\u5185 Repose)"); swIdr.setTextColor(TEXT); swIdr.setTextSize(13.5f); swIdr.setChecked(portraitInDistRepose);
            swIdr.setOnCheckedChangeListener((b, on) -> { portraitInDistRepose = on; prefs.edit().putBoolean("portrait_indist_repose", on).apply(); if (gen != null) gen.setPortraitInDistRepose(on); });
            ppCard.addView(swIdr);
            TextView srLbl = tv("Fullscreen 2\u00d7 SR (\u5927\u56fe\u8d85\u5206 512\u00d71024)", 12, MUTED); srLbl.setPadding(0, dp(10), 0, dp(4)); ppCard.addView(srLbl);
            LinearLayout srRow = new LinearLayout(this);
            String[] srNames = {"Pixel v1", "Latent v2", "Off"};
            for (int i = 0; i < 3; i++) {
                final int k = i;
                TextView b = pill(srNames[i], portraitSrMode == k ? ACCENT : SURFACE2, portraitSrMode == k ? Color.WHITE : TEXT, () -> {
                    if (portraitSrMode != k) { portraitSrMode = k; prefs.edit().putInt("portrait_sr_mode", k).apply(); renderSettings(); startOrSetup(); }
                });
                b.setTextSize(12f); b.setPadding(dp(8), dp(7), dp(8), dp(7));
                srRow.addView(b, lp(0, -2, 0, 0, i < 2 ? 6 : 0, 0)); ((LinearLayout.LayoutParams) b.getLayoutParams()).weight = 1;
            }
            ppCard.addView(srRow);
        }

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
        TextView a = tv("Animit 2.7.2 \u00b7 multi-feed on-device NPU generator\nFeeds: Anime (192\u00d7288) \u00b7 Portrait (256\u00d7512, pose) \u00b7 Legit (192\u00d7288, pose)\nDiT: Oleander student (QNN HTP V75, fp16)   VAE: per-feed TAEF2 on NPU\nSource \u00b7 github.com/hyarto/animit", 12, MUTED);
        ab.addView(a);
        settingsScroll.post(() -> settingsScroll.scrollTo(0, y));
    }

    private void reposeViewerItem() {
        final Generator.Item target = viewerItem;
        if (target == null || gen == null) return;
        viewerRepose.setEnabled(false);
        viewerRepose.setText("Reposing\u2026");
        gen.repose(target, updated -> ui.post(() -> {
            if (viewerItem == updated && viewerLayer.getVisibility() == View.VISIBLE) {
                if (updated.bmp != null) viewerImg.setImageBitmap(updated.bmp);
                viewerCap.setText(updated.caption + "\n\n" + updated.info);
                viewerRepose.setEnabled(true);
                viewerRepose.setText("\u21bb  Repose");
                if ("portrait".equals(feed.id) && portraitSrMode != 2) upscaleViewerItem(updated);
            }
            adapter.notifyDataSetChanged();
        }));
    }

    private void upscaleViewerItem(final Generator.Item target) {
        if (target == null || gen == null) return;
        gen.upscale(target, updated -> ui.post(() -> {
            if (viewerItem == updated && viewerLayer.getVisibility() == View.VISIBLE && updated.hdBmp != null) {
                viewerImg.setImageBitmap(updated.hdBmp);
                String hdTag = String.format(" \u00b7 HD %d\u00d7%d (SR %.0f ms)", updated.hdBmp.getWidth(), updated.hdBmp.getHeight(), updated.hdMs);
                viewerCap.setText(updated.caption + "\n\n" + updated.info + hdTag);
            }
        }));
    }

    private void savePortraitPosePrefs() {
        prefs.edit().putInt("portrait_pose_mode", portraitPoseMode)
            .putInt("pp_hy", customPortraitPose.headYaw).putInt("pp_hp", customPortraitPose.headPitch)
            .putInt("pp_hr", customPortraitPose.headRoll).putInt("pp_ty", customPortraitPose.torsoYaw)
            .putInt("pp_st", customPortraitPose.shTilt).putInt("pp_arm", customPortraitPose.armMode)
            .putBoolean("pp_mir", customPortraitPose.mirror)
            .putFloat("pp_hx", customPortraitPose.headX).putFloat("pp_hyf", customPortraitPose.headY)
            .putFloat("pp_sc", customPortraitPose.scale).apply();
    }

    private void showPortraitPoseEditor() {
        final PortraitRig.Spec ed = customPortraitPose.copy();
        final int[] mode = {portraitPoseMode};

        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(dp(16), dp(12), dp(16), dp(12));
        box.setBackgroundColor(BG);
        sv.addView(box);

        TextView mLbl = tv("Pose mode", 12, MUTED); box.addView(mLbl);
        LinearLayout mRow = new LinearLayout(this);
        final TextView[] mBtns = new TextView[3];
        String[] mNames = {"Random", "Custom", "Off"};
        for (int i = 0; i < 3; i++) {
            mBtns[i] = pill(mNames[i], mode[0] == i ? ACCENT : SURFACE2, mode[0] == i ? Color.WHITE : TEXT, null);
            mRow.addView(mBtns[i], lp(0, -2, 0, 4, 6, 8)); ((LinearLayout.LayoutParams) mBtns[i].getLayoutParams()).weight = 1;
        }
        box.addView(mRow);

        final ImageView prev = new ImageView(this);
        prev.setScaleType(ImageView.ScaleType.FIT_CENTER);
        prev.setBackground(rounded(0xFF000000, 14));
        roundClip(prev, 14);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(116), dp(232));
        plp.gravity = Gravity.CENTER_HORIZONTAL; plp.setMargins(0, dp(4), 0, dp(4));
        box.addView(prev, plp);
        final TextView info = tv("", 11.5f, MUTED); info.setGravity(Gravity.CENTER); box.addView(info);

        TextView aLbl = tv("Arm pose", 12, MUTED); aLbl.setPadding(0, dp(6), 0, 0); box.addView(aLbl);
        final TextView[] aBtns = new TextView[PortraitRig.ARM_NAMES.length];
        for (int r = 0; r < 2; r++) {
            LinearLayout ar = new LinearLayout(this);
            for (int c = 0; c < 2; c++) {
                final int k = r * 2 + c;
                aBtns[k] = pill(PortraitRig.ARM_NAMES[k].replace('_', ' '), ed.armMode == k ? ACCENT : SURFACE2, ed.armMode == k ? Color.WHITE : TEXT, null);
                aBtns[k].setTextSize(11.5f); aBtns[k].setPadding(dp(8), dp(7), dp(8), dp(7));
                ar.addView(aBtns[k], lp(0, -2, 0, 3, 4, 3)); ((LinearLayout.LayoutParams) aBtns[k].getLayoutParams()).weight = 1;
            }
            box.addView(ar);
        }

        final TextView tyLbl = tv("Torso yaw: " + ed.torsoYaw + "\u00b0   (drag preview to turn)", 12, MUTED); tyLbl.setPadding(0, dp(6), 0, 0); box.addView(tyLbl);
        final SeekBar tyBar = new SeekBar(this); tyBar.setMax(76); tyBar.setProgress(ed.torsoYaw + 38); box.addView(tyBar);
        final TextView hyLbl = tv("Head yaw: " + ed.headYaw + "\u00b0", 12, MUTED); box.addView(hyLbl);
        final SeekBar hyBar = new SeekBar(this); hyBar.setMax(76); hyBar.setProgress(ed.headYaw + 38); box.addView(hyBar);
        final TextView hrLbl = tv("Head tilt: " + ed.headRoll + "\u00b0", 12, MUTED); box.addView(hrLbl);
        final SeekBar hrBar = new SeekBar(this); hrBar.setMax(32); hrBar.setProgress(ed.headRoll + 16); box.addView(hrBar);
        final TextView scLbl = tv("Framing scale", 12, MUTED); box.addView(scLbl);
        final SeekBar scBar = new SeekBar(this); scBar.setMax(50); scBar.setProgress(Math.round((ed.scale - 0.125f) * 1000f)); box.addView(scBar);

        final Runnable refresh = () -> {
            for (int i = 0; i < 3; i++) {
                mBtns[i].setBackground(ripple(mode[0] == i ? gradient(22, ACCENT, ACCENT2) : rounded(SURFACE2, 22), 22));
                mBtns[i].setTextColor(mode[0] == i ? Color.WHITE : TEXT);
            }
            for (int i = 0; i < aBtns.length; i++) {
                aBtns[i].setBackground(ripple(ed.armMode == i ? gradient(22, ACCENT, ACCENT2) : rounded(SURFACE2, 22), 22));
                aBtns[i].setTextColor(ed.armMode == i ? Color.WHITE : TEXT);
            }
            tyLbl.setText("Torso yaw: " + ed.torsoYaw + "\u00b0   (drag preview to turn)");
            hyLbl.setText("Head yaw: " + ed.headYaw + "\u00b0");
            hrLbl.setText("Head tilt: " + ed.headRoll + "\u00b0");
            prev.setImageBitmap(PortraitRig.toBitmap(PortraitRig.getMask(ed)));
            info.setText(mode[0] == 2 ? "Pose guidance OFF" : mode[0] == 0 ? "Random upper-body pose per image" : "Custom \u00b7 " + PortraitRig.ARM_NAMES[ed.armMode].replace('_', ' '));
        };

        for (int i = 0; i < 3; i++) { final int k = i; mBtns[i].setOnClickListener(v -> { mode[0] = k; refresh.run(); }); }
        for (int i = 0; i < aBtns.length; i++) { final int k = i; aBtns[i].setOnClickListener(v -> { ed.armMode = k; ed.mirror = !ed.mirror; mode[0] = 1; refresh.run(); }); }
        tyBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean u) { if (u) { ed.torsoYaw = p - 38; mode[0] = 1; refresh.run(); } }
            @Override public void onStartTrackingTouch(SeekBar sb) {} @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        hyBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean u) { if (u) { ed.headYaw = p - 38; mode[0] = 1; refresh.run(); } }
            @Override public void onStartTrackingTouch(SeekBar sb) {} @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        hrBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean u) { if (u) { ed.headRoll = p - 16; mode[0] = 1; refresh.run(); } }
            @Override public void onStartTrackingTouch(SeekBar sb) {} @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        scBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean u) { if (u) { ed.scale = 0.125f + p * 0.001f; mode[0] = 1; refresh.run(); } }
            @Override public void onStartTrackingTouch(SeekBar sb) {} @Override public void onStopTrackingTouch(SeekBar sb) {}
        });

        final float[] lastTouch = {0, 0};
        prev.setOnTouchListener((v, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) { lastTouch[0] = ev.getX(); lastTouch[1] = ev.getY(); v.getParent().requestDisallowInterceptTouchEvent(true); return true; }
            if (ev.getActionMasked() == MotionEvent.ACTION_MOVE) {
                int dx = Math.round((ev.getX() - lastTouch[0]) * 0.45f);
                int dy = Math.round((ev.getY() - lastTouch[1]) * 0.25f);
                if (dx != 0 || dy != 0) {
                    lastTouch[0] = ev.getX(); lastTouch[1] = ev.getY();
                    ed.torsoYaw = Math.max(-38, Math.min(38, ed.torsoYaw + dx));
                    ed.headYaw = Math.max(-38, Math.min(38, ed.headYaw + dx));
                    ed.headPitch = Math.max(-16, Math.min(16, ed.headPitch + dy));
                    tyBar.setProgress(ed.torsoYaw + 38); hyBar.setProgress(ed.headYaw + 38);
                    mode[0] = 1; refresh.run();
                }
                return true;
            }
            return false;
        });

        refresh.run();
        new AlertDialog.Builder(this).setTitle("Portrait Pose Guidance").setView(sv)
            .setNeutralButton("Randomize", (d, w) -> {
                PortraitRig.Result r = PortraitRig.pickRandom(new java.util.Random(System.nanoTime()));
                customPortraitPose = r.spec; portraitPoseMode = 1; savePortraitPosePrefs();
                refreshChips(); if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings(); startOrSetup();
            })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply", (d, w) -> {
                portraitPoseMode = mode[0]; customPortraitPose = ed; savePortraitPosePrefs();
                refreshChips(); if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings(); startOrSetup();
            }).show();
    }

    private void savePosePrefs() {
        prefs.edit().putInt("legit_pose_mode", legitPoseMode).putBoolean("legit_rig_rounder", legitRounder)
            .putInt("lp_pose", customPose.poseIdx).putInt("lp_build", customPose.buildIdx).putInt("lp_shoe", customPose.shoeIdx)
            .putInt("lp_yaw", customPose.yaw).putInt("lp_pitch", customPose.pitch).apply();
    }

    private void showPoseEditor() {
        final LegRig.Spec ed = customPose.copy();
        final int[] mode = {legitPoseMode};
        final boolean[] rounder = {legitRounder};

        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(dp(16), dp(12), dp(16), dp(12));
        box.setBackgroundColor(BG);
        sv.addView(box);

        TextView mLbl = tv("Pose mode", 12, MUTED); box.addView(mLbl);
        LinearLayout mRow = new LinearLayout(this);
        final TextView[] mBtns = new TextView[3];
        String[] mNames = {"Random", "Custom", "Off"};
        for (int i = 0; i < 3; i++) {
            mBtns[i] = pill(mNames[i], mode[0] == i ? ACCENT : SURFACE2, mode[0] == i ? Color.WHITE : TEXT, null);
            mRow.addView(mBtns[i], lp(0, -2, 0, 4, 6, 8)); ((LinearLayout.LayoutParams) mBtns[i].getLayoutParams()).weight = 1;
        }
        box.addView(mRow);

        TextView rLbl = tv("Leg model", 12, MUTED); box.addView(rLbl);
        LinearLayout rRow = new LinearLayout(this);
        final TextView[] rBtns = new TextView[2];
        rBtns[0] = pill("Rounder (v2)", rounder[0] ? ACCENT : SURFACE2, rounder[0] ? Color.WHITE : TEXT, null);
        rBtns[1] = pill("Training (v1)", !rounder[0] ? ACCENT : SURFACE2, !rounder[0] ? Color.WHITE : TEXT, null);
        rRow.addView(rBtns[0], lp(0, -2, 0, 4, 6, 8)); ((LinearLayout.LayoutParams) rBtns[0].getLayoutParams()).weight = 1;
        rRow.addView(rBtns[1], lp(0, -2, 0, 4, 0, 8)); ((LinearLayout.LayoutParams) rBtns[1].getLayoutParams()).weight = 1;
        box.addView(rRow);

        final ImageView prev = new ImageView(this);
        prev.setScaleType(ImageView.ScaleType.FIT_CENTER);
        prev.setBackground(rounded(0xFF000000, 14));
        roundClip(prev, 14);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(132), dp(198));
        plp.gravity = Gravity.CENTER_HORIZONTAL; plp.setMargins(0, dp(4), 0, dp(4));
        box.addView(prev, plp);
        final TextView info = tv("", 11.5f, MUTED); info.setGravity(Gravity.CENTER); box.addView(info);

        TextView pLbl = tv("Preset pose", 12, MUTED); pLbl.setPadding(0, dp(6), 0, 0); box.addView(pLbl);
        final TextView[] pBtns = new TextView[LegRig.POSE_NAMES.length];
        for (int r = 0; r < 2; r++) {
            LinearLayout pr = new LinearLayout(this);
            for (int c = 0; c < 3; c++) {
                final int k = r * 3 + c;
                pBtns[k] = pill(LegRig.POSE_NAMES[k].replace('_', ' '), ed.poseIdx == k ? ACCENT : SURFACE2, ed.poseIdx == k ? Color.WHITE : TEXT, null);
                pBtns[k].setTextSize(11.5f); pBtns[k].setPadding(dp(8), dp(7), dp(8), dp(7));
                pr.addView(pBtns[k], lp(0, -2, 0, 3, 4, 3)); ((LinearLayout.LayoutParams) pBtns[k].getLayoutParams()).weight = 1;
            }
            box.addView(pr);
        }

        final TextView yawLbl = tv("Yaw: " + ed.yaw + "\u00b0", 12, MUTED); yawLbl.setPadding(0, dp(6), 0, 0); box.addView(yawLbl);
        final SeekBar yawBar = new SeekBar(this); yawBar.setMax(90); yawBar.setProgress(ed.yaw + 45); box.addView(yawBar);
        final TextView pitchLbl = tv("Pitch: " + ed.pitch + "\u00b0", 12, MUTED); box.addView(pitchLbl);
        final SeekBar pitchBar = new SeekBar(this); pitchBar.setMax(16); pitchBar.setProgress(ed.pitch + 8); box.addView(pitchBar);

        TextView bLbl = tv("Build", 12, MUTED); bLbl.setPadding(0, dp(4), 0, 0); box.addView(bLbl);
        LinearLayout bRow = new LinearLayout(this);
        final TextView[] bBtns = new TextView[3];
        for (int i = 0; i < 3; i++) {
            bBtns[i] = pill(LegRig.BUILDS[i], ed.buildIdx == i ? ACCENT : SURFACE2, ed.buildIdx == i ? Color.WHITE : TEXT, null);
            bBtns[i].setTextSize(11.5f); bBtns[i].setPadding(dp(8), dp(6), dp(8), dp(6));
            bRow.addView(bBtns[i], lp(0, -2, 0, 3, 4, 3)); ((LinearLayout.LayoutParams) bBtns[i].getLayoutParams()).weight = 1;
        }
        box.addView(bRow);

        TextView sLbl = tv("Shoe silhouette", 12, MUTED); sLbl.setPadding(0, dp(4), 0, 0); box.addView(sLbl);
        LinearLayout sRow = new LinearLayout(this);
        final TextView[] sBtns = new TextView[4];
        for (int i = 0; i < 4; i++) {
            sBtns[i] = pill(LegRig.SHOES[i], ed.shoeIdx == i ? ACCENT : SURFACE2, ed.shoeIdx == i ? Color.WHITE : TEXT, null);
            sBtns[i].setTextSize(11f); sBtns[i].setPadding(dp(6), dp(6), dp(6), dp(6));
            sRow.addView(sBtns[i], lp(0, -2, 0, 3, 4, 3)); ((LinearLayout.LayoutParams) sBtns[i].getLayoutParams()).weight = 1;
        }
        box.addView(sRow);

        final Runnable refresh = () -> {
            ed.rounder = rounder[0];
            for (int i = 0; i < 3; i++) {
                mBtns[i].setBackground(ripple(mode[0] == i ? gradient(22, ACCENT, ACCENT2) : rounded(SURFACE2, 22), 22));
                mBtns[i].setTextColor(mode[0] == i ? Color.WHITE : TEXT);
            }
            for (int i = 0; i < 2; i++) {
                boolean on = (i == 0) == rounder[0];
                rBtns[i].setBackground(ripple(on ? gradient(22, ACCENT, ACCENT2) : rounded(SURFACE2, 22), 22));
                rBtns[i].setTextColor(on ? Color.WHITE : TEXT);
            }
            for (int i = 0; i < pBtns.length; i++) {
                pBtns[i].setBackground(ripple(ed.poseIdx == i ? gradient(22, ACCENT, ACCENT2) : rounded(SURFACE2, 22), 22));
                pBtns[i].setTextColor(ed.poseIdx == i ? Color.WHITE : TEXT);
            }
            for (int i = 0; i < bBtns.length; i++) {
                bBtns[i].setBackground(ripple(ed.buildIdx == i ? gradient(22, ACCENT, ACCENT2) : rounded(SURFACE2, 22), 22));
                bBtns[i].setTextColor(ed.buildIdx == i ? Color.WHITE : TEXT);
            }
            for (int i = 0; i < sBtns.length; i++) {
                sBtns[i].setBackground(ripple(ed.shoeIdx == i ? gradient(22, ACCENT, ACCENT2) : rounded(SURFACE2, 22), 22));
                sBtns[i].setTextColor(ed.shoeIdx == i ? Color.WHITE : TEXT);
            }
            yawLbl.setText("Yaw: " + ed.yaw + "\u00b0   (drag preview to orbit)");
            pitchLbl.setText("Pitch: " + ed.pitch + "\u00b0");
            float[] m = LegRig.getMask(ed);
            if (m != null) {
                prev.setImageBitmap(LegRig.toBitmap(m));
                info.setText(mode[0] == 2 ? "Pose guidance OFF" : (rounder[0] ? "Rounder v2" : "Training v1") + " \u00b7 " + LegRig.POSE_NAMES[ed.poseIdx]);
                info.setTextColor(MUTED);
            } else {
                info.setText("Pose out of frame \u2014 reduce yaw/pitch");
                info.setTextColor(0xFFff8a8a);
            }
        };

        for (int i = 0; i < 3; i++) { final int k = i; mBtns[i].setOnClickListener(v -> { mode[0] = k; refresh.run(); }); }
        rBtns[0].setOnClickListener(v -> { rounder[0] = true; refresh.run(); });
        rBtns[1].setOnClickListener(v -> { rounder[0] = false; refresh.run(); });
        for (int i = 0; i < pBtns.length; i++) { final int k = i; pBtns[i].setOnClickListener(v -> { ed.poseIdx = k; ed.jitter = 0; mode[0] = 1; refresh.run(); }); }
        for (int i = 0; i < bBtns.length; i++) { final int k = i; bBtns[i].setOnClickListener(v -> { ed.buildIdx = k; mode[0] = 1; refresh.run(); }); }
        for (int i = 0; i < sBtns.length; i++) { final int k = i; sBtns[i].setOnClickListener(v -> { ed.shoeIdx = k; mode[0] = 1; refresh.run(); }); }

        yawBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) { if (fromUser) { ed.yaw = p - 45; mode[0] = 1; refresh.run(); } }
            @Override public void onStartTrackingTouch(SeekBar sb) {} @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        pitchBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) { if (fromUser) { ed.pitch = p - 8; mode[0] = 1; refresh.run(); } }
            @Override public void onStartTrackingTouch(SeekBar sb) {} @Override public void onStopTrackingTouch(SeekBar sb) {}
        });

        final float[] lastTouch = {0, 0};
        prev.setOnTouchListener((v, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) { lastTouch[0] = ev.getX(); lastTouch[1] = ev.getY(); v.getParent().requestDisallowInterceptTouchEvent(true); return true; }
            if (ev.getActionMasked() == MotionEvent.ACTION_MOVE) {
                int dyaw = Math.round((ev.getX() - lastTouch[0]) * 0.45f);
                int dpitch = Math.round((ev.getY() - lastTouch[1]) * 0.15f);
                if (dyaw != 0 || dpitch != 0) {
                    lastTouch[0] = ev.getX(); lastTouch[1] = ev.getY();
                    ed.yaw = Math.max(-45, Math.min(45, ed.yaw + dyaw));
                    ed.pitch = Math.max(-8, Math.min(8, ed.pitch + dpitch));
                    yawBar.setProgress(ed.yaw + 45); pitchBar.setProgress(ed.pitch + 8);
                    mode[0] = 1; refresh.run();
                }
                return true;
            }
            return false;
        });

        refresh.run();
        new AlertDialog.Builder(this).setTitle("Legit Pose Guidance").setView(sv)
            .setNeutralButton("Randomize", (d, w) -> {
                LegRig.Result r = LegRig.pickRandom(new java.util.Random(System.nanoTime()), ed.buildIdx, ed.shoeIdx, rounder[0]);
                customPose = r.spec; legitPoseMode = 1; legitRounder = rounder[0]; savePosePrefs();
                refreshChips(); if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings(); startOrSetup();
            })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply", (d, w) -> {
                legitPoseMode = mode[0]; legitRounder = rounder[0]; customPose = ed; savePosePrefs();
                refreshChips(); if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings(); startOrSetup();
            }).show();
    }

    private void runMirrorTest() {
        testing = true; testDone = 0; testTotal = Mirrors.LIST.length + 1; cancelTest.set(false); mirrorErr.clear(); renderSettings();
        final ModelStore.Spec probe = feed.specs[modelIdx];
        new Thread(() -> {
            Mirrors.test(prefs, probe.baseUrl + probe.cond.name, (r, d, t) -> ui.post(() -> {
                testDone = d; testTotal = t; if (r.err != null) mirrorErr.put(r.prefix, r.err);
                if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings();
            }), cancelTest);
            ui.post(() -> { testing = false; if (settingsLayer.getVisibility() == View.VISIBLE) renderSettings(); if (setupPanel.getVisibility() == View.VISIBLE && !downloading) showSetup(feed.specs[modelIdx]); });
        }, "animit-mirror").start();
    }
}
