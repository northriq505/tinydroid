package tinydroid;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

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
 */
public final class GmsService extends Service {
    public IBinder onBind(Intent i) {
        final String act = i == null ? "" : String.valueOf(i.getAction());
        return new Binder() {
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code == INTERFACE_TRANSACTION) { reply.writeString(act); return true; }
                if (reply != null) reply.writeNoException();
                return true;
            }
        };
    }
}
