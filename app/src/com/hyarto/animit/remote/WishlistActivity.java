package com.hyarto.animit.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Dedicated Activity for the Lyra Salon Wishlist & Wish Composer ("莱拉许愿池").
 * Lets the user browse multi-season syllabi (e.g. 48-episode Heidegger seminar),
 * submit new episode wishes or series directly to Box .16, prioritize/delete wishes,
 * and tap any completed wish to jump straight into StoryReaderActivity.
 */
public final class WishlistActivity extends Activity {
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

    static final class SeriesMeta {
        String id;
        String title;
        String subtitle;
        int total;
        int done;
        int queued;
    }

    static final class WishItem {
        String id;
        String seriesId;
        int season;
        String seasonTitle;
        int epNo;
        String title;
        String germanTerm;
        String angle;
        String visualVibe;
        int priority;
        String status;
        String episodeId;
        String addedAt;
        String doneAt;
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService netExec = Executors.newSingleThreadExecutor();
    private AnimitApp app;
    private Haptics haptics;
    private UiKit uiKit;

    private final List<SeriesMeta> seriesList = new ArrayList<>();
    private final List<WishItem> allItems = new ArrayList<>();
    private int totalCount = 0;
    private int doneCount = 0;
    private int queuedCount = 0;

    private String targetSeriesId = "salon_inbox";
    private String filterSeriesId = ""; // "" = all
    private String filterStatus = STATUS_QUEUED;
    private boolean urgentPriority = true;
    private boolean submitting = false;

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
        haptics = new Haptics(this);
        haptics.setLevel(app.prefs.getHapticLevel());
        uiKit = new UiKit(this, haptics);

        getWindow().setStatusBarColor(BG_DEEP);
        getWindow().setNavigationBarColor(BG_DEEP);

        setContentView(buildUi());
        fetchWishlist(false);
    }

    @Override protected void onDestroy() {
        netExec.shutdownNow();
        super.onDestroy();
    }

    private String baseUrl() {
        String s = app != null && app.prefs != null ? app.prefs.getServerUrl() : "http://192.168.124.16:18090";
        if (s == null || s.trim().isEmpty()) return "http://192.168.124.16:18090";
        s = s.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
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
        subTitleTv = uiKit.tv("正在同步愿望清单…", 11.5f, UiKit.MUTED);
        titleBox.addView(titleTv);
        titleBox.addView(subTitleTv);
        topBar.addView(titleBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView newSeriesBtn = glassBtn("＋ 系列", CARD_GLASS2, GOLD, this::showNewSeriesDialog);
        LinearLayout.LayoutParams nsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nsLp.rightMargin = uiKit.dp(6);
        topBar.addView(newSeriesBtn, nsLp);

        topBar.addView(glassBtn("↻", CARD_GLASS2, UiKit.TEXT, () -> fetchWishlist(true)));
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

        TextView head = uiKit.tv("🌠 丢一个想看的选题给莱拉", 13f, GOLD);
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

    private void fetchWishlist(boolean showToast) {
        netExec.execute(() -> {
            try {
                String raw = httpRequest("GET", baseUrl() + "/api/stories/wishlist", null);
                JSONObject d = new JSONObject(raw);
                if (!d.optBoolean("ok", false)) throw new RuntimeException(d.optString("error", "API error"));
                List<SeriesMeta> sList = new ArrayList<>();
                JSONArray sArr = d.optJSONArray("series");
                if (sArr != null) {
                    for (int i = 0; i < sArr.length(); i++) {
                        JSONObject o = sArr.optJSONObject(i);
                        if (o == null) continue;
                        SeriesMeta sm = new SeriesMeta();
                        sm.id = o.optString("id", "");
                        sm.title = o.optString("title", sm.id);
                        sm.subtitle = o.optString("subtitle", "");
                        sm.total = o.optInt("total", 0);
                        sm.done = o.optInt("done", 0);
                        sm.queued = o.optInt("queued", 0);
                        sList.add(sm);
                    }
                }
                List<WishItem> iList = new ArrayList<>();
                JSONArray iArr = d.optJSONArray("items");
                if (iArr != null) {
                    for (int i = 0; i < iArr.length(); i++) {
                        JSONObject o = iArr.optJSONObject(i);
                        if (o == null) continue;
                        WishItem w = new WishItem();
                        w.id = o.optString("id", "");
                        w.seriesId = o.optString("series_id", "salon_inbox");
                        w.season = o.optInt("season", 0);
                        w.seasonTitle = o.optString("season_title", "");
                        w.epNo = o.optInt("ep_no", 0);
                        w.title = o.optString("title", "");
                        w.germanTerm = o.optString("german_term", "");
                        w.angle = o.optString("angle", "");
                        w.visualVibe = o.optString("visual_vibe", "");
                        w.priority = o.optInt("priority", 2);
                        w.status = o.optString("status", STATUS_QUEUED);
                        w.episodeId = o.isNull("episode_id") ? null : o.optString("episode_id", null);
                        w.addedAt = o.optString("added_at", "");
                        w.doneAt = o.isNull("done_at") ? null : o.optString("done_at", null);
                        iList.add(w);
                    }
                }
                int tot = d.optInt("total", iList.size());
                int dn = d.optInt("done", 0);
                int qd = d.optInt("queued", 0);
                ui.post(() -> {
                    seriesList.clear();
                    seriesList.addAll(sList);
                    allItems.clear();
                    allItems.addAll(iList);
                    totalCount = tot;
                    doneCount = dn;
                    queuedCount = qd;
                    renderAll();
                    if (showToast) {
                        Toast.makeText(WishlistActivity.this, "已刷新许愿池 (" + tot + " 条)", Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Exception e) {
                ui.post(() -> {
                    subTitleTv.setText("连接 .16 失败：" + e.getMessage());
                    if (showToast) {
                        Toast.makeText(WishlistActivity.this, "刷新失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    private void submitWish() {
        if (submitting) return;
        String title = titleInput.getText() != null ? titleInput.getText().toString().trim() : "";
        String angle = angleInput.getText() != null ? angleInput.getText().toString().trim() : "";
        if (title.isEmpty()) {
            haptics.tick(titleInput);
            Toast.makeText(this, "先写一个想看的标题或选题呀 ✨", Toast.LENGTH_SHORT).show();
            titleInput.requestFocus();
            return;
        }
        hideKeyboard();
        submitting = true;
        submitBtn.setText("许愿中…");
        final String sid = targetSeriesId;
        final int prio = urgentPriority ? 1 : 2;

        netExec.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("title", title);
                body.put("series_id", sid);
                body.put("angle", angle);
                body.put("priority", prio);
                body.put("source", "phone");
                String raw = httpRequest("POST", baseUrl() + "/api/stories/wishlist/add", body.toString());
                JSONObject res = new JSONObject(raw);
                if (!res.optBoolean("ok", false)) throw new RuntimeException(res.optString("error", "提交失败"));
                JSONObject item = res.optJSONObject("item");
                String wid = item != null ? item.optString("id", "") : "";
                ui.post(() -> {
                    submitting = false;
                    submitBtn.setText("✨ 投入许愿池");
                    titleInput.setText("");
                    angleInput.setText("");
                    haptics.confirmDone();
                    Toast.makeText(WishlistActivity.this, "✨ 许愿成功 [" + wid + "]，莱拉收到啦！", Toast.LENGTH_LONG).show();
                    filterStatus = STATUS_QUEUED;
                    fetchWishlist(false);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    submitting = false;
                    submitBtn.setText("✨ 投入许愿池");
                    Toast.makeText(WishlistActivity.this, "许愿失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        });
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
                    netExec.execute(() -> {
                        try {
                            JSONObject body = new JSONObject();
                            body.put("title", title);
                            body.put("subtitle", sub);
                            String raw = httpRequest("POST", baseUrl() + "/api/stories/wishlist/series", body.toString());
                            JSONObject res = new JSONObject(raw);
                            if (!res.optBoolean("ok", false)) throw new RuntimeException(res.optString("error", "创建失败"));
                            JSONObject s = res.optJSONObject("series");
                            String newId = s != null ? s.optString("id", "salon_inbox") : "salon_inbox";
                            ui.post(() -> {
                                targetSeriesId = newId;
                                Toast.makeText(WishlistActivity.this, "已创建系列《" + title + "》", Toast.LENGTH_SHORT).show();
                                fetchWishlist(false);
                            });
                        } catch (Exception e) {
                            ui.post(() -> Toast.makeText(WishlistActivity.this, "创建失败：" + e.getMessage(), Toast.LENGTH_SHORT).show());
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void renderAll() {
        subTitleTv.setText("共 " + totalCount + " 个愿望 · 已拍 " + doneCount + " · 待拍 " + queuedCount);
        rebuildTargetSeriesRow();
        rebuildFilterSeriesRow();
        renderList();
    }

    private void rebuildTargetSeriesRow() {
        targetSeriesRow.removeAllViews();
        for (SeriesMeta sm : seriesList) {
            boolean sel = sm.id.equals(targetSeriesId);
            String lbl = sm.id.equals("salon_inbox") ? "📥 自由愿望箱" : ("📚 " + shortTitle(sm.title));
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
        TextView allChip = uiKit.pill("全部 (" + totalCount + ")", allSel ? UiKit.ACCENT : CARD_GLASS2,
                allSel ? Color.WHITE : UiKit.TEXT, () -> {
                    filterSeriesId = "";
                    rebuildFilterSeriesRow();
                    renderList();
                });
        allChip.setTextSize(12f);
        uiKit.addChip(filterSeriesRow, allChip);

        for (SeriesMeta sm : seriesList) {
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
        String[] stKeys = new String[]{STATUS_QUEUED, STATUS_DONE, STATUS_ALL};
        for (int i = 0; i < 3; i++) {
            boolean sel = stKeys[i].equals(filterStatus);
            statusPills[i].setBackground(uiKit.ripple(
                    sel ? uiKit.gradient(18, GOLD_DEEP, GOLD) : glassBox(CARD_GLASS2, BORDER_SUBTLE, 18), 18));
            statusPills[i].setTextColor(sel ? 0xFF14100a : UiKit.TEXT);
            statusPills[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }

        List<WishItem> shown = new ArrayList<>();
        for (WishItem w : allItems) {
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
                    : "这个愿望箱还是空的——在上面丢个选题给莱拉吧 ✨");
            return;
        }
        emptyTv.setVisibility(View.GONE);

        String lastSeason = null;
        for (WishItem w : shown) {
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

    private View buildWishCard(WishItem w) {
        boolean isDone = STATUS_DONE.equals(w.status);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(uiKit.ripple(glassBox(CARD_GLASS, isDone ? 0x384ADE80 : BORDER_SUBTLE, 16), 16));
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

        if (isDone) {
            headRow.addView(smallBadge("✅ 已拍成", 0xFF133022, GREEN_OK));
        } else if (w.priority <= 1) {
            headRow.addView(smallBadge("🔥 优先排期", 0xFF3a2312, GOLD));
        } else {
            headRow.addView(smallBadge("⬜ 待拍", 0xFF1e1e2c, UiKit.MUTED));
        }

        headRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));

        if (isDone && !TextUtils.isEmpty(w.episodeId)) {
            TextView watchPill = smallBadge("▶ 立即观看", 0xFF2f2310, GOLD);
            headRow.addView(watchPill);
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

    private void showWishDetailDialog(WishItem w) {
        StringBuilder msg = new StringBuilder();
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
            b.setNeutralButton(nextPrio == 1 ? "🔥 设为插队优先" : "📌 取消插队", (d, which) -> updateWishPriority(w.id, nextPrio));
            b.setNegativeButton("🗑 移除愿望", (d, which) -> deleteWish(w.id));
        }
        b.show();
    }

    private void updateWishPriority(String wid, int prio) {
        netExec.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("priority", prio);
                httpRequest("POST", baseUrl() + "/api/stories/wishlist/" + wid + "/status", body.toString());
                ui.post(() -> {
                    Toast.makeText(WishlistActivity.this, prio == 1 ? "🔥 已设为优先排期" : "已恢复常规排期", Toast.LENGTH_SHORT).show();
                    fetchWishlist(false);
                });
            } catch (Exception e) {
                ui.post(() -> Toast.makeText(WishlistActivity.this, "更新失败：" + e.getMessage(), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void deleteWish(String wid) {
        netExec.execute(() -> {
            try {
                httpRequest("POST", baseUrl() + "/api/stories/wishlist/" + wid + "/delete", "{}");
                ui.post(() -> {
                    Toast.makeText(WishlistActivity.this, "已移除愿望 [" + wid + "]", Toast.LENGTH_SHORT).show();
                    fetchWishlist(false);
                });
            } catch (Exception e) {
                ui.post(() -> Toast.makeText(WishlistActivity.this, "移除失败：" + e.getMessage(), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private String seriesTitleOf(String sid) {
        for (SeriesMeta sm : seriesList) {
            if (sm.id.equals(sid)) return sm.title;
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

    private String httpRequest(String method, String urlStr, String jsonBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(12000);
        conn.setRequestProperty("Accept", "application/json");
        if (jsonBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] out = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(out);
            }
        }
        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
        }
        String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        if (code < 200 || code >= 300) {
            throw new RuntimeException("HTTP " + code + ": " + text);
        }
        return text;
    }
}
