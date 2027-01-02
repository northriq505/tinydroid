package tinydroid;

import android.app.*;
import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;

import static tinydroid.Sys.tr;

/**
 * Tahap 5: the apps that were opened last, newest first, in /data/system/recents.tsv
 * (time, package, file, main activity, label; tabs between them). Written when the
 * home screen opens an app and when an app is left (Atm.gone, which also keeps a
 * small picture of its last screen beside the list). One app runs at a time, so a
 * card only opens that app again through the usual process switch; nothing of it
 * stayed alive meanwhile.
 */
public final class Recents {
    static final File FILE = new File("/data/system/recents.tsv");
    static final File THUMBS = new File("/data/system/recents");
    static final int MOST = 12;

    public static final class Entry {
        public long time;
        public String pkg, file, main, label;
    }

    private static String clean(String s) { return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').trim(); }

    public static synchronized List<Entry> list() {
        List<Entry> l = new ArrayList<>();
        try {
            for (String line : Apps.read(FILE).split("\n")) {
                String[] w = line.split("\t", -1);
                if (w.length < 5) continue;
                Entry e = new Entry();
                try { e.time = Long.parseLong(w[0]); } catch (NumberFormatException x) { continue; }
                e.pkg = w[1]; e.file = w[2]; e.main = w[3]; e.label = w[4];
                if (!e.pkg.isEmpty() && !e.main.isEmpty()) l.add(e);
            }
        } catch (IOException e) { }
        return l;
    }
    private static synchronized void save(List<Entry> l) {
        StringBuilder b = new StringBuilder();
        for (Entry e : l) b.append(e.time).append('\t').append(e.pkg).append('\t').append(e.file).append('\t').append(e.main).append('\t').append(e.label).append('\n');
        Apps.write(FILE, b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    /** An app was opened (or left): it stands first now, and only once. */
    public static void record(String pkg, String label, String file, String main) {
        if (pkg == null || pkg.isEmpty() || main == null || main.isEmpty()) return;
        List<Entry> l = list();
        l.removeIf(e -> e.pkg.equals(pkg));
        Entry e = new Entry();
        e.time = System.currentTimeMillis(); e.pkg = clean(pkg); e.file = clean(file); e.main = clean(main); e.label = clean(label).isEmpty() ? e.pkg : clean(label);
        l.add(0, e);
        while (l.size() > MOST) { Entry gone = l.remove(l.size() - 1); thumb(gone.pkg).delete(); }
        save(l);
    }
    public static void remove(String pkg) {
        List<Entry> l = list();
        l.removeIf(e -> e.pkg.equals(pkg));
        save(l);
        thumb(pkg).delete();
    }
    public static void clear() {
        save(new ArrayList<>());
        File[] f = THUMBS.listFiles();
        if (f != null) for (File x : f) x.delete();
    }
    static File thumb(String pkg) { return new File(THUMBS, pkg.replaceAll("[^A-Za-z0-9._-]", "_") + ".jpg"); }

    /** A small picture of what is on the screen now, for the card of the app that is being left. Nothing if no picture is ready. */
    static void capture(String pkg) {
        try {
            int[] d = Sys.display(), px = Sys.screen();
            if (px == null || d[0] <= 0 || d[1] <= 0 || px.length < d[0] * d[1]) return;
            Bitmap full = Bitmap.createBitmap(px, d[0], d[1], Bitmap.Config.ARGB_8888);
            int w = 288, h = Math.max(1, d[1] * w / d[0]);
            Bitmap small = Bitmap.createScaledBitmap(full, w, h, true);
            full.recycle();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            small.compress(Bitmap.CompressFormat.JPEG, 70, o);
            small.recycle();
            Apps.write(thumb(pkg), o.toByteArray());
        } catch (RuntimeException e) { android.util.Log.w("tinydroid", "recents picture", e); }
    }

    /** Open an entry the way the home screen opens an app: the other process takes over, or the activity begins here. */
    public static void open(Context c, Entry e) {
        record(e.pkg, e.label, e.file, e.main);
        c.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(e.pkg, e.main).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    // ---- the cards, over whatever is there, as Shade does it ----
    private static Recents now;
    private final Context c = new ContextThemeWrapper(Boot.thread.getApplication(), android.R.style.Theme_DeviceDefault_Light);
    private final WindowManager w = c.getSystemService(WindowManager.class);
    private final LinearLayout l = new LinearLayout(c);
    private final FrameLayout all = new FrameLayout(c) {
        @Override public boolean dispatchKeyEvent(KeyEvent e) { if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) { if (e.getAction() == KeyEvent.ACTION_UP) shut(); return true; } return super.dispatchKeyEvent(e); }
    };
    private int dp(float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    public static void show() { if (now != null) { shut(); return; } now = new Recents(); }
    static void shut() { Recents r = now; now = null; if (r != null) r.w.removeView(r.all); }

    private Recents() {
        all.setBackgroundColor(0xcc10141c);
        all.setOnClickListener(v -> shut());
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(36), dp(16), dp(16));
        ScrollView s = new ScrollView(c);
        s.addView(l);
        all.addView(s, new FrameLayout.LayoutParams(-1, -1));
        fill();
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        p.setTitle("Recents");
        w.addView(all, p);
    }
    private TextView text(String s, float sp, int color, String font) {
        TextView t = new TextView(c);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color); t.setTypeface(Typeface.create(font, 0)); t.setIncludeFontPadding(false);
        return t;
    }
    private String when(long time) {
        long ago = Math.max(0, System.currentTimeMillis() - time);
        if (ago < 60_000) return tr("just now");
        if (ago < 3_600_000) return tr("{0} min ago", ago / 60_000);
        if (ago < 86_400_000) return tr("{0} h ago", ago / 3_600_000);
        return new java.text.SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(new Date(time));
    }
    private void fill() {
        l.removeAllViews();
        List<Entry> entries = list();
        LinearLayout head = new LinearLayout(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text(tr("Recents"), 20, Color.WHITE, "sans-serif-medium"), new LinearLayout.LayoutParams(0, -2, 1));
        if (!entries.isEmpty()) {
            TextView clear = text(tr("Clear all"), 14, 0xffbcd2f5, "sans-serif-medium");
            clear.setPadding(dp(12), dp(8), dp(4), dp(8));
            clear.setOnClickListener(v -> { clear(); fill(); });
            head.addView(clear);
        }
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(-1, -2); hp.bottomMargin = dp(12);
        l.addView(head, hp);
        if (entries.isEmpty()) {
            l.addView(text(tr("No recent apps yet. Apps you open will stand here."), 14, 0xffb8c2d4, "sans-serif"));
            return;
        }
        for (Entry e : entries) {
            LinearLayout card = new LinearLayout(c);
            card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable g = new GradientDrawable(); g.setColor(Color.WHITE); g.setCornerRadius(dp(16));
            card.setBackground(g); card.setClipToOutline(true);
            card.setForeground(new RippleDrawable(ColorStateList.valueOf(0x22000000), null, new ColorDrawable(-1)));
            // the last picture of the app, or its icon on a plain ground
            FrameLayout shot = new FrameLayout(c);
            shot.setBackgroundColor(0xffe4edfc);
            Bitmap b = BitmapFactory.decodeFile(thumb(e.pkg).getPath());
            boolean picture = b != null;
            if (!picture) {
                Apps.App a = Apps.find(e.pkg);
                b = a == null ? null : a.icon();
            }
            if (b != null) {
                ImageView iv = new ImageView(c);
                iv.setImageBitmap(b);
                iv.setScaleType(picture ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.CENTER_INSIDE);
                if (picture) shot.addView(iv, new FrameLayout.LayoutParams(-1, -1));
                else {
                    FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER);
                    shot.addView(iv, ip);
                }
            }
            card.addView(shot, new LinearLayout.LayoutParams(-1, dp(180)));
            LinearLayout row = new LinearLayout(c);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(10), dp(6), dp(10));
            LinearLayout words = new LinearLayout(c);
            words.setOrientation(LinearLayout.VERTICAL);
            words.addView(text(e.label, 15, 0xff17233d, "sans-serif-medium"));
            words.addView(text(when(e.time), 12, 0xff5b6b8a, "sans-serif"));
            row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
            TextView x = text("✕", 16, 0xff5b6b8a, "sans-serif");
            x.setPadding(dp(12), dp(8), dp(12), dp(8));
            x.setContentDescription(tr("Remove from recents"));
            x.setOnClickListener(v -> { remove(e.pkg); fill(); });
            row.addView(x);
            card.addView(row);
            card.setOnClickListener(v -> { shut(); open(c, e); });
            card.setOnLongClickListener(v -> { remove(e.pkg); fill(); return true; });
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2); cp.bottomMargin = dp(12);
            l.addView(card, cp);
        }
    }
}
