package tinydroid;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.IContentProvider;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

/**
 * Tinydroid's built-in GMS provider stub (Tahap 7 fix1): gsf.gservices
 * and gms.chimera lookups and queries answer with empty/default values
 * when no microG APK is installed, instead of failing provider lookup
 * and making apps ask to download microG. A real installed microG
 * serves its own providers instead.
 *
 * It is attached with a package context for the presented package
 * (whose ApplicationInfo points at real resources, Pm.pkg fix2), so
 * its context and resources are valid; the system context is only a
 * fallback if that context cannot be made.
 */
public final class GmsProvider extends ContentProvider {
    static IContentProvider make(ProviderInfo p) {
        try {
            GmsProvider cp = new GmsProvider();
            Context c = Boot.thread.getSystemContext();
            try { c = c.createPackageContext(p.packageName, Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY); }
            catch (Throwable e) { Log.w("tinydroid", "built-in gms provider context " + p.authority, e); }
            cp.attachInfo(c, p);
            return cp.getIContentProvider();
        } catch (Throwable e) { Log.w("tinydroid", "built-in gms provider " + p.authority, e); return null; }
    }
    public boolean onCreate() {
        Log.i("tinydroid", "built-in gms provider created package=" + getContext().getPackageName());
        return true;
    }
    public Cursor query(Uri u, String[] cols, String sel, String[] args, String sort) {
        return new MatrixCursor(cols == null || cols.length == 0 ? new String[] { "name", "value" } : cols);
    }
    public String getType(Uri u) { return null; }
    public Uri insert(Uri u, ContentValues v) { return null; }
    public int delete(Uri u, String sel, String[] args) { return 0; }
    public int update(Uri u, ContentValues v, String sel, String[] args) { return 0; }
    public Bundle call(String method, String arg, Bundle extras) { return new Bundle(); }
}
