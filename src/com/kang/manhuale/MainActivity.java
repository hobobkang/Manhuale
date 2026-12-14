package com.kang.manhuale;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 漫畫樂: lightweight comic-only reader for old e-ink devices.
 * No book features, no PDF, no cloud sync. One page bitmap in
 * memory at a time (RGB565, sampled to screen), pages extracted
 * sequentially to cache, covers decoded small on one thread.
 */
public class MainActivity extends Activity {
    private static final int REQ_FOLDER = 1;
    private static final int REQ_STORAGE = 2;
    private static final String[] FORMATS = {
            "cbz", "zip", "cbr", "rar", "cb7", "7z", "epub", "mobi", "azw3", "azw"};

    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private FrameLayout root;
    private TextView status;
    private final List<BookStore.Book> books = new ArrayList<>();
    private List<ComicSeries.Series> series = new ArrayList<>();
    private ComicSeries.Series currentSeries;
    private volatile int coverGen;
    // built-in folder browser state (null = not browsing)
    private File browsingDir;
    private File browseStart;
    private boolean pendingPick;
    private boolean scanning;
    private boolean showingText;

    // reader state
    private BookStore.Book reading;
    private List<File> pageFiles = new ArrayList<>();
    private ComicSpread spread;
    private boolean[] spreadFlags = new boolean[0];
    private int logicalPage;
    private PageView pageView;
    private TextView pageLabel;
    private Bitmap currentBitmap;
    private volatile int pageGen;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("manhuale", MODE_PRIVATE);
        root = new FrameLayout(this);
        setContentView(root);
        loadLibrary();
        showHome();
        if (books.isEmpty())
            toast("點「加入資料夾」選漫畫所在資料夾");
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
    private Button btn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text); b.setAllCaps(false);
        b.setTextColor(Color.BLACK);
        b.setOnClickListener(l);
        return b;
    }
    private TextView label(String s, float sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(sp); t.setTextColor(Color.BLACK);
        if (bold) t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        return t;
    }

    // ---------- library persistence ----------
    private void loadLibrary() {
        books.clear();
        String raw = prefs.getString("library", "");
        for (String line : raw.split("\n")) {
            String[] p = line.split("\t", -1);
            if (p.length < 5) continue;
            BookStore.Book bk = new BookStore.Book();
            bk.id = p[0]; bk.title = p[1]; bk.sourceFolder = p[2];
            bk.format = p[3]; bk.path = p[4];
            try { bk.size = Long.parseLong(p.length > 5 ? p[5] : "0"); }
            catch (Exception ignored) {}
            try { bk.addedAt = Long.parseLong(p.length > 6 ? p[6] : "0"); }
            catch (Exception ignored) {}
            try { bk.updatedAt = Long.parseLong(p.length > 7 ? p[7] : "0"); }
            catch (Exception ignored) {}
            long readAt = prefs.getLong("readAt:" + bk.id, 0);
            if (readAt > bk.updatedAt) bk.updatedAt = readAt;
            books.add(bk);
        }
        series = ComicSeries.group(books);
    }
    private void saveLibrary() {
        StringBuilder sb = new StringBuilder();
        for (BookStore.Book bk : books) {
            sb.append(bk.id).append('\t').append(clean(bk.title)).append('\t')
              .append(clean(bk.sourceFolder)).append('\t').append(bk.format)
              .append('\t').append(clean(bk.path)).append('\t').append(bk.size)
              .append('\t').append(bk.addedAt)
              .append('\t').append(bk.updatedAt).append('\n');
        }
        prefs.edit().putString("library", sb.toString()).apply();
        series = ComicSeries.group(books);
    }
    private static String clean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ');
    }
    private int[] progressOf(BookStore.Book bk) {
        String v = prefs.getString("prog:" + bk.id, "");
        String[] p = v.split("/");
        if (p.length == 2) {
            try { return new int[]{Integer.parseInt(p[0]),
                    Integer.parseInt(p[1])}; } catch (Exception ignored) {}
        }
        return new int[]{0, 0};
    }
    private void saveProgress() {
        if (reading == null || spread == null) return;
        int phys = prefs.getBoolean("split", true)
                ? spread.physicalOf(logicalPage) : logicalPage;
        reading.updatedAt = System.currentTimeMillis();
        prefs.edit().putString("prog:" + reading.id,
                phys + "/" + pageFiles.size())
                .putLong("readAt:" + reading.id, reading.updatedAt)
                .apply();
    }

    // ---------- home / series / volumes ----------
    private LinearLayout page() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(Color.WHITE);
        col.setPadding(dp(12), dp(10), dp(12), dp(10));
        root.removeAllViews();
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        return col;
    }

    private static final String[] SORT_NAMES =
            {"最近閱讀", "書名", "加入時間", "進度"};
    private int sortMode() {
        return Math.max(0, Math.min(3, prefs.getInt("sortMode", 0)));
    }
    private boolean coverMode() {
        return prefs.getBoolean("coverMode", true);
    }
    private long addedKey(BookStore.Book bk) {
        if (bk.addedAt > 0) return bk.addedAt;
        if (!bk.path.isEmpty()) {
            long m = new File(bk.path).lastModified();
            if (m > 0) return m;
        }
        return bk.updatedAt;
    }
    private double progressPercent(BookStore.Book bk) {
        int[] pr = progressOf(bk);
        return pr[1] > 0 ? (pr[0] + 1) / (double) pr[1] : 0;
    }
    /** Same series order as HabaoReader: 最近閱讀/書名/加入時間/進度,
     *  series aggregate = newest / name / newest added / highest
     *  progress; episodes inside a series stay in episode order. */
    private void sortSeries() {
        final int mode = sortMode();
        series.sort((a, b) -> {
            int c;
            switch (mode) {
                case 1:
                    c = BookFormats.NATURAL_ORDER.compare(a.name, b.name);
                    break;
                case 2: {
                    long ma = 0, mb = 0;
                    for (BookStore.Book bk : a.books)
                        ma = Math.max(ma, addedKey(bk));
                    for (BookStore.Book bk : b.books)
                        mb = Math.max(mb, addedKey(bk));
                    c = Long.compare(mb, ma);
                    break;
                }
                case 3: {
                    double ma = 0, mb = 0;
                    for (BookStore.Book bk : a.books)
                        ma = Math.max(ma, progressPercent(bk));
                    for (BookStore.Book bk : b.books)
                        mb = Math.max(mb, progressPercent(bk));
                    c = Double.compare(mb, ma);
                    break;
                }
                default: {
                    long ma = 0, mb = 0;
                    for (BookStore.Book bk : a.books)
                        ma = Math.max(ma, bk.updatedAt);
                    for (BookStore.Book bk : b.books)
                        mb = Math.max(mb, bk.updatedAt);
                    c = Long.compare(mb, ma);
                    break;
                }
            }
            if (c != 0) return c;
            return BookFormats.NATURAL_ORDER.compare(a.name, b.name);
        });
    }
    /** 純文字檢視 / 封面檢視 switch (○/●), shared by both levels. */
    private void addViewModeRow(LinearLayout col, Runnable refresh) {
        boolean cover = coverMode();
        LinearLayout row = new LinearLayout(this);
        Button textBtn = btn((cover ? "○ " : "● ") + "純文字檢視", v -> {
            if (!coverMode()) return;
            prefs.edit().putBoolean("coverMode", false).apply();
            refresh.run();
        });
        Button coverBtn = btn((cover ? "● " : "○ ") + "封面檢視", v -> {
            if (coverMode()) return;
            prefs.edit().putBoolean("coverMode", true).apply();
            refresh.run();
        });
        textBtn.setSingleLine(true); coverBtn.setSingleLine(true);
        row.addView(textBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(coverBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        col.addView(row);
    }
    private void addSortRow(LinearLayout col) {
        Button sortBtn = btn("排序方式：" + SORT_NAMES[sortMode()] + "  ▾",
                v -> new AlertDialog.Builder(this)
                        .setTitle("排序方式")
                        .setSingleChoiceItems(SORT_NAMES, sortMode(),
                                (d, which) -> {
                                    d.dismiss();
                                    if (sortMode() == which) return;
                                    prefs.edit().putInt("sortMode", which)
                                            .apply();
                                    showHome();
                                })
                        .setNegativeButton("取消", null).show());
        sortBtn.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        sortBtn.setSingleLine(true);
        col.addView(sortBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void showHome() {
        reading = null; currentSeries = null; browsingDir = null;
        showingText = false; coverGen++;
        LinearLayout col = page();
        col.addView(label("漫畫樂", 26, true));
        // Subtitle like HabaoReader: Manhuale vX (Changelog) (授權),
        // plain tappable text, no underline, no button frame.
        LinearLayout sub = new LinearLayout(this);
        sub.addView(label("Manhuale v" + versionName() + " ", 12.5f, false));
        TextView cl = label("(Changelog)", 12.5f, false);
        cl.setPadding(dp(2), dp(4), dp(2), dp(4));
        cl.setOnClickListener(v -> showTextPage("Changelog",
                "changelog.txt"));
        sub.addView(cl);
        TextView lic = label("(授權)", 12.5f, false);
        lic.setPadding(dp(6), dp(4), dp(2), dp(4));
        lic.setOnClickListener(v -> showTextPage("授權宣告",
                "license.txt"));
        sub.addView(lic);
        col.addView(sub);
        status = label(books.size() + " 本漫畫・" + series.size() + " 個系列",
                13, false);
        col.addView(status);
        LinearLayout row = new LinearLayout(this);
        row.addView(btn("加入資料夾", v -> pickFolder()),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(btn("重新掃描", v -> rescan()),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(btn("設定", v -> showSettings()),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        col.addView(row);
        if (series.isEmpty()) {
            StringBuilder emptyMsg = new StringBuilder(
                    "還沒有漫畫。點「加入資料夾」，選放漫畫的資料夾"
                    + "（含子資料夾都會掃）。\n支援 CBZ/ZIP、CBR/RAR（含 RAR5）、"
                    + "CB7/7z、圖片型 EPUB/MOBI。");
            Set<String> addedRoots = prefs.getStringSet("roots",
                    Collections.emptySet());
            if (!addedRoots.isEmpty()) {
                emptyMsg.append("\n\n已加入資料夾：");
                for (String r : addedRoots)
                    emptyMsg.append("\n・").append(
                            r.startsWith("file:") ? r.substring(5) : r);
            }
            TextView t = label(emptyMsg.toString(), 15, false);
            t.setPadding(0, dp(24), 0, 0);
            col.addView(t, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            addCloseRow(col);
            return;
        }
        sortSeries();
        addViewModeRow(col, this::showHome);
        addSortRow(col);
        if (!coverMode()) {
            ListView list = new ListView(this);
            list.setAdapter(new BaseAdapter() {
                public int getCount() { return series.size(); }
                public Object getItem(int i) { return series.get(i); }
                public long getItemId(int i) { return i; }
                public View getView(int i, View cv, ViewGroup parent) {
                    ComicSeries.Series s = series.get(i);
                    LinearLayout cell = new LinearLayout(MainActivity.this);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    cell.setPadding(dp(6), dp(10), dp(6), dp(10));
                    cell.addView(label(s.name, 16, true));
                    cell.addView(label(s.books.size() > 1
                            ? "共 " + s.books.size() + " 集" : "1 集",
                            12, false));
                    cell.setOnClickListener(v -> {
                        if (s.books.size() == 1) openBook(s.books.get(0), s);
                        else showVolumes(s);
                    });
                    return cell;
                }
            });
            col.addView(list, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            addCloseRow(col);
            return;
        }
        GridView grid = new GridView(this);
        int wDp = (int) (getResources().getDisplayMetrics().widthPixels
                / getResources().getDisplayMetrics().density);
        grid.setNumColumns(Math.max(2, Math.min(5, wDp / 150)));
        grid.setVerticalSpacing(dp(10)); grid.setHorizontalSpacing(dp(10));
        grid.setAdapter(new BaseAdapter() {
            public int getCount() { return series.size(); }
            public Object getItem(int i) { return series.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View cv, ViewGroup parent) {
                ComicSeries.Series s = series.get(i);
                LinearLayout cell = new LinearLayout(MainActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                ImageView iv = new ImageView(MainActivity.this);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setBackgroundColor(0xFFEEEEEE);
                cell.addView(iv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(170)));
                TextView t = label(s.name, 14, true);
                t.setMaxLines(2);
                cell.addView(t);
                cell.addView(label(s.books.size() > 1
                        ? "共 " + s.books.size() + " 集" : "1 集", 12, false));
                loadCover(s.coverBook(), iv);
                cell.setOnClickListener(v -> {
                    if (s.books.size() == 1) openBook(s.books.get(0), s);
                    else showVolumes(s);
                });
                return cell;
            }
        });
        col.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        addCloseRow(col);
    }

    /** Bottom full-width close button on the home screen. */
    private void addCloseRow(LinearLayout col) {
        col.addView(btn("關閉軟體", v -> closeApp()),
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
    }
    private void closeApp() {
        saveProgress();
        bg.shutdownNow();
        finishAndRemoveTask();
    }

    private String versionName() {
        try {
            return getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) { return "1.0"; }
    }

    /** Changelog / license page: scrollable plain text from assets. */
    private void showTextPage(String title, String asset) {
        showingText = true; coverGen++;
        LinearLayout col = page();
        col.addView(label(title, 20, true));
        ScrollView sv = new ScrollView(this);
        TextView t = label(readAsset(asset), 15, false);
        t.setPadding(0, dp(12), 0, dp(12));
        sv.addView(t);
        col.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        col.addView(btn("關閉", v -> showHome()),
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
    }
    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            java.io.ByteArrayOutputStream out =
                    new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return "讀取失敗";
        }
    }

    private void showVolumes(ComicSeries.Series s) {
        currentSeries = s; browsingDir = null; coverGen++;
        LinearLayout col = page();
        LinearLayout row = new LinearLayout(this);
        row.addView(btn("← 返回", v -> showHome()));
        TextView t = label(s.name + "（共 " + s.books.size() + " 集）", 18, true);
        t.setPadding(dp(8), dp(8), 0, 0);
        row.addView(t);
        col.addView(row);
        // Same text/cover choice as the shelf; episodes always
        // stay in episode order (no sort row at this level).
        addViewModeRow(col, () -> showVolumes(s));
        if (coverMode()) {
            GridView grid = new GridView(this);
            int wDp = (int) (getResources().getDisplayMetrics().widthPixels
                    / getResources().getDisplayMetrics().density);
            grid.setNumColumns(Math.max(2, Math.min(5, wDp / 150)));
            grid.setVerticalSpacing(dp(10));
            grid.setHorizontalSpacing(dp(10));
            grid.setAdapter(new BaseAdapter() {
                public int getCount() { return s.books.size(); }
                public Object getItem(int i) { return s.books.get(i); }
                public long getItemId(int i) { return i; }
                public View getView(int i, View cv, ViewGroup parent) {
                    BookStore.Book bk = s.books.get(i);
                    LinearLayout cell = new LinearLayout(MainActivity.this);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    ImageView iv = new ImageView(MainActivity.this);
                    iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    iv.setBackgroundColor(0xFFEEEEEE);
                    cell.addView(iv, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(170)));
                    TextView title = label(bk.title, 14, true);
                    title.setMaxLines(2);
                    cell.addView(title);
                    int[] pr = progressOf(bk);
                    if (pr[1] > 0)
                        cell.addView(label("進度 " + (pr[0] + 1) + " / "
                                + pr[1] + " 頁", 12, false));
                    loadCover(bk, iv);
                    cell.setOnClickListener(v -> openBook(bk, s));
                    return cell;
                }
            });
            col.addView(grid, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            return;
        }
        ListView list = new ListView(this);
        list.setAdapter(new BaseAdapter() {
            public int getCount() { return s.books.size(); }
            public Object getItem(int i) { return s.books.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View cv, ViewGroup parent) {
                BookStore.Book bk = s.books.get(i);
                LinearLayout cell = new LinearLayout(MainActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setPadding(dp(6), dp(10), dp(6), dp(10));
                cell.addView(label(bk.title, 16, false));
                int[] pr = progressOf(bk);
                if (pr[1] > 0)
                    cell.addView(label("進度 " + (pr[0] + 1) + " / " + pr[1]
                            + " 頁", 12, false));
                cell.setOnClickListener(v -> openBook(bk, s));
                return cell;
            }
        });
        col.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
    }

    private void showSettings() {
        // Defaults all on (Kang): split, right half first,
        // Japanese tap; fit defaults to 適應寬度.
        boolean split = prefs.getBoolean("split", true);
        boolean rightFirst = prefs.getBoolean("rightFirst", true);
        boolean jpTap = prefs.getBoolean("jpTap", true);
        int fit = prefs.getInt("comicFit", 0);
        String[] items = {
                "跨頁拆成單頁：" + (split ? "開" : "關"),
                "跨頁先看右半：" + (rightFirst ? "是" : "否（先左半）"),
                "日式翻頁（點左邊下一頁）：" + (jpTap ? "開" : "關"),
                "漫畫顯示方式：" + (fit == 1 ? "適應高度" : "適應寬度"),
                "清空書庫紀錄（不刪檔案）"};
        new AlertDialog.Builder(this).setTitle("設定")
                .setItems(items, (d, w) -> {
                    if (w == 0) {
                        prefs.edit().putBoolean("split", !split).apply();
                        applyReaderSetting(split, !split, rightFirst);
                    } else if (w == 1) {
                        prefs.edit().putBoolean("rightFirst", !rightFirst)
                                .apply();
                        applyReaderSetting(split, split, !rightFirst);
                    } else if (w == 2) {
                        prefs.edit().putBoolean("jpTap", !jpTap).apply();
                    } else if (w == 3) {
                        prefs.edit().putInt("comicFit", fit == 1 ? 0 : 1)
                                .apply();
                        if (pageView != null) pageView.resetView();
                    } else {
                        books.clear(); saveLibrary();
                        prefs.edit().remove("roots").apply();
                        showHome(); toast("書庫已清空，檔案未刪除");
                        return;
                    }
                    showSettings();
                }).setNegativeButton("關閉", null).show();
    }

    /** Apply a split / half-order change to the open book at
     *  once, keeping the same physical page (and half). */
    private void applyReaderSetting(boolean oldSplit, boolean newSplit,
                                    boolean newRightFirst) {
        if (reading == null || spread == null || pageView == null
                || spreadFlags.length == 0) return;
        int oldLogical = logicalPage;
        ComicSpread oldSpread = spread;
        spread = ComicSpread.build(spreadFlags, newRightFirst);
        if (oldSplit != newSplit)
            logicalPage = oldSpread.convertToggle(oldLogical,
                    oldSplit, newSplit);
        else if (newSplit)
            logicalPage = spread.logicalOf(
                    oldSpread.physicalOf(oldLogical),
                    oldSpread.halfOf(oldLogical));
        showPage(logicalPage);
    }

    // ---------- folder picking: built-in browser (no SAF needed) ----------
    // Some e-ink devices have no DocumentsUI, so ACTION_OPEN_DOCUMENT_TREE
    // throws. Browse the filesystem directly and store "file:<path>" roots.
    // Old SAF tree roots still scan, for installs that already added them.
    private void pickFolder() {
        try {
            if (hasStorageAccess()) { openBrowser(startDir()); return; }
            // Kang asked to go straight to the all-files access
            // page: no SAF picker first, no explanation dialog in
            // between. MANAGE_EXTERNAL_STORAGE is special app
            // access, never listed under App info > 權限 (greyed
            // there on Android 13+), so jump directly to its
            // settings page; onResume continues after granting.
            if (Build.VERSION.SDK_INT >= 30) {
                askAllFilesAccess();
                return;
            }
            if (Build.VERSION.SDK_INT >= 23
                    && checkSelfPermission(Manifest.permission
                            .READ_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                toast("需要儲存權限才能讀漫畫資料夾");
                requestPermissions(new String[]{
                        Manifest.permission.READ_EXTERNAL_STORAGE},
                        REQ_STORAGE);
                return;
            }
            openBrowser(startDir());
        } catch (Throwable e) {
            new AlertDialog.Builder(this).setTitle("無法選資料夾")
                    .setMessage("開啟資料夾瀏覽失敗："
                            + (e.getMessage() == null
                                    ? e.getClass().getSimpleName()
                                    : e.getMessage())
                            + "\n目前權限：" + permissionState())
                    .setPositiveButton("好", null).show();
        }
    }
    /** System folder picker (SAF): grants one folder, no storage
     *  permission needed. False when the device has no DocumentsUI. */
    private boolean trySafPick() {
        if (Build.VERSION.SDK_INT < 21) return false;
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_FOLDER);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }
    @Override public void onRequestPermissionsResult(int req,
            String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req != REQ_STORAGE) return;
        if (grants.length > 0
                && grants[0] == PackageManager.PERMISSION_GRANTED) {
            if (hasStorageAccess()) openBrowser(startDir());
            else askAllFilesAccess();
        } else {
            new AlertDialog.Builder(this).setTitle("需要儲存權限")
                    .setMessage("沒有儲存權限就讀不到漫畫資料夾。"
                            + "請到設定開啟權限，回到漫畫樂會自動繼續選資料夾。")
                    .setPositiveButton("去設定", (d, w) -> {
                        pendingPick = true;
                        openAppSettings();
                    })
                    .setNegativeButton("取消", null).show();
        }
    }
    @Override protected void onResume() {
        super.onResume();
        if (!pendingPick) return;
        pendingPick = false;
        // Returning from the system permission settings: continue
        // straight into the browser instead of making the user
        // guess whether the button works.
        ui.post(() -> {
            if (!hasStorageAccess()) {
                toast("權限尚未開啟，點「加入資料夾」可再試一次");
                return;
            }
            // A folder was already added but scanned empty for
            // lack of permission: rescan it right away instead
            // of making the user pick it again.
            Set<String> roots = prefs.getStringSet("roots",
                    Collections.emptySet());
            if (!roots.isEmpty() && books.isEmpty()) rescan();
            else openBrowser(startDir());
        });
    }
    private String permissionState() {
        StringBuilder sb = new StringBuilder();
        if (Build.VERSION.SDK_INT >= 30)
            sb.append("所有檔案存取")
              .append(Environment.isExternalStorageManager()
                      ? "已開啟" : "未開啟");
        if (Build.VERSION.SDK_INT >= 23
                && Build.VERSION.SDK_INT <= 32) {
            if (sb.length() > 0) sb.append("、");
            sb.append("儲存權限").append(checkSelfPermission(
                    Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED
                    ? "已開啟" : "未開啟");
        }
        if (sb.length() == 0) sb.append("舊版 Android 不需另外授權");
        return sb.toString();
    }
    /**
     * True only when direct File access to shared storage is
     * actually granted. Do NOT infer this from directory listing:
     * on Android 11+ without all-files access, folders still list
     * (Comics showed 14 subfolders) while every file inside is
     * invisible, so a listable subfolder made this return true,
     * pickFolder opened the browser instead of jumping to the
     * permission page, and scans kept finding 0 books.
     */
    private boolean hasStorageAccess() {
        try {
            if (Build.VERSION.SDK_INT >= 30)
                return Environment.isExternalStorageManager();
            if (Build.VERSION.SDK_INT >= 23)
                return checkSelfPermission(Manifest.permission
                        .READ_EXTERNAL_STORAGE)
                        == PackageManager.PERMISSION_GRANTED;
            return true;
        } catch (Throwable e) { return false; }
    }
    private void openAppSettings() {
        try {
            startActivity(new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable e) {
            pendingPick = false;
            toast("這台裝置沒有權限設定頁");
        }
    }
    /** Jump straight to the all-files access settings page for
     *  this app (no dialog first). Falls back to the all-apps
     *  list, then App info, then the SAF picker, so a device
     *  without that settings page is not a dead end. */
    private void askAllFilesAccess() {
        pendingPick = true;
        toast("請開啟「允許管理所有檔案」，再回漫畫樂");
        try {
            startActivity(new Intent(Settings
                    .ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        } catch (Throwable e1) {}
        try {
            startActivity(new Intent(Settings
                    .ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            return;
        } catch (Throwable e2) {}
        pendingPick = false;
        if (trySafPick()) return;
        new AlertDialog.Builder(this).setTitle("需要檔案存取權限")
                .setMessage("這台裝置打不開「所有檔案存取」設定頁，"
                        + "也沒有系統選資料夾功能。\n"
                        + "目前權限：" + permissionState())
                .setPositiveButton("去應用程式資訊",
                        (d, w) -> openAppSettings())
                .setNegativeButton("取消", null).show();
    }
    private File startDir() {
        String last = prefs.getString("browseDir", "");
        if (!last.isEmpty()) {
            File f = new File(last);
            if (f.isDirectory() && f.listFiles() != null) return f;
        }
        File ext = Environment.getExternalStorageDirectory();
        if (ext != null && ext.isDirectory()
                && ext.listFiles() != null) return ext;
        File emulated = new File("/storage/emulated/0");
        if (emulated.isDirectory()) return emulated;
        File storage = new File("/storage");
        if (storage.isDirectory()) return storage;
        return new File("/");
    }
    private void openBrowser(File dir) {
        // Up-navigation goes as far as /storage so SD-card volumes
        // stay reachable, even when reopening at the last subfolder.
        File storage = new File("/storage");
        browseStart = storage.isDirectory() ? storage : new File("/");
        showFolderBrowser(dir);
    }
    private void showFolderBrowser(File dir) {
        browsingDir = dir; reading = null; coverGen++;
        prefs.edit().putString("browseDir", dir.getAbsolutePath()).apply();
        LinearLayout col = page();
        col.addView(label("選漫畫資料夾", 20, true));
        TextView pathLabel = label(dir.getAbsolutePath(), 13, false);
        pathLabel.setPadding(0, dp(4), 0, dp(4));
        col.addView(pathLabel);
        LinearLayout row = new LinearLayout(this);
        File parent = dir.getParentFile();
        Button up = btn("← 上一層", v -> {
            if (parent != null) showFolderBrowser(parent);
        });
        up.setEnabled(parent != null
                && !dir.equals(browseStart));
        row.addView(up, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(btn("加入此資料夾", v -> addFileRoot(dir)),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(btn("取消", v -> showHome()),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        col.addView(row);

        File[] kids = null;
        try { kids = dir.listFiles(); } catch (Throwable ignored) {}
        if (kids == null) {
            TextView t = label("無法讀取這個資料夾（權限不足或不存在）。\n"
                    + "目前權限：" + permissionState() + "\n"
                    + "請回上一層，或開啟檔案存取權限後再試。", 15, false);
            t.setPadding(0, dp(24), 0, 0);
            col.addView(t);
            col.addView(btn("去開啟權限", v -> askAllFilesAccess()));
            return;
        }
        final List<File> dirs = new ArrayList<>();
        int comicHere = 0, filesHere = 0;
        for (File k : kids) {
            String name = k.getName();
            if (name.startsWith(".")) continue;
            if (k.isDirectory()) dirs.add(k);
            else {
                filesHere++;
                if (isComicFile(name)) comicHere++;
            }
        }
        Collections.sort(dirs, (a, b) -> BookFormats.NATURAL_ORDER
                .compare(a.getName(), b.getName()));
        col.addView(label("此資料夾直接有 " + comicHere + " 本漫畫、"
                + filesHere + " 個檔案、" + dirs.size()
                + " 個子資料夾（含子資料夾都會掃）", 13, false));
        if (dirs.isEmpty()) {
            TextView t = label(comicHere > 0
                    ? "沒有子資料夾。漫畫就在這裡，點「加入此資料夾」。"
                    : "沒有子資料夾，這裡也沒有支援的漫畫格式。"
                    + "支援 CBZ/ZIP、CBR/RAR（含 RAR5）、CB7/7z、"
                    + "圖片型 EPUB/MOBI；PDF 不支援。"
                    + "請回上一層換個資料夾。", 15, false);
            t.setPadding(0, dp(24), 0, 0);
            col.addView(t);
            return;
        }
        ListView list = new ListView(this);
        list.setAdapter(new BaseAdapter() {
            public int getCount() { return dirs.size(); }
            public Object getItem(int i) { return dirs.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View cv, ViewGroup parent) {
                TextView t = label("📁 " + dirs.get(i).getName(), 17, false);
                t.setPadding(dp(6), dp(12), dp(6), dp(12));
                t.setOnClickListener(v -> showFolderBrowser(dirs.get(i)));
                return t;
            }
        });
        col.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
    }
    private boolean isComicFile(String name) {
        String fmt = BookFormats.fromName(name);
        for (String f : FORMATS) if (f.equals(fmt))
            return !BookFormats.isSystemLogFile(name);
        return false;
    }
    private void addFileRoot(File dir) {
        if (!hasStorageAccess()) {
            // A listable folder is not readable without access;
            // adding it would only scan 0 books again.
            new AlertDialog.Builder(this).setTitle("需要檔案存取權限")
                    .setMessage("還沒開啟「所有檔案存取」，"
                            + "只看得到資料夾、看不到裡面的漫畫檔案，"
                            + "所以先不加入。\n目前權限："
                            + permissionState())
                    .setPositiveButton("去開啟權限",
                            (d, w) -> askAllFilesAccess())
                    .setNegativeButton("取消", null).show();
            return;
        }
        if (dir.listFiles() == null) {
            new AlertDialog.Builder(this).setTitle("無法讀取")
                    .setMessage(dir.getAbsolutePath()
                            + "\n這個資料夾讀不到（權限不足或不存在），"
                            + "沒有加入。\n目前權限：" + permissionState())
                    .setPositiveButton("去開啟權限",
                            (d, w) -> askAllFilesAccess())
                    .setNegativeButton("取消", null).show();
            return;
        }
        Set<String> roots = new HashSet<>(
                prefs.getStringSet("roots", Collections.emptySet()));
        roots.add("file:" + dir.getAbsolutePath());
        prefs.edit().putStringSet("roots", roots).apply();
        browsingDir = null;
        showHome();
        rescan();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_FOLDER) return;
        if (res != RESULT_OK || data == null || data.getData() == null) {
            // Picker cancelled or granted nothing: offer the
            // all-files + built-in browser path instead of a dead end.
            if (!hasStorageAccess())
                new AlertDialog.Builder(this).setTitle("沒有選資料夾")
                        .setMessage("系統選資料夾沒有完成。"
                                + "也可以開啟「所有檔案存取」後，"
                                + "用漫畫樂內建瀏覽器選資料夾。")
                        .setPositiveButton("去開啟權限",
                                (d, w) -> askAllFilesAccess())
                        .setNegativeButton("取消", null).show();
            return;
        }
        Uri tree = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(tree,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {}
        Set<String> roots = new HashSet<>(
                prefs.getStringSet("roots", Collections.emptySet()));
        roots.add(tree.toString());
        prefs.edit().putStringSet("roots", roots).apply();
        browsingDir = null;
        showHome();
        rescan();
    }

    /** What a scan actually saw, so 0 books can say why. */
    private static class ScanReport {
        int roots, readableRoots, missingRoots, unreadableRoots;
        int dirs, files, comics, unsupported, hiddenSkipped;
        int depthSkipped, errors;
        final StringBuilder details = new StringBuilder();
    }

    private void rescan() {
        if (scanning) { toast("掃描中，請稍候"); return; }
        Set<String> roots = new HashSet<>(prefs.getStringSet("roots",
                Collections.emptySet()));
        if (roots.isEmpty()) {
            toast("還沒有加入任何資料夾");
            pickFolder();
            return;
        }
        scanning = true;
        if (status != null) status.setText("掃描中…");
        toast("掃描中…");
        bg.execute(() -> {
            ScanReport report = new ScanReport();
            report.roots = roots.size();
            List<BookStore.Book> found = new ArrayList<>();
            for (String r : roots) {
                try {
                    if (r.startsWith("file:")) {
                        File f = new File(r.substring(5));
                        if (!f.exists()) {
                            report.missingRoots++;
                            report.details.append("・資料夾不存在：")
                                    .append(f.getAbsolutePath())
                                    .append("\n");
                        } else if (!f.isDirectory()) {
                            report.unreadableRoots++;
                            report.details.append("・不是資料夾：")
                                    .append(f.getAbsolutePath())
                                    .append("\n");
                        } else if (f.listFiles() == null) {
                            report.unreadableRoots++;
                            report.details.append(
                                    "・資料夾無法讀取（權限不足）：")
                                    .append(f.getAbsolutePath())
                                    .append("\n");
                        } else {
                            report.readableRoots++;
                            scanFileDir(f, "", 0, found, report,
                                    new HashSet<>());
                        }
                    } else {
                        Uri tree = Uri.parse(r);
                        String rootId = DocumentsContract
                                .getTreeDocumentId(tree);
                        if (scanDir(tree, rootId, "", 0, found, report))
                            report.readableRoots++;
                        else {
                            report.unreadableRoots++;
                            report.details.append(
                                    "・系統授權的資料夾無法讀取：")
                                    .append(r).append("\n");
                        }
                    }
                } catch (Throwable e) {
                    report.errors++;
                    report.details.append("・掃描出錯：").append(r)
                            .append("（")
                            .append(e.getMessage() == null
                                    ? e.getClass().getSimpleName()
                                    : e.getMessage())
                            .append("）\n");
                }
            }
            // Same book via overlapping roots (or SAF + file) once only.
            Set<String> seen = new HashSet<>();
            List<BookStore.Book> deduped = new ArrayList<>();
            for (BookStore.Book bk : found) {
                String key = bk.path.isEmpty() ? bk.id : bk.path;
                if (seen.add(key)) deduped.add(bk);
            }
            final List<BookStore.Book> result = deduped;
            report.comics = result.size();
            ui.post(() -> {
                scanning = false;
                if (result.isEmpty()) {
                    // Never wipe a working library just because
                    // permission was revoked or a root vanished.
                    boolean keepOld = !books.isEmpty()
                            && report.readableRoots == 0;
                    if (!keepOld) {
                        books.clear(); saveLibrary();
                    }
                    showHome();
                    showScanEmptyDialog(report, keepOld);
                    return;
                }
                // Keep 加入時間/最近閱讀 across rescans: match the
                // old record by id, then by real path.
                java.util.Map<String, BookStore.Book> oldById =
                        new java.util.HashMap<>();
                java.util.Map<String, BookStore.Book> oldByPath =
                        new java.util.HashMap<>();
                for (BookStore.Book ob : books) {
                    oldById.put(ob.id, ob);
                    if (!ob.path.isEmpty()) oldByPath.put(ob.path, ob);
                }
                long now = System.currentTimeMillis();
                for (BookStore.Book bk : result) {
                    BookStore.Book ob = oldById.get(bk.id);
                    if (ob == null && !bk.path.isEmpty())
                        ob = oldByPath.get(bk.path);
                    if (ob != null) {
                        bk.addedAt = ob.addedAt;
                        bk.updatedAt = ob.updatedAt;
                    }
                    long readAt = prefs.getLong("readAt:" + bk.id, 0);
                    if (readAt > bk.updatedAt) bk.updatedAt = readAt;
                    if (bk.addedAt <= 0) {
                        long m = bk.path.isEmpty() ? 0
                                : new File(bk.path).lastModified();
                        bk.addedAt = m > 0 ? m : now;
                    }
                }
                books.clear(); books.addAll(result); saveLibrary();
                showHome();
                toast("掃描完成：" + result.size() + " 本"
                        + (report.missingRoots + report.unreadableRoots > 0
                                ? "（有資料夾讀不到，見已加入清單）" : ""));
            });
        });
    }

    private void showScanEmptyDialog(ScanReport report, boolean keepOld) {
        StringBuilder msg = new StringBuilder("掃描完成：0 本\n\n原因：\n");
        if (report.details.length() > 0) msg.append(report.details);
        if (report.readableRoots > 0 && report.files > 0)
            msg.append("・資料夾讀得到，共看到 ").append(report.files)
               .append(" 個檔案、").append(report.dirs)
               .append(" 個資料夾，但沒有支援的漫畫格式。\n")
               .append("支援 CBZ/ZIP、CBR/RAR（含 RAR5）、CB7/7z、")
               .append("圖片型 EPUB/MOBI；PDF、TXT 不支援。")
               .append("可能選錯資料夾層級。\n");
        else if (report.readableRoots > 0)
            msg.append("・資料夾讀得到，但裡面沒有檔案")
               .append("（共 ").append(report.dirs)
               .append(" 個資料夾）。可能選錯資料夾。\n");
        if (report.unsupported > 0)
            msg.append("・不支援格式的檔案：")
               .append(report.unsupported).append(" 個\n");
        if (report.hiddenSkipped > 0)
            msg.append("・隱藏檔案／資料夾已略過：")
               .append(report.hiddenSkipped).append(" 個\n");
        if (report.depthSkipped > 0)
            msg.append("・太深的子資料夾未掃：")
               .append(report.depthSkipped).append(" 個\n");
        if (!hasStorageAccess())
            msg.append("・沒有檔案存取權限時，只看得到資料夾、")
               .append("看不到裡面的漫畫檔案。\n");
        msg.append("\n目前權限：").append(permissionState());
        if (keepOld)
            msg.append("\n\n原書庫先保留，沒有清空。");
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("掃不到漫畫")
                .setMessage(msg.toString())
                .setNegativeButton("關閉", null);
        if (!hasStorageAccess()) {
            // Direct jump to the all-files access page; granting
            // it rescans the already-added folder on return.
            b.setPositiveButton("去開啟權限",
                    (d, w) -> askAllFilesAccess());
            b.setNeutralButton("系統選資料夾", (d, w) -> {
                if (!trySafPick())
                    toast("這台裝置沒有系統選資料夾功能");
            });
        } else {
            b.setPositiveButton("重新選資料夾",
                    (d, w) -> pickFolder());
        }
        b.show();
    }

    /** Recursive direct-path scan; same series rules as the SAF scan. */
    private void scanFileDir(File dir, String folder, int depth,
                             List<BookStore.Book> out,
                             ScanReport report, Set<String> visited) {
        File[] kids;
        try { kids = dir.listFiles(); } catch (Throwable e) {
            report.errors++;
            return;
        }
        if (kids == null) { report.unreadableRoots++; return; }
        try {
            if (!visited.add(dir.getCanonicalPath())) return;
        } catch (Throwable ignored) {}
        report.dirs++;
        List<File> sorted = new ArrayList<>();
        Collections.addAll(sorted, kids);
        Collections.sort(sorted, (a, b) -> BookFormats.NATURAL_ORDER
                .compare(a.getName(), b.getName()));
        for (File k : sorted) {
            String name = k.getName();
            if (name.startsWith(".")) { report.hiddenSkipped++; continue; }
            if (k.isDirectory()) {
                if (depth < 10)
                    scanFileDir(k, name, depth + 1, out, report, visited);
                else report.depthSkipped++;
                continue;
            }
            report.files++;
            if (!isComicFile(name)) { report.unsupported++; continue; }
            BookStore.Book bk = new BookStore.Book();
            bk.id = "file:" + k.getAbsolutePath();
            bk.title = BookFormats.stripExtension(name);
            bk.sourceFolder = depth == 0 ? "" : folder;
            bk.format = BookFormats.fromName(name);
            bk.size = k.length();
            bk.path = k.getAbsolutePath();
            out.add(bk);
        }
    }

    private boolean scanDir(Uri tree, String docId, String folder,
                            int depth, List<BookStore.Book> out,
                            ScanReport report) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, docId);
        String[] cols = {DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE};
        try (Cursor c = getContentResolver().query(children, cols,
                null, null, null)) {
            if (c == null) return false;
            report.dirs++;
            while (c.moveToNext()) {
                String id = c.getString(0), name = c.getString(1);
                String mime = c.getString(2);
                long size = c.isNull(3) ? 0 : c.getLong(3);
                if (name == null) continue;
                if (name.startsWith(".")) {
                    report.hiddenSkipped++;
                    continue;
                }
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    if (depth < 10)
                        scanDir(tree, id, name, depth + 1, out, report);
                    else report.depthSkipped++;
                    continue;
                }
                report.files++;
                String fmt = BookFormats.fromName(name);
                boolean ok = false;
                for (String f : FORMATS) if (f.equals(fmt)) ok = true;
                if (!ok || BookFormats.isSystemLogFile(name)) {
                    report.unsupported++;
                    continue;
                }
                BookStore.Book bk = new BookStore.Book();
                bk.id = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        .toString();
                bk.title = BookFormats.stripExtension(name);
                bk.sourceFolder = depth == 0 ? "" : folder;
                bk.format = fmt; bk.size = size;
                bk.path = realPath(id);
                out.add(bk);
            }
            return true;
        } catch (Throwable e) {
            report.errors++;
            return false;
        }
    }

    /** primary:Comics/x.cbz -> /storage/emulated/0/Comics/x.cbz */
    private String realPath(String docId) {
        try {
            if (docId != null && docId.startsWith("primary:")) {
                File f = new File(Environment.getExternalStorageDirectory(),
                        docId.substring("primary:".length()));
                if (f.isFile() && f.canRead()) return f.getAbsolutePath();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    // ---------- covers (small, one thread, disk cache) ----------
    private File coverFile(BookStore.Book bk) {
        return new File(new File(getCacheDir(), "covers"),
                Integer.toHexString(bk.id.hashCode()) + ".jpg");
    }
    private void loadCover(BookStore.Book bk, ImageView iv) {
        if (bk == null) return;
        final int gen = coverGen;
        iv.setTag(bk.id);
        File cf = coverFile(bk);
        if (cf.isFile()) {
            Bitmap bm = BitmapFactory.decodeFile(cf.getAbsolutePath());
            if (bm != null) { iv.setImageBitmap(bm); return; }
        }
        bg.execute(() -> {
            Bitmap bm = null;
            try {
                byte[] bytes = coverBytes(bk);
                if (bytes != null) bm = decodeSampled(bytes, dp(150), dp(200));
                if (bm != null) {
                    cf.getParentFile().mkdirs();
                    try (OutputStream os = new FileOutputStream(cf)) {
                        bm.compress(Bitmap.CompressFormat.JPEG, 80, os);
                    }
                }
            } catch (Throwable ignored) {}
            final Bitmap out = bm;
            ui.post(() -> {
                if (gen == coverGen && bk.id.equals(iv.getTag()) && out != null)
                    iv.setImageBitmap(out);
            });
        });
    }
    private byte[] coverBytes(BookStore.Book bk) throws Exception {
        File f = fileFor(bk, false);
        if (f == null) {
            // SAF-granted book with no readable real path: copy the
            // stream to a cover temp file once, then cache the jpg.
            // Skip very large files to stay light on old devices.
            if (bk.size > 100L * 1024 * 1024) return null;
            File tmp = new File(getCacheDir(), "cover-tmp." + bk.format);
            try {
                try (InputStream in = getContentResolver()
                             .openInputStream(Uri.parse(bk.id));
                     OutputStream os = new FileOutputStream(tmp)) {
                    if (in == null) return null;
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                BookStore.Book copy = new BookStore.Book();
                copy.id = bk.id; copy.title = bk.title;
                copy.sourceFolder = bk.sourceFolder;
                copy.format = bk.format; copy.size = bk.size;
                copy.path = tmp.getAbsolutePath();
                return coverBytes(copy);
            } finally {
                tmp.delete();
            }
        }
        switch (bk.format) {
            case "epub":
                try (FileInputStream in = new FileInputStream(f)) {
                    return EpubBook.coverBytes(in.getChannel());
                }
            case "mobi": case "azw3": case "azw":
                try (FileInputStream in = new FileInputStream(f)) {
                    return MobiBook.coverBytes(in.getChannel());
                }
            default:
                return ComicArchive.firstPageBytes(bk.format, f);
        }
    }
    /** Real file if derivable; optionally copy SAF stream to cache. */
    private File fileFor(BookStore.Book bk, boolean copyIfNeeded)
            throws Exception {
        if (!bk.path.isEmpty()) {
            File f = new File(bk.path);
            if (f.isFile()) return f;
        }
        if (!copyIfNeeded) return null;
        File tmp = new File(getCacheDir(), "open." + bk.format);
        try (InputStream in = getContentResolver()
                     .openInputStream(Uri.parse(bk.id));
             OutputStream os = new FileOutputStream(tmp)) {
            if (in == null) throw new Exception("無法開啟檔案");
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
        return tmp;
    }
    private Bitmap decodeSampled(byte[] bytes, int maxW, int maxH) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        o.inSampleSize = sample(o.outWidth, o.outHeight, maxW, maxH);
        o.inJustDecodeBounds = false;
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
    }
    private static int sample(int w, int h, int maxW, int maxH) {
        int s = 1;
        while (w / (s * 2) >= maxW && h / (s * 2) >= maxH) s *= 2;
        while ((long) (w / s) * (h / s) > 2_000_000L) s *= 2; // cap 2MP
        return s;
    }

    // ---------- reader ----------
    private void openBook(BookStore.Book bk, ComicSeries.Series s) {
        currentSeries = s; reading = bk; browsingDir = null; coverGen++;
        LinearLayout col = page();
        col.addView(label(bk.title, 17, true));
        status = label("載入中…", 14, false);
        col.addView(status);
        ProgressBar bar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        col.addView(bar);
        bg.execute(() -> {
            try {
                File dir = new File(getCacheDir(), "current");
                deleteRec(dir); dir.mkdirs();
                File f = fileFor(bk, true);
                List<String> names;
                ComicArchive.Progress prog = (done, total) -> ui.post(() -> {
                    if (status != null)
                        status.setText("解壓中 " + done + " / " + total + " 頁");
                    bar.setMax(total); bar.setProgress(done);
                });
                switch (bk.format) {
                    case "epub": {
                        try (FileInputStream in = new FileInputStream(f)) {
                            EpubBook.Probe p = EpubBook.probe(in.getChannel());
                            if (!EpubBook.isImageBook(p))
                                throw new TextBookParser
                                        .UnsupportedBookException(
                                        "這本 EPUB 是文字書，漫畫樂只看漫畫。");
                        }
                        try (FileInputStream in = new FileInputStream(f)) {
                            names = EpubBook.extractImages(
                                    in.getChannel(), dir, prog);
                        }
                        break;
                    }
                    case "mobi": case "azw3": case "azw": {
                        try (FileInputStream in = new FileInputStream(f)) {
                            MobiBook.Probe p = MobiBook.probe(in.getChannel());
                            if (!MobiBook.isImageBook(p))
                                throw new TextBookParser
                                        .UnsupportedBookException(
                                        "這本 MOBI 是文字書，漫畫樂只看漫畫。");
                        }
                        try (FileInputStream in = new FileInputStream(f)) {
                            names = MobiBook.extractImages(
                                    in.getChannel(), dir, prog);
                        }
                        break;
                    }
                    default:
                        names = ComicArchive.extract(bk.format, f, dir, prog);
                }
                List<File> files = new ArrayList<>();
                int[] ws = new int[names.size()], hs = new int[names.size()];
                for (int i = 0; i < names.size(); i++) {
                    File pf = new File(dir, names.get(i));
                    files.add(pf);
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(pf.getAbsolutePath(), o);
                    ws[i] = Math.max(1, o.outWidth);
                    hs[i] = Math.max(1, o.outHeight);
                }
                boolean[] spreads = ComicSpread.detect(ws, hs);
                ComicSpread sp = ComicSpread.build(spreads,
                        prefs.getBoolean("rightFirst", true));
                ui.post(() -> {
                    pageFiles = files; spread = sp;
                    spreadFlags = spreads;
                    int[] p = progressOf(bk);
                    logicalPage = prefs.getBoolean("split", true)
                            ? sp.logicalOf(Math.min(p[0],
                                    Math.max(0, files.size() - 1)),
                                    ComicSpread.WHOLE)
                            : Math.min(p[0], Math.max(0, files.size() - 1));
                    if (logicalPage < 0) logicalPage = 0;
                    showReader();
                });
            } catch (Throwable e) {
                ui.post(() -> {
                    new AlertDialog.Builder(this).setTitle("打不開")
                            .setMessage(e.getMessage() == null
                                    ? "檔案可能損壞或不支援。" : e.getMessage())
                            .setPositiveButton("好", (d, w) -> backFromReader())
                            .show();
                });
            }
        });
    }
    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        f.delete();
    }

    private int totalLogical() {
        return prefs.getBoolean("split", true)
                ? spread.total() : pageFiles.size();
    }
    private void showReader() {
        LinearLayout col = page();
        col.setPadding(0, 0, 0, 0);
        pageView = new PageView(this);
        col.addView(pageView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout row = new LinearLayout(this);
        row.addView(btn("← 書櫃", v -> backFromReader()));
        pageLabel = label("", 13, false);
        pageLabel.setGravity(Gravity.CENTER);
        row.addView(pageLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(btn("跳頁", v -> jumpPage()));
        col.addView(row);
        showPage(logicalPage);
    }
    private void backFromReader() {
        saveProgress(); pageGen++;
        if (currentBitmap != null) { currentBitmap.recycle(); currentBitmap = null; }
        if (currentSeries != null && currentSeries.books.size() > 1)
            showVolumes(currentSeries);
        else showHome();
    }
    private void jumpPage() {
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        et.setHint("1 – " + totalLogical());
        new AlertDialog.Builder(this).setTitle("跳到第幾頁")
                .setView(et)
                .setPositiveButton("跳", (d, w) -> {
                    try {
                        int p = Integer.parseInt(et.getText().toString()) - 1;
                        showPage(Math.max(0, Math.min(totalLogical() - 1, p)));
                    } catch (Exception ignored) {}
                }).setNegativeButton("取消", null).show();
    }

    private void showPage(int logical) {
        if (spread == null || pageFiles.isEmpty()) return;
        logicalPage = Math.max(0, Math.min(totalLogical() - 1, logical));
        boolean split = prefs.getBoolean("split", true);
        int phys = split ? spread.physicalOf(logicalPage) : logicalPage;
        int half = split ? spread.halfOf(logicalPage) : ComicSpread.WHOLE;
        File pf = pageFiles.get(phys);
        final int gen = ++pageGen;
        pageLabel.setText(reading.title + "　" + (logicalPage + 1)
                + " / " + totalLogical());
        saveProgress();
        bg.execute(() -> {
            Bitmap bm = null;
            try {
                int maxW = Math.max(600,
                        getResources().getDisplayMetrics().widthPixels);
                int maxH = Math.max(800,
                        getResources().getDisplayMetrics().heightPixels);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(pf.getAbsolutePath(), o);
                o.inSampleSize = sample(o.outWidth, o.outHeight, maxW, maxH);
                o.inJustDecodeBounds = false;
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                bm = BitmapFactory.decodeFile(pf.getAbsolutePath(), o);
            } catch (OutOfMemoryError ignored) {}
            final Bitmap out = bm;
            ui.post(() -> {
                if (gen != pageGen) { if (out != null) out.recycle(); return; }
                if (out == null) { toast("這一頁圖片讀不出來"); return; }
                Bitmap old = currentBitmap;
                currentBitmap = out;
                pageView.setBitmap(out, half);
                if (old != null && old != out) old.recycle();
            });
        });
    }
    private void nextPage() {
        if (logicalPage + 1 < totalLogical()) showPage(logicalPage + 1);
        else nextVolume();
    }
    private void prevPage() {
        if (logicalPage > 0) showPage(logicalPage - 1);
    }
    private void nextVolume() {
        if (currentSeries == null) { toast("已經是最後一頁"); return; }
        int i = currentSeries.books.indexOf(reading);
        if (i < 0 || i + 1 >= currentSeries.books.size()) {
            toast("已經是最後一集");
            return;
        }
        BookStore.Book nxt = currentSeries.books.get(i + 1);
        new AlertDialog.Builder(this).setTitle("看完這一集")
                .setMessage("接著看《" + nxt.title + "》？")
                .setPositiveButton("下一集", (d, w) -> {
                    saveProgress(); openBook(nxt, currentSeries);
                })
                .setNegativeButton("回書櫃", (d, w) -> backFromReader())
                .show();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (reading != null && pageView != null
                && e.getAction() == KeyEvent.ACTION_DOWN) {
            if (e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN) {
                nextPage(); return true;
            }
            if (e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP) {
                prevPage(); return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }
    @Override public void onBackPressed() {
        if (showingText) showHome();
        else if (browsingDir != null) {
            File parent = browsingDir.getParentFile();
            if (parent != null && !browsingDir.equals(browseStart))
                showFolderBrowser(parent);
            else showHome();
        }
        else if (reading != null && pageView != null) backFromReader();
        else if (currentSeries != null) showHome();
        else super.onBackPressed();
    }
    @Override protected void onPause() {
        super.onPause();
        saveProgress();
    }

    /** Fit-to-screen page with half-crop, pinch zoom + pan, tap zones. */
    private class PageView extends View {
        private Bitmap bmp;
        private int half = ComicSpread.WHOLE;
        private float scale = 1f, tx, ty;
        private float downX, downY, lastX, lastY;
        private long downAt;
        private boolean moved;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final ScaleGestureDetector scaler;

        PageView(android.content.Context c) {
            super(c);
            setBackgroundColor(Color.WHITE);
            scaler = new ScaleGestureDetector(c,
                    new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                        @Override public boolean onScale(
                                ScaleGestureDetector d) {
                            scale = Math.max(1f, Math.min(5f,
                                    scale * d.getScaleFactor()));
                            if (scale == 1f) { tx = 0; ty = 0; }
                            invalidate();
                            return true;
                        }
                    });
        }
        void setBitmap(Bitmap b, int half) {
            bmp = b; this.half = half; scale = 1f; tx = 0; ty = 0;
            invalidate();
        }
        void resetView() { scale = 1f; tx = 0; ty = 0; invalidate(); }
        /** Base scale for the chosen display mode: 適應寬度 fills
         *  the width (height may overflow, drag to see the rest),
         *  適應高度 fills the height. Pinch scale multiplies it. */
        private float fitScale(Rect src) {
            if (src.width() <= 0 || src.height() <= 0) return 1f;
            return prefs.getInt("comicFit", 0) == 1
                    ? (float) getHeight() / src.height()
                    : (float) getWidth() / src.width();
        }
        private void clampPan() {
            if (bmp == null || bmp.isRecycled()) { tx = 0; ty = 0; return; }
            Rect src = srcRect();
            float fit = fitScale(src) * scale;
            float maxTx = Math.max(0, (src.width() * fit - getWidth()) / 2f);
            float maxTy = Math.max(0, (src.height() * fit - getHeight()) / 2f);
            tx = Math.max(-maxTx, Math.min(maxTx, tx));
            ty = Math.max(-maxTy, Math.min(maxTy, ty));
        }
        private boolean overflows() {
            if (bmp == null || bmp.isRecycled()) return false;
            Rect src = srcRect();
            float fit = fitScale(src) * scale;
            return src.width() * fit > getWidth() + 1
                    || src.height() * fit > getHeight() + 1;
        }
        private Rect srcRect() {
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (half == ComicSpread.LEFT) return new Rect(0, 0, w / 2, h);
            if (half == ComicSpread.RIGHT) return new Rect(w / 2, 0, w, h);
            return new Rect(0, 0, w, h);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (bmp == null || bmp.isRecycled()) return;
            Rect src = srcRect();
            clampPan();
            float fit = fitScale(src);
            float dw = src.width() * fit * scale;
            float dh = src.height() * fit * scale;
            float left = (getWidth() - dw) / 2 + tx;
            float top = (getHeight() - dh) / 2 + ty;
            canvas.drawBitmap(bmp, src,
                    new RectF(left, top, left + dw, top + dh), paint);
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            scaler.onTouchEvent(e);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = lastX = e.getX(); downY = lastY = e.getY();
                    downAt = System.currentTimeMillis(); moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if ((scale > 1f || overflows())
                            && e.getPointerCount() == 1) {
                        tx += e.getX() - lastX; ty += e.getY() - lastY;
                        if (Math.abs(e.getX() - downX) > dp(12)
                                || Math.abs(e.getY() - downY) > dp(12))
                            moved = true;
                        clampPan();
                        invalidate();
                    }
                    lastX = e.getX(); lastY = e.getY();
                    return true;
                case MotionEvent.ACTION_UP:
                    float tapX = e.getX(), tapY = e.getY();
                    boolean center = tapX >= getWidth() / 3f
                            && tapX <= getWidth() * 2f / 3f
                            && tapY >= getHeight() / 3f
                            && tapY <= getHeight() * 2f / 3f;
                    if (!moved && System.currentTimeMillis() - downAt < 400
                            && center) {
                        // Tap the centre while reading: settings.
                        showSettings();
                    } else if (!moved
                            && System.currentTimeMillis() - downAt < 400
                            && scale == 1f) {
                        boolean jp = prefs.getBoolean("jpTap", true);
                        float x = e.getX();
                        if (x < getWidth() / 3f) { if (jp) nextPage(); else prevPage(); }
                        else if (x > getWidth() * 2f / 3f) {
                            if (jp) prevPage(); else nextPage();
                        }
                    } else if (!moved
                            && System.currentTimeMillis() - downAt < 400) {
                        scale = 1f; tx = 0; ty = 0; invalidate();
                    }
                    return true;
            }
            return true;
        }
    }
}
