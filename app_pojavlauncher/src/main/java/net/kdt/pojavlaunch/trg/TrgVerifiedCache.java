package net.kdt.pojavlaunch.trg;

import android.content.SharedPreferences;
import android.util.Log;

import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.prefs.LauncherPreferences;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * TRG Launcher: remembers which game libraries and assets already passed a full SHA-1 check,
 * so PLAY does not re-hash thousands of unchanged files on every launch.
 *
 * An entry is keyed by absolute path and stores the file size, last-modified time and the SHA-1
 * it was verified against. A file is only skipped when path, size, mtime and expected SHA-1 all
 * match; anything else falls back to the full hash check. "Verify game files" in Settings clears
 * the cache so the next launch hashes everything again.
 */
public final class TrgVerifiedCache {
    private static final String TAG = "TrgVerifiedCache";
    public static final String PREF_FORCE_VERIFY = "trg_force_full_verify";

    private static final Map<String, Entry> sEntries = new HashMap<>();
    private static boolean sLoaded = false;
    private static boolean sDirty = false;
    private static boolean sForceFull = false;

    private static final class Entry {
        final long size;
        final long mtime;
        final String sha1;
        Entry(long size, long mtime, String sha1) { this.size = size; this.mtime = mtime; this.sha1 = sha1; }
    }

    private TrgVerifiedCache() {}

    private static File cacheFile() {
        return new File(Tools.DIR_DATA, "trg_verified_files.tsv");
    }

    private static synchronized void load() {
        if (sLoaded) return;
        sLoaded = true;
        SharedPreferences p = LauncherPreferences.DEFAULT_PREF;
        sForceFull = p != null && p.getBoolean(PREF_FORCE_VERIFY, false);
        if (sForceFull) {
            Log.i(TAG, "Full verification requested, ignoring verified-file cache");
            sEntries.clear();
            sDirty = true;
            return;
        }
        File f = cacheFile();
        if (!f.isFile()) return;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] parts = line.split("\t", 4);
                if (parts.length != 4) continue;
                try {
                    sEntries.put(parts[3], new Entry(Long.parseLong(parts[0]), Long.parseLong(parts[1]), parts[2]));
                } catch (NumberFormatException ignored) {}
            }
        } catch (IOException e) {
            Log.w(TAG, "Could not read verified-file cache", e);
        }
    }

    /** @return true if this file was fully verified before and has not changed since. */
    public static synchronized boolean isVerified(File file, String expectedSha1) {
        if (expectedSha1 == null) return false;
        load();
        if (sForceFull) return false;
        Entry e = sEntries.get(file.getAbsolutePath());
        if (e == null) return false;
        return e.size == file.length() && e.mtime == file.lastModified() && e.sha1.equalsIgnoreCase(expectedSha1);
    }

    /** Records that this file passed a full SHA-1 check (or was just downloaded and checked). */
    public static synchronized void markVerified(File file, String sha1) {
        if (sha1 == null || !file.isFile()) return;
        load();
        sEntries.put(file.getAbsolutePath(), new Entry(file.length(), file.lastModified(), sha1.toLowerCase()));
        sDirty = true;
    }

    /** Writes the cache to disk and clears a pending "Verify game files" request. */
    public static synchronized void save() {
        load();
        if (sForceFull) {
            SharedPreferences p = LauncherPreferences.DEFAULT_PREF;
            if (p != null) p.edit().putBoolean(PREF_FORCE_VERIFY, false).apply();
            sForceFull = false;
        }
        if (!sDirty) return;
        File f = cacheFile();
        File tmp = new File(f.getAbsolutePath() + ".tmp");
        try (FileWriter w = new FileWriter(tmp)) {
            for (Map.Entry<String, Entry> en : sEntries.entrySet()) {
                Entry e = en.getValue();
                w.write(e.size + "\t" + e.mtime + "\t" + e.sha1 + "\t" + en.getKey() + "\n");
            }
        } catch (IOException e) {
            Log.w(TAG, "Could not write verified-file cache", e);
            return;
        }
        if (!tmp.renameTo(f)) Log.w(TAG, "Could not replace verified-file cache");
        sDirty = false;
    }

    /** Called by the "Verify game files" settings button. */
    public static synchronized void requestFullVerify() {
        SharedPreferences p = LauncherPreferences.DEFAULT_PREF;
        if (p != null) p.edit().putBoolean(PREF_FORCE_VERIFY, true).apply();
        sLoaded = false;
        sEntries.clear();
        //noinspection ResultOfMethodCallIgnored
        cacheFile().delete();
    }
}
