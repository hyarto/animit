package com.hyarto.animit.remote;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;

/**
 * Experimental "✦ 本地 SR" tab: pick arbitrary single/multiple images from device storage
 * and run resident QNN HTP v75 Mini-SR (0.34B VTCM-GAN + PrunedFlux-Enc + PyramidTAE-Dec)
 * in a continuous queue without unloading models, with zoomable Before/After comparison.
 */
final class SrTabController implements LocalSrEngine.StateListener {
    interface Host {
        void onPickImagesRequested();
        void onImportModelsRequested();
    }

    private final Context ctx;
    private final AnimitApp app;
    private final UiKit uiKit;
    private final LocalSrEngine engine;
    private final ExecutorService decodePool;
    private final Handler ui;
    private final Host host;

    private LinearLayout root;
    private TextView statusTitleTv, statusSubTv, modelInfoTv, unloadBtn, importModelBtn;
    private TextView scaleChip, colorChip, autoSaveChip, engineChip, powerChip;
    private TextView compareBtn, saveBtn, previewInfoTv, emptyPreviewTv;
    private ZoomImageView previewImg;
    private LinearLayout queueRow;

    private float scale = 2.0f;
    private boolean colorFix = true;
    private boolean autoSaveGallery = true;
    private boolean preferServer = false;

    private LocalSrEngine.ExpJob selectedJob;
    private boolean showingOriginal = false;
    private String lastBoundKey = "";

    SrTabController(Context ctx, AnimitApp app, UiKit uiKit, LocalSrEngine engine,
                    ExecutorService decodePool, Handler ui, Host host) {
        this.ctx = ctx;
        this.app = app;
        this.uiKit = uiKit;
        this.engine = engine;
        this.decodePool = decodePool;
        this.ui = ui;
        this.host = host;
    }

    View buildView() {
        root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(uiKit.dp(14), uiKit.dp(4), uiKit.dp(14), uiKit.dp(12));
        root.setVisibility(View.GONE);

        // 1. Engine Status Card
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(uiKit.rounded(UiKit.SURFACE, UiKit.CARD_RADIUS));
        card.setPadding(uiKit.dp(14), uiKit.dp(12), uiKit.dp(14), uiKit.dp(12));

        LinearLayout topCard = new LinearLayout(ctx);
        topCard.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titleCol = new LinearLayout(ctx);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        statusTitleTv = uiKit.tv("本地 NPU Mini-SR (外置模型)", 14f, UiKit.TEXT);
        statusTitleTv.setTypeface(Typeface.DEFAULT_BOLD);
        statusSubTv = uiKit.tv("支持导入 .zip 模型包或单个 .bin 热替换 · 队列常驻不卸载", 11.5f, UiKit.MUTED);
        titleCol.addView(statusTitleTv);
        titleCol.addView(statusSubTv);
        topCard.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        unloadBtn = uiKit.pill("释放显存", UiKit.SURFACE2, UiKit.DANGER, () -> {
            if (engine.isBusy()) {
                Toast.makeText(ctx, "队列运行中，请稍后再释放", Toast.LENGTH_SHORT).show();
            } else {
                engine.unloadNowAsync();
                Toast.makeText(ctx, "已释放本地 NPU 模型显存", Toast.LENGTH_SHORT).show();
            }
        });
        unloadBtn.setVisibility(View.GONE);
        topCard.addView(unloadBtn);
        card.addView(topCard);

        modelInfoTv = uiKit.tv("", 11f, UiKit.MUTED);
        modelInfoTv.setPadding(0, uiKit.dp(6), 0, uiKit.dp(4));
        card.addView(modelInfoTv);

        LinearLayout modelRow = new LinearLayout(ctx);
        modelRow.setGravity(Gravity.CENTER_VERTICAL);
        importModelBtn = uiKit.pill("导入模型 (.zip/.bin)", UiKit.SURFACE2, UiKit.TEXT, () -> {
            if (host != null) host.onImportModelsRequested();
        });
        TextView dlModelBtn = uiKit.pill("下载模型包", UiKit.SURFACE2, UiKit.TEXT, () -> {
            try {
                ctx.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(LocalSrEngine.MODEL_RELEASE_URL)));
            } catch (Exception e) {
                Toast.makeText(ctx, "无法打开浏览器", Toast.LENGTH_SHORT).show();
            }
        });
        uiKit.icon(importModelBtn, Icons.DOWNLOAD, UiKit.MUTED);
        uiKit.icon(dlModelBtn, Icons.GLOBE, UiKit.MUTED);
        uiKit.addChip(modelRow, importModelBtn);
        uiKit.addChip(modelRow, dlModelBtn);
        TextView benchBtn = uiKit.pill("NPU测速", UiKit.SURFACE2, UiKit.TEXT, () -> {
            if (!engine.hasAllModels()) {
                Toast.makeText(ctx, "请先导入模型包再测速", Toast.LENGTH_SHORT).show();
                return;
            }
            if (engine.isBusy()) {
                Toast.makeText(ctx, "当前有任务在运行，请稍候", Toast.LENGTH_SHORT).show();
                return;
            }
            Toast.makeText(ctx, "开始 3 档 NPU 基准测速（平衡/Turbo/Burst，约 8 秒）…", Toast.LENGTH_SHORT).show();
            engine.runProfileMatrixAsync(rep -> {
                if (previewInfoTv != null && rep != null && !rep.isEmpty()) {
                    previewInfoTv.setText(rep);
                    previewInfoTv.setVisibility(View.VISIBLE);
                }
                Toast.makeText(ctx, "NPU 测速完成！", Toast.LENGTH_SHORT).show();
            });
        });
        uiKit.icon(benchBtn, Icons.BOLT, UiKit.MUTED);
        modelRow.addView(benchBtn);
        HorizontalScrollView modelScroll = new HorizontalScrollView(ctx);
        modelScroll.setHorizontalScrollBarEnabled(false);
        uiKit.fadeEdges(modelScroll);
        modelScroll.addView(modelRow);
        card.addView(modelScroll);

        // Primary Pick CTA + options row
        LinearLayout ctaRow = new LinearLayout(ctx);
        ctaRow.setGravity(Gravity.CENTER_VERTICAL);
        ctaRow.setPadding(0, uiKit.dp(8), 0, uiKit.dp(6));
        TextView pickBtn = uiKit.primary("选图加入超分队列（支持多选）", () -> {
            if (!preferServer && !engine.hasAllModels()) {
                Toast.makeText(ctx, "请先点上方「导入模型」导入 .zip 模型包（或切换优先 .18）", Toast.LENGTH_LONG).show();
                return;
            }
            if (host != null) host.onPickImagesRequested();
        });
        ctaRow.addView(pickBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        card.addView(ctaRow);

        HorizontalScrollView optScroll = new HorizontalScrollView(ctx);
        optScroll.setHorizontalScrollBarEnabled(false);
        uiKit.fadeEdges(optScroll);
        LinearLayout optRow = new LinearLayout(ctx);
        scaleChip = uiKit.pill("倍率: 2×", UiKit.SURFACE2, UiKit.TEXT, () -> {
            scale = (scale > 1.75f) ? 1.5f : 2.0f;
            updateOptionChips();
        });
        colorChip = uiKit.pill("色彩对齐: 开", UiKit.SURFACE2, UiKit.OK_GREEN, () -> {
            colorFix = !colorFix;
            updateOptionChips();
        });
        autoSaveChip = uiKit.pill("自动存相册: 开", UiKit.SURFACE2, UiKit.OK_GREEN, () -> {
            autoSaveGallery = !autoSaveGallery;
            updateOptionChips();
        });
        engineChip = uiKit.pill("引擎: 本地 NPU", UiKit.SURFACE2, UiKit.ACCENT, () -> {
            preferServer = !preferServer;
            updateOptionChips();
        });
        powerChip = uiKit.pill("功耗: 自动", UiKit.SURFACE2, UiKit.OK_GREEN, () -> {
            int next = (engine.getPowerProfile() + 1) % 4;
            if (app != null && app.prefs != null) app.prefs.setSrPowerProfile(next);
            engine.setPowerProfile(next);
            updateOptionChips();
            Toast.makeText(ctx, engine.getPowerDetailLine(), Toast.LENGTH_SHORT).show();
        });
        uiKit.addChip(optRow, scaleChip);
        uiKit.addChip(optRow, colorChip);
        uiKit.addChip(optRow, autoSaveChip);
        uiKit.addChip(optRow, engineChip);
        optRow.addView(powerChip);
        optScroll.addView(optRow);
        card.addView(optScroll);

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = uiKit.dp(10);
        root.addView(card, clp);

        // 2. Queue & History Horizontal Strip
        HorizontalScrollView qScroll = new HorizontalScrollView(ctx);
        qScroll.setHorizontalScrollBarEnabled(false);
        uiKit.fadeEdges(qScroll);
        queueRow = new LinearLayout(ctx);
        queueRow.setGravity(Gravity.CENTER_VERTICAL);
        qScroll.addView(queueRow);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.bottomMargin = uiKit.dp(8);
        root.addView(qScroll, qlp);

        // 3. Interactive Zoomable Before/After Preview Card
        FrameLayout prevBox = new FrameLayout(ctx);
        prevBox.setBackground(uiKit.rounded(UiKit.SURFACE, UiKit.CARD_RADIUS));
        uiKit.roundClip(prevBox, UiKit.CARD_RADIUS);

        previewImg = new ZoomImageView(ctx);
        prevBox.addView(previewImg, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyPreviewTv = uiKit.tv(
                "点击上方「选图加入超分队列」\n可一次选多张任意图片，本地 8 Gen 3 NPU 常驻连续超分\n完成后支持双指放大 5.5× 对比原图 / 2×SR 细节",
                12.5f, UiKit.MUTED);
        emptyPreviewTv.setGravity(Gravity.CENTER);
        emptyPreviewTv.setPadding(uiKit.dp(24), uiKit.dp(24), uiKit.dp(24), uiKit.dp(24));
        prevBox.addView(emptyPreviewTv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top overlay controls inside preview
        LinearLayout overlayBar = new LinearLayout(ctx);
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
        refresh();
        return root;
    }

    private String queueSig;

    void setVisible(boolean visible) {
        if (root != null) {
            root.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (visible) refresh();
        }
    }

    boolean isVisible() {
        return root != null && root.getVisibility() == View.VISIBLE;
    }

    void attach() {
        engine.addListener(this);
    }

    void detach() {
        engine.removeListener(this);
    }

    void onImagesPicked(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        String srvUrl = app.autoSave != null ? app.autoSave.getSrServerUrl() : SrClient.DEFAULT_SR_URL;
        LocalSrEngine.ExpJob first = null;
        for (int i = 0; i < uris.size(); i++) {
            Uri u = uris.get(i);
            String label = extractLabel(u, i + 1);
            LocalSrEngine.ExpJob j = engine.enqueueExperiment(
                    u, label, scale, colorFix, autoSaveGallery, preferServer, srvUrl);
            if (first == null) first = j;
        }
        if (selectedJob == null && first != null) {
            selectedJob = first;
            showingOriginal = false;
        }
        BackgroundWorkService.syncState(ctx);
        Toast.makeText(ctx, "已加入 " + uris.size() + " 张到本地 NPU 超分队列", Toast.LENGTH_SHORT).show();
        refresh();
    }

    @Override public void onLocalSrStateChanged() {
        refresh();
    }

    void refresh() {
        if (root == null) return;
        boolean loaded = engine.isModelLoaded();
        boolean ready = engine.hasAllModels();
        int pending = engine.getPendingCount();
        String prog = engine.getActiveProgress();

        if (prog != null) {
            statusTitleTv.setText(prog + (pending > 1 ? (" (余 " + pending + ")") : ""));
            statusTitleTv.setTextColor(UiKit.WARN_AMBER);
        } else if (loaded) {
            statusTitleTv.setText("本地 NPU 已常驻就绪");
            statusTitleTv.setTextColor(UiKit.OK_GREEN);
        } else if (ready) {
            statusTitleTv.setText("本地 NPU Mini-SR · 模型已就绪");
            statusTitleTv.setTextColor(UiKit.TEXT);
        } else {
            statusTitleTv.setText("本地 NPU Mini-SR · 待导入模型包");
            statusTitleTv.setTextColor(UiKit.TEXT); // the amber line below carries the status
        }

        if (modelInfoTv != null) {
            modelInfoTv.setText(engine.getModelStatusLine());
            modelInfoTv.setTextColor(ready ? UiKit.OK_GREEN : UiKit.WARN_ORANGE);
        }
        if (importModelBtn != null) {
            importModelBtn.setText(ready ? "替换模型 (.zip/.bin)" : "导入模型 (.zip/.bin)");
        }
        updateOptionChips();

        String sub = engine.getLastTimingSummary();
        if (engine.getLastError() != null && prog == null) {
            statusSubTv.setText("最近错误: " + engine.getLastError());
            statusSubTv.setTextColor(UiKit.DANGER);
        } else if (sub != null && !sub.isEmpty()) {
            statusSubTv.setText("上次: " + sub);
            statusSubTv.setTextColor(UiKit.MUTED);
        } else {
            statusSubTv.setText("外置 QNN HTP v75 模型 · 队列常驻不卸载");
            statusSubTv.setTextColor(UiKit.MUTED);
        }

        unloadBtn.setVisibility(loaded && !engine.isBusy() ? View.VISIBLE : View.GONE);

        List<LocalSrEngine.ExpJob> jobs = engine.getExpJobsSnapshot();
        // Progress callbacks are frequent: rebuild the chips only when jobs or selection change
        // (a rebuild would drop the pressed state and any in-progress tap).
        boolean rebuild;
        if (!jobs.isEmpty()) {
            // Auto-select latest completed job if current selection isn't done yet
            if (selectedJob == null || (selectedJob.status != LocalSrEngine.ExpJob.STATUS_DONE)) {
                for (LocalSrEngine.ExpJob j : jobs) {
                    if (j.status == LocalSrEngine.ExpJob.STATUS_DONE) {
                        selectedJob = j;
                        showingOriginal = false;
                        break;
                    }
                }
            }
        }
        StringBuilder sig = new StringBuilder(selectedJob != null ? selectedJob.id : "");
        for (LocalSrEngine.ExpJob j : jobs) sig.append('|').append(j.id).append(':').append(j.status);
        rebuild = !sig.toString().equals(queueSig);
        queueSig = sig.toString();
        if (rebuild) queueRow.removeAllViews();
        if (rebuild && !jobs.isEmpty()) {
            for (LocalSrEngine.ExpJob j : jobs) {
                boolean isSel = (selectedJob != null && selectedJob.id.equals(j.id));
                int kind, fg;
                if (j.status == LocalSrEngine.ExpJob.STATUS_DONE) {
                    kind = Icons.CHECK;
                    fg = UiKit.OK_GREEN;
                } else if (j.status == LocalSrEngine.ExpJob.STATUS_RUNNING) {
                    kind = Icons.BOLT;
                    fg = UiKit.WARN_AMBER;
                } else if (j.status == LocalSrEngine.ExpJob.STATUS_FAILED) {
                    kind = Icons.CLOSE;
                    fg = UiKit.DANGER;
                } else {
                    kind = Icons.REFRESH;
                    fg = UiKit.MUTED;
                }
                String shortLbl = j.label.length() > 10 ? j.label.substring(0, 10) : j.label;
                TextView p = uiKit.pill(shortLbl, UiKit.SURFACE2, UiKit.TEXT, () -> {
                    selectedJob = j;
                    showingOriginal = false;
                    refresh();
                });
                uiKit.chipState(p, isSel);
                uiKit.icon(p, kind, fg);
                uiKit.addChip(queueRow, p);
            }
            TextView clr = uiKit.pill("清空记录", UiKit.SURFACE2, UiKit.MUTED, () -> {
                engine.clearFinishedExpJobs();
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
        LocalSrEngine.ExpJob job = selectedJob;
        if (job == null || job.outPngFile == null || !job.outPngFile.isFile()) {
            emptyPreviewTv.setVisibility(View.VISIBLE);
            compareBtn.setVisibility(View.GONE);
            saveBtn.setVisibility(View.GONE);
            if (job != null && (job.status == LocalSrEngine.ExpJob.STATUS_RUNNING || job.status == LocalSrEngine.ExpJob.STATUS_QUEUED)) {
                emptyPreviewTv.setText("正在处理 " + job.label + "\n" + job.progressText);
            } else if (job != null && job.status == LocalSrEngine.ExpJob.STATUS_FAILED) {
                emptyPreviewTv.setText("处理失败：" + job.progressText);
            } else {
                emptyPreviewTv.setText(
                        "点击上方「选图加入超分队列」\n可一次选多张任意图片，本地 8 Gen 3 NPU 常驻连续超分\n完成后支持双指放大 5.5× 对比原图 / 2×SR 细节");
            }
            previewInfoTv.setVisibility(View.GONE);
            return;
        }

        emptyPreviewTv.setVisibility(View.GONE);
        compareBtn.setVisibility(View.VISIBLE);
        saveBtn.setVisibility(View.VISIBLE);
        compareBtn.setText(showingOriginal ? "当前: 原图 (点切 2×SR)" : "当前: 2×SR (点切原图)");
        compareBtn.setTextColor(showingOriginal ? UiKit.ACCENT : UiKit.TEXT);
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
                        if (keepZoom) {
                            previewImg.setBitmapKeepZoom(bmp); // A/B compare stays instant
                        } else {
                            previewImg.setBitmapReset(bmp);
                            previewImg.setAlpha(0f);
                            previewImg.animate().alpha(1f).setDuration(220).setInterpolator(UiKit.EASE_OUT).start();
                        }
                    }
                });
            }
        });
    }

    private void saveSelectedToGallery() {
        LocalSrEngine.ExpJob job = selectedJob;
        if (job == null || job.outPngFile == null || !job.outPngFile.isFile()) return;
        decodePool.execute(() -> {
            boolean ok = false;
            try (FileInputStream in = new FileInputStream(job.outPngFile)) {
                byte[] buf = new byte[(int) job.outPngFile.length()];
                int off = 0, n;
                while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
                ok = LocalSrEngine.saveExpPngToGallery(ctx, job.label, buf);
            } catch (Exception ignored) {
            }
            final boolean fOk = ok;
            ui.post(() -> Toast.makeText(ctx,
                    fOk ? "已保存 2×SR PNG 到 Pictures/AnimitRemote" : "保存失败",
                    Toast.LENGTH_SHORT).show());
        });
    }

    private void updateOptionChips() {
        scaleChip.setText(scale > 1.75f ? "倍率: 2×" : "倍率: 1.5×");
        colorChip.setText(colorFix ? "色彩对齐: 开" : "色彩对齐: 关");
        uiKit.chipState(colorChip, colorFix);
        autoSaveChip.setText(autoSaveGallery ? "自动存相册: 开" : "自动存相册: 关");
        uiKit.chipState(autoSaveChip, autoSaveGallery);
        engineChip.setText(preferServer ? "引擎: 优先.18" : "引擎: 本地 NPU");
        engineChip.setTextColor(UiKit.TEXT);
        if (powerChip != null) {
            powerChip.setText(engine.getPowerChipText());
            int eff = engine.peekEffectiveCorner();
            powerChip.setTextColor(eff == 2 ? UiKit.WARN_AMBER : UiKit.TEXT);
        }
    }

    private static String extractLabel(Uri uri, int idx) {
        if (uri == null) return "img_" + idx;
        String seg = uri.getLastPathSegment();
        if (seg == null || seg.isEmpty()) return "img_" + idx;
        int slash = seg.lastIndexOf('/');
        if (slash >= 0) seg = seg.substring(slash + 1);
        int colon = seg.lastIndexOf(':');
        if (colon >= 0) seg = seg.substring(colon + 1);
        return seg.isEmpty() ? ("img_" + idx) : seg;
    }
}
