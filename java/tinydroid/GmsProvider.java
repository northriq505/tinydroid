package tinydroid;

import android.accounts.Account;
import android.accounts.AccountManager;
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
        if (p == null || p.authority == null || p.authority.isEmpty()) {
            Log.w("tinydroid", "built-in gms provider without authority refused package=" + (p == null ? null : p.packageName));
            return null;
        }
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
        String auth = null;
        try {
            java.lang.reflect.Field f = ContentProvider.class.getDeclaredField("mAuthority");
            f.setAccessible(true);
            auth = (String) f.get(this);
        } catch (Throwable e) { }
        Log.w("tinydroid", "built-in gms provider created authority=" + auth + " package=" + getContext().getPackageName());
        return true;
    }
    public Cursor query(Uri u, String[] cols, String sel, String[] args, String sort) {
        Log.w("tinydroid", "built-in gms provider query authority=" + u.getAuthority());
        // the auth.accounts provider answers account rows; every
        // other GMS provider answers empty
        if (u.getAuthority() != null && u.getAuthority().endsWith(".auth.accounts")) {
            String[] c = cols == null || cols.length == 0 ? new String[] { "_id", "name", "type" } : cols;
            MatrixCursor r = new MatrixCursor(c);
            Account[] a = Accounts.visible(args != null && args.length > 0 ? args[0] : null);
            for (int i = 0; i < a.length; i++) {
                Object[] row = new Object[c.length];
                for (int j = 0; j < c.length; j++) row[j] = "_id".equals(c[j]) ? i : "type".equals(c[j]) ? a[i].type : a[i].name;
                r.addRow(row);
            }
            return r;
        }
        return new MatrixCursor(cols == null || cols.length == 0 ? new String[] { "name", "value" } : cols);
    }
    public String getType(Uri u) { return null; }
    public Uri insert(Uri u, ContentValues v) { return null; }
    public int delete(Uri u, String sel, String[] args) { return 0; }
    public int update(Uri u, ContentValues v, String sel, String[] args) { return 0; }
    public Bundle call(String method, String arg, Bundle extras) {
        Log.w("tinydroid", "built-in gms provider call method=" + method + " arg=" + arg);
        Bundle r = new Bundle();
        // microG's AccountContentProvider protocol: get_accounts with
        // the account type as arg answers a Bundle whose "accounts"
        // is a Parcelable[] of Account. An empty Bundle here made
        // GoogleAuthUtil throw "Key_Accounts is Null" and Morphe
        // finish itself right after opening (fix4). Always carry a
        // valid KEY_ACCOUNTS, empty when signed out; other callers
        // ignore the extra key.
        String type = arg != null && Gms.accountType(arg) ? arg : extras == null ? null : extras.getString("account_type");
        r.putParcelableArray(AccountManager.KEY_ACCOUNTS, Accounts.visible(type));
        r.putBoolean(AccountManager.KEY_BOOLEAN_RESULT, false);
        return r;
    }
    public android.os.ParcelFileDescriptor openFile(Uri u, String mode) throws java.io.FileNotFoundException {
        throw new java.io.FileNotFoundException("no file for " + u.getAuthority());
    }
}
