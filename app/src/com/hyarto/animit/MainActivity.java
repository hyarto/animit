package com.hyarto.animit;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {
    private static final int PREFETCH = 8, KEEP_BITMAPS = 24;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayList<Generator.Item> items = new ArrayList<>();
    private Schema schema;
    private SharedPreferences prefs;
    private int modelIdx, styleIdx;                   // styleIdx 0 = random
    private Generator gen; private GenListener genLis;
    private boolean generating = false, failed = false;

    private ListView list; private FeedAdapter adapter;
    private TextView status; private Button modelBtn, styleBtn;
    private LinearLayout setupPanel; private TextView setupText; private ProgressBar setupBar; private Button setupBtn;
    private AtomicBoolean cancelDl = new AtomicBoolean(false); private boolean downloading = false;

    private float dp;
    private int dp(float v) { return Math.round(v * dp); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        prefs = getSharedPreferences("animit", MODE_PRIVATE);
        modelIdx = Math.min(prefs.getInt("model", 0), ModelStore.ALL.length - 1);
        styleIdx = prefs.getInt("style", 0);
        try { schema = new Schema(readAsset("attributes-anime.json")); } catch (Exception e) { throw new RuntimeException(e); }
        if (styleIdx > schema.styles().length) styleIdx = 0;
        getWindow().setStatusBarColor(0xFF101014); getWindow().setNavigationBarColor(0xFF101014);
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

    // ---------------------------------------------------------------- UI
    private Button flatButton(String t) {
        Button x = new Button(this); x.setText(t); x.setAllCaps(false); x.setTextColor(Color.WHITE); x.setTextSize(13);
        GradientDrawable g = new GradientDrawable(); g.setColor(0xFF2b2b36); g.setCornerRadius(dp(18)); x.setBackground(g);
        x.setPadding(dp(14), 0, dp(14), 0); x.setMinHeight(0); x.setMinimumHeight(dp(36));
        return x;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setBackgroundColor(0xFF101014);
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this); bar.setOrientation(LinearLayout.HORIZONTAL); bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(6), dp(12), dp(6));
        TextView title = new TextView(this); title.setText("Animit"); title.setTextColor(Color.WHITE); title.setTextSize(20);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        modelBtn = flatButton(""); styleBtn = flatButton("");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)); lp.leftMargin = dp(8);
        bar.addView(modelBtn, lp); bar.addView(styleBtn, lp);
        modelBtn.setOnClickListener(v -> chooseModel()); styleBtn.setOnClickListener(v -> chooseStyle());
        root.addView(bar);

        status = new TextView(this); status.setTextColor(0xFF9a9aaa); status.setTextSize(11); status.setPadding(dp(14), 0, dp(14), dp(4));
        root.addView(status);

        FrameLayout body = new FrameLayout(this);
        list = new ListView(this); list.setDivider(null); list.setBackgroundColor(0xFF101014); list.setSelector(android.R.color.transparent);
        adapter = new FeedAdapter(); list.setAdapter(adapter);
        body.addView(list, new FrameLayout.LayoutParams(-1, -1));

        setupPanel = new LinearLayout(this); setupPanel.setOrientation(LinearLayout.VERTICAL); setupPanel.setGravity(Gravity.CENTER);
        setupPanel.setBackgroundColor(0xFF101014); setupPanel.setPadding(dp(28), dp(28), dp(28), dp(28)); setupPanel.setClickable(true);
        setupText = new TextView(this); setupText.setTextColor(Color.WHITE); setupText.setTextSize(15); setupText.setGravity(Gravity.CENTER);
        setupBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); setupBar.setMax(1000);
        setupBtn = flatButton("Download");
        setupPanel.addView(setupText, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-1, dp(12)); pl.topMargin = dp(18); pl.bottomMargin = dp(18);
        setupPanel.addView(setupBar, pl);
        setupPanel.addView(setupBtn, new LinearLayout.LayoutParams(-2, dp(44)));
        body.addView(setupPanel, new FrameLayout.LayoutParams(-1, -1));
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        refreshButtons();
    }

    private void refreshButtons() {
        modelBtn.setText(ModelStore.ALL[modelIdx].label.split(" \u00b7 ")[0]);
        styleBtn.setText(styleIdx == 0 ? "style: any" : schema.styles()[styleIdx - 1].replace('_', ' '));
    }

    private void chooseModel() {
        String[] names = new String[ModelStore.ALL.length];
        for (int i = 0; i < names.length; i++) names[i] = ModelStore.ALL[i].label + (ModelStore.ready(this, ModelStore.ALL[i]) ? "" : "  (download)");
        new AlertDialog.Builder(this).setTitle("Model").setSingleChoiceItems(names, modelIdx, (d, w) -> {
            d.dismiss();
            if (w != modelIdx) { modelIdx = w; prefs.edit().putInt("model", w).apply(); refreshButtons(); startOrSetup(); }
        }).show();
    }

    private void chooseStyle() {
        String[] st = schema.styles(); String[] names = new String[st.length + 1];
        names[0] = "Any style (random)"; for (int i = 0; i < st.length; i++) names[i + 1] = st[i].replace('_', ' ');
        new AlertDialog.Builder(this).setTitle("Style").setSingleChoiceItems(names, styleIdx, (d, w) -> {
            d.dismiss();
            if (w != styleIdx) { styleIdx = w; prefs.edit().putInt("style", w).apply(); refreshButtons(); startOrSetup(); }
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
        items.clear(); adapter.notifyDataSetChanged(); failed = false;
        if (!ModelStore.ready(this, spec)) {
            generating = false; gen = null; genLis = null;
            showSetup(spec);
            return;
        }
        setupPanel.setVisibility(View.GONE);
        generating = true;
        genLis = new GenListener();
        gen = new Generator(this, spec, schema, styleIdx, genLis, gen);
        gen.start(); gen.want(PREFETCH);
        list.setSelection(0);
    }

    private void showSetup(ModelStore.Spec spec) {
        setupPanel.setVisibility(View.VISIBLE);
        status.setText("");
        long mb = spec.totalBytes() / 1048576;
        setupText.setText("Animit needs the " + spec.label + " NPU model (\u2248" + mb + " MB, one-time download from the Legit-DiT-LiteRT prerelease).\n\n"
                + "Qualcomm Snapdragon 8 Gen 3 (Hexagon V75) required.\nYou can also adb-push the files to:\n" + ModelStore.dir(this));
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
                ModelStore.download(this, spec, (done, total) -> ui.post(() -> {
                    setupBar.setProgress((int) (done * 1000 / total));
                    setupText.setText(String.format("Downloading %s\n%d / %d MB", spec.label.split(" \u00b7 ")[0], done >> 20, total >> 20));
                }), cancelDl);
                ui.post(() -> { downloading = false; startOrSetup(); });
            } catch (Exception e) {
                ui.post(() -> { downloading = false; showSetup(spec); setupText.append("\n\nDownload failed: " + e.getMessage() + "\n(tap to retry/resume)"); });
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
    @Override protected void onDestroy() { super.onDestroy(); cancelDl.set(true); stopGenerator(); }

    // ---------------------------------------------------------------- feed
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

    private final class FeedAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size() + (generating ? 1 : 0); }
        @Override public Object getItem(int i) { return i < items.size() ? items.get(i) : null; }
        @Override public long getItemId(int i) { return i; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int i) { return i < items.size() ? 0 : 1; }

        @Override public View getView(int pos, View cv, ViewGroup parent) {
            if (gen != null) gen.want(pos + PREFETCH + 1);
            if (pos >= items.size()) return footer(cv);
            Card c;
            if (cv == null) { c = new Card(); cv = c.root; cv.setTag(c); } else c = (Card) cv.getTag();
            Generator.Item it = items.get(pos);
            Bitmap bmp = it.bmp != null ? it.bmp : BitmapFactory.decodeFile(it.file.getPath());
            if (bmp != null) { c.img.setRatio((float) bmp.getHeight() / bmp.getWidth()); c.img.setImageBitmap(bmp); }
            c.cap.setText(it.caption); c.info.setText(it.info);
            c.save.setOnClickListener(v -> save(it));
            return cv;
        }

        private View footer(View cv) {
            if (cv != null) return cv;
            LinearLayout l = new LinearLayout(MainActivity.this); l.setGravity(Gravity.CENTER); l.setPadding(0, dp(30), 0, dp(60));
            l.addView(new ProgressBar(MainActivity.this), new LinearLayout.LayoutParams(dp(36), dp(36)));
            l.setLayoutParams(new AbsListView.LayoutParams(-1, -2));
            return l;
        }
    }

    private final class Card {
        final LinearLayout root; final AspectImageView img; final TextView cap, info, save;
        Card() {
            root = new LinearLayout(MainActivity.this); root.setOrientation(LinearLayout.VERTICAL);
            FrameLayout wrap = new FrameLayout(MainActivity.this); wrap.setPadding(dp(10), dp(8), dp(10), dp(8));
            LinearLayout card = new LinearLayout(MainActivity.this); card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable g = new GradientDrawable(); g.setColor(0xFF1b1b22); g.setCornerRadius(dp(16)); card.setBackground(g);
            card.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(16)); }
            });
            card.setClipToOutline(true);
            img = new AspectImageView(MainActivity.this);
            card.addView(img, new LinearLayout.LayoutParams(-1, -2));
            LinearLayout row = new LinearLayout(MainActivity.this); row.setPadding(dp(14), dp(10), dp(10), dp(12)); row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout txt = new LinearLayout(MainActivity.this); txt.setOrientation(LinearLayout.VERTICAL);
            cap = new TextView(MainActivity.this); cap.setTextColor(0xFFe8e8f0); cap.setTextSize(13);
            info = new TextView(MainActivity.this); info.setTextColor(0xFF77778a); info.setTextSize(10); info.setPadding(0, dp(4), 0, 0);
            txt.addView(cap); txt.addView(info);
            row.addView(txt, new LinearLayout.LayoutParams(0, -2, 1));
            save = new TextView(MainActivity.this); save.setText("\u2665 Save"); save.setTextColor(0xFFff7aa8); save.setTextSize(14);
            save.setPadding(dp(14), dp(10), dp(14), dp(10));
            row.addView(save);
            card.addView(row, new LinearLayout.LayoutParams(-1, -2));
            wrap.addView(card, new FrameLayout.LayoutParams(-1, -2));
            root.addView(wrap, new LinearLayout.LayoutParams(-1, -2));
        }
    }
}
