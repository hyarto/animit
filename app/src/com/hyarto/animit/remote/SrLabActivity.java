package com.hyarto.animit.remote;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Dedicated Activity for the Experimental Local NPU Mini-SR Lab (✦ 实验 SR).
 * Keeps image picking, model importing, and SR preview completely decoupled from MainActivity.
 */
public final class SrLabActivity extends Activity {
    private static final int REQ_PICK_SR_IMAGES = 202;
    private static final int REQ_IMPORT_SR_MODELS = 203;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService decodePool = Executors.newFixedThreadPool(2);

    private AnimitApp app;
    private Haptics haptics;
    private UiKit uiKit;
    private SrTabController srTab;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        app = (AnimitApp) getApplication();
        haptics = new Haptics(this);
        haptics.setLevel(app.prefs.getHapticLevel());
        uiKit = new UiKit(this, haptics);

        getWindow().setStatusBarColor(UiKit.BG);
        getWindow().setNavigationBarColor(UiKit.BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UiKit.BG);

        // Clean top header bar with back button
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(uiKit.dp(14), uiKit.dp(12), uiKit.dp(14), uiKit.dp(8));

        GradientDrawable backBg = uiKit.rounded(UiKit.SURFACE2, 20);
        backBg.setStroke(uiKit.dp(1), 0x24FFFFFF);
        TextView backBtn = uiKit.tv("‹", 17f, Color.WHITE);
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setPadding(uiKit.dp(13), uiKit.dp(4), uiKit.dp(13), uiKit.dp(5));
        backBtn.setBackground(uiKit.ripple(backBg, 20));
        backBtn.setOnClickListener(v -> {
            haptics.tick(v);
            finish();
        });
        uiKit.pressable(backBtn);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.rightMargin = uiKit.dp(10);
        bar.addView(backBtn, bLp);

        TextView title = uiKit.tv("✦ 本地 NPU SR 实验室", 18f, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(bar);

        srTab = new SrTabController(this, app, uiKit, app.localSr, decodePool, ui, new SrTabController.Host() {
            @Override public void onPickImagesRequested() { launchSrImagePicker(); }
            @Override public void onImportModelsRequested() { launchModelImporter(); }
        });
        View srView = srTab.buildView();
        srTab.setVisible(true);
        srTab.attach();
        root.addView(srView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        if (srTab != null) srTab.refresh();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (srTab != null) srTab.detach();
        decodePool.shutdownNow();
    }

    private void launchSrImagePicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.setType("image/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(intent, "选择要 2× 超分的图片"), REQ_PICK_SR_IMAGES);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开图片选择器", Toast.LENGTH_SHORT).show();
        }
    }

    private void launchModelImporter() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(intent, "选择 SR 模型包 (.zip) 或 .bin 文件"), REQ_IMPORT_SR_MODELS);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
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

        if (requestCode == REQ_PICK_SR_IMAGES && srTab != null) {
            srTab.onImagesPicked(picked);
        } else if (requestCode == REQ_IMPORT_SR_MODELS) {
            Toast.makeText(this, "正在后台导入本地 SR 模型…", Toast.LENGTH_SHORT).show();
            app.localSr.importFromUrisAsync(picked, (ok, msg) -> {
                Toast.makeText(SrLabActivity.this, msg, Toast.LENGTH_LONG).show();
                if (srTab != null) srTab.refresh();
            });
        }
    }
}
