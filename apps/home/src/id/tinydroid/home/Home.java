package id.tinydroid.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.*;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.util.*;
import tinydroid.Apps;
import tinydroid.Recents;
import tinydroid.Stats;
import tinydroid.Sys;

import static tinydroid.Sys.tr;

/** The home screen: a status bar, a clock, what the whole system costs, the apps, a dock and Back/Home/Recents (Tahap 5). */
public class Home extends Activity {
    static final int LIMIT = 50;
    final Handler h = new Handler(Looper.getMainLooper());
    final List<Apps.App> apps = new ArrayList<>();
    /** The apps the grid shows now: all of them, or those the search finds. */
    final List<Apps.App> shown = new ArrayList<>();
    final Map<String, Bitmap> icons = new HashMap<>();
    int waiting, seen;
    String query = "";
    Grid grid;
    TextView clock, date, used, statusClock, statusRight, clearSearch;
    EditText search;
    LinearLayout dock;
    Gauge gauge;
    int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    TextView text(float sp, int color, String font) { TextView t = new TextView(this); t.setTextSize(sp); t.setTextColor(color); t.setTypeface(Typeface.create(font, 0)); t.setIncludeFontPadding(false); return t; }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(new Clouds(getResources().getDisplayMetrics().density));
        // the status bar of the home screen, below the one the compositor draws over every app
        LinearLayout status = new LinearLayout(this);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setPadding(dp(18), 0, dp(18), 0);
        statusClock = text(14, Color.WHITE, "sans-serif-medium");
        statusRight = text(13, 0xffdbe8ff, "sans-serif");
        status.addView(statusClock);
        status.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        status.addView(statusRight);
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(-1, dp(28)); stp.topMargin = dp(24);
        root.addView(status, stp);
        // a device that lies has the clock beside the apps and not above them
        boolean lies = getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(lies ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(24), dp(lies ? 24 : 18), dp(24), 0);
        clock = text(68, Color.WHITE, "sans-serif-light");
        date = text(16, 0xffdbe8ff, "sans-serif");
        top.addView(clock);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2); lp.topMargin = dp(6);
        top.addView(date, lp);
        body.addView(top, lies ? new LinearLayout.LayoutParams(dp(250), -1) : new LinearLayout.LayoutParams(-1, dp(168)));

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.WHITE);
        float r = dp(26);
        g.setCornerRadii(lies ? new float[] { r, r, 0, 0, 0, 0, r, r } : new float[] { r, r, r, r, 0, 0, 0, 0 });
        sheet.setBackground(g);
        sheet.setPadding(dp(12), dp(lies ? 34 : 14), dp(12), 0);
        // search: the grid shows only the apps whose name has what was typed
        LinearLayout find = new LinearLayout(this);
        find.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable fg = new GradientDrawable(); fg.setColor(0xffeef2f9); fg.setCornerRadius(dp(24));
        find.setBackground(fg);
        find.setPadding(dp(18), 0, dp(6), 0);
        search = new EditText(this);
        search.setHint(tr("Search apps"));
        search.setTextSize(15);
        search.setTextColor(0xff17233d);
        search.setHintTextColor(0xff5b6b8a);
        search.setBackground(null);
        search.setSingleLine();
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { }
            public void afterTextChanged(Editable s) { query = s.toString().trim(); clearSearch.setVisibility(query.isEmpty() ? View.GONE : View.VISIBLE); filter(); }
        });
        find.addView(search, new LinearLayout.LayoutParams(0, dp(44), 1));
        clearSearch = text(16, 0xff5b6b8a, "sans-serif");
        clearSearch.setText("✕");
        clearSearch.setPadding(dp(10), dp(8), dp(10), dp(8));
        clearSearch.setContentDescription(tr("Clear search"));
        clearSearch.setVisibility(View.GONE);
        clearSearch.setOnClickListener(v -> search.setText(""));
        find.addView(clearSearch);
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(-1, -2); fp.setMargins(dp(4), 0, dp(4), dp(8));
        sheet.addView(find, fp);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.BOTTOM);
        row.setPadding(dp(12), 0, dp(12), 0);
        used = text(24, 0xff0b2a6f, "sans-serif-medium");
        TextView of = text(14, 0xff4a5a78, "sans-serif");
        of.setText(tr("RAM of the whole system, limit {0} MB", LIMIT));
        row.addView(used);
        LinearLayout.LayoutParams ol = new LinearLayout.LayoutParams(0, -2, 1); ol.setMarginStart(dp(10)); ol.bottomMargin = dp(2);
        row.addView(of, ol);
        sheet.addView(row);
        gauge = new Gauge(this);
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(-1, dp(8)); gl.setMargins(dp(12), dp(10), dp(12), dp(10));
        sheet.addView(gauge, gl);
        grid = new Grid(this);
        sheet.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1));
        body.addView(sheet, lies ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        // the dock: Files, Settings, Open APK, and the app that was opened last
        dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setPadding(dp(10), dp(8), dp(10), dp(6));
        root.addView(dock, new LinearLayout.LayoutParams(-1, -2));
        // Back, Home, Recents. In apps this bar is a choice (Settings, tinydroid.Nav); here it is always there.
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(0xff10141c);
        nav.addView(new NavBtn(0), new LinearLayout.LayoutParams(0, -1, 1));
        nav.addView(new NavBtn(1), new LinearLayout.LayoutParams(0, -1, 1));
        nav.addView(new NavBtn(2), new LinearLayout.LayoutParams(0, -1, 1));
        root.addView(nav, new LinearLayout.LayoutParams(-1, dp(48)));
        setContentView(root);
        reload();
    }
    /** A triangle, a circle, a square: what Android draws there. kind: 0 back, 1 home, 2 recents. */
    class NavBtn extends View {
        final int kind;
        final Paint p = new Paint(1);
        NavBtn(int kind) {
            super(Home.this);
            this.kind = kind;
            setContentDescription(kind == 0 ? tr("Back") : kind == 1 ? tr("Home") : tr("Recents"));
            setOnClickListener(v -> {
                if (kind == 0) { if (!query.isEmpty()) search.setText(""); }
                else if (kind == 1) { search.setText(""); grid.scrollTo(0, 0); }
                else Recents.show();
            });
        }
        @Override protected void onDraw(Canvas c) {
            float x = getWidth() / 2f, y = getHeight() / 2f, k = dp(9);
            p.setColor(Color.WHITE);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(1.8f));
            p.setStrokeJoin(Paint.Join.ROUND);
            Path o = new Path();
            if (kind == 0) { o.moveTo(x + k * .7f, y - k); o.lineTo(x - k * .8f, y); o.lineTo(x + k * .7f, y + k); o.close(); }
            else if (kind == 1) o.addCircle(x, y, k * .85f, Path.Direction.CW);
            else o.addRoundRect(x - k * .8f, y - k * .8f, x + k * .8f, y + k * .8f, dp(2), dp(2), Path.Direction.CW);
            c.drawPath(o, p);
        }
    }

    @Override protected void onResume() { super.onResume(); h.post(tick); h.post(meter); fillDock(); h.postDelayed(stats, Stats.ask() ? 200 : 1500); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(tick); h.removeCallbacks(meter); h.removeCallbacks(stats); }
    @Override public void onBackPressed() { if (!query.isEmpty()) search.setText(""); }

    /** The small clock, the Wi-Fi and the battery of the computer, as the device is told them. */
    void status() {
        String t = android.text.format.DateFormat.getTimeFormat(this).format(new Date()).replaceAll("[^\\p{Nd}:.]+", "");
        statusClock.setText(t);
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
        boolean wifi = ni != null && ni.isConnected();
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level = b == null ? 80 : b.getIntExtra("level", 80), st = b == null ? 3 : b.getIntExtra("status", 3), plugged = b == null ? 0 : b.getIntExtra("plugged", 0);
        statusRight.setText((wifi ? tr("Wi-Fi") : tr("No Wi-Fi")) + "    " + level + "%" + (st == 2 ? " " + tr("charging") : plugged != 0 ? " " + tr("plugged in") : ""));
    }
    final Runnable tick = new Runnable() { public void run() {
        Date d = new Date();
        status();
        // without the part of the day, which is plain to see
        clock.setText(android.text.format.DateFormat.getTimeFormat(Home.this).format(d).replaceAll("[^\\p{Nd}:.]+", ""));
        Locale l = getResources().getConfiguration().getLocales().get(0);
        date.setText(new java.text.SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(l, "EEEEdMMMMy"), l).format(d));
        h.postDelayed(this, 60_000 - System.currentTimeMillis() % 60_000 + 20);
    } };
    final Runnable meter = new Runnable() { int last = -1; public void run() {
        status();
        if (seen != Apps.turn && waiting == 0) reload();
        long[] m = Sys.memory();
        int mb = Math.round((m[1] != 0 ? m[1] : m[0]) / 1024f);
        if (mb != last) { last = mb; used.setText(mb + " MB"); gauge.set(mb / (float) LIMIT); }
        h.postDelayed(this, 2000);
    } };

    private AlertDialog question;
    /** Asks once whether statistics may be sent, and sends them if somebody has agreed. Whoever closes the question has said no. It comes early, before a finger is on its way to an app. */
    final Runnable stats = () -> {
        if (!Stats.ask()) { Stats.send(); return; }
        if (question != null && question.isShowing()) return;
        question = new AlertDialog.Builder(this).setTitle(tr("Help improve Tinydroid?"))
            .setMessage(tr("Tinydroid can send a few numbers once a day: a random ID, its version, Windows or Linux, the most RAM it used, frames per second and the number of crashes. It never sends the names of your apps, your accounts or your files. You can change this in Settings."))
            .setPositiveButton(tr("Send"), (d, i) -> Stats.on(true)).setNegativeButton(tr("Don't send"), (d, i) -> Stats.on(false)).setOnCancelListener(d -> Stats.on(false)).show();
    };

    /** Show what is known, then look into new files one at a time. */
    void reload() {
        apps.clear();
        seen = Apps.turn;
        for (Apps.App a : Apps.list()) if (!a.home && !a.main.isEmpty()) apps.add(a);
        // the file manager and the settings are parts of this app
        for (String[] x : new String[][] { { "/files", "Files", tr("Files") }, { "/settings", "Settings", tr("Settings") } }) {
            Apps.App f = new Apps.App();
            f.file = x[0]; f.pkg = getPackageName(); f.main = "id.tinydroid.home." + x[1]; f.label = x[2]; f.version = "";
            apps.add(f);
        }
        apps.sort((x, y) -> x.label.compareToIgnoreCase(y.label));
        final List<String> w = Apps.fresh();
        waiting = w.size();
        filter();
        fillDock();
        if (w.isEmpty()) { names(); return; }
        new Thread(() -> { Apps.App a = Apps.add(w.get(0)); h.post(a == null && new java.io.File(w.get(0)).exists() ? () -> { Toast.makeText(this, tr("This APK can't be read"), 1).show(); waiting = 0; filter(); } : this::reload); }, "installer").start();
    }
    private static String asked;
    /** What apps are called in the language that the device speaks now: they are asked once more, one after the other, and keep their old names until then. */
    void names() {
        final List<String> l = new ArrayList<>();
        for (Apps.App a : apps) if (!own(a) && !a.named) l.add(a.file);
        if (l.isEmpty() || Apps.tongues().equals(asked)) return;
        asked = Apps.tongues();
        new Thread(() -> { for (String f : l) Apps.add(f); h.post(this::reload); }, "names").start();
    }
    void open(Apps.App a) { Recents.record(a.pkg, a.label, a.file, a.main); startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(a.pkg, a.main)); }
    /** What the grid shows for the search as it stands; no search, everything. */
    void filter() {
        shown.clear();
        String q = query.toLowerCase(Locale.ROOT);
        for (Apps.App a : apps) if (q.isEmpty() || a.label.toLowerCase(Locale.ROOT).contains(q)) shown.add(a);
        if (grid != null) grid.fill();
    }
    /** Files, Settings and Open APK stand in the dock always; the app opened last joins them. */
    void fillDock() {
        if (dock == null) return;
        dock.removeAllViews();
        for (Apps.App a : apps) if (a.file.equals("/files")) dock.addView(dockItem(a.label, dockIcon(0), () -> open(a), null), new LinearLayout.LayoutParams(0, -2, 1));
        for (Apps.App a : apps) if (a.file.equals("/settings")) dock.addView(dockItem(a.label, dockIcon(1), () -> open(a), null), new LinearLayout.LayoutParams(0, -2, 1));
        dock.addView(dockItem(tr("Open APK"), dockIcon(2), () -> Sys.host("pick"), null), new LinearLayout.LayoutParams(0, -2, 1));
        for (Recents.Entry e : Recents.list()) {
            if (e.pkg.equals(getPackageName())) continue;
            Apps.App found = null;
            for (Apps.App a : apps) if (a.pkg.equals(e.pkg) && !own(a)) found = a;
            if (found == null) continue;
            Apps.App a = found;
            Bitmap b = icons.get(a.pkg);
            if (b == null) { b = a.icon(); if (b != null) icons.put(a.pkg, b); }
            dock.addView(dockItem(a.label, b == null ? dockIcon(3) : b, () -> open(a), () -> menu(a)), new LinearLayout.LayoutParams(0, -2, 1));
            break;
        }
    }
    View dockItem(String label, Bitmap icon, Runnable tap, Runnable hold) {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView iv = new ImageView(this);
        iv.setImageBitmap(icon);
        v.addView(iv, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView t = text(11, Color.WHITE, "sans-serif");
        t.setText(label);
        t.setSingleLine();
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, -2); tp.topMargin = dp(3);
        v.addView(t, tp);
        v.setOnClickListener(x -> tap.run());
        if (hold != null) v.setOnLongClickListener(x -> { hold.run(); return true; });
        return v;
    }
    /** The dock's own pictures, in the colours of the grid: 0 folder, 1 sliders, 2 plus, 3 plain. */
    Bitmap dockIcon(int kind) {
        int z = dp(56);
        Bitmap b = Bitmap.createBitmap(z, z, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(1);
        RectF dst = new RectF(0, 0, z, z);
        if (kind == 2) {
            p.setColor(0xffe4edfc); c.drawRoundRect(dst, dp(16), dp(16), p);
            p.setColor(0xff1f57c3);
            float q = dp(2.2f) / 2f, k = dp(11), cx = z / 2f, cy = z / 2f;
            c.drawRoundRect(cx - k, cy - q, cx + k, cy + q, q, q, p);
            c.drawRoundRect(cx - q, cy - k, cx + q, cy + k, q, q, p);
            return b;
        }
        p.setColor(kind == 3 ? 0xffd5e3fb : 0xff0b2a6f);
        c.drawRoundRect(dst, dp(15), dp(15), p);
        if (kind == 0) {
            p.setColor(0xff5a91e4); c.drawRoundRect(z * .22f, z * .27f, z * .52f, z * .5f, z * .05f, z * .05f, p);
            p.setColor(0xffe9f2ff); c.drawRoundRect(z * .22f, z * .35f, z * .78f, z * .72f, z * .06f, z * .06f, p);
        } else if (kind == 1) {
            float hh = z * .035f;
            float[] at = { .62f, .38f, .55f };
            for (int i = 0; i < 3; i++) {
                float v = z * (.3f + .2f * i), k = z * at[i];
                p.setColor(0xff5a91e4); c.drawRoundRect(z * .22f, v - hh, z * .78f, v + hh, hh, hh, p);
                p.setColor(0xffe9f2ff); c.drawCircle(k, v, z * .075f, p);
            }
        }
        return b;
    }
    static boolean own(Apps.App a) { return a.file.equals("/files") || a.file.equals("/settings"); }
    void menu(Apps.App a) {
        if (own(a)) { open(a); return; }
        final List<String> l = new ArrayList<>();
        l.add(tr("Open"));
        l.add(tr("Clear data"));
        if (!a.system) l.add(tr("Uninstall"));
        l.add(tr("Desktop shortcut"));
        l.add(tr("Profile"));
        l.add(tr("Snapshots"));
        new AlertDialog.Builder(this).setTitle(a.label + " " + a.version).setItems(l.toArray(new String[0]), (d, i) -> {
            String what = l.get(i);
            if (what.equals(tr("Open"))) open(a);
            else if (what.equals(tr("Clear data"))) { Apps.clear(a); Toast.makeText(this, tr("Cleared the data of {0}", a.label), 0).show(); }
            else if (what.equals(tr("Uninstall"))) { Apps.remove(a); reload(); }
            else if (what.equals(tr("Desktop shortcut"))) Sys.host("shortcut " + a.pkg + "\t" + a.label.replace('\t', ' ') + "\t" + a.file);
            else if (what.equals(tr("Snapshots"))) Snap.show(this, a);
            else profile(a);
        }).show();
    }

    // ---- what one app gets that the others do not (host/src/profile.rs) ----
    static final java.io.File PROFILES = new java.io.File("/data/system/profiles");
    static Map<String, String> profileOf(String pkg) {
        Map<String, String> m = new LinkedHashMap<>();
        try {
            for (String line : new String(java.nio.file.Files.readAllBytes(PROFILES.toPath()), "UTF-8").split("\n")) {
                String[] w = line.trim().split("\\s+");
                if (w.length > 0 && w[0].equals(pkg)) for (int i = 1; i < w.length; i++) { int e = w[i].indexOf('='); if (e > 0) m.put(w[i].substring(0, e), w[i].substring(e + 1)); }
            }
        } catch (Exception e) { }
        return m;
    }
    static void profileSave(String pkg, Map<String, String> m) {
        try {
            List<String> lines = new ArrayList<>();
            if (PROFILES.exists()) for (String line : new String(java.nio.file.Files.readAllBytes(PROFILES.toPath()), "UTF-8").split("\n")) if (!line.trim().isEmpty() && !line.trim().split("\\s+")[0].equals(pkg)) lines.add(line.trim());
            if (!m.isEmpty()) {
                StringBuilder b = new StringBuilder(pkg);
                for (Map.Entry<String, String> e : m.entrySet()) b.append(' ').append(e.getKey()).append('=').append(e.getValue());
                lines.add(b.toString());
            }
            PROFILES.getParentFile().mkdirs();
            java.nio.file.Files.write(PROFILES.toPath(), (String.join("\n", lines) + "\n").getBytes("UTF-8"));
        } catch (Exception e) { }
    }
    /** Plain list, tap to change: the value is what the next start of the app gets. */
    void profile(Apps.App a) {
        final Map<String, String> m = profileOf(a.pkg);
        final String[][] rows = {
            { "budget", tr("Memory budget"), "50", "100", "200", "400" },
            { "dpi", tr("Density (dpi)"), null, "240", "320", "400" },
            { "landscape", tr("Landscape"), null, "1", "0" },
            { "net", tr("Network"), null, "1", "0" },
            { "fps", tr("Frames per second"), null, "30", "60" },
            { "keys", tr("Key mapping (WASD and mouse)"), null, "1", "0" },
            { "joy", tr("Joystick side"), null, "left", "right" },
            { "look", tr("Mouse look speed"), null, "0.5", "1", "2" },
        };
        List<String> l = new ArrayList<>();
        for (String[] r : rows) {
            String v = m.get(r[0]);
            String shown = v == null ? tr("default") : r[0].equals("landscape") || r[0].equals("net") || r[0].equals("keys") ? (v.equals("1") ? tr("on") : tr("off")) : r[0].equals("joy") ? (v.equals("right") ? tr("right") : tr("left")) : r[0].equals("budget") ? v + " MB" : v;
            l.add(r[1] + ": " + shown);
        }
        new AlertDialog.Builder(this).setTitle(a.label + " — " + tr("Profile")).setItems(l.toArray(new String[0]), (d, i) -> {
            String[] r = rows[i];
            String cur = m.get(r[0]);
            int at = -1;
            for (int k = 2; k < r.length; k++) if (r[k] == null ? cur == null : r[k].equals(cur)) at = k;
            String next = at < 2 ? r[2] : r[2 + (at - 1) % (r.length - 2)];
            if (next == null) m.remove(r[0]); else m.put(r[0], next);
            profileSave(a.pkg, m);
            profile(a);
        }).setNegativeButton(tr("Done"), (d, i) -> Toast.makeText(this, tr("Profile saved. It applies the next time {0} opens.", a.label), Toast.LENGTH_LONG).show()).show();
    }

    /** Four columns of apps, drawn by one view. */
    class Grid extends ScrollView {
        final Cells c;
        Grid(Context x) { super(x); setVerticalScrollBarEnabled(false); c = new Cells(x); addView(c, new FrameLayout.LayoutParams(-1, -2)); }
        void fill() { c.requestLayout(); c.invalidate(); }
    }
    class Cells extends View {
        final Paint p = new Paint(3), t = new Paint(1), s = new Paint(1);
        final Rect src = new Rect(); final RectF dst = new RectF();
        final int H = dp(100); int down = -1;
        final Runnable hold = new Runnable() { public void run() { if (down >= 0 && down < shown.size()) { int k = down; down = -1; invalidate(); menu(shown.get(k)); } } };
        Cells(Context x) { super(x); t.setTextSize(dp(12.5f)); t.setColor(0xff17233d); t.setTextAlign(Paint.Align.CENTER); s.setTextSize(dp(11)); s.setColor(0xff5b6b8a); s.setTextAlign(Paint.Align.CENTER); setContentDescription(tr("Apps")); }
        /** The first one is on the right where one reads from there. */
        private boolean back() { return getLayoutDirection() == LAYOUT_DIRECTION_RTL; }
        int count() { return shown.size() + (query.isEmpty() ? waiting + 1 : 0); }
        @Override protected void onMeasure(int w, int hh) { setMeasuredDimension(MeasureSpec.getSize(w), (count() + 3) / 4 * H + dp(8)); }
        @Override protected void onDraw(Canvas c) {
            int w = getWidth() / 4, i56 = dp(56);
            for (int i = 0; i < count(); i++) {
                int x = (back() ? 3 - i % 4 : i % 4) * w, y = i / 4 * H, cx = x + w / 2, top = y + dp(8);
                dst.set(cx - i56 / 2f, top, cx + i56 / 2f, top + i56);
                if (i == down) { p.setColor(0x14000000); c.drawRoundRect(x + dp(2), y + dp(2), x + w - dp(2), y + H - dp(4), dp(14), dp(14), p); }
                String n, m = "";
                if (i < shown.size()) {
                    Apps.App a = shown.get(i);
                    n = a.label;
                    int r = a.ram();
                    if (r > 0) m = Math.round(r / 1024f) + " MB";
                    if (own(a)) { if (a.file.equals("/files")) files(c); else knobs(c); c.drawText(n, cx, top + i56 + dp(17), t); continue; }
                    Bitmap b = icons.get(a.pkg);
                    if (b == null) { b = a.icon(); if (b != null) icons.put(a.pkg, b); }
                    p.setColor(0xff000000);
                    if (b != null) c.drawBitmap(b, null, dst, p); else { p.setColor(0xffd5e3fb); c.drawRoundRect(dst, dp(14), dp(14), p); }
                } else {
                    boolean add = i == count() - 1;
                    n = add ? tr("Open APK") : tr("Installing");
                    p.setColor(add ? 0xffe4edfc : 0xffd5e3fb);
                    c.drawRoundRect(dst, dp(16), dp(16), p);
                    p.setColor(0xff1f57c3);
                    float q = dp(2.2f) / 2f, k = dp(11), cy = top + i56 / 2f;
                    if (add) { c.drawRoundRect(cx - k, cy - q, cx + k, cy + q, q, q, p); c.drawRoundRect(cx - q, cy - k, cx + q, cy + k, q, q, p); }
                    else for (int j = -1; j <= 1; j++) c.drawCircle(cx + j * dp(10), cy, dp(3), p);
                }
                c.drawText(fit(n, w - dp(6)), cx, top + i56 + dp(17), t);
                if (!m.isEmpty()) c.drawText(m, cx, top + i56 + dp(31), s);
            }
        }
        /** A folder in the colours of the clouds */
        void files(Canvas c) {
            float x = dst.left, y = dst.top, z = dst.width();
            p.setColor(0xff0b2a6f); c.drawRoundRect(dst, dp(15), dp(15), p);
            p.setColor(0xff5a91e4); c.drawRoundRect(x + z * .22f, y + z * .27f, x + z * .52f, y + z * .5f, z * .05f, z * .05f, p);
            p.setColor(0xffe9f2ff); c.drawRoundRect(x + z * .22f, y + z * .35f, x + z * .78f, y + z * .72f, z * .06f, z * .06f, p);
        }
        /** Three sliders */
        void knobs(Canvas c) {
            float x = dst.left, y = dst.top, z = dst.width(), h = z * .035f;
            p.setColor(0xff0b2a6f); c.drawRoundRect(dst, dp(15), dp(15), p);
            float[] at = { .62f, .38f, .55f };
            for (int i = 0; i < 3; i++) {
                float v = y + z * (.3f + .2f * i), k = x + z * at[i];
                p.setColor(0xff5a91e4); c.drawRoundRect(x + z * .22f, v - h, x + z * .78f, v + h, h, h, p);
                p.setColor(0xffe9f2ff); c.drawCircle(k, v, z * .075f, p);
            }
        }
        String fit(String n, float w) { if (t.measureText(n) <= w) return n; int k = t.breakText(n, true, w - t.measureText("…"), null); return n.substring(0, k).trim() + "…"; }
        @Override public boolean onTouchEvent(MotionEvent e) {
            int i = (int) (e.getY() / H) * 4 + Math.min(3, (int) ((back() ? getWidth() - 1 - e.getX() : e.getX()) * 4 / getWidth()));
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN: down = i < count() ? i : -1; h.postDelayed(hold, ViewConfiguration.getLongPressTimeout()); invalidate(); return true;
                case MotionEvent.ACTION_UP: h.removeCallbacks(hold); if (down == i && i >= 0) { if (i < shown.size()) open(shown.get(i)); else if (query.isEmpty() && i == count() - 1) Sys.host("pick"); } down = -1; invalidate(); return true;
                case MotionEvent.ACTION_CANCEL: h.removeCallbacks(hold); down = -1; invalidate(); return true;
            }
            return true;
        }
    }
    static class Gauge extends View {
        final Paint p = new Paint(1); float v;
        Gauge(Context c) { super(c); }
        void set(float x) { v = Math.min(1, x); invalidate(); }
        @Override protected void onDraw(Canvas c) { float w = getWidth(), h = getHeight(), r = h / 2; if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) c.scale(-1, 1, w / 2, 0); p.setColor(0xffdce7fa); c.drawRoundRect(0, 0, w, h, r, r, p); p.setColor(0xff1f57c3); c.drawRoundRect(0, 0, Math.max(h, w * v), h, r, r, p); }
    }
    /** Mega mendung, the layered clouds of Cirebon batik: a few circles, no bitmap. */
    static class Clouds extends Drawable {
        static final int[] C = { 0xff113585, 0xff1a49a8, 0xff2c66cb, 0xff5a91e4, 0xff9dc2f5, 0xffe9f2ff };
        // cloud: centre x, y and size, then puffs: dx, dy, r
        static final float[][] K = { { 306, 66, 0.95f, 0, 0, 16, 20, -7, 20, 44, 2, 15, -22, 5, 11, 64, 8, 8 }, { 372, 158, 0.8f, 0, 0, 20, -26, 8, 14, -46, 12, 9, 20, -12, 22 }, { 14, 232, 1f, 0, 0, 24, 30, -10, 18, 54, 2, 14, 74, 9, 8 }, { 222, 214, 0.75f, 0, 0, 18, 26, 6, 13, -26, 6, 13, 44, 12, 7, -46, 11, 8 } };
        final Paint p = new Paint(1); final float d;
        Clouds(float d) { this.d = d; }
        @Override public void draw(Canvas c) {
            c.drawColor(0xff0b2a6f);
            c.save();
            c.clipRect(0, 0, getBounds().width(), 270 * d);
            // the clock stands on the other side then
            if (getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) c.scale(-1, 1, getBounds().width() / 2f, 0);
            for (float[] k : K) for (int l = 0; l < C.length; l++) {
                p.setColor(C[l]);
                float out = (C.length - 1 - l) * 5.5f;
                for (int i = 3; i < k.length; i += 3) c.drawCircle((k[0] + k[i] * k[2]) * d, (k[1] + k[i + 1] * k[2]) * d, (k[i + 2] * k[2] + out) * d, p);
            }
            c.restore();
        }
        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(ColorFilter f) { }
        @Override public int getOpacity() { return PixelFormat.OPAQUE; }
    }
}
