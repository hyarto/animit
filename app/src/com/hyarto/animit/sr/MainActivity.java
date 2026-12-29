package com.hyarto.animit.sr;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Standalone 100% offline Snapdragon 8 Gen 3 Local NPU Super-Resolution studio.
 * Supports multi-image batch import, Android system Share (ACTION_SEND / SEND_MULTIPLE),
 * 4-mode NPU PowerProfile (Auto / Normal / Turbo / Burst), and 5.5x zoom Before/After inspection.
 */
public final class MainActivity extends Activity implements LocalSrEngine.StateListener {
    private static final int REQ_PICK_IMAGES = 2001;
    private static final int REQ_IMPORT_MODELS = 2002;
    private static final int REQ_NOTIF_PERM = 2003;

    private SrApp app;
    private SrPrefs prefs;
    private LocalSrEngine engine;
    private Haptics haptics;
    private UiKit uiKit;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService decodePool = Executors.newSingleThreadExecutor();

    private LinearLayout root;
    private TextView statusTitleTv, statusSubTv, deviceInfoTv, modelInfoTv, powerDetailTv;
    private TextView unloadBtn, importModelBtn, restoreBundledBtn;
    private TextView powerChip, scaleChip, colorChip, autoSaveChip;
    private TextView compareBtn, saveBtn, previewInfoTv, emptyPreviewTv;
    private ZoomImageView previewImg;
    private LinearLayout queueRow;

    private float scale = 2.0f;
    private boolean colorFix = true;
    private boolean autoSaveGallery = true;

    private LocalSrEngine.SrJob selectedJob;
    private boolean showingOriginal = false;
    private String lastBoundKey = "";

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(UiKit.BG);
        getWindow().setNavigationBarColor(UiKit.BG);

        app = (SrApp) getApplication();
        prefs = app.prefs;
        engine = app.localSr;
        haptics = new Haptics(this);
        uiKit = new UiKit(this, haptics);

        scale = prefs.getScale();
        colorFix = prefs.isColorFix();
        autoSaveGallery = prefs.isAutoSaveGallery();

        setContentView(buildContentView());
        engine.addListener(this);
        requestNotificationPermissionIfNeeded();
        handleShareIntent(getIntent());
        refresh();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override protected void onDestroy() {
        engine.removeListener(this);
        decodePool.shutdownNow();
        super.onDestroy();
    }

    private View buildContentView() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UiKit.BG);
        final int padH = uiKit.dp(12);
        final int padTopBase = uiKit.dp(10);
        final int padBotBase = uiKit.dp(12);
        root.setPadding(padH, padTopBase, padH, padBotBase);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = padTopBase;
            int bot = padBotBase;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
                top = Math.max(padTopBase, sys.top + uiKit.dp(4));
                bot = Math.max(padBotBase, sys.bottom + uiKit.dp(6));
            } else {
                top = Math.max(padTopBase, insets.getSystemWindowInsetTop() + uiKit.dp(4));
                bot = Math.max(padBotBase, insets.getSystemWindowInsetBottom() + uiKit.dp(6));
            }
            v.setPadding(padH, top, padH, bot);
            return insets;
        });

        // 0. Top Brand Bar
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(uiKit.dp(2), 0, uiKit.dp(2), uiKit.dp(8));

        TextView brand = uiKit.tv("✦ Animit SR", 19f, UiKit.TEXT);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(brand);

        TextView badge = uiKit.tv(engine.isBundledVariant() ? "内置模型" : "四代通吃轻量版", 10.5f,
                engine.isBundledVariant() ? UiKit.OK_GREEN : UiKit.WARN_AMBER);
        badge.setBackground(uiKit.rounded(UiKit.SURFACE2, 10));
        badge.setPadding(uiKit.dp(8), uiKit.dp(3), uiKit.dp(8), uiKit.dp(3));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = uiKit.dp(8);
        header.addView(badge, blp);

        View spacer = new View(this);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));

        unloadBtn = uiKit.pill("释放显存", UiKit.SURFACE2, 0xFFfca5a5, () -> {
            if (engine.isBusy()) {
                Toast.makeText(this, "超分队列运行中，请稍后再释放", Toast.LENGTH_SHORT).show();
            } else {
                engine.unloadNowAsync();
                Toast.makeText(this, "已释放 NPU 模型显存", Toast.LENGTH_SHORT).show();
            }
        });
        unloadBtn.setVisibility(View.GONE);
        header.addView(unloadBtn);
        root.addView(header);

        // 1. Engine & Control Card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(uiKit.rounded(UiKit.SURFACE, 14));
        card.setPadding(uiKit.dp(14), uiKit.dp(12), uiKit.dp(14), uiKit.dp(12));

        statusTitleTv = uiKit.tv("本地 NPU 2× 超分", 14.5f, UiKit.TEXT);
        statusTitleTv.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(statusTitleTv);

        statusSubTv = uiKit.tv("纯离线 Hexagon HTP (8 Gen 2 / 3 / Elite / Gen 5) · 零网络权限", 11.5f, UiKit.MUTED);
        statusSubTv.setPadding(0, uiKit.dp(2), 0, 0);
        card.addView(statusSubTv);

        deviceInfoTv = uiKit.tv("", 11f, UiKit.ACCENT2);
        deviceInfoTv.setPadding(0, uiKit.dp(5), 0, 0);
        card.addView(deviceInfoTv);

        modelInfoTv = uiKit.tv("", 11f, UiKit.OK_GREEN);
        modelInfoTv.setPadding(0, uiKit.dp(2), 0, 0);
        card.addView(modelInfoTv);

        powerDetailTv = uiKit.tv("", 11f, UiKit.MUTED);
        powerDetailTv.setPadding(0, uiKit.dp(2), 0, uiKit.dp(7));
        card.addView(powerDetailTv);

        // Model & Benchmark row
        HorizontalScrollView mScroll = new HorizontalScrollView(this);
        mScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout modelRow = new LinearLayout(this);
        modelRow.setGravity(Gravity.CENTER_VERTICAL);

        importModelBtn = uiKit.pill("📥 导入模型 (.zip/.bin)", UiKit.SURFACE2, UiKit.OK_GREEN, this::launchModelPicker);
        uiKit.addChip(modelRow, importModelBtn);

        if (engine.isBundledVariant()) {
            restoreBundledBtn = uiKit.pill("♻ 恢复内置", UiKit.SURFACE2, UiKit.ACCENT2, () -> {
                if (engine.isBusy()) {
                    Toast.makeText(this, "队列运行中，请稍候", Toast.LENGTH_SHORT).show();
                    return;
                }
                engine.restoreBundledModelsAsync((ok, msg) -> {
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                    refresh();
                });
            });
            restoreBundledBtn.setVisibility(View.GONE);
            uiKit.addChip(modelRow, restoreBundledBtn);
        } else {
            TextView dlBtn = uiKit.pill("🌐 下载模型包", UiKit.SURFACE2, UiKit.ACCENT2, () -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(LocalSrEngine.MODEL_RELEASE_URL)));
                } catch (Exception e) {
                    Toast.makeText(this, "无法打开浏览器", Toast.LENGTH_SHORT).show();
                }
            });
            uiKit.addChip(modelRow, dlBtn);
        }

        modelRow.addView(uiKit.pill("⚡ NPU测速", UiKit.SURFACE2, UiKit.WARN_AMBER, () -> {
            if (!engine.hasAllModels()) {
                Toast.makeText(this, engine.isBundledVariant() ? "内置模型解压中，请稍候…" : "请先导入模型包再测速",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (engine.isBusy()) {
                Toast.makeText(this, "当前有任务在运行，请稍候", Toast.LENGTH_SHORT).show();
                return;
            }
            Toast.makeText(this, "开始 3 档 NPU 测速（平衡/Turbo/Burst，约 8 秒）…", Toast.LENGTH_SHORT).show();
            engine.runBenchmarkAsync(rep -> {
                if (previewInfoTv != null && rep != null && !rep.isEmpty()) {
                    previewInfoTv.setText(rep);
                    previewInfoTv.setVisibility(View.VISIBLE);
                }
                haptics.confirmDone();
                Toast.makeText(this, "3 档 NPU 测速完成！", Toast.LENGTH_SHORT).show();
            });
        }));
        mScroll.addView(modelRow);
        card.addView(mScroll);

        // Primary Batch Import CTA
        LinearLayout ctaRow = new LinearLayout(this);
        ctaRow.setPadding(0, uiKit.dp(8), 0, uiKit.dp(7));
        TextView pickBtn = uiKit.pill("+ 批量导入图片超分（支持多选）", UiKit.ACCENT, Color.WHITE, () -> {
            if (!engine.hasAllModels()) {
                Toast.makeText(this,
                        engine.isBundledVariant() ? "内置模型正在解压，1 秒后重试…" : "请先点上方「📥 导入模型」载入 .zip / .bin 模型包",
                        Toast.LENGTH_LONG).show();
                return;
            }
            launchImagePicker();
        });
        pickBtn.setTypeface(Typeface.DEFAULT_BOLD);
        ctaRow.addView(pickBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        card.addView(ctaRow);

        // Options chips row
        HorizontalScrollView optScroll = new HorizontalScrollView(this);
        optScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout optRow = new LinearLayout(this);

        powerChip = uiKit.pill("功耗: 自动", UiKit.SURFACE2, UiKit.OK_GREEN, () -> {
            int next = (engine.getPowerProfile() + 1) % 4;
            prefs.setPowerProfile(next);
            engine.setPowerProfile(next);
            haptics.markSwitch(null, true);
            updateOptionChips();
            Toast.makeText(this, engine.getPowerDetailLine(), Toast.LENGTH_SHORT).show();
        });
        scaleChip = uiKit.pill("倍率: 2×", UiKit.SURFACE2, UiKit.TEXT, () -> {
            scale = (scale > 1.75f) ? 1.5f : 2.0f;
            prefs.setScale(scale);
            updateOptionChips();
        });
        colorChip = uiKit.pill("色彩对齐: 开", UiKit.SURFACE2, UiKit.OK_GREEN, () -> {
            colorFix = !colorFix;
            prefs.setColorFix(colorFix);
            updateOptionChips();
        });
        autoSaveChip = uiKit.pill("自动存相册: 开", UiKit.SURFACE2, UiKit.OK_GREEN, () -> {
            autoSaveGallery = !autoSaveGallery;
            prefs.setAutoSaveGallery(autoSaveGallery);
            updateOptionChips();
        });
        uiKit.addChip(optRow, powerChip);
        uiKit.addChip(optRow, scaleChip);
        uiKit.addChip(optRow, colorChip);
        optRow.addView(autoSaveChip);
        optScroll.addView(optRow);
        card.addView(optScroll);

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = uiKit.dp(10);
        root.addView(card, clp);

        // 2. Batch Queue Strip
        HorizontalScrollView qScroll = new HorizontalScrollView(this);
        qScroll.setHorizontalScrollBarEnabled(false);
        queueRow = new LinearLayout(this);
        queueRow.setGravity(Gravity.CENTER_VERTICAL);
        qScroll.addView(queueRow);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.bottomMargin = uiKit.dp(8);
        root.addView(qScroll, qlp);

        // 3. Interactive 5.5x Zoomable Before/After Preview Card
        FrameLayout prevBox = new FrameLayout(this);
        prevBox.setBackground(uiKit.rounded(UiKit.SURFACE, 14));
        uiKit.roundClip(prevBox, 14);

        previewImg = new ZoomImageView(this);
        previewImg.setOnZoomHaptic(() -> haptics.tick(previewImg));
        previewImg.setOnSingleTap(() -> {
            if (selectedJob == null || selectedJob.outPngFile == null) return;
            showingOriginal = !showingOriginal;
            haptics.tick(previewImg);
            bindPreviewBitmap(true);
        });
        prevBox.addView(previewImg, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyPreviewTv = uiKit.tv(
                "点击上方「+ 批量导入图片超分」或从相册直接分享到 Animit SR\n"
                        + "本地 8 Gen 3 NPU 常驻连续批量处理（支持后台/锁屏）\n"
                        + "完成后支持双指 5.5× 放大 · 单击图片瞬切原图 / 2×SR 对比",
                12.5f, UiKit.MUTED);
        emptyPreviewTv.setGravity(Gravity.CENTER);
        emptyPreviewTv.setPadding(uiKit.dp(24), uiKit.dp(24), uiKit.dp(24), uiKit.dp(24));
        prevBox.addView(emptyPreviewTv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout overlayBar = new LinearLayout(this);
        overlayBar.setGravity(Gravity.CENTER_VERTICAL);
        overlayBar.setPadding(uiKit.dp(10), uiKit.dp(10), uiKit.dp(10), uiKit.dp(6));
        compareBtn = uiKit.pill("当前: 2×SR (点切原图)", 0xCC16161e, UiKit.OK_GREEN, () -> {
            if (selectedJob == null || selectedJob.outPngFile == null) return;
            showingOriginal = !showingOriginal;
            bindPreviewBitmap(true);
        });
        compareBtn.setVisibility(View.GONE);
        saveBtn = uiKit.pill("存相册", 0xCC16161e, UiKit.TEXT, this::saveSelectedToGallery);
        saveBtn.setVisibility(View.GONE);
        uiKit.addChip(overlayBar, compareBtn);
        overlayBar.addView(saveBtn);
        prevBox.addView(overlayBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END));

        previewInfoTv = uiKit.tv("", 11f, UiKit.TEXT);
        previewInfoTv.setBackground(uiKit.rounded(0xBB0c0c11, 10));
        previewInfoTv.setPadding(uiKit.dp(10), uiKit.dp(5), uiKit.dp(10), uiKit.dp(5));
        previewInfoTv.setVisibility(View.GONE);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        ilp.leftMargin = uiKit.dp(10);
        ilp.bottomMargin = uiKit.dp(10);
        ilp.rightMargin = uiKit.dp(10);
        prevBox.addView(previewInfoTv, ilp);

        root.addView(prevBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        updateOptionChips();
        return root;
    }

    private void launchImagePicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_PICK_IMAGES);
    }

    private void launchModelPicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_IMPORT_MODELS);
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF_PERM);
        }
    }

    @SuppressWarnings("deprecation")
    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        ArrayList<Uri> shared = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) shared.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) shared.addAll(list);
        }
        if (!shared.isEmpty()) {
            // Clear action so rotation / resume won't re-enqueue
            intent.setAction(Intent.ACTION_MAIN);
            enqueuePickedUris(shared);
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        ArrayList<Uri> picked = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) picked.add(u);
            }
        } else if (data.getData() != null) {
            picked.add(data.getData());
        }
        if (picked.isEmpty()) return;

        if (requestCode == REQ_PICK_IMAGES) {
            enqueuePickedUris(picked);
        } else if (requestCode == REQ_IMPORT_MODELS) {
            Toast.makeText(this, "正在导入本地 SR 模型…", Toast.LENGTH_SHORT).show();
            engine.importFromUrisAsync(picked, (ok, msg) -> {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                refresh();
            });
        }
    }

    private void enqueuePickedUris(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        if (!engine.hasAllModels() && !engine.isBundledVariant()) {
            Toast.makeText(this, "请先导入模型包 (.zip / .bin) 再批量超分", Toast.LENGTH_LONG).show();
            return;
        }
        LocalSrEngine.SrJob first = null;
        for (int i = 0; i < uris.size(); i++) {
            Uri u = uris.get(i);
            String label = LocalSrEngine.queryDisplayName(getContentResolver(), u);
            LocalSrEngine.SrJob j = engine.enqueueImage(u, label, scale, colorFix, autoSaveGallery);
            if (first == null) first = j;
        }
        if (selectedJob == null && first != null) {
            selectedJob = first;
            showingOriginal = false;
        }
        BackgroundWorkService.syncState(this);
        Toast.makeText(this, "已加入 " + uris.size() + " 张到本地 NPU 超分队列", Toast.LENGTH_SHORT).show();
        refresh();
    }

    @Override public void onLocalSrStateChanged() {
        refresh();
    }

    private void refresh() {
        if (root == null) return;
        boolean loaded = engine.isModelLoaded();
        boolean ready = engine.hasAllModels();
        int pending = engine.getPendingCount();
        String prog = engine.getActiveProgress();

        if (prog != null) {
            statusTitleTv.setText("⚡ " + prog + (pending > 1 ? (" (队列余 " + pending + ")") : ""));
            statusTitleTv.setTextColor(UiKit.WARN_AMBER);
        } else if (loaded) {
            statusTitleTv.setText("✓ 本地 NPU 已常驻就绪");
            statusTitleTv.setTextColor(UiKit.OK_GREEN);
        } else if (ready) {
            statusTitleTv.setText("本地 NPU 2× 超分 · 模型已就绪");
            statusTitleTv.setTextColor(UiKit.TEXT);
        } else {
            statusTitleTv.setText(engine.isBundledVariant() ? "正在初始化内置模型…" : "待导入模型包 (.zip / .bin)");
            statusTitleTv.setTextColor(UiKit.WARN_ORANGE);
        }

        String sub = engine.getLastTimingSummary();
        if (engine.getLastError() != null && prog == null) {
            statusSubTv.setText("最近错误: " + engine.getLastError());
            statusSubTv.setTextColor(0xFFfca5a5);
        } else if (sub != null && !sub.isEmpty()) {
            statusSubTv.setText("上次: " + sub);
            statusSubTv.setTextColor(UiKit.MUTED);
        } else {
            statusSubTv.setText("纯离线 Hexagon HTP (v73/v75/v79/v81) · 零网络权限");
            statusSubTv.setTextColor(UiKit.MUTED);
        }

        if (deviceInfoTv != null) {
            deviceInfoTv.setText(engine.getDeviceChipDisplay());
            deviceInfoTv.setTextColor(engine.getDeviceArch().isEmpty() ? UiKit.WARN_ORANGE : UiKit.ACCENT2);
        }

        modelInfoTv.setText(engine.getModelStatusLine());
        modelInfoTv.setTextColor(engine.isModelArchMismatch() ? UiKit.ERR_RED : (ready ? UiKit.OK_GREEN : UiKit.WARN_ORANGE));

        powerDetailTv.setText(engine.getPowerDetailLine());
        int eff = engine.peekEffectiveCorner();
        powerDetailTv.setTextColor(eff == 0 ? UiKit.OK_GREEN : (eff == 2 ? UiKit.WARN_AMBER : UiKit.MUTED));

        importModelBtn.setText(ready ? "📥 替换模型 (.zip/.bin)" : "📥 导入模型 (.zip/.bin)");
        if (restoreBundledBtn != null) {
            restoreBundledBtn.setVisibility(engine.isCustomOverride() ? View.VISIBLE : View.GONE);
        }
        unloadBtn.setVisibility(loaded && !engine.isBusy() ? View.VISIBLE : View.GONE);
        updateOptionChips();

        List<LocalSrEngine.SrJob> jobs = engine.getJobsSnapshot();
        queueRow.removeAllViews();
        if (!jobs.isEmpty()) {
            if (selectedJob == null || selectedJob.status != LocalSrEngine.SrJob.STATUS_DONE) {
                for (LocalSrEngine.SrJob j : jobs) {
                    if (j.status == LocalSrEngine.SrJob.STATUS_DONE) {
                        selectedJob = j;
                        showingOriginal = false;
                        break;
                    }
                }
            }
            for (LocalSrEngine.SrJob j : jobs) {
                boolean isSel = (selectedJob != null && selectedJob.id.equals(j.id));
                String prefix;
                int fg;
                if (j.status == LocalSrEngine.SrJob.STATUS_DONE) {
                    prefix = "✓ ";
                    fg = isSel ? Color.WHITE : UiKit.OK_GREEN;
                } else if (j.status == LocalSrEngine.SrJob.STATUS_RUNNING) {
                    prefix = "⚡ ";
                    fg = UiKit.WARN_AMBER;
                } else if (j.status == LocalSrEngine.SrJob.STATUS_FAILED) {
                    prefix = "✕ ";
                    fg = 0xFFfca5a5;
                } else {
                    prefix = "… ";
                    fg = UiKit.MUTED;
                }
                int bg = isSel ? UiKit.ACCENT : UiKit.SURFACE2;
                String shortLbl = j.label.length() > 12 ? j.label.substring(0, 12) : j.label;
                TextView p = uiKit.pill(prefix + shortLbl, bg, fg, () -> {
                    selectedJob = j;
                    showingOriginal = false;
                    refresh();
                });
                uiKit.addChip(queueRow, p);
            }
            int unsaved = engine.countUnsavedDoneJobs();
            if (unsaved > 0) {
                TextView saveAll = uiKit.pill("全部存相册 (" + unsaved + ")", 0xFF059669, Color.WHITE, () ->
                        engine.saveAllUnsavedToGalleryAsync((ok, msg) -> {
                            haptics.confirmDone();
                            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                        }));
                uiKit.addChip(queueRow, saveAll);
            }
            TextView clr = uiKit.pill("清空已完成", UiKit.SURFACE2, UiKit.MUTED, () -> {
                engine.clearFinishedJobs();
                selectedJob = null;
                lastBoundKey = "";
                previewImg.setImageDrawable(null);
                refresh();
            });
            queueRow.addView(clr);
        }

        bindPreviewBitmap(false);
    }

    private void bindPreviewBitmap(boolean keepZoom) {
        LocalSrEngine.SrJob job = selectedJob;
        if (job == null || job.outPngFile == null || !job.outPngFile.isFile()) {
            emptyPreviewTv.setVisibility(View.VISIBLE);
            compareBtn.setVisibility(View.GONE);
            saveBtn.setVisibility(View.GONE);
            if (job != null && (job.status == LocalSrEngine.SrJob.STATUS_RUNNING
                    || job.status == LocalSrEngine.SrJob.STATUS_QUEUED)) {
                emptyPreviewTv.setText("正在处理 " + job.label + "\n" + job.progressText);
            } else if (job != null && job.status == LocalSrEngine.SrJob.STATUS_FAILED) {
                emptyPreviewTv.setText("处理失败：" + job.progressText);
            } else {
                emptyPreviewTv.setText(
                        "点击上方「+ 批量导入图片超分」或从相册直接分享到 Animit SR\n"
                                + "本地 8 Gen 3 NPU 常驻连续批量处理（支持后台/锁屏）\n"
                                + "完成后支持双指 5.5× 放大 · 单击图片瞬切原图 / 2×SR 对比");
            }
            if (job != null) previewInfoTv.setVisibility(View.GONE);
            return;
        }

        emptyPreviewTv.setVisibility(View.GONE);
        compareBtn.setVisibility(View.VISIBLE);
        saveBtn.setVisibility(View.VISIBLE);
        compareBtn.setText(showingOriginal ? "当前: 原图 (点切 2×SR)" : "当前: 2×SR (点切原图)");
        compareBtn.setTextColor(showingOriginal ? UiKit.WARN_AMBER : UiKit.OK_GREEN);
        saveBtn.setText(job.savedToGallery ? "已存相册 ✓" : "存相册");
        previewInfoTv.setText(job.summary);
        previewInfoTv.setVisibility(View.VISIBLE);

        final File targetFile = (showingOriginal && job.srcPreviewFile != null && job.srcPreviewFile.isFile())
                ? job.srcPreviewFile : job.outPngFile;
        final String key = job.id + ":" + (showingOriginal ? "orig" : "sr");
        if (key.equals(lastBoundKey)) return;
        lastBoundKey = key;

        decodePool.execute(() -> {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bmp = BitmapFactory.decodeFile(targetFile.getAbsolutePath(), opts);
            if (bmp != null) {
                ui.post(() -> {
                    if (key.equals(lastBoundKey)) {
                        if (keepZoom) previewImg.setBitmapKeepZoom(bmp);
                        else previewImg.setBitmapReset(bmp);
                    }
                });
            }
        });
    }

    private void saveSelectedToGallery() {
        LocalSrEngine.SrJob job = selectedJob;
        if (job == null || job.outPngFile == null || !job.outPngFile.isFile()) return;
        decodePool.execute(() -> {
            boolean ok = false;
            try {
                byte[] buf = LocalSrEngine.readAllBytes(job.outPngFile);
                ok = LocalSrEngine.savePngToGallery(this, job.label, buf);
                if (ok) job.savedToGallery = true;
            } catch (Exception ignored) {
            }
            final boolean fOk = ok;
            ui.post(() -> {
                if (fOk) haptics.confirmDone();
                Toast.makeText(this,
                        fOk ? "已保存无损 PNG 到 Pictures/AnimitSR" : "保存失败",
                        Toast.LENGTH_SHORT).show();
                refresh();
            });
        });
    }

    private void updateOptionChips() {
        if (powerChip != null) {
            powerChip.setText(engine.getPowerChipText());
            int eff = engine.peekEffectiveCorner();
            powerChip.setTextColor(eff == 0 ? UiKit.OK_GREEN : (eff == 2 ? UiKit.WARN_AMBER : UiKit.ACCENT2));
        }
        scaleChip.setText(scale > 1.75f ? "倍率: 2×" : "倍率: 1.5×");
        colorChip.setText(colorFix ? "色彩对齐: 开" : "色彩对齐: 关");
        colorChip.setTextColor(colorFix ? UiKit.OK_GREEN : UiKit.MUTED);
        autoSaveChip.setText(autoSaveGallery ? "自动存相册: 开" : "自动存相册: 关");
        autoSaveChip.setTextColor(autoSaveGallery ? UiKit.OK_GREEN : UiKit.MUTED);
    }
}
