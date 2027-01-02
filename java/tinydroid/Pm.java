// Parts follow Android (Apache-2.0), see NOTICE
package tinydroid;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.*;
import android.net.Uri;
import android.os.Bundle;
import android.util.ArrayMap;
import android.util.ArraySet;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import static tinydroid.Sys.tr;

/** The package manager reads manifests straight from the APKs; there is no package database. */
public abstract class Pm extends IPackageManager.Stub {
    private static Pm me;
    static Pm get() { if (me == null) me = Sys.implement(Pm.class); return me; }

    static final int UID = 10085;
    /** (to read one takes long, and several may be read at the same time) */
    final java.util.Map<String, PackageParser.Package> pkgs = java.util.Collections.synchronizedMap(new ArrayMap<>());
    final PackageUserState st = new PackageUserState();
    final java.util.Map<ComponentName, Integer> enabled = java.util.Collections.synchronizedMap(new ArrayMap<>());
    PackageParser.Package app;
    long installed;

    /** The storage that all apps lie on, as every phone calls its own (StorageManager.UUID_DEFAULT). Some send it on as a text, and break off if there is none. */
    private static final java.util.UUID STORAGE = new java.util.UUID(0x412176649172527aL, 0xb3d5edabb50a7d69L);
    static final String[] FEATURES = { "android.hardware.touchscreen", "android.hardware.touchscreen.multitouch", "android.hardware.touchscreen.multitouch.distinct", "android.hardware.faketouch", "android.hardware.screen.portrait", "android.hardware.screen.landscape", "android.hardware.wifi", "android.hardware.ram.low", "android.hardware.audio.output", "android.hardware.microphone", "android.software.input_methods", "android.software.print" };

    PackageParser.Package install(String path) throws Exception {
        PackageParser.Package p = read(path);
        Sys.setPackage(p.packageName, Bundles.base(path));
        granted.addAll(grants(p.packageName));
        installed = new File(path).lastModified();
        return app = p;
    }
    /** An app as it is known to itself, and to the tests that are an app of their own. */
    PackageParser.Package read(String path) throws Exception {
        PackageParser pp = new PackageParser();
        pp.setCallback(new PackageParser.Callback() {
            public boolean hasFeature(String f) { return hasSystemFeature(f, 0); }
            public String[] getOverlayPaths(String t, String p) { return null; }
            public String[] getOverlayApks(String t) { return null; }
        });
        PackageParser.Package p = pp.parsePackage(new File(path), 0);
        sign(p, path);
        ApplicationInfo a = p.applicationInfo;
        String data = "/data/user/0/" + p.packageName, libs = "/data/app-lib/" + p.packageName;
        new File(libs).mkdirs();
        a.uid = UID;
        // an app sees itself where every phone would have it
        if (!path.startsWith("/system/")) {
            String to = "/data/app/" + p.packageName + "-1";
            boolean one = p.baseCodePath.equals(path);
            Sys.named(to + "/lib/arm64", libs); Sys.named(one ? to + "/base.apk" : to, path);
            libs = to + "/lib/arm64";
            if (p.splitCodePaths != null) for (int i = 0; i < p.splitCodePaths.length; i++) p.splitCodePaths[i] = to + p.splitCodePaths[i].substring(path.length());
            p.codePath = to; p.baseCodePath = one ? to + "/base.apk" : to + p.baseCodePath.substring(path.length());
        }
        a.sourceDir = a.publicSourceDir = p.baseCodePath;
        a.setCodePath(p.codePath); a.setBaseCodePath(p.baseCodePath); a.setResourcePath(p.codePath); a.setBaseResourcePath(p.baseCodePath);
        a.splitSourceDirs = a.splitPublicSourceDirs = p.splitCodePaths;
        a.nativeLibraryDir = libs; a.nativeLibraryRootDir = libs.endsWith("/arm64") ? libs.substring(0, libs.length() - 6) : libs;
        a.primaryCpuAbi = "arm64-v8a";
        if (a.processName == null) a.processName = p.packageName;
        for (PackageParser.Activity x : p.activities) if (x.info.processName == null) x.info.processName = a.processName;
        for (PackageParser.Activity x : p.receivers) if (x.info.processName == null) x.info.processName = a.processName;
        for (PackageParser.Service x : p.services) if (x.info.processName == null) x.info.processName = a.processName;
        for (PackageParser.Provider x : p.providers) if (x.info.processName == null) x.info.processName = a.processName;
        a.flags |= ApplicationInfo.FLAG_INSTALLED;
        if ((a.targetSdkVersion < 28 || wants(p.usesLibraries) || wants(p.usesOptionalLibraries)) && new File(HTTP_JAR).exists()) {
            p.usesLibraryFiles = new String[] { HTTP_JAR };
            p.usesLibraryInfos = new ArrayList<>(java.util.Arrays.asList(new SharedLibraryInfo(HTTP_JAR, null, null, HTTP, SharedLibraryInfo.VERSION_UNDEFINED, SharedLibraryInfo.TYPE_BUILTIN, new VersionedPackage("android", 0L), null, null)));
        }
        a.seInfo = "default"; a.storageUuid = STORAGE;
        a.initForUser(0);
        dirs(a);
        for (PackageParser.Instrumentation x : p.instrumentation) {
            InstrumentationInfo i = x.info;
            i.sourceDir = a.sourceDir; i.publicSourceDir = a.publicSourceDir; i.splitNames = p.splitNames; i.splitSourceDirs = a.splitSourceDirs; i.splitPublicSourceDirs = a.splitPublicSourceDirs;
            i.dataDir = a.dataDir; i.deviceProtectedDataDir = a.deviceProtectedDataDir; i.credentialProtectedDataDir = a.credentialProtectedDataDir; i.primaryCpuAbi = a.primaryCpuAbi; i.nativeLibraryDir = a.nativeLibraryDir;
        }
        // libraries that the app wants to stay in its archive are nowhere else: what loads one of them by both names would have it twice
        boolean stay = (a.flags & ApplicationInfo.FLAG_EXTRACT_NATIVE_LIBS) == 0;
        for (String s : Bundles.parts(path)) Sys.libs(s, a.nativeLibraryDir, !stay ? null : s.length() > path.length() ? a.sourceDir.substring(0, a.sourceDir.lastIndexOf('/')) + s.substring(path.length()) : a.sourceDir);
        pkgs.put(p.packageName, p);
        return p;
    }

    /** The HTTP client that was part of Android once: old apps have it, others have to ask. */
    static final String HTTP = "org.apache.http.legacy", HTTP_JAR = "/system/framework/" + HTTP + ".jar";
    private static boolean wants(ArrayList<String> l) { return l != null && l.contains(HTTP); }
    public String[] getSystemSharedLibraryNames() { return new String[] { HTTP }; }
    static void sign(PackageParser.Package p, String path) {
        byte[][] c = Sys.certs(Bundles.base(path));
        if (c == null) return;
        Signature[] s = new Signature[c.length - 1];
        for (int i = 0; i < s.length; i++) s[i] = new Signature(c[i + 1]);
        p.mSigningDetails = new PackageParser.SigningDetails(s, c[0][0], null, null);
    }
    /** Only a home screen gets to see what else is installed. */
    boolean home() { if (app != null) for (PackageParser.Activity a : app.activities) for (IntentFilter f : a.intents) if (f.hasCategory(Intent.CATEGORY_HOME)) return true; return false; }
    /** Libraries that only games come with: their engines */
    private static final String[] ENGINES = { "unity", "il2cpp", "cocos2dcpp", "cocos2djs", "cocos2dlua", "cocos", "gdx", "godot_android", "UE4", "Unreal", "love", "SDL", "SDL2", "SDL3", "yoyo", "corona", "renpython", "minetest", "luanti", "allegro", "openmw" };
    /** Is it a game? It says so itself, or one sees what it is made with. */
    boolean game() {
        ApplicationInfo a = app.applicationInfo;
        if (a.category == ApplicationInfo.CATEGORY_GAME || (a.flags & ApplicationInfo.FLAG_IS_GAME) != 0) return true;
        if (a.category != ApplicationInfo.CATEGORY_UNDEFINED) return false;
        for (String e : ENGINES) if (has("lib" + e + ".so")) return true;
        return false;
    }
    /** Made with a toolkit that draws whole apps with OpenGL: that they do so says nothing about what they are. */
    boolean toolkit() {
        for (String n : made()) if (n.equals("libflutter.so") || n.startsWith("libQt5Core") || n.startsWith("libQt6Core")) return true;
        return false;
    }
    boolean unity() { return has("libunity.so"); }
    private String[] made;
    /** The libraries that it brings, in its archives */
    private String[] made() { if (made == null) { ApplicationInfo a = app.applicationInfo; made = Sys.libs(a.splitSourceDirs == null ? a.sourceDir : a.sourceDir + ":" + String.join(":", a.splitSourceDirs)); } return made; }
    private boolean has(String lib) { for (String n : made()) if (n.equals(lib)) return true; return false; }
    /** Others see it if they are stores and the like, which ask for that, or so old that nobody had to ask. */
    boolean sees() { return app != null && (app.applicationInfo.targetSdkVersion < 30 || app.requestedPermissions.contains("android.permission.QUERY_ALL_PACKAGES") || home()); }
    /** This package, for this app: microG's packages stay visible to an app
        whose profile turns microG on (Tahap 7), as on a microG ROM, even
        when the app targets Android 11 package visibility. */
    boolean seesPkg(String n) { return sees() || Gms.on() && Gms.pkg(n); }
    /** Something happened to this app. */
    void changed(String n) { if (app == null || !n.equals(app.packageName)) pkgs.remove(n); }
    /** Where the files of another app lie: on a phone none of these is missing, and apps that list what is installed make a File of each */
    static void place(ApplicationInfo a, String file) {
        a.sourceDir = a.publicSourceDir = file;
        a.nativeLibraryRootDir = file.startsWith("/system/") ? "/system/lib/" + a.packageName : "/data/app-lib/" + a.packageName; a.nativeLibraryDir = a.nativeLibraryRootDir;
        a.primaryCpuAbi = "arm64-v8a"; a.seInfo = "default"; a.storageUuid = STORAGE;
        a.initForUser(0);
        dirs(a);
    }
    /** The data directories of a package, made before any of its code
        runs. On a phone the installer makes them; here a package can be
        presented under another name (a microG role or family nobody
        installed, fix5) or run beside the app (its provider, service
        or page), and then nobody had made them: microG's gservices
        provider crashed Morphe with SQLiteCantOpenDatabaseException
        because /data/user/0/app.morphe.android.gsf/databases did not
        exist. Making them is idempotent and touches no existing data. */
    static void dirs(ApplicationInfo a) {
        if (a == null) return;
        if (a.dataDir == null) a.initForUser(0);
        for (String root : new String[] { a.dataDir, a.deviceProtectedDataDir, a.credentialProtectedDataDir }) {
            if (root == null) continue;
            for (String s : new String[] { "", "/files", "/cache", "/code_cache", "/databases", "/shared_prefs", "/no_backup" }) new File(root + s).mkdirs();
        }
    }
    PackageParser.Package pkg(String n) {
        PackageParser.Package p = pkgs.get(n);
        if (p == null && n != null && !"android".equals(n) && seesPkg(n)) { Apps.App a = Apps.find(n); if (a != null) try { p = new PackageParser().parsePackage(new File(a.file), 0); sign(p, a.file); p.applicationInfo.flags |= ApplicationInfo.FLAG_INSTALLED | (a.system ? ApplicationInfo.FLAG_SYSTEM : 0); if (p.applicationInfo.processName == null) p.applicationInfo.processName = n; p.applicationInfo.uid = Gms.spoof(n) ? UID : UID + 1; p.applicationInfo.splitSourceDirs = p.applicationInfo.splitPublicSourceDirs = p.splitCodePaths; place(p.applicationInfo, p.baseCodePath); pkgs.put(n, p); } catch (Exception e) { return null; } }
        if (p == null && Gms.spoof(n)) {
            // microG is installed under some name, but not this one: an
            // app that looks for its own family's name (Morphe looks for
            // app.morphe.android.gms) or for a Companion/GSF that is not
            // installed finds the installed microG presented under the
            // asked-for name, with Google's signature and the installed
            // build's version. Presentation only; the installed microG
            // is what runs, and installing this name for real replaces it.
            String behind = Gms.alias(n);
            Apps.App real = behind == null ? null : Apps.find(behind);
            if (real == null) { String g = Gms.installed("gms"); real = g == null ? null : Apps.find(g); }
            p = new PackageParser.Package(n);
            // with nothing installed the stub layer presents a
            // current Play-services-scale version, so version gates
            // pass signed-out; an installed microG presents its own
            p.mVersionCode = real == null ? 255070366 : real.code; p.mVersionName = real == null ? "25.50.70" : real.version;
            ApplicationInfo ai = p.applicationInfo;
            ai.packageName = n; ai.processName = n; ai.uid = UID; ai.targetSdkVersion = 30; ai.minSdkVersion = 21;
            ai.nonLocalizedLabel = "vending".equals(Gms.role(n)) ? "microG Companion" : "gsf".equals(Gms.role(n)) ? "Google Services Framework" : "microG Services";
            ai.flags |= ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED | ApplicationInfo.FLAG_HAS_CODE;
            ai.enabled = true;
            p.mSigningDetails = new PackageParser.SigningDetails(new Signature[] { Gms.google() }, 3, null, null);
            // With no microG installed the stub still needs a
            // source that exists: ActivityThread creates the service
            // with a package context from sourceDir, and a made-up
            // /system/app/<pkg>.apk left its resources null, which
            // crashed handleCreateService on Resources.getLoaders()
            // (Morphe, Tahap 7 fix1). The framework resources are real,
            // and the stub classes live in Tinydroid's own dex on the
            // boot classpath, so service/provider creation and
            // createPackageContext all get a valid context.
            place(ai, real == null ? "/system/framework/framework-res.apk" : real.file);
            if (real == null) {
                ai.theme = android.R.style.Theme_DeviceDefault;
                ai.nativeLibraryRootDir = ai.nativeLibraryDir = "/system/lib64";
                ai.splitSourceDirs = ai.splitPublicSourceDirs = null;
            }
            if (behind != null && !behind.equals(n)) {
                // the installed build's own Application class, splits,
                // native libraries and data directories, so its
                // services/providers run as itself even when asked for
                // under another family's name
                PackageParser.Package rp = pkg(behind);
                if (rp != null) {
                    ai.className = rp.applicationInfo.className; ai.metaData = rp.applicationInfo.metaData; ai.theme = rp.applicationInfo.theme; ai.icon = rp.applicationInfo.icon;
                    ai.splitSourceDirs = rp.applicationInfo.splitSourceDirs; ai.splitPublicSourceDirs = rp.applicationInfo.splitPublicSourceDirs;
                    ai.nativeLibraryDir = rp.applicationInfo.nativeLibraryDir; ai.nativeLibraryRootDir = rp.applicationInfo.nativeLibraryRootDir;
                    p.splitCodePaths = rp.splitCodePaths; p.splitNames = rp.splitNames;
                }
                ai.dataDir = "/data/user/0/" + behind;
                ai.credentialProtectedDataDir = ai.dataDir;
                ai.deviceProtectedDataDir = "/data/user_de/0/" + behind;
            }
            // a presented role/family (gsf or vending nobody installed,
            // another family's name) has its own dataDir from place();
            // it must exist with its subdirectories before the real
            // microG provider/service code runs under that name
            dirs(ai);
            pkgs.put(n, p);
        }
        if (p == null && "android".equals(n)) {
            try {
                p = new PackageParser().parsePackage(new File("/system/framework/framework-res.apk"), 0);
                p.applicationInfo.uid = 1000;
                p.mSigningDetails = new PackageParser.SigningDetails(new Signature[] { new Signature(android.util.Base64.decode(PLATFORM, 0)) }, 3, null, null);
                p.applicationInfo.flags |= ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
                p.applicationInfo.processName = "system";
                place(p.applicationInfo, p.baseCodePath);
                pkgs.put(n, p);
            } catch (Exception e) { android.util.Log.w("tinydroid", "framework-res", e); }
        }
        return p;
    }
    /** Who has signed the platform: a certificate that is good for nothing else. Apps that list what is installed take each one apart. */
    private static final String PLATFORM = "MIIBWzCCAQCgAwIBAgIBATAKBggqhkjOPQQDAjAdMRswGQYDVQQDDBJUaW55ZHJvaWQgcGxhdGZvcm0wIBcNMjYxMjI4MDI1MTU1WhgPMjA2NjEyMTgwMjUxNTVaMB0xGzAZBgNVBAMMElRpbnlkcm9pZCBwbGF0Zm9ybTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABHWcTuqAhlFfK48vHnQ/un8+AuN3o+vXFI9VKSxFTNFX5kTi+o8ZSaqfn2ciRp662JZlq/pILQlTM6gIPL0n2rijLzAtMAwGA1UdEwQFMAMBAf8wHQYDVR0OBBYEFJg346cMRjH6OWhFXLMyof/eoVegMAoGCCqGSM49BAMCA0kAMEYCIQC22kVS+trPgn1BnypJH82Lu5Ne3wwlxRa9mUvJEfrmRAIhAPGNV+avyVPfi3pKnWieLeyaln3Jdu1Rh36vihbSnQsh";
    static final int DANGER = PermissionInfo.PROTECTION_DANGEROUS;
    static final ArraySet<String> granted = new ArraySet<>();
    /** What somebody has allowed an app with `pm grant`: a file for each app that has any. */
    static final File GRANTS = new File("/data/system/grants");
    static java.util.Set<String> grants(String pkg) { ArraySet<String> s = new ArraySet<>(); File f = new File(GRANTS, pkg); if (f.exists()) try { for (String x : Apps.read(f).split("\n")) if (!x.isEmpty()) s.add(x); } catch (java.io.IOException e) { } return s; }
    /** To read them, change something and write them back is one thing: two who do so at the same time would each lose what the other one has said. */
    static void grants(String pkg, java.util.function.Consumer<java.util.Set<String>> c) { synchronized (GRANTS) { java.util.Set<String> s = grants(pkg); c.accept(s); grants(pkg, s); } }
    private static void grants(String pkg, java.util.Set<String> s) { File f = new File(GRANTS, pkg); if (s.isEmpty()) f.delete(); else Apps.write(f, String.join("\n", s).getBytes()); }
    /** Install-time permissions are granted; the ones that need a dialog are not, until asked for. */
    static boolean dangerous(String p) {
        switch (p.startsWith("android.permission.") ? p.substring(19) : "") {
            case "READ_CONTACTS": case "WRITE_CONTACTS": case "GET_ACCOUNTS": case "READ_CALENDAR": case "WRITE_CALENDAR": case "SEND_SMS": case "RECEIVE_SMS": case "READ_SMS": case "ACCESS_FINE_LOCATION": case "ACCESS_COARSE_LOCATION": case "ACCESS_BACKGROUND_LOCATION": case "READ_CALL_LOG": case "WRITE_CALL_LOG": case "PROCESS_OUTGOING_CALLS": case "READ_PHONE_STATE": case "READ_PHONE_NUMBERS": case "CALL_PHONE": case "ANSWER_PHONE_CALLS": case "RECORD_AUDIO": case "ACTIVITY_RECOGNITION": case "CAMERA": case "BODY_SENSORS": return true;
            case "READ_EXTERNAL_STORAGE": case "WRITE_EXTERNAL_STORAGE": case "ACCESS_MEDIA_LOCATION": return true;
            case "SYSTEM_ALERT_WINDOW": case "WRITE_SETTINGS": case "PACKAGE_USAGE_STATS": case "REQUEST_INSTALL_PACKAGES": return true;
        }
        return false;
    }
    /** What a package says about a permission that it has made */
    static PermissionInfo permission(PackageParser.Package p, String n) { if (p != null) for (PackageParser.Permission x : p.permissions) if (x.info.name.equals(n)) return x.info; return null; }
    /** Permissions microG's own code checks before it will answer an
        account or Google-package call (fix6): its AccountContentProvider
        refuses with "missing google package permission or GET_ACCOUNTS"
        unless the caller holds one of these. On a microG ROM the
        running app and the presented microG packages hold them; here
        that is true only while the profile turns microG on, and only
        for the running app or a presented microG package -- an app
        with microG off gains nothing. */
    private static boolean gmsPerm(String name) {
        if (name == null) return false;
        switch (name) {
            case "android.permission.GET_ACCOUNTS": case "android.permission.MANAGE_ACCOUNTS":
            case "android.permission.AUTHENTICATE_ACCOUNTS": case "android.permission.USE_CREDENTIALS":
            case "android.permission.FAKE_PACKAGE_SIGNATURE": return true;
        }
        for (String p : new String[] { "com.google.android.gms.permission.", "com.google.android.googleapps.permission.",
                "com.google.android.providers.gsf.permission.", "com.google.android.c2dm.permission.",
                "org.microg.gms.permission.", "app.morphe.android.gms.permission.", "app.revanced.android.gms.permission." })
            if (name.startsWith(p)) return true;
        return false;
    }
    private static final java.util.Set<String> gmsPermLog = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    int perm(String name, String pkg) {
        // microG's self-check and account gate (fix6): signature
        // spoofing, GET_ACCOUNTS and the google-package permissions
        // are granted to microG's own packages and to the running app
        // when its profile turns microG on
        if (Gms.on() && gmsPerm(name) && (Gms.pkg(pkg) || app != null && app.packageName.equals(pkg))) {
            if (gmsPermLog.add(name + " " + pkg)) android.util.Log.w("tinydroid", "gms permission grant perm=" + name + " package=" + pkg);
            return 0;
        }
        PackageParser.Package p = pkg(pkg);
        if (p == null) return -1;
        if ("android".equals(pkg) || p == app && Probe.may(name)) return 0;
        // the shared storage is open to every app that asks for it
        if (dangerous(name) && !name.endsWith("_EXTERNAL_STORAGE") && !name.endsWith("MEDIA_LOCATION")) return granted.contains(name) ? 0 : -1;
        return p.requestedPermissions.contains(name) ? 0 : -1;
    }
    public int checkPermission(String perm, String pkg, int user) { return perm(perm, pkg); }
    public int checkUidPermission(String perm, int uid) {
        if (uid == 1000) return 0;
        if (app == null) return -1;
        // the one process is the app and, with microG on, the presented
        // microG packages too (fix6): a uid check for a google-package
        // permission must answer as either of them would
        if ((uid == UID || uid == UID + 1) && Gms.on() && gmsPerm(perm)) return perm(perm, app.packageName);
        return uid == UID ? perm(perm, app.packageName) : -1;
    }

    public ApplicationInfo getApplicationInfo(String n, int flags, int user) {
        PackageParser.Package p = pkg(n);
        return p == null ? null : PackageParser.generateApplicationInfo(p, flags | 0x2000 /* disabled until used */, st, 0);
    }
    public PackageInfo getPackageInfo(String n, int flags, int user) {
        PackageParser.Package p = pkg(n);
        if (p == null) return null;
        ArraySet<String> g = new ArraySet<>();
        if ((flags & 0x1000) != 0) for (String s : p.requestedPermissions) if (perm(s, n) == 0) g.add(s);
        // as long as nobody says so, it does not matter whether a component could run before the user unlocks the phone
        if ((flags & (PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE)) == 0) flags |= PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
        PackageInfo pi = PackageParser.generatePackageInfo(p, null, flags, installed, installed, g, st, 0);
        if (pi != null && Gms.spoof(n)) {
            // signature spoofing for microG (Tahap 7): present Google's
            // certificate, as a microG ROM's PackageManager does
            if (pi.signatures != null) pi.signatures = new Signature[] { Gms.google() };
            if (pi.signingInfo != null) pi.signingInfo = new SigningInfo(new PackageParser.SigningDetails(new Signature[] { Gms.google() }, 3, null, null));
        }
        return pi;
    }
    public PackageInfo getPackageInfoVersioned(VersionedPackage v, int flags, int user) { return getPackageInfo(v.getPackageName(), flags, user); }
    /** The groups of Linux that come with permissions: the one that may open sockets (AID_INET) */
    public int[] getPackageGids(String n, int flags, int user) { return pkg(n) == null ? null : perm(android.Manifest.permission.INTERNET, n) == 0 ? new int[] { 3003 } : new int[0]; }
    /** Who has at least one of these. Unless the caller wants to know all that they have asked for, he hears which. */
    public ParceledListSlice getPackagesHoldingPermissions(String[] some, int flags, int user) {
        ArrayList<PackageInfo> l = new ArrayList<>();
        for (Object o : getInstalledPackages(flags, user).getList()) {
            PackageInfo p = (PackageInfo) o;
            ArrayList<String> has = new ArrayList<>();
            for (String s : some) if (perm(s, p.packageName) == 0) has.add(s);
            if (has.isEmpty()) continue;
            if ((flags & PackageManager.GET_PERMISSIONS) == 0) p.requestedPermissions = has.toArray(new String[0]);
            l.add(p);
        }
        return new ParceledListSlice<>(l);
    }
    public InstrumentationInfo getInstrumentationInfo(ComponentName n, int flags) {
        PackageParser.Package p = pkg(n.getPackageName());
        if (p != null) for (PackageParser.Instrumentation i : p.instrumentation) if (i.info.name.equals(n.getClassName())) return PackageParser.generateInstrumentationInfo(i, flags);
        return null;
    }
    public ParceledListSlice queryInstrumentation(String target, int flags) {
        ArrayList<InstrumentationInfo> l = new ArrayList<>();
        if (app != null) for (PackageParser.Instrumentation i : app.instrumentation) if (target == null || target.equals(i.info.targetPackage)) l.add(PackageParser.generateInstrumentationInfo(i, flags));
        return new ParceledListSlice<>(l);
    }
    public int getPackageUid(String n, int flags, int user) { return pkg(n) == null ? -1 : "android".equals(n) ? 1000 : UID; }
    /** The packages of a uid. Everything runs in one process under one
        uid; with microG on, that process is also the presented microG
        packages (their providers, services and authenticator run beside
        the app), so the uid is related to them as well. microG checks
        exactly this before answering a call and crashed Morphe in fix5
        with "UID [10085] is not related to packageName
        [app.morphe.android.gms]" because only the running app was
        named. With microG off nothing is added, and no other app's
        package is ever claimed. */
    /** The packages of this process, the app first. With microG on the
        presented microG packages run in this process beside the app,
        so they belong in its pkgList too (Am.proc, Realm.info): microG
        0.3.19 PackageUtils.getAndCheckPackage asks
        packageFromProcessId first and only falls back to
        getPackagesForUid when the process names more than one
        package. Fix6 named them for the uid but left the process
        naming the app alone, so microG took the app as the answer
        and crashed Morphe again with the same "UID [10085] is not
        related to packageName [app.morphe.android.gms] (seems to be
        app.morphe.android.youtube)". With microG off the process is
        the app alone, exactly as before. */
    String[] processPackages() {
        if (app == null) return new String[0];
        if (!Gms.on()) return new String[] { app.packageName };
        java.util.ArrayList<String> l = new java.util.ArrayList<>();
        l.add(app.packageName);
        for (String n : Gms.ALL) if (!l.contains(n)) l.add(n);
        if (gmsPermLog.add("process")) android.util.Log.w("tinydroid", "gms process packages first=" + l.get(0) + " packages=" + l.size() + " related=" + (l.size() - 1) + " microG packages");
        return l.toArray(new String[0]);
    }
    public String[] getPackagesForUid(int uid) {
        if (uid == 1000) return new String[] { "android" };
        if (app == null || uid != UID && uid != UID + 1) return null;
        if (!Gms.on()) return uid == UID ? new String[] { app.packageName } : null;
        String[] l = processPackages();
        if (gmsPermLog.add("uid " + uid)) android.util.Log.w("tinydroid", "gms uid packages uid=" + uid + " first=" + l[0] + " packages=" + l.length + " related=" + (l.length - 1) + " microG packages");
        return l;
    }
    // whoever gives a list gets as many answers
    public String[] getNamesForUids(int[] u) { String[] r = new String[u.length]; for (int i = 0; i < r.length; i++) r[i] = getNameForUid(u[i]); return r; }
    public String[] currentToCanonicalPackageNames(String[] n) { return n.clone(); }
    public String[] canonicalToCurrentPackageNames(String[] n) { return n.clone(); }
    public String getNameForUid(int uid) {
        String[] p = getPackagesForUid(uid);
        String n = p == null ? null : p[0];
        // the first package stays the app: microG's
        // firstPackageFromUserId and getCallingPackage fall back to it
        if (Gms.on() && n != null && gmsPermLog.add("name " + uid)) android.util.Log.w("tinydroid", "gms name for uid uid=" + uid + " name=" + n);
        return n;
    }
    /** What is remembered about an app, without reading its manifest; who signed it only if that is asked. */
    private static PackageInfo brief(Apps.App a, int flags) {
        PackageInfo p = new PackageInfo();
        p.packageName = a.pkg; p.versionName = a.version; p.versionCode = a.code; p.applicationInfo = Apps.info(a).applicationInfo; p.firstInstallTime = p.lastUpdateTime = a.time;
        if ((flags & (PackageManager.GET_SIGNATURES | PackageManager.GET_SIGNING_CERTIFICATES)) != 0) {
            PackageParser.Package q = new PackageParser.Package(a.pkg);
            sign(q, a.file);
            if (Gms.spoof(a.pkg)) { if ((flags & PackageManager.GET_SIGNATURES) != 0) p.signatures = new Signature[] { Gms.google() }; if ((flags & PackageManager.GET_SIGNING_CERTIFICATES) != 0) p.signingInfo = new SigningInfo(new PackageParser.SigningDetails(new Signature[] { Gms.google() }, 3, null, null)); }
            else if (q.mSigningDetails.signatures != null) { if ((flags & PackageManager.GET_SIGNATURES) != 0) p.signatures = q.mSigningDetails.signatures.clone(); if ((flags & PackageManager.GET_SIGNING_CERTIFICATES) != 0) p.signingInfo = new SigningInfo(q.mSigningDetails); }
        }
        return p;
    }
    public ParceledListSlice getInstalledPackages(int flags, int user) { ArrayList<PackageInfo> l = new ArrayList<>(); if (app != null) l.add(getPackageInfo(app.packageName, flags, 0)); if (sees()) { for (Apps.App a : Apps.list()) if (!a.pkg.equals(app.packageName)) l.add(brief(a, flags)); if (Gms.on()) for (String n : Gms.ALL) if (Apps.find(n) == null && !n.equals(app.packageName)) { PackageInfo pi = getPackageInfo(n, flags, 0); if (pi != null) l.add(pi); } } else if (Gms.on()) for (String n : Gms.ALL) { PackageInfo pi = getPackageInfo(n, flags, 0); if (pi != null && !n.equals(app.packageName)) l.add(pi); } l.add(getPackageInfo("android", flags, 0)); return new ParceledListSlice<>(l); }
    public ParceledListSlice getInstalledApplications(int flags, int user) { ArrayList<ApplicationInfo> l = new ArrayList<>(); if (app != null) l.add(getApplicationInfo(app.packageName, flags, 0)); if (sees()) for (Apps.App a : Apps.list()) if (!a.pkg.equals(app.packageName)) l.add(Apps.info(a).applicationInfo); if (Gms.on()) for (String n : Gms.ALL) if (Apps.find(n) == null && (app == null || !n.equals(app.packageName))) { ApplicationInfo ai = getApplicationInfo(n, flags, 0); if (ai != null) l.add(ai); } l.add(getApplicationInfo("android", flags, 0)); return new ParceledListSlice<>(l); }
    /** With a SIM card this is a phone, without one a tablet: apps that want a number ask for it. */
    private static final String[] PHONE = { "android.hardware.telephony", "android.hardware.telephony.gsm" };
    private static boolean phone() { return "READY".equals(android.os.SystemProperties.get("gsm.sim.state")); }
    /** The webcam of the computer, when there is one (Tahap 4b): a back camera, no flash, no front camera. */
    private static final String[] CAMERA = { "android.hardware.camera.any", "android.hardware.camera" };
    public boolean hasSystemFeature(String f, int v) { for (String s : FEATURES) if (s.equals(f)) return true; return (PHONE[0].equals(f) || PHONE[1].equals(f)) && phone() || (CAMERA[0].equals(f) || CAMERA[1].equals(f)) && Cam.has() || f.equals(PackageManager.FEATURE_WEBVIEW) && WebEngine.able(); }
    public ParceledListSlice getSystemAvailableFeatures() {
        ArrayList<FeatureInfo> l = new ArrayList<>();
        ArrayList<String> n = new ArrayList<>(Arrays.asList(FEATURES));
        if (phone()) Collections.addAll(n, PHONE);
        if (Cam.has()) Collections.addAll(n, CAMERA);
        if (WebEngine.able()) n.add(PackageManager.FEATURE_WEBVIEW);
        for (String s : n) { FeatureInfo f = new FeatureInfo(); f.name = s; l.add(f); }
        FeatureInfo gl = new FeatureInfo(); gl.reqGlEsVersion = 0x30000; l.add(gl);
        return new ParceledListSlice<>(l);
    }
    /** Code is interpreted from the file that it is in, there is nothing to prepare. */
    public void registerDexModule(String pkg, String path, boolean shared, android.content.pm.IDexModuleRegisterCallback cb) { if (cb != null) try { cb.onDexModuleRegistered(path, true, "Dex module registered successfully"); } catch (android.os.RemoteException e) { } }
    public boolean isPackageAvailable(String n, int user) { return pkg(n) != null; }
    public int checkSignatures(String a, String b) { return !there(a) || !there(b) ? PackageManager.SIGNATURE_UNKNOWN_PACKAGE : a.equals(b) || Gms.spoof(a) && Gms.spoof(b) ? PackageManager.SIGNATURE_MATCH : PackageManager.SIGNATURE_NO_MATCH; }
    public int checkUidSignatures(int a, int b) { return a == b || Gms.on() && (a == UID || a == UID + 1) && (b == UID || b == UID + 1) ? 0 : -3; }
    private static boolean signed(PackageParser.Package p, byte[] cert, int type) { return p != null && (type == PackageManager.CERT_INPUT_RAW_X509 ? p.mSigningDetails.hasCertificate(cert) : type == PackageManager.CERT_INPUT_SHA256 && p.mSigningDetails.hasSha256Certificate(cert)); }
    public boolean hasSigningCertificate(String n, byte[] cert, int type) {
        if (Gms.spoof(n) && cert != null) {
            byte[] g = Gms.google().toByteArray();
            try {
                if (type == PackageManager.CERT_INPUT_RAW_X509 && java.util.Arrays.equals(cert, g)) return true;
                if (type == PackageManager.CERT_INPUT_SHA256 && java.util.Arrays.equals(cert, java.security.MessageDigest.getInstance("SHA-256").digest(g))) return true;
            } catch (java.security.GeneralSecurityException e) { }
        }
        return signed(pkg(n), cert, type);
    }
    public boolean hasUidSigningCertificate(int uid, byte[] cert, int type) {
        String[] n = getPackagesForUid(uid);
        if (n == null) return false;
        // the uid is the app and, with microG on, the presented microG
        // packages presenting Google's certificate (fix6)
        for (String p : n) if (hasSigningCertificate(p, cert, type)) return true;
        return false;
    }
    /** Does the app that asks know this package? */
    private boolean there(String n) { return "android".equals(n) || app != null && app.packageName.equals(n) || seesPkg(n) && (Apps.find(n) != null || Gms.spoof(n)); }
    public String getInstallerPackageName(String n) {
        // (stores ask about one app after the other, and to look for one takes a file for each that is installed: once is enough)
        Apps.App a = sees() || app != null && app.packageName.equals(n) ? Apps.find(n) : null;
        if (a == null && !there(n)) throw new IllegalArgumentException("Unknown package: " + n);
        // a presented microG package was not installed by anybody the
        // app could name; on a microG ROM it sits in the system image
        if (a == null && Gms.spoof(n)) return "android";
        return a == null ? null : Apps.from(a);
    }
    public InstallSourceInfo getInstallSourceInfo(String n) { try { String f = getInstallerPackageName(n); return new InstallSourceInfo(f, null, null, f); } catch (IllegalArgumentException e) { return null; } }
    public IPackageInstaller getPackageInstaller() { return Installer.get(); }
    /** Every time somebody is asked, so nobody has to allow it beforehand. */
    /** Whoever wants to install something is asked each time, so an app may try unless somebody has said no on its page. */
    public boolean canRequestPackageInstalls(String n, int user) { return app != null && app.requestedPermissions.contains("android.permission.REQUEST_INSTALL_PACKAGES") && Ops.get().mode(android.app.AppOpsManager.OP_REQUEST_INSTALL_PACKAGES, app.packageName) != android.app.AppOpsManager.MODE_ERRORED; }
    public int getInstallLocation() { return 0; }
    public String getServicesSystemSharedLibraryPackageName() { return "android"; }
    public String getSharedSystemSharedLibraryPackageName() { return "android"; }
    public String getPermissionControllerPackageName() { return "com.android.permissioncontroller"; }
    public List<ModuleInfo> getInstalledModules(int f) { return new ArrayList<>(); }

    private boolean on(ComponentInfo c) {
        Integer s = enabled.get(new ComponentName(c.packageName, c.name));
        return s == null || s == 0 ? c.enabled : s == 1;
    }
    public int getComponentEnabledSetting(ComponentName c, int user) { if (c != null && !there(c.getPackageName())) throw new IllegalArgumentException("Unknown component: " + c); Integer s = enabled.get(c); return s == null ? 0 : s; }
    /** Downloads, contacts, calendar and the like are packages on a phone and part of the system here: apps ask whether somebody has switched them off before they use them. */
    public int getApplicationEnabledSetting(String n, int user) { if (!there(n) && (n == null || !n.startsWith("com.android.providers."))) throw new IllegalArgumentException("Unknown package: " + n); return PackageManager.COMPONENT_ENABLED_STATE_DEFAULT; }
    public void setComponentEnabledSetting(ComponentName c, int s, int flags, int user) { enabled.put(c, s); }
    public ActivityInfo getActivityInfo(ComponentName c, int flags, int user) {
        if (Store.ours(c.getClassName())) return Store.screen(c.getClassName());
        PackageParser.Package p = pkg(c.getPackageName());
        if (p != null) for (PackageParser.Activity a : p.activities) if (a.info.name.equals(c.getClassName())) return PackageParser.generateActivityInfo(a, flags | 0x200, st, 0);
        return null;
    }
    public ActivityInfo getReceiverInfo(ComponentName c, int flags, int user) {
        PackageParser.Package p = pkg(c.getPackageName());
        if (p != null) for (PackageParser.Activity a : p.receivers) if (a.info.name.equals(c.getClassName())) return PackageParser.generateActivityInfo(a, flags | 0x200, st, 0);
        return null;
    }
    public ServiceInfo getServiceInfo(ComponentName c, int flags, int user) {
        PackageParser.Package p = pkg(c.getPackageName());
        if (p != null) for (PackageParser.Service a : p.services) if (a.info.name.equals(c.getClassName())) return PackageParser.generateServiceInfo(a, flags | 0x200, st, 0);
        // a microG service asked for under another family's name: the
        // installed microG stands behind it (binding still needs its
        // own process, as Tahap 7 already says honestly)
        if (Gms.spoof(c.getPackageName())) {
            String behind = Gms.alias(c.getPackageName());
            PackageParser.Package rp = behind == null ? null : pkg(behind);
            if (rp != null) for (PackageParser.Service a : rp.services) if (a.info.name.equals(c.getClassName())) {
                ServiceInfo si = PackageParser.generateServiceInfo(a, flags | 0x200, st, 0);
                si.packageName = c.getPackageName(); si.processName = c.getPackageName();
                si.applicationInfo = getApplicationInfo(c.getPackageName(), 0, 0);
                return si;
            }
            // no installed microG class by that name: Tinydroid's own
            // stub service is what gets created, never a class that
            // does not exist in any dex
            return gmsService(c.getPackageName(), "tinydroid.GmsService");
        }
        return null;
    }
    private ServiceInfo gmsService(String pkg, String name) {
        ServiceInfo si = new ServiceInfo();
        si.packageName = pkg; si.name = name; si.processName = pkg; si.exported = true; si.enabled = true; si.directBootAware = true;
        si.applicationInfo = getApplicationInfo(pkg, 0, 0);
        return si;
    }
    public ProviderInfo getProviderInfo(ComponentName c, int flags, int user) {
        PackageParser.Package p = pkg(c.getPackageName());
        if (p != null) for (PackageParser.Provider a : p.providers) if (a.info.name.equals(c.getClassName())) return PackageParser.generateProviderInfo(a, flags | 0x200, st, 0);
        if (Gms.spoof(c.getPackageName())) {
            String behind = Gms.alias(c.getPackageName());
            PackageParser.Package rp = behind == null ? null : pkg(behind);
            if (rp != null) for (PackageParser.Provider a : rp.providers) if (a.info.name.equals(c.getClassName())) {
                ProviderInfo pi = PackageParser.generateProviderInfo(a, flags | 0x200, st, 0);
                pi.packageName = c.getPackageName(); pi.processName = c.getPackageName();
                // the authority must be the asked-for family's too, or a
                // provider created from this info fails its first query
                pi.authority = Gms.renameAuthority(pi.authority, c.getPackageName());
                pi.applicationInfo = getApplicationInfo(c.getPackageName(), 0, 0);
                return pi;
            }
            return gmsProvider(c.getPackageName(), "tinydroid.GmsProvider", null);
        }
        return null;
    }
    private ProviderInfo gmsProvider(String pkg, String name, String auth) {
        ProviderInfo pi = new ProviderInfo();
        pi.packageName = pkg; pi.name = name; pi.processName = pkg;
        pi.authority = auth != null ? auth : pkg + ".chimera";
        pi.exported = pi.enabled = true; pi.directBootAware = true;
        pi.applicationInfo = getApplicationInfo(pkg, 0, 0);
        return pi;
    }
    public ProviderInfo resolveContentProvider(String auth, int flags, int user) {
        if (app != null) for (PackageParser.Provider a : app.providers) if (a.info.authority != null) for (String s : a.info.authority.split(";")) if (s.equals(auth)) return PackageParser.generateProviderInfo(a, flags | 0x200, st, 0);
        // microG's providers (gsf.gservices, gms.chimera) under any
        // family name: answer with the installed microG's own provider
        // of the same kind, renamed to the asked-for authority, or a
        // presented one when the installed build has none by that kind.
        // The info lookup must not fail: with a microG installed its
        // own provider answers, with none the Tinydroid stub does.
        String want = Gms.providerPkg(auth);
        if (want != null && Gms.spoof(want)) {
            String kind = auth.substring(want.length());
            String behind = Gms.alias(want);
            if (behind == null) behind = Gms.installed("gms");
            PackageParser.Package p = behind == null ? null : pkg(behind);
            if (p != null) for (PackageParser.Provider a : p.providers) if (a.info.authority != null) for (String s : a.info.authority.split(";")) if (s.endsWith(kind)) {
                ProviderInfo pi = PackageParser.generateProviderInfo(a, flags | 0x200, st, 0);
                pi.packageName = want; pi.authority = auth; pi.processName = want;
                pi.applicationInfo = getApplicationInfo(want, 0, 0);
                return pi;
            }
            // the provider stub, a real Tinydroid class, so
            // whoever instantiates it by name finds it in the dex
            return gmsProvider(want, "tinydroid.GmsProvider", auth);
        }
        return Store.info(auth);
    }
    List<ProviderInfo> providers() {
        ArrayList<ProviderInfo> l = new ArrayList<>();
        // everything runs in the one process there is
        for (PackageParser.Provider a : app.providers) if (on(a.info) && !a.info.multiprocess && main(a.info.processName)) l.add(PackageParser.generateProviderInfo(a, 0x80, st, 0));
        l.sort((x, y) -> y.initOrder - x.initOrder);
        return l;
    }
    /** Is this a component that belongs to another process? */
    boolean apart(String cls) {
        for (PackageParser.Activity x : app.activities) if (x.info.name.equals(cls)) return !main(x.info.processName);
        for (PackageParser.Service x : app.services) if (x.info.name.equals(cls)) return !main(x.info.processName);
        for (PackageParser.Activity x : app.receivers) if (x.info.name.equals(cls)) return !main(x.info.processName);
        return false;
    }
    /**
     * Does this service need a process of its own? Those of which an app wants several at once do, each in one, as a browser does for its pages: they cannot share what there is
     * once in a process. The code of such an app also looks which of its processes it is in, so its other services have the ones that they ask for, too. In any other app they work in
     * the one that there is, and take less memory there.
     */
    boolean apart(ServiceInfo s) {
        String p = s.processName;
        if (main(p) || !s.packageName.equals(app.packageName)) return false;
        // what is not a service may be talked to as if it were in this one
        for (PackageParser.Activity x : app.activities) if (p.equals(x.info.processName)) return false;
        for (PackageParser.Activity x : app.receivers) if (p.equals(x.info.processName)) return false;
        for (PackageParser.Provider x : app.providers) if (p.equals(x.info.processName)) return false;
        return several();
    }
    private Boolean several;
    /** Does the app want several services of a kind, each in a process of its own? */
    private boolean several() {
        if (several != null) return several;
        HashMap<Class<?>, String> in = new HashMap<>();
        for (PackageParser.Service x : app.services) if (!main(x.info.processName)) for (Class<?> k : kinds(x.info.name)) { String q = in.putIfAbsent(k, x.info.processName); if (q != null && !q.equals(x.info.processName)) return several = true; }
        return several = false;
    }
    /** What a service of the app is, apart from being one */
    private static java.util.List<Class<?>> kinds(String name) {
        ArrayList<Class<?>> l = new ArrayList<>();
        try { for (Class<?> k = Class.forName(name, false, Realm.classes()).getSuperclass(); k.getClassLoader() != Object.class.getClassLoader(); k = k.getSuperclass()) l.add(k); } catch (ClassNotFoundException | LinkageError e) { }
        return l;
    }
    static boolean main(String proc) { return proc == null || proc.equals(get().app.applicationInfo.processName); }

    static int match(IntentFilter f, Intent i, String type) { return f.match(i.getAction(), type, i.getScheme(), i.getData(), i.getCategories(), "tinydroid"); }
    private <C extends PackageParser.Component<? extends IntentFilter>> void find(List<C> from, Intent i, String type, int flags, List<ResolveInfo> out, Conv<C> f) {
        ComponentName want = i.getComponent();
        Intent k = i.getSelector() != null ? i.getSelector() : i;
        // one that says nothing is for nobody
        if (want == null && k.getAction() == null && k.getScheme() == null && type == null && k.getType() == null) return;
        if (k.getPackage() != null && !k.getPackage().equals(app.packageName) || want != null && !want.getPackageName().equals(app.packageName)) return;
        for (C c : from) {
            ComponentInfo ci = f.info(c);
            if (want != null) { if (want.getClassName().equals(ci.name) && want.getPackageName().equals(ci.packageName)) { ResolveInfo r = f.make(c, flags); r.match = 0x100000; out.add(r); } continue; }
            if (!on(ci)) continue;
            for (IntentFilter g : c.intents) {
                int m = match(g, k, type);
                if (m < 0) continue;
                if ((flags & 0x10000) != 0 && !g.hasCategory(Intent.CATEGORY_DEFAULT)) continue;
                ResolveInfo r = f.make(c, flags);
                r.match = m; r.priority = g.getPriority(); r.isDefault = g.hasCategory(Intent.CATEGORY_DEFAULT);
                if ((flags & 0x40) != 0) r.filter = g;
                PackageParser.IntentInfo ii = (PackageParser.IntentInfo) g;
                r.labelRes = ii.labelRes; r.nonLocalizedLabel = ii.nonLocalizedLabel; r.icon = ii.icon;
                out.add(r);
                break;
            }
        }
        // (as a phone sorts them)
        out.sort((a, b) -> a.priority != b.priority ? b.priority - a.priority : a.isDefault != b.isDefault ? (a.isDefault ? -1 : 1) : b.match - a.match);
    }
    interface Conv<C> { ComponentInfo info(C c); ResolveInfo make(C c, int flags); }
    private final Conv<PackageParser.Activity> act = new Conv<PackageParser.Activity>() {
        public ComponentInfo info(PackageParser.Activity c) { return c.info; }
        public ResolveInfo make(PackageParser.Activity c, int f) { ResolveInfo r = new ResolveInfo(); r.activityInfo = PackageParser.generateActivityInfo(c, f | 0x200, st, 0); return r; }
    };
    private final Conv<PackageParser.Service> srv = new Conv<PackageParser.Service>() {
        public ComponentInfo info(PackageParser.Service c) { return c.info; }
        public ResolveInfo make(PackageParser.Service c, int f) { ResolveInfo r = new ResolveInfo(); r.serviceInfo = PackageParser.generateServiceInfo(c, f | 0x200, st, 0); return r; }
    };
    private final Conv<PackageParser.Provider> prv = new Conv<PackageParser.Provider>() {
        public ComponentInfo info(PackageParser.Provider c) { return c.info; }
        public ResolveInfo make(PackageParser.Provider c, int f) { ResolveInfo r = new ResolveInfo(); r.providerInfo = PackageParser.generateProviderInfo(c, f | 0x200, st, 0); return r; }
    };
    List<ResolveInfo> activities(Intent i, String type, int flags) {
        ArrayList<ResolveInfo> l = new ArrayList<>();
        String s = Store.answers(i, type);
        if (s != null) { ResolveInfo r = new ResolveInfo(); r.activityInfo = Store.screen(s); r.match = 0x108000; r.isDefault = r.system = true; l.add(r); }
        if (app != null) find(app.activities, i, type, flags, l, act);
        // every phone has a home screen, and apps ask which one before they offer it something
        if (l.isEmpty() && i.hasCategory(Intent.CATEGORY_HOME) && Intent.ACTION_MAIN.equals(i.getAction()) && i.getComponent() == null && i.getPackage() == null) { Apps.App a = new Apps.App(); a.pkg = "id.tinydroid.home"; a.main = a.pkg + ".Home"; a.label = "Tinydroid"; a.file = "/system/app/home.apk"; a.system = true; a.target = 30; ResolveInfo r = new ResolveInfo(); r.activityInfo = Apps.info(a); r.match = 0x108000; r.isDefault = r.system = true; l.add(r); }
        // pages of the Play Store, for apps that ask first whether anybody shows them
        if (l.isEmpty() && Install.play(i) != null) { ResolveInfo r = new ResolveInfo(); r.activityInfo = Store.screen("tinydroid.Install"); r.match = 0x108000; r.isDefault = r.system = true; l.add(r); }
        if (l.isEmpty() && Gms.on() && Gms.installed()) {
            String want = i.getComponent() != null ? i.getComponent().getPackageName() : i.getPackage();
            if (Gms.pkg(want)) {
                String behind = Gms.alias(want);
                Apps.App g = behind == null ? null : Apps.find(behind);
                if (g != null && !g.main.isEmpty()) {
                    ResolveInfo r = new ResolveInfo();
                    r.activityInfo = Apps.info(g); r.activityInfo.packageName = want;
                    if (r.activityInfo.applicationInfo != null) r.activityInfo.applicationInfo.packageName = want;
                    r.match = 0x108000; r.nonLocalizedLabel = g.label; r.isDefault = true;
                    l.add(r);
                }
            }
        }
        if (l.isEmpty() || Intent.ACTION_MAIN.equals(i.getAction())) if (sees()) others(i, l);
        // pages are for the browser of the computer: whoever looks for one before he opens a page finds it
        if (l.isEmpty() && Intent.ACTION_VIEW.equals(i.getAction()) && i.getComponent() == null && (i.getPackage() == null || i.getPackage().equals("android")) && ("https".equals(i.getScheme()) || "http".equals(i.getScheme()))) {
            ResolveInfo r = new ResolveInfo(); r.activityInfo = Store.screen(WEB); r.activityInfo.nonLocalizedLabel = tr("Browser on the computer"); r.match = 0x208000; r.isDefault = r.system = true;
            if ((flags & 0x40) != 0) { r.filter = new IntentFilter(Intent.ACTION_VIEW); r.filter.addCategory(Intent.CATEGORY_BROWSABLE); r.filter.addCategory(Intent.CATEGORY_DEFAULT); r.filter.addDataScheme("http"); r.filter.addDataScheme("https"); }
            l.add(r);
        }
        if (l.isEmpty() && i.getComponent() == null && settings(i.getAction())) { ResolveInfo r = new ResolveInfo(); r.activityInfo = Store.screen(PAGE); r.activityInfo.nonLocalizedLabel = tr("Settings"); r.match = 0x108000; r.isDefault = r.system = true; l.add(r); }
        // what is sent, shown or chosen: our own sheet takes it, and apps ask whether somebody does before they offer it
        if (l.isEmpty() && Share.asked(i)) { ResolveInfo r = new ResolveInfo(); r.activityInfo = Store.screen("tinydroid.Share"); r.activityInfo.nonLocalizedLabel = tr("Share"); r.match = 0x108000; r.isDefault = r.system = true; l.add(r); }
        return l;
    }
    /** Who takes it, apart from the sheet and the browser of the computer: those are for Atm.start */
    ResolveInfo someone(Intent i, String type, int flags) { ResolveInfo r = resolveIntent(i, type, flags, 0); return r != null && i.getComponent() == null && (r.activityInfo.name.equals(WEB) || r.activityInfo.name.equals(PAGE) || r.activityInfo.name.equals("tinydroid.Share")) ? null : r; }
    /** Is this a page of the settings that every phone with Android 11 has? Apps ask before they offer to go there, and some do not work on without one. */
    static boolean settings(String a) {
        if (a == null || !a.startsWith("android.settings.")) return "com.android.settings.TTS_SETTINGS".equals(a) || Intent.ACTION_POWER_USAGE_SUMMARY.equals(a);
        for (java.lang.reflect.Field f : android.provider.Settings.class.getFields()) try { if (f.getName().startsWith("ACTION_") && a.equals(f.get(null))) return true; } catch (IllegalAccessException e) { }
        return false;
    }
    /** Nothing on this device ever loses a permission because it was not used. */
    public boolean isAutoRevokeWhitelisted(String p) { return true; }
    static final String WEB = "tinydroid.Browser", PAGE = "tinydroid.Prefs";
    /** Names of addresses that this app has for itself, each with a space in front: a page in the browser comes back to it with them. */
    String names() {
        StringBuilder s = new StringBuilder();
        for (PackageParser.Activity a : app.activities) for (IntentFilter f : a.intents) if (on(a.info) && f.hasAction(Intent.ACTION_VIEW) && f.hasCategory(Intent.CATEGORY_BROWSABLE)) for (int k = 0; k < f.countDataSchemes(); k++) { String n = f.getDataScheme(k); if (!n.startsWith("http") && n.indexOf(' ') < 0 && (s + " ").indexOf(" " + n + " ") < 0) s.append(' ').append(n); }
        return s.toString();
    }
    /** Main activities of the other apps, from what is remembered about them. */
    private void others(Intent i, List<ResolveInfo> l) {
        ComponentName c = i.getComponent();
        boolean main = Intent.ACTION_MAIN.equals(i.getAction()) && (i.hasCategory(Intent.CATEGORY_LAUNCHER) || i.getPackage() != null) && !i.hasCategory(Intent.CATEGORY_HOME);
        if (c == null && !main) return;
        for (Apps.App a : Apps.list()) {
            if (a.pkg.equals(app.packageName) || a.main.isEmpty() || a.home) continue;
            if (c != null ? !c.getPackageName().equals(a.pkg) || !c.getClassName().equals(a.main) : i.getPackage() != null && !i.getPackage().equals(a.pkg)) continue;
            ResolveInfo r = new ResolveInfo();
            r.activityInfo = Apps.info(a); r.match = 0x108000; r.nonLocalizedLabel = a.label; r.isDefault = true;
            l.add(r);
        }
    }
    /** What a home screen can show: an app sees itself in any case, and others if it may */
    public abstract static class Starters extends ILauncherApps.Stub {
        public ParceledListSlice getLauncherActivities(String from, String pkg, android.os.UserHandle u) { return new ParceledListSlice<>(get().activities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg), null, 0)); }
        public ActivityInfo resolveActivity(String from, ComponentName n, android.os.UserHandle u) { return get().getActivityInfo(n, 0, 0); }
        public ApplicationInfo getApplicationInfo(String from, String pkg, int flags, android.os.UserHandle u) { return get().getApplicationInfo(pkg, flags, 0); }
        public boolean isPackageEnabled(String from, String pkg, android.os.UserHandle u) { return get().pkg(pkg) != null; }
        public boolean isActivityEnabled(String from, ComponentName n, android.os.UserHandle u) { return get().getActivityInfo(n, 0, 0) != null; }
        public void showAppDetailsAsUser(android.app.IApplicationThread c, String from, String feat, ComponentName n, android.graphics.Rect at, android.os.Bundle o, android.os.UserHandle u) { Atm.get().start(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", n.getPackageName(), null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), null, null, -1, null, o); }
        public void startActivityAsUser(android.app.IApplicationThread c, String from, String feat, ComponentName n, android.graphics.Rect at, android.os.Bundle o, android.os.UserHandle u) { Atm.get().start(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(n).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), null, null, -1, null, o); }
    }
    List<ResolveInfo> receivers(Intent i, String type, int flags) { ArrayList<ResolveInfo> l = new ArrayList<>(); if (app != null) find(app.receivers, i, type, flags, l, act); return l; }
    /** Does this filter take a microG action of this kind (.gass.START and kin), under any family name? */
    private static boolean hasKind(IntentFilter f, String kind) {
        for (int k = 0; k < f.countActions(); k++) { String a = f.getAction(k); if (a != null && a.endsWith(kind) && Gms.serviceAction(a)) return true; }
        return false;
    }
    List<ResolveInfo> services(Intent i, String type, int flags) {
        ArrayList<ResolveInfo> l = new ArrayList<>();
        if (app != null) find(app.services, i, type, flags, l, srv);
        // Tahap 7: with microG on and installed, its services resolve, so
        // Play-services availability checks pass. Binding still needs
        // microG's own process, which Tinydroid does not run beside
        // another app; that failure stays honest instead of faked.
        String act = i.getAction();
        String want = i.getComponent() != null ? i.getComponent().getPackageName() : i.getPackage();
        if (l.isEmpty() && Gms.on() && (Gms.pkg(want) || Gms.serviceAction(act))) {
            // answered under the name the app asked for, whichever
            // family that is; the installed microG's own service class
            // stands behind it, so binding runs microG's real code
            // in this process instead of failing to connect
            String as = Gms.pkg(want) ? want : Gms.installed("gms") != null ? Gms.installed("gms") : Gms.GMS;
            String kind = act == null ? null : Gms.pkg(want) && act.startsWith(want + ".") ? act.substring(want.length()) : act.startsWith("com.google.android.gms") ? act.substring("com.google.android.gms".length()) : null;
            ResolveInfo r = new ResolveInfo();
            String behind = Gms.alias(as);
            PackageParser.Package rp = behind == null ? null : pkg(behind);
            if (rp != null) for (PackageParser.Service a : rp.services) {
                boolean hit = i.getComponent() != null && a.info.name.equals(i.getComponent().getClassName());
                if (!hit && act != null) for (IntentFilter f : a.intents) if (f.hasAction(act) || kind != null && hasKind(f, kind)) { hit = true; break; }
                if (hit) {
                    r.serviceInfo = PackageParser.generateServiceInfo(a, flags | 0x200, st, 0);
                    r.serviceInfo.packageName = as; r.serviceInfo.processName = as;
                    r.serviceInfo.applicationInfo = getApplicationInfo(as, 0, 0);
                    break;
                }
            }
            if (r.serviceInfo == null) r.serviceInfo = gmsService(as, "tinydroid.GmsService");
            r.match = 0x108000; r.isDefault = true;
            l.add(r);
        }
        return l;
    }
    public ParceledListSlice queryIntentActivities(Intent i, String type, int flags, int user) { return new ParceledListSlice<>(activities(i, type, flags)); }
    public ParceledListSlice queryIntentReceivers(Intent i, String type, int flags, int user) { return new ParceledListSlice<>(receivers(i, type, flags)); }
    public ParceledListSlice queryIntentServices(Intent i, String type, int flags, int user) { return new ParceledListSlice<>(services(i, type, flags)); }
    public ParceledListSlice queryIntentContentProviders(Intent i, String type, int flags, int user) { ArrayList<ResolveInfo> l = new ArrayList<>(); if (app != null) find(app.providers, i, type, flags, l, prv); if ("android.content.action.DOCUMENTS_PROVIDER".equals(i.getAction()) && i.getPackage() == null) { ResolveInfo r = new ResolveInfo(); r.providerInfo = Store.info(Store.DOCS); l.add(r); } if (l.isEmpty() && Gms.spoof(i.getPackage())) { String role = Gms.role(i.getPackage()); String auth = "gsf".equals(role) ? i.getPackage() + ".gservices" : "gms".equals(role) ? i.getPackage() + ".chimera" : null; if (auth != null) { ResolveInfo r = new ResolveInfo(); r.providerInfo = resolveContentProvider(auth, flags, user); if (r.providerInfo != null) { r.match = 0x108000; r.isDefault = true; l.add(r); } } } return new ParceledListSlice<>(l); }
    /** Whoever takes it. Several that are equally good: then it is the page that asks which one, by the name that it has on a phone */
    static final String WHICH = "com.android.internal.app.ResolverActivity";
    public ResolveInfo resolveIntent(Intent i, String type, int flags, int user) {
        List<ResolveInfo> l = activities(i, type, flags);
        if (l.isEmpty()) return null;
        ResolveInfo r = l.get(0), n = l.size() > 1 && i.getComponent() == null ? l.get(1) : null;
        if (n == null || r.system || r.priority != n.priority || r.isDefault != n.isDefault) return r;
        r = new ResolveInfo();
        r.activityInfo = Store.screen(WHICH); r.activityInfo.nonLocalizedLabel = tr("Open with"); r.match = 0x108000; r.isDefault = r.system = true;
        return r;
    }
    public ResolveInfo resolveService(Intent i, String type, int flags, int user) { List<ResolveInfo> l = services(i, type, flags); return l.isEmpty() ? null : l.get(0); }
    public ParceledListSlice queryContentProviders(String proc, int uid, int flags, String key) { return new ParceledListSlice<>(app == null ? new ArrayList<ProviderInfo>() : providers()); }
    public PermissionGroupInfo getPermissionGroupInfo(String n, int f) { return null; }
}
