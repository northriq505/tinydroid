package tinydroid;

import android.content.pm.Signature;

/**
 * microG support (Tahap 7). Since fix5 the official microG Services
 * (GmsCore) and Companion are built in: they ride inside the program
 * (own.zip, tools/microg.sh, Apache-2.0, NOTICE part 4) and are
 * unpacked into /system/app on first start, so an app whose profile
 * turns microG on can sign in to a Google account with no separate
 * install, whichever Google/microG family name it asks for
 * (com.google.android.gms, app.morphe.android.gms,
 * app.revanced.android.gms and their gsf/vending kin). A microG the
 * user installed himself under a renamed package stays untouched
 * beside it; the built-in one answers first, so the behaviour is the
 * same on every machine. What Tinydroid adds, only for an app whose
 * profile turns microG on, is what a microG ROM adds: those packages
 * stay visible even when the app targets Android 11+ package
 * visibility, and microG presents Google's signing certificate, so
 * apps that verify Play services accept it. The certificate below is
 * Google's public Android signing certificate (SHA-1
 * 38918a453d07199354f8b19af05ec6562ced5788), the same one microG's
 * signature-spoofing support presents; it is a public certificate,
 * not a key, and grants nothing by itself. No proprietary Google
 * Play services code is included anywhere, and Tinydroid never sees
 * the password: sign-in happens in microG's own page.
 *
 * One app runs at a time, so microG's providers, services and
 * authenticator run in this process beside the app (Boot.beside,
 * Am, Accounts), with their data directories made first (Pm.dirs).
 */
final class Gms {
    static final String GMS = "com.google.android.gms", GSF = "com.google.android.gsf", VENDING = "com.android.vending";
    // Renamed microG builds (fix1): Morphe and ReVanced ship microG under
    // their own package names, and their apps look for those names, not
    // Google's. A family is a prefix; a role is gms, gsf or vending.
    // Whichever family is installed answers for whichever family an app
    // asks for, so Morphe finds an installed ReVanced microG (and the
    // other way round) without a second download. Presentation only:
    // no code is invented, the installed microG is what runs.
    private static final String[] FAMILY = { "com.google.android", "app.morphe.android", "app.revanced.android" };
    private static final String[] ROLE = { "gms", "gsf", "vending" };
    static final String[] ALL = build();
    private static String[] build() {
        java.util.ArrayList<String> l = new java.util.ArrayList<>();
        l.add(GMS); l.add(GSF); l.add(VENDING);
        for (String f : FAMILY) for (String r : ROLE) { String n = f + "." + r; if (!l.contains(n)) l.add(n); }
        return l.toArray(new String[0]);
    }
    /** The role of a microG package name, or null if it is not one. */
    static String role(String n) {
        if (n == null) return null;
        if (VENDING.equals(n)) return "vending";
        for (String f : FAMILY) for (String r : ROLE) if (n.equals(f + "." + r)) return r;
        return null;
    }
    static boolean pkg(String n) { return role(n) != null; }
    /** The profile of the running app asks for microG. */
    static boolean on() { return Prefs.gms(); }
    private static final java.util.HashMap<String, String> found = new java.util.HashMap<>();
    /** The microG of this role, whichever family it is: the built-in
        official one first (it is in /system/app and ALL names Google's
        first), else one the user installed under a renamed package.
        Remembered for this process: Apps.find walks what is installed,
        and asking it for every bind made Morphe's taps crawl. */
    static String installed(String role) {
        synchronized (found) {
            if (found.containsKey(role)) return found.get(role);
            String r = null;
            for (String n : ALL) if (role.equals(role(n))) { Apps.App a = Apps.find(n); if (a != null) { r = n; android.util.Log.w("tinydroid", "gms " + role + " present package=" + n + " version=" + a.version + (a.system ? " built-in" : " installed")); break; } }
            found.put(role, r);
            return r;
        }
    }
    /** microG itself is really installed, under any of its names. */
    static boolean installed() { return installed("gms") != null; }
    /** What stands behind this name: itself if installed, else the
        installed microG of the same role under another family name. */
    static String alias(String n) {
        String r = role(n);
        if (r == null) return null;
        return Apps.find(n) != null ? n : installed(r);
    }
    /** May this package present Google's signature to the running app?
        Yes whenever the profile turns microG on: Tinydroid carries a
        built-in GMS compatibility layer, so the packages, providers
        and service binds answer with no microG APK installed at all.
        The built-in microG stands behind the answers (its code, its
        account flow); the stub layer is only the fallback for a role
        or class the built-in build does not have. */
    static boolean spoof(String n) { return on() && pkg(n); }
    /** Is this authority one of microG's (gsf.gservices, gms.chimera,
        and their kin), under any family name? Returns the package the
        authority belongs to, or null. */
    static String providerPkg(String auth) {
        if (auth == null) return null;
        for (String n : ALL) if (auth.startsWith(n + ".")) return n;
        return null;
    }
    /** The same authority renamed into the family of wantPkg: an
        installed microG provider aliased to another family's name must
        be attached with the authority the caller asked for, not its
        own, or validateIncomingAuthority rejects the first query.
        Authorities that are not microG's are left alone; several
        authorities separated by ; are renamed one by one. */
    static String renameAuthority(String auth, String wantPkg) {
        if (auth == null || wantPkg == null) return auth;
        String wantRole = role(wantPkg);
        if (wantRole == null) return auth;
        String family = VENDING.equals(wantPkg) ? "com.google.android" : wantPkg.substring(0, wantPkg.length() - wantRole.length() - 1);
        StringBuilder out = new StringBuilder();
        for (String one : auth.split(";")) {
            if (out.length() > 0) out.append(';');
            String owner = providerPkg(one);
            String ownerRole = owner == null ? null : role(owner);
            out.append(ownerRole == null ? one : family + "." + ownerRole + one.substring(owner.length()));
        }
        return out.toString();
    }
    /** Account types microG adds accounts under, per family: Google's
        com.google, Morphe's app.morphe, ReVanced's app.revanced. */
    static boolean accountType(String t) { return "com.google".equals(t) || "app.morphe".equals(t) || "app.revanced".equals(t); }
    static final String[] ACCOUNT_TYPES = { "com.google", "app.morphe", "app.revanced" };
    /** The gms package of an account type's family. */
    static String accountPkg(String t) { return "app.morphe".equals(t) ? "app.morphe.android.gms" : "app.revanced".equals(t) ? "app.revanced.android.gms" : GMS; }
    /** Is this service action microG's, under any family name? */
    static boolean serviceAction(String act) {
        if (act == null) return false;
        if (act.startsWith("com.google.android.c2dm")) return true;
        for (String n : ALL) if (act.startsWith(n + ".")) return true;
        return false;
    }
    private static Signature google;
    static Signature google() {
        if (google == null) google = new Signature(CERT);
        return google;
    }
    // Google's public Android signing certificate, hex DER.
    private static final String CERT = "308204433082032ba003020102020900c2e08746644a308d300d06092a864886f70d01010405003074310b3009060355040613025553311330110603550408130a43616c69666f726e6961311630140603550407130d4d6f756e7461696e205669657731143012060355040a130b476f6f676c6520496e632e3110300e060355040b1307416e64726f69643110300e06035504031307416e64726f6964301e170d3038303832313233313333345a170d3336303130373233313333345a3074310b3009060355040613025553311330110603550408130a43616c69666f726e6961311630140603550407130d4d6f756e7461696e205669657731143012060355040a130b476f6f676c6520496e632e3110300e060355040b1307416e64726f69643110300e06035504031307416e64726f696430820120300d06092a864886f70d01010105000382010d00308201080282010100ab562e00d83ba208ae0a966f124e29da11f2ab56d08f58e2cca91303e9b754d372f640a71b1dcb130967624e4656a7776a92193db2e5bfb724a91e77188b0e6a47a43b33d9609b77183145ccdf7b2e586674c9e1565b1f4c6a5955bff251a63dabf9c55c27222252e875e4f8154a645f897168c0b1bfc612eabf785769bb34aa7984dc7e2ea2764cae8307d8c17154d7ee5f64a51a44a602c249054157dc02cd5f5c0e55fbef8519fbe327f0b1511692c5a06f19d18385f5c4dbc2d6b93f68cc2979c70e18ab93866b3bd5db8999552a0e3b4c99df58fb918bedc182ba35e003c1b4b10dd244a8ee24fffd333872ab5221985edab0fc0d0b145b6aa192858e79020103a381d93081d6301d0603551d0e04160414c77d8cc2211756259a7fd382df6be398e4d786a53081a60603551d2304819e30819b8014c77d8cc2211756259a7fd382df6be398e4d786a5a178a4763074310b3009060355040613025553311330110603550408130a43616c69666f726e6961311630140603550407130d4d6f756e7461696e205669657731143012060355040a130b476f6f676c6520496e632e3110300e060355040b1307416e64726f69643110300e06035504031307416e64726f6964820900c2e08746644a308d300c0603551d13040530030101ff300d06092a864886f70d010104050003820101006dd252ceef85302c360aaace939bcff2cca904bb5d7a1661f8ae46b2994204d0ff4a68c7ed1a531ec4595a623ce60763b167297a7ae35712c407f208f0cb109429124d7b106219c084ca3eb3f9ad5fb871ef92269a8be28bf16d44c8d9a08e6cb2f005bb3fe2cb96447e868e731076ad45b33f6009ea19c161e62641aa99271dfd5228c5c587875ddb7f452758d661f6cc0cccb7352e424cc4365c523532f7325137593c4ae341f4db41edda0d0b1071a7c440f0fe9ea01cb627ca674369d084bd2fd911ff06cdbf2cfa10dc0f893ae35762919048c7efc64c7144178342f70581c9de573af55b390dd7fdb9418631895d5f759f30112687ff621410c069308a";
}
