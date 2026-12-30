package com.hyarto.animit.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Dedicated Activity for the Lyra Salon Wishlist & Wish Composer ("莱拉许愿池").
 * Backed by offline-first WishlistStore: works seamlessly in Airplane Mode
 * (browse cached syllabus, create new series, add/prioritize/delete wishes),
 * and automatically syncs pending wishes to Box .16 when LAN reconnects.
 */
public final class WishlistActivity extends Activity implements WishlistStore.Listener {
    private static final int BG_DEEP = 0xFF09090f;
    private static final int CARD_GLASS = 0xFF13131d;
    private static final int CARD_GLASS2 = 0xFF1b1b29;
    private static final int BORDER_SUBTLE = 0x24FFFFFF;
    private static final int BORDER_GOLD = 0x55F6C177;
    private static final int GOLD = 0xFFF6C177;
    private static final int GOLD_DEEP = 0xFFD97706;
    private static final int GREEN_OK = 0xFF4ADE80;
    private static final int LAVENDER = 0xFFC4B5FD;

    private static final String STATUS_QUEUED = "queued";
    private static final String STATUS_DONE = "done";
    private static final String STATUS_ALL = "all";

    static void open(Context ctx) {
        ctx.startActivity(new Intent(ctx, WishlistActivity.class));
    }

    private AnimitApp app;
    private WishlistStore wishlistStore;
    private Haptics haptics;
    private UiKit uiKit;

    private WishlistStore.Snapshot snap;
    private String targetSeriesId = "salon_inbox";
    private String filterSeriesId = ""; // "" = all
    private String filterStatus = STATUS_QUEUED;
    private boolean urgentPriority = true;

    private TextView subTitleTv;
    private LinearLayout targetSeriesRow;
    private EditText titleInput;
    private EditText angleInput;
    private TextView priorityChip;
    private TextView submitBtn;
    private LinearLayout filterSeriesRow;
    private final TextView[] statusPills = new TextView[3];
    private LinearLayout listContainer;
    private TextView emptyTv;
    private String shownViewKey;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        app = (AnimitApp) getApplication();
        wishlistStore = app.wishlistStore;
        haptics = new Haptics(this);
        haptics.setLevel(app.prefs.getHapticLevel());
        uiKit = new UiKit(this, haptics);

        getWindow().setStatusBarColor(BG_DEEP);
        getWindow().setNavigationBarColor(BG_DEEP);

        setContentView(buildUi());
        snap = wishlistStore.getSnapshot();
        renderAll();
    }

    @Override protected void onStart() {
        super.onStart();
        wishlistStore.addListener(this);
        snap = wishlistStore.getSnapshot();
        renderAll();
        wishlistStore.syncAsync(true);
    }

    @Override protected void onStop() {
        super.onStop();
        wishlistStore.removeListener(this);
    }

    @Override public void onWishlistChanged() {
        snap = wishlistStore.getSnapshot();
        renderAll();
    }

    private View buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG_DEEP);
        sv.setFillViewport(true);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(uiKit.dp(14), uiKit.dp(14), uiKit.dp(14), uiKit.dp(28));

        // Top Bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(0, uiKit.dp(4), 0, uiKit.dp(14));

        TextView backBtn = glassBtn("‹", CARD_GLASS2, UiKit.TEXT, this::finish);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.rightMargin = uiKit.dp(10);
        topBar.addView(backBtn, bLp);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView titleTv = uiKit.tv("✨ 莱拉许愿池", 20f, Color.WHITE);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        subTitleTv = uiKit.tv("正在同步愿望清单…", 11.5f, UiKit.MUTED);
        subTitleTv.setSingleLine(true);
        subTitleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleBox.addView(titleTv);
        titleBox.addView(subTitleTv);
        topBar.addView(titleBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView newSeriesBtn = glassBtn("＋ 系列", CARD_GLASS2, GOLD, this::showNewSeriesDialog);
        LinearLayout.LayoutParams nsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nsLp.rightMargin = uiKit.dp(6);
        topBar.addView(newSeriesBtn, nsLp);

        topBar.addView(glassBtn("↻", CARD_GLASS2, UiKit.TEXT, () -> {
            wishlistStore.syncAsync(true);
            Toast.makeText(this, "正在同步许愿池…", Toast.LENGTH_SHORT).show();
        }));
        col.addView(topBar);

        // Quick Wish Composer Card
        LinearLayout composer = buildComposerCard();
        LinearLayout.LayoutParams compLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        compLp.bottomMargin = uiKit.dp(14);
        col.addView(composer, compLp);

        // Series Filter Row
        HorizontalScrollView sfScroll = new HorizontalScrollView(this);
        sfScroll.setHorizontalScrollBarEnabled(false);
        uiKit.fadeEdges(sfScroll);
        filterSeriesRow = new LinearLayout(this);
        filterSeriesRow.setOrientation(LinearLayout.HORIZONTAL);
        sfScroll.addView(filterSeriesRow);
        LinearLayout.LayoutParams sfLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sfLp.bottomMargin = uiKit.dp(10);
        col.addView(sfScroll, sfLp);

        // Status Filter Pills Row
        LinearLayout stRow = new LinearLayout(this);
        stRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] stLabels = new String[]{"⬜ 待拍", "✅ 已拍", "全部"};
        String[] stKeys = new String[]{STATUS_QUEUED, STATUS_DONE, STATUS_ALL};
        for (int i = 0; i < 3; i++) {
            final String key = stKeys[i];
            TextView pill = uiKit.pill(stLabels[i], CARD_GLASS2, UiKit.TEXT, () -> {
                filterStatus = key;
                renderList();
            });
            pill.setTextSize(12f);
            statusPills[i] = pill;
            uiKit.addChip(stRow, pill);
        }
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.bottomMargin = uiKit.dp(14);
        col.addView(stRow, stLp);

        // Wish Cards Container
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setLayoutAnimation(uiKit.staggerIn());
        col.addView(listContainer);

        emptyTv = uiKit.tv("", 13f, UiKit.MUTED);
        emptyTv.setGravity(Gravity.CENTER);
        emptyTv.setPadding(uiKit.dp(20), uiKit.dp(36), uiKit.dp(20), uiKit.dp(36));
        col.addView(emptyTv);

        sv.addView(col);
        return sv;
    }

    private LinearLayout buildComposerCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glassBox(CARD_GLASS, BORDER_GOLD, 18));
        card.setPadding(uiKit.dp(14), uiKit.dp(13), uiKit.dp(14), uiKit.dp(13));

        TextView head = uiKit.tv("🌠 丢一个想看的选题给莱拉（支持离线许愿）", 13f, GOLD);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(8));
        card.addView(head);

        HorizontalScrollView tsScroll = new HorizontalScrollView(this);
        tsScroll.setHorizontalScrollBarEnabled(false);
        uiKit.fadeEdges(tsScroll);
        targetSeriesRow = new LinearLayout(this);
        targetSeriesRow.setOrientation(LinearLayout.HORIZONTAL);
        tsScroll.addView(targetSeriesRow);
        card.addView(tsScroll);

        titleInput = new EditText(this);
        titleInput.setHint("标题 / 选题（如：拉康的镜像阶段 / 为什么猫总能四脚落地）");
        titleInput.setHintTextColor(0xFF6e6e85);
        titleInput.setTextColor(Color.WHITE);
        titleInput.setTextSize(13.5f);
        titleInput.setInputType(InputType.TYPE_CLASS_TEXT);
        titleInput.setSingleLine(true);
        titleInput.setBackground(glassBox(CARD_GLASS2, BORDER_SUBTLE, 12));
        titleInput.setPadding(uiKit.dp(12), uiKit.dp(9), uiKit.dp(12), uiKit.dp(9));
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.topMargin = uiKit.dp(10);
        card.addView(titleInput, tLp);

        angleInput = new EditText(this);
        angleInput.setHint("想聊的切入角度、原词或穿搭氛围（可选）");
        angleInput.setHintTextColor(0xFF6e6e85);
        angleInput.setTextColor(UiKit.TEXT);
        angleInput.setTextSize(12.5f);
        angleInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        angleInput.setMaxLines(3);
        angleInput.setBackground(glassBox(CARD_GLASS2, BORDER_SUBTLE, 12));
        angleInput.setPadding(uiKit.dp(12), uiKit.dp(8), uiKit.dp(12), uiKit.dp(8));
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aLp.topMargin = uiKit.dp(8);
        card.addView(angleInput, aLp);

        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = uiKit.dp(10);

        priorityChip = glassBtn("🔥 插队优先", 0xFF3a2312, GOLD, () -> {
            urgentPriority = !urgentPriority;
            refreshPriorityChip();
        });
        bottomRow.addView(priorityChip);
        bottomRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));

        submitBtn = uiKit.pill("✨ 投入许愿池", GOLD_DEEP, 0xFF120d06, this::submitWish);
        submitBtn.setTypeface(Typeface.DEFAULT_BOLD);
        submitBtn.setBackground(uiKit.ripple(uiKit.gradient(20, GOLD_DEEP, GOLD), 20));
        bottomRow.addView(submitBtn);
        card.addView(bottomRow, bLp);

        refreshPriorityChip();
        return card;
    }

    private void refreshPriorityChip() {
        if (priorityChip == null) return;
        if (urgentPriority) {
            priorityChip.setText("🔥 插队优先");
            priorityChip.setTextColor(GOLD);
            priorityChip.setBackground(uiKit.ripple(glassBox(0xFF3a2312, BORDER_GOLD, 16), 16));
        } else {
            priorityChip.setText("📌 常规排期");
            priorityChip.setTextColor(UiKit.MUTED);
            priorityChip.setBackground(uiKit.ripple(glassBox(CARD_GLASS2, BORDER_SUBTLE, 16), 16));
        }
    }

    private void submitWish() {
        String title = titleInput.getText() != null ? titleInput.getText().toString().trim() : "";
        String angle = angleInput.getText() != null ? angleInput.getText().toString().trim() : "";
        if (title.isEmpty()) {
            haptics.tick(titleInput);
            Toast.makeText(this, "先写一个想看的标题或选题呀 ✨", Toast.LENGTH_SHORT).show();
            titleInput.requestFocus();
            return;
        }
        hideKeyboard();
        final String sid = targetSeriesId;
        final int prio = urgentPriority ? 1 : 2;
        titleInput.setText("");
        angleInput.setText("");
        filterStatus = STATUS_QUEUED;
        haptics.confirmDone();

        wishlistStore.addWish(sid, title, angle, prio, (online, wid, msg) ->
                Toast.makeText(WishlistActivity.this, msg, Toast.LENGTH_SHORT).show());
    }

    private void showNewSeriesDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(uiKit.dp(20), uiKit.dp(12), uiKit.dp(20), uiKit.dp(4));

        EditText nameEt = new EditText(this);
        nameEt.setHint("新系列名称（如：莱拉的物理直觉课）");
        nameEt.setSingleLine(true);
        box.addView(nameEt);

        EditText subEt = new EditText(this);
        subEt.setHint("一句话副标题（可选）");
        subEt.setSingleLine(true);
        box.addView(subEt);

        new AlertDialog.Builder(this)
                .setTitle("新建愿望系列")
                .setView(box)
                .setPositiveButton("创建", (dlg, which) -> {
                    String title = nameEt.getText() != null ? nameEt.getText().toString().trim() : "";
                    String sub = subEt.getText() != null ? subEt.getText().toString().trim() : "";
                    if (title.isEmpty()) return;
                    wishlistStore.createSeries(title, sub, (online, sid, msg) -> {
                        targetSeriesId = sid;
                        Toast.makeText(WishlistActivity.this, msg, Toast.LENGTH_SHORT).show();
                        renderAll();
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void renderAll() {
        if (snap == null) return;
        if (snap.pendingOutboxCount > 0) {
            subTitleTv.setText("☁ 离线待同步 " + snap.pendingOutboxCount + " 条 · 共 "
                    + snap.total + " 愿望 (待拍 " + snap.queued + ")");
            subTitleTv.setTextColor(UiKit.WARN_AMBER);
        } else if (snap.offline) {
            subTitleTv.setText("离线模式 · 本地已存 " + snap.total + " 条 · 支持随时离线许愿");
            subTitleTv.setTextColor(UiKit.OK_GREEN);
        } else {
            subTitleTv.setText("共 " + snap.total + " 个愿望 · 已拍 " + snap.done + " · 待拍 " + snap.queued);
            subTitleTv.setTextColor(UiKit.MUTED);
        }
        rebuildTargetSeriesRow();
        rebuildFilterSeriesRow();
        renderList();
    }

    private void rebuildTargetSeriesRow() {
        targetSeriesRow.removeAllViews();
        for (WishlistStore.SeriesMeta sm : snap.series) {
            boolean sel = sm.id.equals(targetSeriesId);
            String lbl = sm.id.equals("salon_inbox") ? "📥 自由愿望箱" : ("📚 " + shortTitle(sm.title));
            if (sm.pendingLocal) lbl = lbl + " ☁";
            TextView chip = uiKit.pill(lbl, sel ? GOLD_DEEP : CARD_GLASS2, sel ? 0xFF14100a : UiKit.TEXT, () -> {
                targetSeriesId = sm.id;
                rebuildTargetSeriesRow();
            });
            chip.setTextSize(11.5f);
            if (sel) chip.setBackground(uiKit.ripple(uiKit.gradient(18, GOLD_DEEP, GOLD), 18));
            uiKit.addChip(targetSeriesRow, chip);
        }
    }

    private void rebuildFilterSeriesRow() {
        filterSeriesRow.removeAllViews();
        boolean allSel = filterSeriesId.isEmpty();
        TextView allChip = uiKit.pill("全部 (" + snap.total + ")", allSel ? UiKit.ACCENT : CARD_GLASS2,
                allSel ? Color.WHITE : UiKit.TEXT, () -> {
                    filterSeriesId = "";
                    rebuildFilterSeriesRow();
                    renderList();
                });
        allChip.setTextSize(12f);
        uiKit.addChip(filterSeriesRow, allChip);

        for (WishlistStore.SeriesMeta sm : snap.series) {
            boolean sel = sm.id.equals(filterSeriesId);
            String lbl = shortTitle(sm.title) + " (" + sm.done + "/" + sm.total + ")";
            TextView chip = uiKit.pill(lbl, sel ? UiKit.ACCENT : CARD_GLASS2,
                    sel ? Color.WHITE : UiKit.TEXT, () -> {
                        filterSeriesId = sm.id;
                        rebuildFilterSeriesRow();
                        renderList();
                    });
            chip.setTextSize(12f);
            uiKit.addChip(filterSeriesRow, chip);
        }
    }

    private void renderList() {
        if (snap == null) return;
        String[] stKeys = new String[]{STATUS_QUEUED, STATUS_DONE, STATUS_ALL};
        for (int i = 0; i < 3; i++) {
            boolean sel = stKeys[i].equals(filterStatus);
            statusPills[i].setBackground(uiKit.ripple(
                    sel ? uiKit.gradient(18, GOLD_DEEP, GOLD) : glassBox(CARD_GLASS2, BORDER_SUBTLE, 18), 18));
            statusPills[i].setTextColor(sel ? 0xFF14100a : UiKit.TEXT);
            statusPills[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }

        List<WishlistStore.WishItem> shown = new ArrayList<>();
        for (WishlistStore.WishItem w : snap.items) {
            if (!filterSeriesId.isEmpty() && !filterSeriesId.equals(w.seriesId)) continue;
            if (!STATUS_ALL.equals(filterStatus) && !filterStatus.equals(w.status)) continue;
            shown.add(w);
        }

        String viewKey = filterSeriesId + "/" + filterStatus;
        if (!viewKey.equals(shownViewKey) && !shown.isEmpty()) {
            if (shownViewKey != null) uiKit.fadeUp(listContainer);
            shownViewKey = viewKey;
        }
        listContainer.removeAllViews();
        if (shown.isEmpty()) {
            emptyTv.setVisibility(View.VISIBLE);
            emptyTv.setText(STATUS_DONE.equals(filterStatus)
                    ? "这一栏还没有已拍成的剧集"
                    : "这个愿望箱还是空的——在上面丢个选题给莱拉吧（离线也能加哦）✨");
            return;
        }
        emptyTv.setVisibility(View.GONE);

        String lastSeason = null;
        for (WishlistStore.WishItem w : shown) {
            String sec = !TextUtils.isEmpty(w.seasonTitle) ? w.seasonTitle : seriesTitleOf(w.seriesId);
            if (!sec.equals(lastSeason)) {
                TextView secTv = uiKit.tv(sec, 12f, GOLD);
                secTv.setTypeface(Typeface.DEFAULT_BOLD);
                secTv.setPadding(uiKit.dp(3), lastSeason == null ? uiKit.dp(2) : uiKit.dp(12), uiKit.dp(3), uiKit.dp(7));
                listContainer.addView(secTv);
                lastSeason = sec;
            }
            listContainer.addView(buildWishCard(w));
        }
    }

    private View buildWishCard(WishlistStore.WishItem w) {
        boolean isDone = STATUS_DONE.equals(w.status);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int borderCol = w.pendingSync ? BORDER_GOLD : (isDone ? 0x384ADE80 : BORDER_SUBTLE);
        card.setBackground(uiKit.ripple(glassBox(CARD_GLASS, borderCol, 16), 16));
        card.setPadding(uiKit.dp(13), uiKit.dp(11), uiKit.dp(13), uiKit.dp(11));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = uiKit.dp(9);
        card.setLayoutParams(lp);

        // Top badges row
        LinearLayout headRow = new LinearLayout(this);
        headRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView idBadge = smallBadge(w.id, 0xFF1f2033, LAVENDER);
        LinearLayout.LayoutParams idLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        idLp.rightMargin = uiKit.dp(6);
        headRow.addView(idBadge, idLp);

        if (w.pendingSync) {
            TextView pBadge = smallBadge("☁ 待同步", 0xFF2b2240, LAVENDER);
            LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pLp.rightMargin = uiKit.dp(6);
            headRow.addView(pBadge, pLp);
        }

        if (isDone) {
            headRow.addView(smallBadge("✅ 已拍成", 0xFF133022, GREEN_OK));
        } else if (w.priority <= 1) {
            headRow.addView(smallBadge("🔥 优先排期", 0xFF3a2312, GOLD));
        } else {
            headRow.addView(smallBadge("⬜ 待拍", 0xFF1e1e2c, UiKit.MUTED));
        }

        headRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));

        if (isDone && !TextUtils.isEmpty(w.episodeId)) {
            headRow.addView(smallBadge("▶ 立即观看", 0xFF2f2310, GOLD));
        }
        card.addView(headRow);

        TextView titleTv = uiKit.tv("《" + w.title + "》", 15f, Color.WHITE);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setPadding(0, uiKit.dp(7), 0, uiKit.dp(3));
        card.addView(titleTv);

        if (!TextUtils.isEmpty(w.germanTerm)) {
            TextView termTv = uiKit.tv(w.germanTerm, 11.5f, GOLD);
            termTv.setPadding(0, 0, 0, uiKit.dp(4));
            card.addView(termTv);
        }

        if (!TextUtils.isEmpty(w.angle)) {
            TextView angleTv = uiKit.tv(w.angle, 12.5f, 0xFFc5c5d8);
            angleTv.setMaxLines(3);
            angleTv.setEllipsize(TextUtils.TruncateAt.END);
            angleTv.setLineSpacing(0f, 1.22f);
            card.addView(angleTv);
        }

        if (!TextUtils.isEmpty(w.visualVibe)) {
            TextView vibeTv = uiKit.tv("👗 " + w.visualVibe, 11f, UiKit.MUTED);
            vibeTv.setPadding(0, uiKit.dp(5), 0, 0);
            vibeTv.setMaxLines(1);
            vibeTv.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(vibeTv);
        }

        uiKit.pressable(card);
        card.setOnClickListener(v -> {
            haptics.tick(v);
            if (isDone && !TextUtils.isEmpty(w.episodeId)) {
                StoryReaderActivity.open(WishlistActivity.this, w.episodeId);
            } else {
                showWishDetailDialog(w);
            }
        });
        return card;
    }

    private void showWishDetailDialog(WishlistStore.WishItem w) {
        StringBuilder msg = new StringBuilder();
        if (w.pendingSync) msg.append("☁ 状态：已离线保存，连上局域网后将自动同步至 Box .16\n\n");
        if (!TextUtils.isEmpty(w.germanTerm)) msg.append("核心概念：").append(w.germanTerm).append("\n\n");
        if (!TextUtils.isEmpty(w.angle)) msg.append("切入角度：\n").append(w.angle).append("\n\n");
        if (!TextUtils.isEmpty(w.visualVibe)) msg.append("预设舞台与穿搭：\n").append(w.visualVibe).append("\n\n");
        msg.append("编号：").append(w.id).append(" · 状态：").append(w.status);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("《" + w.title + "》")
                .setMessage(msg.toString())
                .setPositiveButton("关闭", null);

        if (!STATUS_DONE.equals(w.status)) {
            final int nextPrio = w.priority <= 1 ? 2 : 1;
            b.setNeutralButton(nextPrio == 1 ? "🔥 设为插队优先" : "📌 取消插队", (d, which) ->
                    wishlistStore.updatePriority(w.id, nextPrio, (online, wid, resMsg) ->
                            Toast.makeText(WishlistActivity.this, resMsg, Toast.LENGTH_SHORT).show()));
            b.setNegativeButton("🗑 移除愿望", (d, which) ->
                    wishlistStore.deleteWish(w.id, (online, wid, resMsg) ->
                            Toast.makeText(WishlistActivity.this, resMsg, Toast.LENGTH_SHORT).show()));
        }
        b.show();
    }

    private String seriesTitleOf(String sid) {
        if (snap != null) {
            for (WishlistStore.SeriesMeta sm : snap.series) {
                if (sm.id.equals(sid)) return sm.title;
            }
        }
        return sid;
    }

    private String shortTitle(String s) {
        if (s == null) return "";
        if (s.startsWith("莱拉的")) s = s.substring(3);
        if (s.startsWith("莱拉沙龙")) s = s.substring(4);
        return s.length() > 10 ? s.substring(0, 10) + "…" : s;
    }

    private TextView smallBadge(String text, int bg, int fg) {
        TextView tv = uiKit.tv(text, 10.5f, fg);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setBackground(glassBox(bg, 0x22FFFFFF, 10));
        tv.setPadding(uiKit.dp(7), uiKit.dp(3), uiKit.dp(7), uiKit.dp(3));
        return tv;
    }

    private TextView glassBtn(String text, int bg, int fg, Runnable onClick) {
        TextView tv = uiKit.tv(text, 12f, fg);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setBackground(uiKit.ripple(glassBox(bg, BORDER_SUBTLE, 16), 16));
        tv.setPadding(uiKit.dp(10), uiKit.dp(6), uiKit.dp(10), uiKit.dp(6));
        uiKit.pressable(tv);
        tv.setOnClickListener(v -> {
            haptics.tick(v);
            onClick.run();
        });
        return tv;
    }

    private GradientDrawable glassBox(int fill, int stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(uiKit.dp(radiusDp));
        gd.setStroke(Math.max(1, uiKit.dp(1)), stroke);
        return gd;
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            View v = getCurrentFocus();
            if (imm != null && v != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        } catch (Throwable ignored) {}
    }
}
