// Some texts, icons, dimensions and animation curves follow Android (Apache-2.0), see NOTICE
package tinydroid;

import android.animation.ValueAnimator;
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
import android.view.animation.PathInterpolator;
import android.widget.*;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import static tinydroid.Sys.tr;

/**
 * Quick Settings and the notifications of the app, pulled down from the
 * status bar (core/src/machine.rs). A window and not an activity: what
 * lies below goes on, as on a phone.
 *
 * Tahap 6 fix2: the panel moves as Android 11's shade does. The pull is
 * forwarded finger by finger (down/move/up with the guest y), the panel
 * follows the finger, and letting go settles it with the curves of AOSP
 * SystemUI's Interpolators (FAST_OUT_SLOW_IN opening, FAST_OUT_LINEAR_IN
 * closing) over at most the 0.6 s of its FlingAnimationUtils, sooner the
 * faster the fling. The scrim fades with the expansion. Dimensions are
 * AOSP SystemUI's own (res/values/dimens.xml, Android 11): qs_panel_padding
 * 16dp, qs_tile_height 88dp, qs_tile_icon_size 28dp, qs_tile_text_size
 * 12sp, qs_brightness_margin_bottom 16dp. The tile icons are the guest
 * framework's ic_qs_* (genuine AOSP assets, Apache-2.0); the brightness
 * sun is the path of AOSP Settings' ic_settings_display_white.
 *
 * This is Tinydroid code drawing with AOSP values, not the SystemUI APK:
 * that APK is a privileged platform-signed app (sharedUserId
 * android.uid.systemui, coreApp) started by system_server, and Tinydroid
 * has no system_server, binder or second process for it to live in
 * (docs/architecture.md). See NOTICE.
 */
final class Shade {
    private static Shade now;
    private final Context c = new ContextThemeWrapper(Boot.thread.getApplication(), android.R.style.Theme_DeviceDefault_Light);
    private final WindowManager w = c.getSystemService(WindowManager.class);
    private final LinearLayout l = new LinearLayout(c);
    private final ScrollView scroll = new ScrollView(c);
    private final FrameLayout all = new FrameLayout(c) {
        @Override public boolean dispatchKeyEvent(KeyEvent e) { if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) { if (e.getAction() == KeyEvent.ACTION_UP) shut(); return true; } return super.dispatchKeyEvent(e); }
    };
    private final List<Tile> tiles = new ArrayList<>();
    private int dp(float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    // AOSP SystemUI Interpolators (frameworks/base/packages/SystemUI/.../animation/Interpolators.java)
    private static final PathInterpolator FAST_OUT_SLOW_IN = new PathInterpolator(0.4f, 0f, 0.2f, 1f);
    private static final PathInterpolator FAST_OUT_LINEAR_IN = new PathInterpolator(0.4f, 0f, 1f, 1f);
    // AOSP FlingAnimationUtils: a fling lasts at most 0.6 s
    private static final long FLING_MAX_MS = 600;

    private float frac;                 // 0 shut, 1 fully down, as the shade's expansion fraction
    private int panelH;                 // measured height of the panel content
    private ValueAnimator anim;
    private boolean dragging;
    private float dragStartY, dragStartFrac, lastY, vel;   // vel: guest px per second
    private long dragStartT, lastT;

    static void open() {
        if (now != null) { shut(); return; }
        now = new Shade();
        now.scroll.post(() -> { if (now != null) now.settle(1, 0); });
    }
    static void shut() { if (now != null) now.settle(0, 0); }
    /** Some have come or gone */
    static void changed() { if (now != null && !now.dragging) now.fill(); }

    /** From the runtime, finger by finger: "d <y>", "m <y>", "u <y>", "c <y>" in guest pixels. */
    static void drag(String s) {
        try {
            String[] p = s.split(" ");
            float y = Float.parseFloat(p[1]);
            if (p[0].equals("d")) {
                if (now == null) now = new Shade();
                now.begin(y);
            } else if (now != null) {
                if (p[0].equals("m")) now.move(y);
                else if (p[0].equals("u")) now.end(y, false);
                else if (p[0].equals("c")) now.end(y, true);
            }
        } catch (RuntimeException e) { Log.w("tinydroid", "shade drag: " + e); }
    }

    private void begin(float y) {
        if (anim != null) anim.cancel();
        dragging = true;
        dragStartY = lastY = y;
        dragStartFrac = frac;
        vel = 0;
        dragStartT = lastT = SystemClock.uptimeMillis();
        measure();
    }
    private void move(float y) {
        if (!dragging) return;
        long t = SystemClock.uptimeMillis();
        if (t > lastT) {
            float v = (y - lastY) * 1000f / (t - lastT);
            vel = vel * 0.7f + v * 0.3f;
            lastY = y; lastT = t;
        }
        int h = panelH > 0 ? panelH : Math.max(1, all.getHeight() / 2);
        apply(clamp(dragStartFrac + (y - dragStartY) / h));
    }
    private void end(float y, boolean cancel) {
        if (!dragging) return;
        dragging = false;
        move(y);
        long held = SystemClock.uptimeMillis() - dragStartT;
        float fling = 600f * c.getResources().getDisplayMetrics().density;
        int target;
        if (cancel) target = dragStartFrac > 0.5f ? 1 : 0;
        else if (Math.abs(y - dragStartY) < dp(8) && held < 300) target = dragStartFrac > 0.5f ? 0 : 1;   // a tap on the bar toggles, as before
        else if (vel > fling) target = 1;
        else if (vel < -fling) target = 0;
        else target = frac > 0.5f ? 1 : 0;
        settle(target, cancel ? 0 : vel);
    }
    private static float clamp(float f) { return Math.max(0f, Math.min(1f, f)); }

    private void settle(int target, float velocity) {
        if (anim != null) anim.cancel();
        measure();
        float from = frac, rest = Math.abs(target - from);
        if (rest < 0.001f) { apply(target); finish(target); return; }
        long dur;
        if (Math.abs(velocity) > 1 && panelH > 0) dur = Math.round(rest * panelH / Math.abs(velocity) * 1000f);
        else dur = Math.round(FLING_MAX_MS * rest);
        dur = Math.max(150, Math.min(FLING_MAX_MS, dur));
        anim = ValueAnimator.ofFloat(from, target);
        anim.setDuration(dur);
        anim.setInterpolator(target == 1 ? FAST_OUT_SLOW_IN : FAST_OUT_LINEAR_IN);
        anim.addUpdateListener(a -> apply((Float) a.getAnimatedValue()));
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) { if (anim == a) { anim = null; finish(target); } }
        });
        anim.start();
    }
    private void finish(int target) {
        if (target == 1) { Log.i("tinydroid", "shade open"); return; }
        Shade s = now; now = null;
        if (s != null) { try { s.w.removeView(s.all); } catch (RuntimeException e) { } Log.i("tinydroid", "shade shut"); }
    }
    private void measure() {
        if (scroll.getHeight() > 0) panelH = scroll.getHeight();
        else if (panelH == 0) panelH = Math.max(1, all.getHeight() / 2);
    }
    private void apply(float f) {
        frac = clamp(f);
        measure();
        scroll.setTranslationY(-(1f - frac) * panelH);
        // the scrim behind the shade darkens with the expansion (AOSP ScrimController)
        all.setBackgroundColor(Color.argb((int) (0.6f * 255 * frac), 0, 0, 0));
    }

    private Shade() {
        all.setBackgroundColor(Color.TRANSPARENT);
        // a finger on the scrim below the panel drags the shade with it; a tap there shuts it
        all.setOnTouchListener((v, e) -> {
            float y = e.getRawY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: begin(y); return true;
                case MotionEvent.ACTION_MOVE: move(y); return true;
                case MotionEvent.ACTION_UP: end(y, false); return true;
                case MotionEvent.ACTION_CANCEL: end(y, true); return true;
            }
            return false;
        });
        l.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(l);
        scroll.setVerticalScrollBarEnabled(false);
        all.addView(scroll, new FrameLayout.LayoutParams(-1, -2));
        fill();
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        p.setTitle("Shade");
        w.addView(all, p);
        scroll.post(() -> { measure(); apply(frac); });
    }

    // AOSP SystemUI colours (Android 11 dark shade): the QS panel and its tiles.
    private static final int QS_BG = 0xff263238, QS_ON = 0xff1a73e8, QS_OFF = 0xff455a64;

    private final class Tile {
        final LinearLayout view;
        final GradientDrawable circle;
        final Supplier<Boolean> state;
        boolean shown;
        Tile(int icon, String label, Supplier<Boolean> state, Runnable tap) {
            this.state = state;
            shown = state.get();
            view = new LinearLayout(c);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setGravity(Gravity.CENTER_HORIZONTAL);
            view.setContentDescription(label);
            view.setForeground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, new ColorDrawable(-1)));
            FrameLayout disc = new FrameLayout(c);
            circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(shown ? QS_ON : QS_OFF);
            disc.setBackground(circle);
            ImageView iv = new ImageView(c);
            try { iv.setImageDrawable(c.getDrawable(icon)); } catch (RuntimeException e) { Log.w("tinydroid", "qs icon: " + e); }
            iv.setColorFilter(Color.WHITE);
            disc.addView(iv, new FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER));   // qs_tile_icon_size
            LinearLayout.LayoutParams dp48 = new LinearLayout.LayoutParams(dp(48), dp(48));
            dp48.topMargin = dp(12);
            view.addView(disc, dp48);
            TextView name = new TextView(c);
            name.setText(label);
            name.setTextColor(Color.WHITE);
            name.setTextSize(12);   // qs_tile_text_size
            name.setGravity(Gravity.CENTER);
            name.setSingleLine();
            LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(-1, -2);
            np.topMargin = dp(6);
            view.addView(name, np);
            view.setOnClickListener(v -> {
                // the press itself: a quick dip and back, as a tile answers a finger
                v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80).withEndAction(() ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(160).setInterpolator(FAST_OUT_SLOW_IN).start()).start();
                tap.run();
                for (Tile t : tiles) t.refresh();
            });
        }
        /** The circle crosses to its new colour instead of jumping. */
        void refresh() {
            boolean on = state.get();
            if (on == shown) return;
            shown = on;
            int from = on ? QS_OFF : QS_ON, to = on ? QS_ON : QS_OFF;
            ValueAnimator a = ValueAnimator.ofArgb(from, to);
            a.setDuration(200);
            a.setInterpolator(FAST_OUT_SLOW_IN);
            a.addUpdateListener(x -> circle.setColor((Integer) x.getAnimatedValue()));
            a.start();
        }
    }

    private View quickSettings() {
        tiles.clear();
        LinearLayout panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(QS_BG);
        panel.setPadding(dp(16), dp(24), dp(16), dp(16));   // qs_panel_padding, under the status bar
        panel.setClickable(true); // taps on the panel are not taps outside it
        // the shade header: clock and date, as Android 11 heads the panel
        LinearLayout head = new LinearLayout(c);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView clock = new TextView(c);
        clock.setText(new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date()));
        clock.setTextColor(Color.WHITE);
        clock.setTextSize(20);
        clock.setTypeface(Typeface.create("sans-serif-medium", 0));
        head.addView(clock);
        TextView date = new TextView(c);
        date.setText(new SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(new Date()));
        date.setTextColor(0xb3ffffff);
        date.setTextSize(14);
        LinearLayout.LayoutParams dtp = new LinearLayout.LayoutParams(-2, -2);
        dtp.setMarginStart(dp(12));
        head.addView(date, dtp);
        panel.addView(head, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        // the framework's own QS icons, as AOSP SystemUI uses them
        tiles.add(new Tile(com.android.internal.R.drawable.ic_wifi_signal_4, tr("Wi-Fi"),
            () -> Prefs.qsWifi() && !Prefs.qsAirplane(), () -> Prefs.qsWifi(!Prefs.qsWifi())));
        tiles.add(new Tile(com.android.internal.R.drawable.ic_qs_bluetooth, tr("Bluetooth"),
            Prefs::qsBluetooth, () -> Prefs.qsBluetooth(!Prefs.qsBluetooth())));
        tiles.add(new Tile(com.android.internal.R.drawable.ic_qs_auto_rotate, tr("Auto-rotate"),
            Prefs::qsRotate, () -> Prefs.qsRotate(!Prefs.qsRotate())));
        tiles.add(new Tile(com.android.internal.R.drawable.ic_qs_airplane, tr("Airplane mode"),
            Prefs::qsAirplane, () -> Prefs.qsAirplane(!Prefs.qsAirplane())));
        for (Tile t : tiles) row.addView(t.view, new LinearLayout.LayoutParams(0, dp(88), 1));   // qs_tile_height
        panel.addView(row, new LinearLayout.LayoutParams(-1, -2));
        // brightness: the sun of AOSP Settings (ic_settings_display_white)
        LinearLayout bright = new LinearLayout(c);
        bright.setOrientation(LinearLayout.HORIZONTAL);
        bright.setGravity(Gravity.CENTER_VERTICAL);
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
        sun.setAlpha(0.4f + 0.6f * Prefs.qsBrightness() / 255f);
        bright.addView(sun, new LinearLayout.LayoutParams(dp(24), dp(24)));
        SeekBar bar = new SeekBar(c);
        bar.setMin(0);
        bar.setMax(255);
        bar.setProgress(Prefs.qsBrightness());
        bar.setContentDescription(tr("Brightness"));
        bar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        bar.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int v, boolean fromUser) { sun.setAlpha(0.4f + 0.6f * v / 255f); }
            public void onStartTrackingTouch(SeekBar b) { }
            // the host sets the laptop panel; once, when the finger lets go
            public void onStopTrackingTouch(SeekBar b) { Prefs.qsBrightness(b.getProgress()); }
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(0, -2, 1);
        bp.setMarginStart(dp(12));
        bright.addView(bar, bp);
        LinearLayout.LayoutParams brp = new LinearLayout.LayoutParams(-1, -2);
        brp.bottomMargin = dp(16);   // qs_brightness_margin_bottom
        panel.addView(bright, brp);
        return panel;
    }

    private void fill() {
        l.removeAllViews();
        l.addView(quickSettings(), new LinearLayout.LayoutParams(-1, -2));
        LinearLayout notes = new LinearLayout(c);
        notes.setOrientation(LinearLayout.VERTICAL);
        notes.setPadding(dp(8), dp(8), dp(8), dp(16));
        l.addView(notes, new LinearLayout.LayoutParams(-1, -2));
        List<StatusBarNotification> n = Notes.shown();
        if (n.isEmpty()) {
            TextView t = new TextView(c);
            t.setText(tr("No notifications"));
            t.setTextColor(Color.WHITE);
            t.setTextSize(14);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(16), dp(16), dp(16), dp(16));
            notes.addView(t, new LinearLayout.LayoutParams(-1, -2));
        } else {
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
                notes.addView(f, p);
            }
            if (clear) {
                TextView t = new TextView(c);
                t.setText(tr("Clear all")); t.setTextColor(Color.WHITE); t.setTextSize(14); t.setPadding(dp(16), dp(10), dp(16), dp(10)); t.setTypeface(Typeface.create("sans-serif-medium", 0));
                t.setOnClickListener(v -> { for (StatusBarNotification s : Notes.shown()) if (s.isClearable()) { Notes.gone(s); send(s.getNotification().deleteIntent, null); } shut(); });
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2); p.gravity = Gravity.END;
                notes.addView(t, p);
            }
        }
        // the handle under the panel: drag it up to shut, as the shade's bottom edge answers
        View handle = new View(c) {
            final Paint p = new Paint(1);
            @Override protected void onDraw(Canvas g) {
                p.setColor(0x99ffffff);
                float w = dp(36), h = dp(4), x = (getWidth() - w) / 2f, y = (getHeight() - h) / 2f;
                g.drawRoundRect(x, y, x + w, y + h, h / 2f, h / 2f, p);
            }
        };
        handle.setOnTouchListener((v, e) -> {
            float y = e.getRawY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: begin(y); return true;
                case MotionEvent.ACTION_MOVE: move(y); return true;
                case MotionEvent.ACTION_UP: end(y, false); return true;
                case MotionEvent.ACTION_CANCEL: end(y, true); return true;
            }
            return false;
        });
        l.addView(handle, new LinearLayout.LayoutParams(-1, dp(28)));
        scroll.post(() -> { measure(); apply(frac); });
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
