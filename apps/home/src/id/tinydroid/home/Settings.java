package id.tinydroid.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.view.animation.PathInterpolator;
import android.widget.*;
import java.io.File;
import java.util.*;
import tinydroid.Apps;
import tinydroid.Prefs;
import tinydroid.Stats;

import static tinydroid.Sys.tr;

/**
 * Settings. Tahap 6: the pages a phone has — About phone, Storage, Apps
 * (with clear cache/data, a snapshot first) and Permissions per app —
 * above what Tinydroid itself can choose. The homepage icons are AOSP
 * Settings' own (res/drawable/ic_homepage_*.xml, Apache-2.0).
 *
 * Tahap 6 fix2: the look and movement follow AOSP Settings on Android 11
 * (the guest framework's version): white app bar, primary text #de000000,
 * secondary #8a000000, accent #1a73e8, 16dp row padding, 16sp titles with
 * 14sp summaries, and page changes slide and fade over 300 ms with
 * SystemUI's FAST_OUT_SLOW_IN curve (PathInterpolator 0.4, 0, 0.2, 1),
 * forward from the right, back from the left. This is Tinydroid code
 * with AOSP values, not the Settings APK: that APK is platform-signed
 * with sharedUserId android.uid.system and needs system_server services
 * Tinydroid does not have (docs/architecture.md). See NOTICE.
 */
public class Settings extends Activity {
    private final List<Runnable> marks = new ArrayList<>();
    private String page = "main", prevPage;
    // AOSP text colours and accent (Android 11 Settings / Material)
    private static final int PRIMARY = 0xde000000, SECONDARY = 0x8a000000, ACCENT = 0xff1a73e8;
    private static final PathInterpolator FAST_OUT_SLOW_IN = new PathInterpolator(0.4f, 0f, 0.2f, 1f);
    private Apps.App current;
    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    private TextView text(String s, float sp, int color, String font) { TextView t = new TextView(this); t.setText(s); t.setTextSize(sp); t.setTextColor(color); t.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START); t.setTypeface(Typeface.create(font, 0)); return t; }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        showMain();
    }
    @Override public void onBackPressed() {
        if (page.equals("app") || page.equals("perms")) { if (current != null && page.equals("perms")) showApp(current); else showApps(false); }
        else if (!page.equals("main")) showMain();
        else super.onBackPressed();
    }
    /** The title bar and the scrolling list under it; a page that is not the first gets a back arrow. */
    private LinearLayout shell(String name) {
        int dir = page.equals(prevPage) ? 0 : page.equals("main") ? -1 : 1;
        prevPage = page;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.WHITE);
        bar.setPadding(dp(4), dp(24), dp(16), 0);
        if (!page.equals("main")) {
            TextView back = text("\u2190", 22, PRIMARY, "sans-serif");
            back.setPadding(dp(12), dp(8), dp(12), dp(8));
            back.setBackground(new RippleDrawable(ColorStateList.valueOf(0x1f000000), null, new ColorDrawable(-1)));
            back.setContentDescription(tr("Back"));
            back.setOnClickListener(v -> onBackPressed());
            bar.addView(back);
        } else {
            View pad = new View(this);
            bar.addView(pad, new LinearLayout.LayoutParams(dp(12), 1));
        }
        TextView title = text(name, 20, PRIMARY, "sans-serif-medium");
        title.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(title, new LinearLayout.LayoutParams(0, -1, 1));
        root.addView(bar, new LinearLayout.LayoutParams(-1, dp(80)));
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(0, dp(8), 0, dp(24));
        ScrollView s = new ScrollView(this);
        s.addView(l);
        root.addView(s, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        if (dir != 0) {
            // the page arrives as AOSP Settings' fragments do: in from the side, fading, 300 ms
            root.setTranslationX(dir * dp(56));
            root.setAlpha(0f);
            root.animate().translationX(0f).alpha(1f).setDuration(300).setInterpolator(FAST_OUT_SLOW_IN).start();
        }
        return l;
    }
    /** A homepage row: the AOSP icon, the name, one line under it. */
    private void homeRow(LinearLayout l, int icon, String name, String about, Runnable tap) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(12), dp(16), dp(12));
        r.setBackground(new RippleDrawable(ColorStateList.valueOf(0x1f1a73e8), null, new ColorDrawable(-1)));
        ImageView iv = new ImageView(this);
        iv.setImageResource(icon);
        r.addView(iv, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -2, 1);
        cp.setMarginStart(dp(16));
        c.addView(text(name, 16, PRIMARY, "sans-serif"));
        c.addView(text(about, 14, SECONDARY, "sans-serif"));
        r.addView(c, cp);
        r.setContentDescription(name);
        r.setOnClickListener(v -> tap.run());
        l.addView(r);
    }
    /** A name and its value, as About phone lists them. */
    private void infoRow(LinearLayout l, String name, String value) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding(dp(16), dp(10), dp(16), dp(10));
        r.addView(text(name, 16, PRIMARY, "sans-serif"));
        r.addView(text(value, 14, SECONDARY, "sans-serif"));
        l.addView(r);
    }
    private void showMain() {
        page = "main";
        current = null;
        marks.clear();
        LinearLayout l = shell(tr("Settings"));
        homeRow(l, R.drawable.ic_homepage_about, tr("About phone"), tr("Tinydroid, Android {0}", Build.VERSION.RELEASE), this::showAbout);
        homeRow(l, R.drawable.ic_homepage_storage, tr("Storage"), tr("What the guest storage holds"), this::showStorage);
        homeRow(l, R.drawable.ic_homepage_apps, tr("Apps"), tr("Installed apps, cache and data"), () -> showApps(false));
        homeRow(l, R.drawable.ic_homepage_security, tr("Permissions"), tr("What each app may do"), () -> showApps(true));
        section(l, tr("Tinydroid"));
        section(l, tr("Frames per second (FPS)"));
        String[] what = { tr("Only draws when something has changed, in step with the monitor (about 60). Uses the least power."), tr("Less smooth, easiest on the CPU."), tr("Right for most monitors."), tr("For monitors with 90 Hz or more."), tr("For monitors with 120 Hz or more. Uses the most power.") };
        for (int i = 0; i < Prefs.FPS.length; i++) {
            int n = Prefs.FPS[i];
            row(l, n == 0 ? tr("Dynamic") : n + " FPS", what[i], true, () -> Prefs.fps() == n, () -> Prefs.fps(n));
        }
        l.addView(new Track(), new LinearLayout.LayoutParams(-1, dp(64)));
        TextView t = text(tr("This is how movement looks with the choice above. If an app can't keep up with it, the number is divided evenly, such as 120 to 60, so that nothing stutters. Games are not divided: every frame is shown as soon as it is ready, and Unity games that usually stop at 60 go up to 90 or 120, too. If a game runs too fast, choose 60."), 13, SECONDARY, "sans-serif");
        t.setPadding(dp(16), 0, dp(20), dp(8));
        l.addView(t);
        section(l, tr("Game mode"));
        String[] game = { tr("Automatic"), tr("On"), tr("Off") }, why = { tr("Turns on by itself when a game is opened."), tr("For all apps, not only games."), tr("Games use as little RAM as other apps.") };
        for (int i = 0; i < Prefs.GAME.length; i++) { String n = Prefs.GAME[i]; row(l, game[i], why[i], true, () -> Prefs.game().equals(n), () -> Prefs.game(n)); }
        t = text(tr("In game mode RAM has no limit, and there are 60 frames per second unless something else is chosen above. All of this ends when the game is closed."), 13, SECONDARY, "sans-serif");
        t.setPadding(dp(16), 0, dp(20), dp(8));
        l.addView(t);
        section(l, tr("Processor"));
        row(l, tr("Several cores at once"), tr("Apps that have a lot to compute use up to four cores and are done sooner. Turn this off if an app has problems with it. Applies from the next app you open."), false, Prefs::many, () -> Prefs.many(!Prefs.many()));
        section(l, tr("Game graphics (OpenGL)"));
        String[] gl = { tr("Automatic"), tr("Graphics card"), tr("Processor") }, for_ = { tr("The graphics card for games, the processor for other apps."), tr("For all apps. The driver alone can use hundreds of MB of RAM."), tr("Uses the least RAM. Choose this if a game looks wrong.") };
        for (int i = 0; i < Prefs.GL.length; i++) { String n = Prefs.GL[i]; row(l, gl[i], for_[i], true, () -> Prefs.gl().equals(n), () -> Prefs.gl(n)); }
        row(l, tr("Straight to the window"), tr("What the graphics card draws is shown without being copied first, which is faster. Turn this off if a game stays blank or flickers."), false, Prefs::straight, () -> Prefs.straight(!Prefs.straight()));
        t = text(tr("Applies from the next app you open."), 13, SECONDARY, "sans-serif");
        t.setPadding(dp(16), 0, dp(20), dp(8));
        l.addView(t);
        section(l, tr("Web pages"));
        String[] web = { tr("Automatic"), tr("Hidden ones, too"), tr("Off") }, when = { tr("Chrome or Chromium of this computer runs without a window, and only while a web page can be seen in an app."), tr("Also for apps that load pages in the background. Uses more RAM."), tr("Apps only get a button that opens the page in the computer's browser.") };
        for (int i = 0; i < Prefs.WEB.length; i++) { String n = Prefs.WEB[i]; row(l, web[i], when[i], true, () -> Prefs.web().equals(n), () -> Prefs.web(n)); }
        t = text(tr("The number in the status bar does not include the RAM of this browser. It is shown separately, such as 38 MB + web 140 MB."), 13, SECONDARY, "sans-serif");
        t.setPadding(dp(16), 0, dp(20), dp(8));
        l.addView(t);
        section(l, tr("Device"));
        row(l, tr("Language and time"), tr("Language, region, time zone and clock. Until you choose something, they are the same as on this computer."), false, null, () -> startActivity(new android.content.Intent().setClassName("android", "tinydroid.Place")));
        section(l, tr("Status bar"));
        row(l, tr("Show FPS"), tr("How many frames were really shown in the last second."), false, Prefs::meter, () -> Prefs.meter(!Prefs.meter()));
        section(l, tr("Navigation bar"));
        row(l, tr("Show in apps"), tr("Back, Home and Recents buttons at the bottom of apps, as on a phone. The app ends above them. They stay away in landscape, in games, in full screen and while you type. The home screen has them either way."), false, Prefs::nav, () -> Prefs.nav(!Prefs.nav()));
        // how tall the bar is: the app ends above exactly this much, so a smaller bar leaves the app more room and covers none of it
        LinearLayout size = new LinearLayout(this);
        size.setOrientation(LinearLayout.VERTICAL);
        size.setPadding(dp(16), dp(10), dp(16), dp(10));
        TextView sizeName = text(tr("Size"), 16, PRIMARY, "sans-serif");
        TextView sizeValue = text(Prefs.navSize() + " dp", 13, SECONDARY, "sans-serif");
        size.addView(sizeName);
        size.addView(sizeValue);
        SeekBar sizeBar = new SeekBar(this);
        sizeBar.setMin(28);
        sizeBar.setMax(56);
        sizeBar.setProgress(Prefs.navSize());
        sizeBar.setContentDescription(tr("Navigation bar size"));
        sizeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int v, boolean fromUser) { sizeValue.setText(v + " dp"); if (fromUser) Prefs.navSize(v); }
            public void onStartTrackingTouch(SeekBar b) { }
            public void onStopTrackingTouch(SeekBar b) { }
        });
        size.addView(sizeBar, new LinearLayout.LayoutParams(-1, -2));
        l.addView(size);
        if (Stats.can()) {
            section(l, tr("Statistics"));
            row(l, tr("Send statistics"), tr("Once a day: a random ID, the version, Windows or Linux, the most RAM used, frames per second and the number of crashes. No names of apps, accounts or files."), false, Stats::on, () -> Stats.on(!Stats.on()));
        }
        // a device in a browser has no disk
        long[] w = Prefs.written();
        if (w[0] + w[1] > 0) {
            section(l, "SSD");
            row(l, tr("Cache in RAM"), tr("Temporary videos and pictures of apps are not written to the SSD. Applies from the next app you open."), false, () -> !Prefs.safe(), () -> Prefs.safe(!Prefs.safe()));
            TextView n = text(tr("Since Tinydroid was opened: {0} written to the SSD, {1} kept in RAM.", size(w[0]), size(w[1])), 13, SECONDARY, "sans-serif");
            n.setPadding(dp(20), 0, dp(20), dp(8));
            l.addView(n);
        }
    }

    // ---- About phone ----
    private void showAbout() {
        page = "about";
        LinearLayout l = shell(tr("About phone"));
        infoRow(l, tr("Device name"), "Tinydroid");
        infoRow(l, tr("Android version"), Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        infoRow(l, tr("Model"), Build.MODEL);
        infoRow(l, tr("Manufacturer"), Build.MANUFACTURER);
        infoRow(l, tr("Build number"), Build.DISPLAY);
        infoRow(l, tr("Security patch level"), Build.VERSION.SECURITY_PATCH);
        TextView t = text(tr("Tinydroid is an Android compatibility layer on this computer, not a phone. The values above are what apps are told."), 13, SECONDARY, "sans-serif");
        t.setPadding(dp(16), dp(12), dp(20), dp(8));
        l.addView(t);
    }

    // ---- Storage ----
    private static long treeSize(File f) {
        if (f == null || !f.exists()) return 0;
        try { if (android.system.OsConstants.S_ISLNK(android.system.Os.lstat(f.getPath()).st_mode)) return 0; } catch (Exception e) { return 0; }
        if (f.isFile()) return f.length();
        long n = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) n += treeSize(k);
        return n;
    }
    private static String human(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.0f KB", n / 1024f);
        if (n < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", n / 1048576f);
        return String.format(Locale.US, "%.2f GB", n / 1073741824f);
    }
    private void showStorage() {
        page = "storage";
        LinearLayout l = shell(tr("Storage"));
        TextView wait = text(tr("Counting…"), 14, SECONDARY, "sans-serif");
        wait.setPadding(dp(16), dp(16), dp(20), dp(8));
        l.addView(wait);
        new Thread(() -> {
            long apps = 0, data = 0;
            for (Apps.App a : Apps.list()) { apps += a.size; data += treeSize(new File("/data/user/0", a.pkg)) + treeSize(new File("/data/user_de/0", a.pkg)); }
            long shared = treeSize(new File("/storage/emulated/0"));
            long total = 0, free = 0;
            try { StatFs s = new StatFs("/data"); total = s.getTotalBytes(); free = s.getAvailableBytes(); } catch (RuntimeException e) { }
            long[] v = { apps, data, shared, total, free };
            new Handler(Looper.getMainLooper()).post(() -> {
                if (!page.equals("storage")) return;
                l.removeAllViews();
                if (v[3] > 0) infoRow(l, tr("Internal storage"), tr("{0} used of {1}, {2} free", human(v[3] - v[4]), human(v[3]), human(v[4])));
                infoRow(l, tr("Apps"), human(v[0]));
                infoRow(l, tr("App data"), human(v[1]));
                infoRow(l, tr("Shared storage"), human(v[2]));
                TextView t = text(tr("Shared storage is the folder apps see as the phone's storage, including TinydroidSnapshots."), 13, SECONDARY, "sans-serif");
                t.setPadding(dp(16), dp(12), dp(20), dp(8));
                l.addView(t);
            });
        }, "storage").start();
    }

    // ---- Apps and Permissions ----
    private List<Apps.App> sortedApps() {
        List<Apps.App> l = new ArrayList<>();
        for (Apps.App a : Apps.list()) if (!a.home && !a.main.isEmpty()) l.add(a);
        l.sort((x, y) -> x.label.compareToIgnoreCase(y.label));
        return l;
    }
    private void showApps(boolean perms) {
        page = perms ? "perms-list" : "apps";
        current = null;
        LinearLayout l = shell(perms ? tr("Permissions") : tr("Apps"));
        for (Apps.App a : sortedApps()) {
            LinearLayout r = new LinearLayout(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(dp(16), dp(10), dp(16), dp(10));
            r.setBackground(new RippleDrawable(ColorStateList.valueOf(0x1f1a73e8), null, new ColorDrawable(-1)));
            ImageView iv = new ImageView(this);
            Bitmap b = a.icon();
            if (b != null) iv.setImageBitmap(b);
            r.addView(iv, new LinearLayout.LayoutParams(dp(40), dp(40)));
            LinearLayout c = new LinearLayout(this);
            c.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -2, 1);
            cp.setMarginStart(dp(16));
            c.addView(text(a.label, 16, PRIMARY, "sans-serif"));
            c.addView(text(a.pkg + (a.version.isEmpty() ? "" : " · " + a.version), 12, SECONDARY, "sans-serif"));
            r.addView(c, cp);
            r.setContentDescription(a.label);
            r.setOnClickListener(v -> { if (perms) showPermissions(a); else showApp(a); });
            l.addView(r);
        }
    }
    private void showApp(Apps.App a) {
        page = "app";
        current = a;
        LinearLayout l = shell(a.label);
        infoRow(l, tr("Package"), a.pkg);
        if (!a.version.isEmpty()) infoRow(l, tr("Version"), a.version);
        TextView sizes = text(tr("Counting…"), 13, SECONDARY, "sans-serif");
        sizes.setPadding(dp(16), dp(4), dp(20), dp(8));
        l.addView(sizes);
        new Thread(() -> {
            long data = treeSize(new File("/data/user/0", a.pkg)) + treeSize(new File("/data/user_de/0", a.pkg));
            long cache = 0;
            for (String root : new String[] { "/data/user/0/" + a.pkg, "/data/user_de/0/" + a.pkg, "/storage/emulated/0/Android/data/" + a.pkg })
                for (String name : new String[] { "cache", "code_cache" }) cache += treeSize(new File(root, name));
            String s = tr("App size {0} · data {1} · cache {2}", human(a.size), human(data), human(cache));
            new Handler(Looper.getMainLooper()).post(() -> { if (page.equals("app") && current == a) sizes.setText(s); });
        }, "app-size").start();
        homeRow(l, R.drawable.ic_homepage_storage, tr("Clear cache"), tr("Caches grow back; nothing is lost"), () -> {
            new Thread(() -> { Apps.clearCache(a); new Handler(Looper.getMainLooper()).post(() -> { Toast.makeText(this, tr("Cache cleared"), Toast.LENGTH_SHORT).show(); showApp(a); }); }, "clear-cache").start();
        });
        homeRow(l, R.drawable.ic_homepage_apps, tr("Clear data"), tr("A snapshot is saved first, so it can be undone"), () -> askClearData(a));
        homeRow(l, R.drawable.ic_homepage_security, tr("Permissions"), tr("What this app may do"), () -> showPermissions(a));
        homeRow(l, R.drawable.ic_homepage_about, tr("Snapshots"), tr("Saved copies of this app's data"), () -> Snap.show(this, a));
    }
    /** Clear data, snapshot first: the copy is in TinydroidSnapshots and can be restored from Snapshots. */
    private void askClearData(Apps.App a) {
        new AlertDialog.Builder(this).setTitle(tr("Clear data of {0}?", a.label))
            .setMessage(tr("Its data is saved as a snapshot first (TinydroidSnapshots), then cleared. You can restore it from Snapshots."))
            .setPositiveButton(tr("Clear data"), (d, i) -> new Thread(() -> {
                String done;
                try {
                    Snap.write(a, "before-clear");
                    Apps.clear(a);
                    done = tr("Data cleared. The snapshot is in TinydroidSnapshots.");
                } catch (Exception e) {
                    done = tr("Snapshot failed ({0}). Nothing was cleared.", String.valueOf(e.getMessage()));
                }
                String msg = done;
                new Handler(Looper.getMainLooper()).post(() -> { Toast.makeText(this, msg, Toast.LENGTH_LONG).show(); showApp(a); });
            }, "clear-data").start())
            .setNegativeButton(tr("Cancel"), null).show();
    }
    private void showPermissions(Apps.App a) {
        page = "perms";
        current = a;
        LinearLayout l = shell(tr("Permissions"));
        infoRow(l, a.label, a.pkg);
        List<String> perms = Apps.permissions(a);
        if (perms.isEmpty()) {
            TextView t = text(tr("This app asks for no permissions."), 14, SECONDARY, "sans-serif");
            t.setPadding(dp(16), dp(16), dp(20), dp(8));
            l.addView(t);
            return;
        }
        for (String perm : perms) {
            boolean dangerous = Apps.dangerous(perm);
            String shortName = perm.startsWith("android.permission.") ? perm.substring(19) : perm;
            row(l, shortName, dangerous ? tr("Tap to allow or deny") : tr("Allowed at install"), false,
                () -> Apps.granted(a.pkg, perm),
                () -> { if (dangerous) Apps.setGranted(a.pkg, perm, !Apps.granted(a.pkg, perm)); });
        }
        TextView t = text(tr("A change applies the next time the app opens."), 13, SECONDARY, "sans-serif");
        t.setPadding(dp(16), dp(12), dp(20), dp(8));
        l.addView(t);
    }

    private static String size(long n) { return String.format(Locale.getDefault(), n < 10 << 20 ? "%.1f MB" : "%.0f MB", n / 1048576f); }
    private void section(LinearLayout l, String s) { TextView t = text(s, 14, ACCENT, "sans-serif-medium"); t.setPadding(dp(16), dp(16), dp(20), dp(4)); l.addView(t); }
    private interface Is { boolean on(); }
    /** A line to tap: a circle for one of several, a square for on and off. */
    private void row(LinearLayout l, String name, String about, boolean one, Is is, Runnable set) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL); r.setPadding(dp(16), dp(10), dp(16), dp(10));
        r.setBackground(new RippleDrawable(ColorStateList.valueOf(0x1f1a73e8), null, new ColorDrawable(-1)));
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.addView(text(name, 16, PRIMARY, "sans-serif"));
        c.addView(text(about, 14, SECONDARY, "sans-serif"));
        r.addView(c, new LinearLayout.LayoutParams(0, -2, 1));
        View m = new View(this) {
            final Paint p = new Paint(1);
            @Override protected void onDraw(Canvas g) {
                float x = getWidth() / 2f, y = getHeight() / 2f, k = dp(9), w = dp(2);
                boolean on = is.on();
                p.setColor(on ? ACCENT : 0xff8a99b5);
                p.setStyle(on && !one ? Paint.Style.FILL : Paint.Style.STROKE); p.setStrokeWidth(w);
                if (one) g.drawCircle(x, y, k, p); else g.drawRoundRect(x - k, y - k, x + k, y + k, dp(3), dp(3), p);
                p.setStyle(Paint.Style.FILL);
                if (on && one) g.drawCircle(x, y, k * .55f, p);
                if (on && !one) { p.setColor(-1); p.setStyle(Paint.Style.STROKE); g.drawLines(new float[] { x - k * .5f, y, x - k * .1f, y + k * .4f, x - k * .1f, y + k * .4f, x + k * .55f, y - k * .4f }, p); }
            }
        };
        // a line that leads somewhere has nothing to mark
        if (is != null) { marks.add(m::invalidate); r.addView(m, new LinearLayout.LayoutParams(dp(40), dp(40))); }
        r.setContentDescription(name);
        r.setOnClickListener(v -> { set.run(); for (Runnable q : marks) q.run(); });
        l.addView(r);
    }

    /** Something that moves all the time at the same speed: whoever looks at it sees the difference. */
    private class Track extends View implements Choreographer.FrameCallback {
        final Paint p = new Paint(1);
        long at;
        Track() { super(Settings.this); }
        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); Choreographer.getInstance().postFrameCallback(this); }
        @Override protected void onDetachedFromWindow() { super.onDetachedFromWindow(); Choreographer.getInstance().removeFrameCallback(this); }
        @Override protected void onWindowVisibilityChanged(int v) { super.onWindowVisibilityChanged(v); Choreographer.getInstance().removeFrameCallback(this); if (v == VISIBLE) Choreographer.getInstance().postFrameCallback(this); }
        @Override public void doFrame(long t) { at = t; invalidate(); if (getWindowVisibility() == VISIBLE) Choreographer.getInstance().postFrameCallback(this); }
        @Override protected void onDraw(Canvas c) {
            float l = dp(20), w = getWidth() - 2 * l, y = getHeight() / 2f, r = dp(11), way = w - 2 * r;
            p.setColor(0xffe4edfc); c.drawRoundRect(l, y - r, l + w, y + r, r, r, p);
            // there and back in four seconds
            float k = at / 1000000 % 4000 / 2000f, x = l + r + way * (k < 1 ? k : 2 - k);
            p.setColor(ACCENT); c.drawCircle(x, y, r, p);
        }
    }
}
