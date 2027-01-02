// Some texts and icons follow Android (Apache-2.0), see NOTICE
package tinydroid;

import android.app.*;
import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.util.PathParser;
import android.view.*;
import android.widget.*;
import java.util.List;

import static tinydroid.Sys.tr;

/**
 * Quick Settings and the notifications of the app, pulled down from the
 * status bar (core/src/machine.rs). A window and not an activity: what
 * lies below goes on, as on a phone.
 *
 * Tahap 6: the panel above the notifications is Quick Settings as AOSP
 * Android 11 draws it — a dark panel, round tiles with the framework's
 * own ic_qs_* icons (genuine AOSP assets from the guest framework-res,
 * Apache-2.0), the accent circle for a tile that is on, and the
 * brightness slider under them. Wi-Fi and brightness drive the computer
 * itself (Prefs, host/src/win); Bluetooth, rotation lock and airplane
 * mode are guest flags. The brightness sun is the path of AOSP
 * Settings' ic_settings_display_white, taken as it stands.
 */
final class Shade {
    private static Shade now;
    private final Context c = new ContextThemeWrapper(Boot.thread.getApplication(), android.R.style.Theme_DeviceDefault_Light);
    private final WindowManager w = c.getSystemService(WindowManager.class);
    private final LinearLayout l = new LinearLayout(c);
    private final FrameLayout all = new FrameLayout(c) {
        @Override public boolean dispatchKeyEvent(KeyEvent e) { if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) { if (e.getAction() == KeyEvent.ACTION_UP) shut(); return true; } return super.dispatchKeyEvent(e); }
    };
    private int dp(float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    static void open() { if (now != null) { shut(); return; } now = new Shade(); Log.i("tinydroid", "shade open"); }
    static void shut() { Shade s = now; now = null; if (s != null) { s.w.removeView(s.all); Log.i("tinydroid", "shade shut"); } }
    /** Some have come or gone */
    static void changed() { if (now != null) now.fill(); }

    private Shade() {
        all.setBackgroundColor(0x99000000);
        all.setOnClickListener(v -> shut());
        l.setOrientation(LinearLayout.VERTICAL); l.setPadding(dp(8), dp(28), dp(8), dp(16));
        ScrollView s = new ScrollView(c);
        s.addView(l);
        all.addView(s, new FrameLayout.LayoutParams(-1, -2));
        fill();
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        p.setTitle("Shade");
        w.addView(all, p);
    }

    // AOSP SystemUI colours (Android 11): the QS panel and its tiles.
    private static final int QS_BG = 0xff263238, QS_ON = 0xff1a73e8, QS_OFF = 0xff455a64;

    private View tile(int icon, String label, boolean on, Runnable tap) {
        LinearLayout t = new LinearLayout(c);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        t.setPadding(dp(4), dp(10), dp(4), dp(10));
        t.setContentDescription(label);
        FrameLayout circle = new FrameLayout(c);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(on ? QS_ON : QS_OFF);
        circle.setBackground(g);
        ImageView iv = new ImageView(c);
        try { iv.setImageDrawable(c.getDrawable(icon)); } catch (RuntimeException e) { Log.w("tinydroid", "qs icon: " + e); }
        iv.setColorFilter(Color.WHITE);
        FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER);
        circle.addView(iv, ip);
        t.addView(circle, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView name = new TextView(c);
        name.setText(label);
        name.setTextColor(Color.WHITE);
        name.setTextSize(12);
        name.setGravity(Gravity.CENTER);
        name.setSingleLine();
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(-1, -2);
        np.topMargin = dp(6);
        t.addView(name, np);
        t.setOnClickListener(v -> { tap.run(); fill(); });
        return t;
    }

    private View quickSettings() {
        LinearLayout panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(QS_BG);
        bg.setCornerRadius(dp(14));
        panel.setBackground(bg);
        panel.setPadding(dp(12), dp(8), dp(12), dp(12));
        panel.setClickable(true); // taps on the panel are not taps outside it
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        // the framework's own QS icons, as AOSP SystemUI uses them
        row.addView(tile(com.android.internal.R.drawable.ic_wifi_signal_4, tr("Wi-Fi"), Prefs.qsWifi() && !Prefs.qsAirplane(),
            () -> Prefs.qsWifi(!Prefs.qsWifi())), new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(tile(com.android.internal.R.drawable.ic_qs_bluetooth, tr("Bluetooth"), Prefs.qsBluetooth(),
            () -> Prefs.qsBluetooth(!Prefs.qsBluetooth())), new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(tile(com.android.internal.R.drawable.ic_qs_auto_rotate, tr("Auto-rotate"), Prefs.qsRotate(),
            () -> Prefs.qsRotate(!Prefs.qsRotate())), new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(tile(com.android.internal.R.drawable.ic_qs_airplane, tr("Airplane mode"), Prefs.qsAirplane(),
            () -> Prefs.qsAirplane(!Prefs.qsAirplane())), new LinearLayout.LayoutParams(0, -2, 1));
        panel.addView(row, new LinearLayout.LayoutParams(-1, -2));
        // brightness: the sun of AOSP Settings (ic_settings_display_white)
        LinearLayout bright = new LinearLayout(c);
        bright.setOrientation(LinearLayout.HORIZONTAL);
        bright.setGravity(Gravity.CENTER_VERTICAL);
        bright.setPadding(dp(8), dp(4), dp(8), 0);
        View sun = new View(c) {
            final Paint p = new Paint(1);
            final Path path = PathParser.createPathFromPathData(
                "M20,8.69V4h-4.69L12,0.69L8.69,4H4v4.69L0.69,12L4,15.31V20h4.69L12,23.31L15.31,20H20v-4.69L23.31,12L20,8.69zM18,14.48V18h-3.52L12,20.48L9.52,18H6v-3.52L3.52,12L6,9.52V6h3.52L12,3.52L14.48,6H18v3.52L20.48,12L18,14.48zM12,17c2.76,0 5,-2.24 5,-5s-2.24,-5 -5,-5V17z");
            @Override protected void onDraw(Canvas g) {
                p.setColor(Color.WHITE);
                g.save();
                g.scale(getWidth() / 24f, getHeight() / 24f);
                g.drawPath(path, p);
                g.restore();
            }
        };
        sun.setContentDescription(tr("Brightness"));
        bright.addView(sun, new LinearLayout.LayoutParams(dp(24), dp(24)));
        SeekBar bar = new SeekBar(c);
        bar.setMin(0);
        bar.setMax(255);
        bar.setProgress(Prefs.qsBrightness());
        bar.setContentDescription(tr("Brightness"));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int v, boolean fromUser) { }
            public void onStartTrackingTouch(SeekBar b) { }
            // the host sets the laptop panel; once, when the finger lets go
            public void onStopTrackingTouch(SeekBar b) { Prefs.qsBrightness(b.getProgress()); }
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(0, -2, 1);
        bp.setMarginStart(dp(12));
        bright.addView(bar, bp);
        panel.addView(bright, new LinearLayout.LayoutParams(-1, -2));
        return panel;
    }

    private void fill() {
        l.removeAllViews();
        LinearLayout.LayoutParams qp = new LinearLayout.LayoutParams(-1, -2);
        qp.bottomMargin = dp(8);
        l.addView(quickSettings(), qp);
        List<StatusBarNotification> n = Notes.shown();
        if (n.isEmpty()) {
            TextView t = new TextView(c);
            t.setText(tr("No notifications"));
            t.setTextColor(Color.WHITE);
            t.setTextSize(14);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(16), dp(16), dp(16), dp(16));
            l.addView(t, new LinearLayout.LayoutParams(-1, -2));
            return;
        }
        boolean clear = false;
        // the newest one comes first
        for (int i = n.size() - 1; i >= 0; i--) {
            StatusBarNotification s = n.get(i);
            clear |= s.isClearable();
            FrameLayout f = new FrameLayout(c);
            GradientDrawable g = new GradientDrawable(); g.setColor(Color.WHITE); g.setCornerRadius(dp(14));
            f.setBackground(g); f.setClipToOutline(true);
            f.setForeground(new RippleDrawable(ColorStateList.valueOf(0x22000000), null, new ColorDrawable(-1)));
            try { f.addView(look(s.getNotification()).apply(c, f, (v, p, r) -> act(v, p, r))); } catch (RuntimeException e) { Log.w("tinydroid", "notification: " + e); TextView t = new TextView(c); t.setText(String.valueOf(s.getNotification().extras.getCharSequence(Notification.EXTRA_TITLE))); t.setPadding(dp(16), dp(16), dp(16), dp(16)); f.addView(t); }
            f.setOnClickListener(v -> tap(s));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2); p.bottomMargin = dp(8);
            l.addView(f, p);
        }
        if (!clear) return;
        TextView t = new TextView(c);
        t.setText(tr("Clear all")); t.setTextColor(Color.WHITE); t.setTextSize(14); t.setPadding(dp(16), dp(10), dp(16), dp(10)); t.setTypeface(Typeface.create("sans-serif-medium", 0));
        t.setOnClickListener(v -> { for (StatusBarNotification s : Notes.shown()) if (s.isClearable()) { Notes.gone(s); send(s.getNotification().deleteIntent, null); } shut(); });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2); p.gravity = Gravity.END;
        l.addView(t, p);
    }
    /** What the app has made itself, or what the platform makes out of title, text, style and buttons */
    private RemoteViews look(Notification n) {
        Notification.Builder b = Notification.Builder.recoverBuilder(c, n);
        RemoteViews r = n.bigContentView != null ? n.bigContentView : b.createBigContentView();
        return r != null ? r : n.contentView != null ? n.contentView : b.createContentView();
    }
    private void tap(StatusBarNotification s) {
        Notification n = s.getNotification();
        if (n.contentIntent == null) return;
        shut();
        send(n.contentIntent, null);
        if ((n.flags & Notification.FLAG_AUTO_CANCEL) != 0) Notes.gone(s);
    }
    private void send(PendingIntent p, Intent more) { if (p != null) try { p.send(c, 0, more); } catch (PendingIntent.CanceledException e) { Log.w("tinydroid", "notification: " + e); } }
    /** A button. One that wants an answer gets a line to write it. */
    private boolean act(View v, PendingIntent p, RemoteViews.RemoteResponse r) {
        Object o = v.getTag(com.android.internal.R.id.remote_input_tag);
        RemoteInput[] want = o instanceof RemoteInput[] ? (RemoteInput[]) o : null;
        RemoteInput free = null;
        if (want != null) for (RemoteInput i : want) if (i.getAllowFreeFormInput()) free = i;
        if (free == null) { if (p.isActivity()) shut(); return RemoteViews.startPendingIntent(v, p, r.getLaunchOptions(v)); }
        RemoteInput in = free;
        LinearLayout line = new LinearLayout(c);
        EditText e = new EditText(c);
        e.setSingleLine(); e.setHint(in.getLabel()); line.addView(e, new LinearLayout.LayoutParams(0, -2, 1));
        Button b = new Button(c, null, android.R.attr.borderlessButtonStyle);
        b.setText(tr("Send")); line.addView(b);
        b.setOnClickListener(x -> { Bundle a = new Bundle(); a.putCharSequence(in.getResultKey(), e.getText().toString()); Intent i = new Intent(); RemoteInput.addResultsToIntent(want, i, a); send(p, i); fill(); });
        ViewGroup f = null;
        for (ViewParent q = v.getParent(); q != l && q instanceof ViewGroup; q = q.getParent()) f = (ViewGroup) q;
        line.setBackgroundColor(Color.WHITE); line.setPadding(dp(12), 0, dp(4), 0); line.setClickable(true);
        f.addView(line, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        e.requestFocus();
        return true;
    }
}
