package id.tinydroid.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.zip.*;
import tinydroid.Apps;

import static tinydroid.Sys.tr;

/**
 * App-data snapshots (Tahap 2). Plain zip files in
 * /storage/emulated/0/TinydroidSnapshots/<package>/, made from here, on the
 * home screen, where the app itself is not running (one app alive at a time),
 * so its files are at rest. Caches are left out: they grow back.
 * A snapshot can hold a whole chat database. It stays on this computer, and
 * the dialog says so plainly.
 */
final class Snap {
    private static final File ROOT = new File("/storage/emulated/0/TinydroidSnapshots");
    /** zip entry prefix -> where it lives */
    private static String[][] roots(String pkg) {
        return new String[][] {
            { "data", "/data/user/0/" + pkg },
            { "data_de", "/data/user_de/0/" + pkg },
            { "ext", "/storage/emulated/0/Android/data/" + pkg },
        };
    }
    private static File dir(String pkg) { return new File(ROOT, pkg); }
    private static List<File> list(String pkg) {
        List<File> l = new ArrayList<>();
        File[] f = dir(pkg).listFiles();
        if (f != null) for (File x : f) if (x.getName().endsWith(".zip")) l.add(x);
        l.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return l;
    }
    private static String size(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return Math.round(n / 1024f) + " KB";
        return String.format(Locale.US, "%.1f MB", n / 1048576f);
    }
    private static String when(File f) { return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(f.lastModified())); }

    static void show(Activity act, Apps.App a) {
        List<File> snaps = list(a.pkg);
        List<String> rows = new ArrayList<>();
        rows.add(tr("Save snapshot now"));
        for (File f : snaps) rows.add(when(f) + "  ·  " + size(f.length()) + (f.getName().startsWith("pre-restore") ? "  ·  " + tr("before a restore") : ""));
        if (!snaps.isEmpty()) rows.add(tr("Delete a snapshot…"));
        new AlertDialog.Builder(act).setTitle(a.label + " — " + tr("Snapshots"))
            .setMessage(tr("A snapshot is a zip of this app's data, without its caches, in TinydroidSnapshots on the shared storage. It can contain private things like chats. It stays on this computer. Tap one to restore it; the data that is there now is saved first, as a \"before a restore\" snapshot."))
            .setItems(rows.toArray(new String[0]), (d, i) -> {
                if (i == 0) save(act, a, "snapshot");
                else if (i <= snaps.size()) askRestore(act, a, snaps.get(i - 1));
                else deleteList(act, a, snaps);
            })
            .setNegativeButton(tr("Close"), null).show();
    }
    private static void deleteList(Activity act, Apps.App a, List<File> snaps) {
        List<String> rows = new ArrayList<>();
        for (File f : snaps) rows.add(when(f) + "  ·  " + size(f.length()));
        new AlertDialog.Builder(act).setTitle(tr("Delete a snapshot"))
            .setItems(rows.toArray(new String[0]), (d, i) -> {
                File f = snaps.get(i);
                new AlertDialog.Builder(act).setTitle(tr("Delete this snapshot?"))
                    .setMessage(when(f) + "  ·  " + size(f.length()))
                    .setPositiveButton(tr("Delete"), (x, y) -> { f.delete(); show(act, a); })
                    .setNegativeButton(tr("Keep"), (x, y) -> show(act, a)).show();
            })
            .setNegativeButton(tr("Back"), (d, i) -> show(act, a)).show();
    }
    private static void askRestore(Activity act, Apps.App a, File f) {
        new AlertDialog.Builder(act).setTitle(tr("Restore this snapshot?"))
            .setMessage(tr("The data of {0} goes back to {1}. What is there now is saved first, so this can be undone.", a.label, when(f)))
            .setPositiveButton(tr("Restore"), (d, i) -> restore(act, a, f))
            .setNegativeButton(tr("Cancel"), (d, i) -> show(act, a)).show();
    }
    private static void toast(Activity act, String s) { new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(act, s, Toast.LENGTH_LONG).show()); }

    private static void save(Activity act, Apps.App a, String kind) {
        toast(act, tr("Saving snapshot of {0}…", a.label));
        new Thread(() -> {
            try {
                File f = write(a, kind);
                toast(act, tr("Snapshot saved: {0}", size(f.length())));
            } catch (Exception e) {
                toast(act, tr("Snapshot failed: {0}", String.valueOf(e.getMessage())));
            }
            new Handler(Looper.getMainLooper()).post(() -> show(act, a));
        }, "snapshot").start();
    }
    /** The zip itself. Also used for the automatic copy before a restore. */
    static File write(Apps.App a, String kind) throws IOException {
        File dir = dir(a.pkg);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot make " + dir);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File out = new File(dir, kind + "-" + stamp + ".zip");
        for (int i = 2; out.exists(); i++) out = new File(dir, kind + "-" + stamp + "-" + i + ".zip");
        File tmp = new File(dir, out.getName() + ".part");
        try (ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))) {
            z.setLevel(6);
            String meta = "package=" + a.pkg + "\nlabel=" + a.label + "\nsaved=" + stamp + "\nkind=" + kind + "\n";
            z.putNextEntry(new ZipEntry("snapshot.txt"));
            z.write(meta.getBytes("UTF-8"));
            z.closeEntry();
            for (String[] r : roots(a.pkg)) {
                File root = new File(r[1]);
                if (root.isDirectory()) add(z, root, r[0], true);
            }
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
        if (!tmp.renameTo(out)) { tmp.delete(); throw new IOException("cannot finish " + out.getName()); }
        return out;
    }
    private static boolean link(File f) {
        try { return android.system.OsConstants.S_ISLNK(android.system.Os.lstat(f.getPath()).st_mode); }
        catch (Exception e) { return true; }
    }
    private static void add(ZipOutputStream z, File f, String name, boolean top) throws IOException {
        if (link(f)) return;
        if (f.isDirectory()) {
            z.putNextEntry(new ZipEntry(name + "/"));
            z.closeEntry();
            File[] l = f.listFiles();
            if (l != null) {
                Arrays.sort(l, Comparator.comparing(File::getName));
                for (File x : l) {
                    // caches are left out, only where an app keeps them: at the top of its data
                    if (top && (x.getName().equals("cache") || x.getName().equals("code_cache"))) continue;
                    add(z, x, name + "/" + x.getName(), false);
                }
            }
            return;
        }
        if (!f.isFile()) return;
        ZipEntry e = new ZipEntry(name);
        e.setTime(f.lastModified());
        z.putNextEntry(e);
        try (InputStream in = new BufferedInputStream(new FileInputStream(f))) {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) z.write(b, 0, n);
        }
        z.closeEntry();
    }

    private static void restore(Activity act, Apps.App a, File f) {
        toast(act, tr("Restoring {0}…", a.label));
        new Thread(() -> {
            File back = null;
            try {
                back = write(a, "pre-restore");
                unpack(a, f);
                toast(act, tr("Restored. The data from before is saved as a \"before a restore\" snapshot."));
            } catch (Exception e) {
                String why = String.valueOf(e.getMessage());
                if (back != null) {
                    try { unpack(a, back); toast(act, tr("Restore failed ({0}). The data from before was put back.", why)); }
                    catch (Exception e2) { toast(act, tr("Restore failed ({0}), and putting the old data back failed too. The copy is in TinydroidSnapshots.", why)); }
                } else toast(act, tr("Restore failed: {0}. Nothing was changed.", why));
            }
            new Handler(Looper.getMainLooper()).post(() -> show(act, a));
        }, "restore").start();
    }
    /** Replace the app's data with what the zip holds. Only the three known roots, nothing outside them. */
    static void unpack(Apps.App a, File zip) throws IOException {
        Map<String, File> roots = new LinkedHashMap<>();
        for (String[] r : roots(a.pkg)) roots.put(r[0], new File(r[1]));
        // first look at every entry, before anything is deleted
        try (ZipFile z = new ZipFile(zip)) {
            Enumeration<? extends ZipEntry> e = z.entries();
            boolean any = false;
            while (e.hasMoreElements()) {
                String n = e.nextElement().getName();
                if (n.equals("snapshot.txt")) continue;
                int slash = n.indexOf('/');
                if (slash < 0 || !roots.containsKey(n.substring(0, slash)) || n.contains("..")) throw new IOException("not a snapshot of this app: " + n);
                any = true;
            }
            if (!any) throw new IOException("the snapshot is empty");
        }
        for (File root : roots.values()) Apps.rm(root);
        try (ZipFile z = new ZipFile(zip)) {
            Enumeration<? extends ZipEntry> e = z.entries();
            byte[] b = new byte[65536];
            while (e.hasMoreElements()) {
                ZipEntry en = e.nextElement();
                String n = en.getName();
                if (n.equals("snapshot.txt")) continue;
                int slash = n.indexOf('/');
                File out = new File(roots.get(n.substring(0, slash)), n.substring(slash + 1));
                if (en.isDirectory()) { out.mkdirs(); continue; }
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                try (InputStream in = z.getInputStream(en); OutputStream o = new BufferedOutputStream(new FileOutputStream(out))) {
                    int k;
                    while ((k = in.read(b)) > 0) o.write(b, 0, k);
                }
                if (en.getTime() > 0) out.setLastModified(en.getTime());
            }
        }
    }
}
