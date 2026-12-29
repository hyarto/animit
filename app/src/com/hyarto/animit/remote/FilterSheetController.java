package com.hyarto.animit.remote;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Compact bottom sheet for Feed / Marked filtering:
 *  - Pre-SR status (All / Pre-SR'd / Raw)
 *  - Resolution tier (All / >=2MP / 1MP / <=0.5MP)
 *  - Keyword search (space-AND, `-exclude`, quick tag suggestions) with live match count
 */
final class FilterSheetController {
    interface Host {
        FeedFilter getCurrentFilter();
        int countMatches(FeedFilter candidate);
        void onApplyFilter(FeedFilter filter);
    }

    private final Context ctx;
    private final UiKit uiKit;
    private final Host host;

    private FrameLayout layer;
    private LinearLayout sheet;
    private EditText kwInput;
    private TextView matchCountTv;
    private TextView[] srBtns;
    private TextView[] resBtns;

    private int draftSrMode = FeedFilter.SR_ALL;
    private int draftResMode = FeedFilter.RES_ALL;

    FilterSheetController(Context ctx, UiKit uiKit, Host host) {
        this.ctx = ctx;
        this.uiKit = uiKit;
        this.host = host;
    }

    View buildView() {
        layer = new FrameLayout(ctx);
        layer.setBackgroundColor(0xBB000000);
        layer.setVisibility(View.GONE);
        layer.setOnClickListener(v -> close());

        sheet = new LinearLayout(ctx);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(uiKit.rounded(UiKit.SURFACE, 18));
        sheet.setPadding(uiKit.dp(18), uiKit.dp(16), uiKit.dp(18), uiKit.dp(20));
        sheet.setOnClickListener(v -> {});

        // Header
        LinearLayout top = new LinearLayout(ctx);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = uiKit.tv("筛选与关键词搜索", 17f, UiKit.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        top.addView(uiKit.pill("重置", UiKit.SURFACE2, 0xFFfca5a5, () -> {
            draftSrMode = FeedFilter.SR_ALL;
            draftResMode = FeedFilter.RES_ALL;
            kwInput.setText("");
            refreshDraftUi();
            applyAndClose();
        }));
        sheet.addView(top);

        ScrollView scroll = new ScrollView(ctx);
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, uiKit.dp(12), 0, 0);

        // 1. Pre-SR status
        body.addView(uiKit.tv("有无出厂预超分 (2×SR)", 12f, UiKit.MUTED));
        LinearLayout srRow = new LinearLayout(ctx);
        srRow.setPadding(0, uiKit.dp(6), 0, uiKit.dp(14));
        String[] srLabels = new String[]{"全部", "仅已预 SR", "仅未 SR 原图"};
        srBtns = new TextView[3];
        for (int i = 0; i < 3; i++) {
            final int mode = i;
            srBtns[i] = uiKit.pill(srLabels[i], UiKit.SURFACE2, UiKit.TEXT, () -> {
                draftSrMode = mode;
                refreshDraftUi();
            });
            uiKit.addChip(srRow, srBtns[i]);
        }
        body.addView(srRow);

        // 2. Resolution tier
        body.addView(uiKit.tv("分辨率档位", 12f, UiKit.MUTED));
        HorizontalScrollView resScroll = new HorizontalScrollView(ctx);
        resScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout resRow = new LinearLayout(ctx);
        resRow.setPadding(0, uiKit.dp(6), 0, uiKit.dp(14));
        String[] resLabels = new String[]{"全部", "≥2MP (1024+)", "1MP (768p)", "≤0.5MP (512/544)"};
        resBtns = new TextView[4];
        for (int i = 0; i < 4; i++) {
            final int mode = i;
            resBtns[i] = uiKit.pill(resLabels[i], UiKit.SURFACE2, UiKit.TEXT, () -> {
                draftResMode = mode;
                refreshDraftUi();
            });
            uiKit.addChip(resRow, resBtns[i]);
        }
        resScroll.addView(resRow);
        body.addView(resScroll);

        // 3. Keyword search
        body.addView(uiKit.tv("关键词包含（空格隔开多项 AND，加 - 排除，如: socks -boots）", 12f, UiKit.MUTED));
        LinearLayout kwRow = new LinearLayout(ctx);
        kwRow.setGravity(Gravity.CENTER_VERTICAL);
        kwRow.setPadding(0, uiKit.dp(6), 0, uiKit.dp(8));

        kwInput = new EditText(ctx);
        kwInput.setHint("输入 prompt / 属性 / 模型关键词…");
        kwInput.setHintTextColor(UiKit.MUTED);
        kwInput.setTextColor(UiKit.TEXT);
        kwInput.setTextSize(13.5f);
        kwInput.setSingleLine(true);
        kwInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        kwInput.setBackground(uiKit.rounded(UiKit.SURFACE2, 10));
        kwInput.setPadding(uiKit.dp(12), uiKit.dp(10), uiKit.dp(12), uiKit.dp(10));
        kwInput.setOnEditorActionListener((v, actionId, ev) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                applyAndClose();
                return true;
            }
            return false;
        });
        kwInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { updateMatchCount(); }
        });
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        klp.rightMargin = uiKit.dp(8);
        kwRow.addView(kwInput, klp);
        kwRow.addView(uiKit.pill("✕", UiKit.SURFACE2, UiKit.MUTED, () -> kwInput.setText("")));
        body.addView(kwRow);

        // Quick keyword chips
        HorizontalScrollView qScroll = new HorizontalScrollView(ctx);
        qScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout qRow = new LinearLayout(ctx);
        qRow.setPadding(0, 0, 0, uiKit.dp(14));
        String[] quickTags = new String[]{"socks", "stockings", "fishnet", "heels", "boots", "sitting", "yoga", "qwen"};
        for (String tag : quickTags) {
            uiKit.addChip(qRow, uiKit.pill("+ " + tag, UiKit.SURFACE2, UiKit.MUTED, () -> {
                String cur = kwInput.getText().toString().trim();
                String next = cur.isEmpty() ? tag : (cur + " " + tag);
                kwInput.setText(next);
                kwInput.setSelection(next.length());
            }));
        }
        qScroll.addView(qRow);
        body.addView(qScroll);

        // Footer: live match count + Apply button
        LinearLayout footer = new LinearLayout(ctx);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        matchCountTv = uiKit.tv("", 12.5f, UiKit.OK_GREEN);
        footer.addView(matchCountTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView applyBtn = uiKit.pill("应用筛选", UiKit.ACCENT, Color.WHITE, this::applyAndClose);
        applyBtn.setTypeface(Typeface.DEFAULT_BOLD);
        footer.addView(applyBtn);
        body.addView(footer);

        scroll.addView(body);
        sheet.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        slp.leftMargin = uiKit.dp(8);
        slp.rightMargin = uiKit.dp(8);
        slp.bottomMargin = uiKit.dp(8);
        layer.addView(sheet, slp);
        return layer;
    }

    boolean isVisible() {
        return layer != null && layer.getVisibility() == View.VISIBLE;
    }

    void open() {
        FeedFilter cur = host != null ? host.getCurrentFilter() : FeedFilter.NONE;
        draftSrMode = cur.srMode;
        draftResMode = cur.resMode;
        kwInput.setText(cur.keyword);
        kwInput.setSelection(cur.keyword.length());
        refreshDraftUi();

        layer.animate().cancel();
        sheet.animate().cancel();
        layer.setAlpha(0f);
        layer.setVisibility(View.VISIBLE);
        sheet.setTranslationY(uiKit.dp(40));
        sheet.setAlpha(0.6f);
        layer.animate().alpha(1f).setDuration(135).setInterpolator(UiKit.EASE_OUT).start();
        sheet.animate().translationY(0f).alpha(1f).setDuration(160)
                .setInterpolator(UiKit.EASE_OUT).withLayer().start();
    }

    void close() {
        if (!isVisible()) return;
        hideKeyboard();
        sheet.animate().translationY(uiKit.dp(32)).alpha(0f).setDuration(120)
                .setInterpolator(UiKit.EASE_IN).withLayer().start();
        layer.animate().alpha(0f).setDuration(130).setInterpolator(UiKit.EASE_IN)
                .withEndAction(() -> layer.setVisibility(View.GONE)).start();
    }

    private void applyAndClose() {
        FeedFilter next = buildDraft();
        if (host != null) host.onApplyFilter(next);
        close();
    }

    private FeedFilter buildDraft() {
        String kw = kwInput != null ? kwInput.getText().toString() : "";
        return new FeedFilter(draftSrMode, draftResMode, kw);
    }

    private void refreshDraftUi() {
        for (int i = 0; i < srBtns.length; i++) {
            boolean on = (i == draftSrMode);
            srBtns[i].setBackground(uiKit.ripple(
                    on ? uiKit.gradient(20, UiKit.ACCENT, UiKit.ACCENT2) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
            srBtns[i].setTextColor(on ? Color.WHITE : UiKit.TEXT);
        }
        for (int i = 0; i < resBtns.length; i++) {
            boolean on = (i == draftResMode);
            resBtns[i].setBackground(uiKit.ripple(
                    on ? uiKit.rounded(0xFF059669, 20) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
            resBtns[i].setTextColor(on ? Color.WHITE : UiKit.TEXT);
        }
        updateMatchCount();
    }

    private void updateMatchCount() {
        if (matchCountTv == null || host == null) return;
        int n = host.countMatches(buildDraft());
        matchCountTv.setText("当前匹配 " + n + " 张");
        matchCountTv.setTextColor(n > 0 ? UiKit.OK_GREEN : UiKit.WARN_ORANGE);
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && kwInput != null) imm.hideSoftInputFromWindow(kwInput.getWindowToken(), 0);
        } catch (Exception ignored) {
        }
    }
}
