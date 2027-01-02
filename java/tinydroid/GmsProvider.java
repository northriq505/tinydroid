package tinydroid;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.IContentProvider;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * Tinydroid's built-in GMS provider stub (Tahap 7 fix1): gsf.gservices
 * and gms.chimera lookups and queries answer with empty/default values
 * when no microG APK is installed, instead of failing provider lookup
 * and making apps ask to download microG. A real installed microG
 * serves its own providers instead.
 */
public final class GmsProvider extends ContentProvider {
    static IContentProvider make(ProviderInfo p) {
        try {
            GmsProvider cp = new GmsProvider();
            cp.attachInfo(Boot.thread.getSystemContext(), p);
            return cp.getIContentProvider();
        } catch (Throwable e) { android.util.Log.w("tinydroid", "built-in gms provider " + p.authority, e); return null; }
    }
    public boolean onCreate() { return true; }
    public Cursor query(Uri u, String[] cols, String sel, String[] args, String sort) {
        return new MatrixCursor(cols == null || cols.length == 0 ? new String[] { "name", "value" } : cols);
    }
    public String getType(Uri u) { return null; }
    public Uri insert(Uri u, ContentValues v) { return null; }
    public int delete(Uri u, String sel, String[] args) { return 0; }
    public int update(Uri u, ContentValues v, String sel, String[] args) { return 0; }
    public Bundle call(String method, String arg, Bundle extras) { return new Bundle(); }
}
