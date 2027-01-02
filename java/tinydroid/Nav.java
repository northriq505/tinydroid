package tinydroid;

import android.content.*;
import android.graphics.*;
import android.os.*;
import android.view.*;
import android.widget.*;

/**
 * Tahap 5: Back, Home and Recents buttons over the bottom of an app, as a window
 * like Shade. Only when somebody has chosen it (Prefs.nav, off by default): the
 * bar covers the bottom of the app and nothing moves up for it, so it stays away
 * while the device lies (games, video), in game mode, while the status bar is
 * hidden (full screen) and while somebody types. The home screen has its own
 * bar in its layout and never gets this one.
 */
final class Nav {
    private static Nav now;
    private final Context c = new ContextThemeWrapper(Boot.thread.getApplication(), android.R.style.Theme_DeviceDefault_Light);
    private final WindowManager w = c.getSystemService(WindowManager.class);
    private final Handler h = new Handler(Boot.looper);
    private final LinearLayout bar = new LinearLayout(c);
    private boolean shown;
    private int dp(float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    /** The choice was made, or an app has begun: show or take away. */
    static void refresh() {
        Handler h = new Handler(Boot.looper);
        h.post(() -> {
            boolean want = Prefs.nav() && !Pm.get().home();
            if (want && now == null) {
                // the application is not there yet while the app begins
                if (Boot.thread.getApplication() == null) { h.postDelayed(Nav::refresh, 300); return; }
                now = new Nav();
            } else if (!want && now != null) {
                Nav n = now; now = null; n.stop();
            }
        });
    }
    private void stop() {
        h.removeCallbacks(poll);
        if (shown) { shown = false; w.removeView(bar); }
    }
    private Nav() {
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0xf010141c);
        bar.addView(button(0, "Back", v -> back()), new LinearLayout.LayoutParams(0, -1, 1));
        bar.addView(button(1, "Home", v -> { if (!Atm.get().going()) Atm.get().leave("home"); }), new LinearLayout.LayoutParams(0, -1, 1));
        bar.addView(button(2, "Recents", v -> Recents.show()), new LinearLayout.LayoutParams(0, -1, 1));
        h.post(poll);
    }
    /** Where it may stand now. */
    private final Runnable poll = new Runnable() { public void run() {
        int[] d = Sys.display();
        boolean want = d[0] <= d[1] && !Prefs.playing && !Wm.get().barHidden && Wm.get().imeHeight == 0;
        if (want && !shown) {
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(-1, dp(48), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.BOTTOM;
            p.setTitle("Navigation bar");
            w.addView(bar, p);
            shown = true;
        } else if (!want && shown) {
            shown = false;
            w.removeView(bar);
        }
        h.postDelayed(this, 700);
    } };
    /** Back, as the host's own button and Esc send it: down and up to the window with the focus. */
    private void back() {
        long t = SystemClock.uptimeMillis();
        for (int action : new int[] { KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP })
            Wm.get().inject(new KeyEvent(t, t, action, KeyEvent.KEYCODE_BACK, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD), 0);
    }
    /** A triangle, a circle, a square: what Android draws there. kind: 0 back, 1 home, 2 recents. */
    private View button(final int kind, String name, View.OnClickListener tap) {
        View v = new View(c) {
            final Paint p = new Paint(1);
            @Override protected void onDraw(Canvas g) {
                float x = getWidth() / 2f, y = getHeight() / 2f, k = dp(9);
                p.setColor(Color.WHITE);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(dp(1.8f));
                p.setStrokeJoin(Paint.Join.ROUND);
                Path o = new Path();
                if (kind == 0) { o.moveTo(x + k * .7f, y - k); o.lineTo(x - k * .8f, y); o.lineTo(x + k * .7f, y + k); o.close(); }
                else if (kind == 1) o.addCircle(x, y, k * .85f, Path.Direction.CW);
                else o.addRoundRect(x - k * .8f, y - k * .8f, x + k * .8f, y + k * .8f, dp(2), dp(2), Path.Direction.CW);
                g.drawPath(o, p);
            }
        };
        v.setContentDescription(name);
        v.setOnClickListener(tap);
        return v;
    }
}
