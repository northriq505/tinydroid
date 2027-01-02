package tinydroid;

import android.accounts.AccountManager;
import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

/**
 * Tinydroid's built-in GMS service stub (Tahap 7 fix1): with no microG
 * APK installed, binds to GMS services (gass, telemetry, mobstore and
 * the general GmsClient actions, under Google's names or a renamed
 * family's) still connect and are answered here, so availability
 * checks pass and signed-out use works with zero install. Answers are
 * the empty/default ones: no exception, zero/false/null results. This
 * is not Google Play services and contains no proprietary code; a
 * real installed microG is preferred whenever one is there, and
 * Google sign-in / fresh auth tokens still need it.
 *
 * The service is created by ActivityThread with a package context
 * built from the presented ApplicationInfo, whose sourceDir is the
 * framework resources when nothing is installed (Pm.pkg), so its
 * resources are never null (fix2; fix1 presented a made-up APK path
 * and creation crashed on Resources.getLoaders()).
 */
public final class GmsService extends Service {
    private IBinder binder;
    public void onCreate() {
        super.onCreate();
        Log.w("tinydroid", "built-in gms service created package=" + getPackageName());
    }
    public int onStartCommand(Intent i, int flags, int startId) {
        Log.w("tinydroid", "built-in gms service start package=" + getPackageName() + " action=" + (i == null ? null : i.getAction()));
        return START_NOT_STICKY;
    }
    public IBinder onBind(Intent i) {
        final String act = i == null ? "" : String.valueOf(i.getAction());
        Log.w("tinydroid", "built-in gms service bind package=" + getPackageName() + " action=" + act);
        if (binder == null) binder = new Binder() {
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code == INTERFACE_TRANSACTION) { reply.writeString(act); return true; }
                Log.w("tinydroid", "built-in gms service transact action=" + act + " code=" + code);
                if (reply != null) {
                    reply.writeNoException();
                    // the auth service (IAuthManagerService) answers
                    // every method with a Bundle; an empty reply made
                    // GoogleAuthUtil read accounts as null and throw
                    // "Key_Accounts is Null" (fix4). Carry a valid
                    // KEY_ACCOUNTS, empty when signed out.
                    if (act.contains(".auth")) {
                        Bundle b = new Bundle();
                        b.putParcelableArray(AccountManager.KEY_ACCOUNTS, Accounts.visible(null));
                        b.writeToParcel(reply, 0);
                    }
                }
                return true;
            }
        };
        return binder;
    }
}
