package net.kdt.pojavlaunch.trg;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import net.kdt.pojavlaunch.BuildConfig;
import net.kdt.pojavlaunch.PojavApplication;
import net.kdt.pojavlaunch.R;
import net.kdt.pojavlaunch.Tools;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TRG Launcher in-app updater.
 *
 * Reads the public GitHub releases of TheRealGhost007/trg-launcher (including pre-releases),
 * picks the release with the highest "trg-build: N" value (from the release body, or the
 * "-trgN" suffix of the tag), and offers it when N is higher than BuildConfig.TRG_BUILD.
 *
 * Releases ship one APK per CPU (TRG-Launcher-<abi>.apk). The updater downloads the APK for
 * this device's primary ABI (Build.SUPPORTED_ABIS[0]) over HTTPS into the app cache, and the
 * file must match the SHA-256 published for that ABI in the release body
 * ("sha256-<abi>: <hex>"). A missing hash or a mismatch means the file is deleted and not installed.
 */
public final class TrgUpdater {
    private static final String TAG = "TrgUpdater";
    public static final String RELEASES_URL = "https://api.github.com/repos/TheRealGhost007/trg-launcher/releases?per_page=30";
    private static final String PREFS = "trg_updater";
    private static final String KEY_LAST_CHECK = "last_check";
    private static final String KEY_SKIPPED_BUILD = "skipped_build";
    private static final long DAY_MS = 24L * 60 * 60 * 1000;
    private static final Pattern BUILD_LINE = Pattern.compile("(?im)^\\s*trg-build:\\s*(\\d+)\\s*$");
    private static final Pattern BUILD_TAG = Pattern.compile("trg(\\d+)\\s*$");
    private static final Pattern SHA_LINE = Pattern.compile("(?im)^\\s*sha-?256-([A-Za-z0-9_-]+):\\s*([0-9a-f]{64})\\s*$");

    private static boolean sCheckedThisSession = false;
    private static File sPendingInstall = null;

    private TrgUpdater() {}

    public static class ReleaseInfo {
        public int build;
        public String tag;
        public String name;
        public String notes;
        /** ABI (e.g. "arm64-v8a") -> SHA-256 from the "sha256-<abi>:" lines. */
        public final Map<String, String> sha256ByAbi = new HashMap<>();
        /** ABI -> APK asset for that ABI. */
        public final Map<String, ApkAsset> apkByAbi = new LinkedHashMap<>();
        /** ABI chosen for this device, or null if the release has no APK for it. */
        public String abi;
        public String sha256;
        public String apkUrl;
        public String apkName;
        public long apkSize;
        public String pageUrl;
    }

    /** Automatic check on launch, at most once a day. */
    public static void checkOnLaunch(Activity activity) {
        if (sCheckedThisSession) return;
        sCheckedThisSession = true;
        SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long last = prefs.getLong(KEY_LAST_CHECK, 0);
        long now = System.currentTimeMillis();
        if (now - last < DAY_MS && now >= last) return;
        check(activity, false);
    }

    /** Manual check from Settings. Always reports the result. */
    public static void checkManually(Activity activity) {
        Toast.makeText(activity, R.string.trg_update_checking, Toast.LENGTH_SHORT).show();
        check(activity, true);
    }

    private static void check(Activity activity, boolean manual) {
        PojavApplication.sExecutorService.execute(() -> {
            ReleaseInfo newest = null;
            String error = null;
            try {
                newest = findNewestRelease(fetchReleases(activity));
                activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();
            } catch (Exception e) {
                Log.w(TAG, "Update check failed", e);
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final ReleaseInfo release = newest;
            final String err = error;
            Tools.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (err != null) {
                    if (manual) Toast.makeText(activity, activity.getString(R.string.trg_update_check_failed, err), Toast.LENGTH_LONG).show();
                    return;
                }
                if (release == null || release.build <= BuildConfig.TRG_BUILD) {
                    if (manual) Toast.makeText(activity, activity.getString(R.string.trg_update_up_to_date, BuildConfig.VERSION_NAME), Toast.LENGTH_LONG).show();
                    return;
                }
                int skipped = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SKIPPED_BUILD, 0);
                if (!manual && skipped >= release.build) return;
                showUpdateDialog(activity, release, manual);
            });
        });
    }

    private static String fetchReleases(Context ctx) throws IOException {
        // Debug-only test hook: if cache/trg_update_mock.json exists, use it instead of GitHub.
        if (BuildConfig.DEBUG) {
            File mock = new File(ctx.getCacheDir(), "trg_update_mock.json");
            if (mock.isFile()) {
                Log.i(TAG, "Using mock release list " + mock);
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(mock), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line).append('\n');
                }
                return sb.toString();
            }
        }
        return httpGet(RELEASES_URL);
    }

    private static String httpGet(String url) throws IOException {
        HttpURLConnection conn = openHttps(url, "application/vnd.github+json");
        try {
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[8192];
                int n;
                while ((n = r.read(buf)) != -1) sb.append(buf, 0, n);
            }
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    /** Opens an HTTPS connection, following redirects but never downgrading to plain HTTP. */
    private static HttpURLConnection openHttps(String url, String accept) throws IOException {
        String current = url;
        for (int redirects = 0; redirects < 6; redirects++) {
            if (!current.toLowerCase(Locale.ROOT).startsWith("https://")) throw new IOException("Refusing non-HTTPS URL");
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", "TRG-Launcher/" + BuildConfig.VERSION_NAME);
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null) throw new IOException("Redirect without Location");
                current = new URL(new URL(current), location).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    public static class ApkAsset {
        public String url;
        public String name;
        public long size;
    }

    /** Normalizes an ABI name so "arm64_v8a" and "arm64-v8a" compare equal. */
    static String normalizeAbi(String abi) {
        return abi == null ? "" : abi.trim().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** Extracts the ABI from an asset name like "TRG-Launcher-arm64-v8a.apk", or null. */
    static String abiOfAsset(String name) {
        String n = normalizeAbi(name);
        if (!n.endsWith(".apk")) return null;
        n = n.substring(0, n.length() - 4);
        // Longest names first so "x86" never matches "x86-64".
        for (String abi : new String[]{"arm64-v8a", "armeabi-v7a", "x86-64", "x86", "armeabi"}) {
            if (n.endsWith("-" + abi) || n.endsWith("_" + abi) || n.equals(abi)) return abi;
        }
        return null;
    }

    /** Picks the APK for this device: the primary ABI first, then the other supported ABIs. */
    static void selectApkForDevice(ReleaseInfo info) {
        String[] abis = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS : new String[]{Build.CPU_ABI};
        info.abi = null;
        info.apkUrl = null;
        info.apkName = null;
        info.sha256 = null;
        for (String abi : abis) {
            String key = normalizeAbi(abi);
            ApkAsset a = info.apkByAbi.get(key);
            if (a == null) continue;
            info.abi = key;
            info.apkUrl = a.url;
            info.apkName = a.name;
            info.apkSize = a.size;
            info.sha256 = info.sha256ByAbi.get(key);
            Log.i(TAG, "Selected update APK " + a.name + " for ABI " + key);
            return;
        }
        Log.w(TAG, "Release " + info.tag + " has no APK for ABIs " + java.util.Arrays.toString(abis));
    }

    static ReleaseInfo findNewestRelease(String json) throws Exception {
        JSONArray arr = new JSONArray(json);
        ReleaseInfo best = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            if (o.optBoolean("draft", false)) continue;
            String body = o.optString("body", "");
            String tag = o.optString("tag_name", "");
            int build = -1;
            Matcher m = BUILD_LINE.matcher(body);
            if (m.find()) build = Integer.parseInt(m.group(1));
            else {
                Matcher t = BUILD_TAG.matcher(tag);
                if (t.find()) build = Integer.parseInt(t.group(1));
            }
            if (build < 0) continue;
            if (best != null && build <= best.build) continue;

            ReleaseInfo info = new ReleaseInfo();
            info.build = build;
            info.tag = tag;
            info.name = o.optString("name", tag);
            info.notes = body;
            info.pageUrl = o.optString("html_url", "");
            Matcher s = SHA_LINE.matcher(body);
            while (s.find()) {
                info.sha256ByAbi.put(normalizeAbi(s.group(1)), s.group(2).toLowerCase(Locale.ROOT));
            }
            JSONArray assets = o.optJSONArray("assets");
            if (assets != null) {
                for (int j = 0; j < assets.length(); j++) {
                    JSONObject a = assets.getJSONObject(j);
                    String an = a.optString("name", "");
                    String abi = abiOfAsset(an);
                    if (abi == null) continue;
                    ApkAsset asset = new ApkAsset();
                    asset.url = a.optString("browser_download_url", "");
                    asset.name = an;
                    asset.size = a.optLong("size", 0);
                    info.apkByAbi.put(abi, asset);
                }
            }
            selectApkForDevice(info);
            best = info;
        }
        return best;
    }

    private static String cleanNotes(String body) {
        StringBuilder sb = new StringBuilder();
        for (String line : body.split("\\r?\\n")) {
            if (BUILD_LINE.matcher(line).matches() || SHA_LINE.matcher(line).matches()) continue;
            sb.append(line.replaceFirst("^#+\\s*", "")).append('\n');
        }
        return sb.toString().trim();
    }

    private static void showUpdateDialog(Activity activity, ReleaseInfo release, boolean manual) {
        View view = LayoutInflater.from(activity).inflate(R.layout.dialog_trg_update, null);
        TextView title = view.findViewById(R.id.trg_update_title);
        TextView versions = view.findViewById(R.id.trg_update_versions);
        TextView notes = view.findViewById(R.id.trg_update_notes);
        ProgressBar progress = view.findViewById(R.id.trg_update_progress);
        TextView progressText = view.findViewById(R.id.trg_update_progress_text);

        title.setText(R.string.trg_update_available_title);
        versions.setText(activity.getString(R.string.trg_update_versions,
                BuildConfig.VERSION_NAME, release.name == null || release.name.isEmpty() ? release.tag : release.name));
        String cleaned = cleanNotes(release.notes == null ? "" : release.notes);
        notes.setText(cleaned.isEmpty() ? activity.getString(R.string.trg_update_no_notes) : cleaned);

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setView(view)
                .setPositiveButton(R.string.trg_update_button, null)
                .setNegativeButton(R.string.trg_update_later, null)
                .setNeutralButton(manual ? null : activity.getString(R.string.trg_update_skip), null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(0xFF10B981);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                if (release.apkUrl == null || release.apkUrl.isEmpty()) {
                    Toast.makeText(activity, activity.getString(R.string.trg_update_no_apk,
                            Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : ""),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                if (release.sha256 == null) {
                    Toast.makeText(activity, R.string.trg_update_no_hash, Toast.LENGTH_LONG).show();
                    return;
                }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
                dialog.setCancelable(false);
                progress.setVisibility(View.VISIBLE);
                progressText.setVisibility(View.VISIBLE);
                downloadAndInstall(activity, release, dialog, progress, progressText);
            });
            if (!manual) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                    activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                            .putInt(KEY_SKIPPED_BUILD, release.build).apply();
                    dialog.dismiss();
                });
            }
        });
        dialog.show();
    }

    private static void downloadAndInstall(Activity activity, ReleaseInfo release, AlertDialog dialog,
                                           ProgressBar progress, TextView progressText) {
        PojavApplication.sExecutorService.execute(() -> {
            File dir = new File(activity.getCacheDir(), "trg-updates");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File apk = new File(dir, "TRG-Launcher-build" + release.build + ".apk");
            try {
                String actual = downloadHttps(release.apkUrl, apk, (done, total) -> Tools.runOnUiThread(() -> {
                    if (total > 0) {
                        int pct = (int) (done * 100 / total);
                        progress.setIndeterminate(false);
                        progress.setProgress(pct);
                        progressText.setText(activity.getString(R.string.trg_update_downloading_pct, pct,
                                done / 1048576, total / 1048576));
                    } else {
                        progress.setIndeterminate(true);
                        progressText.setText(activity.getString(R.string.trg_update_downloading_mb, done / 1048576));
                    }
                }));
                Tools.runOnUiThread(() -> progressText.setText(R.string.trg_update_verifying));
                if (!release.sha256.equalsIgnoreCase(actual)) {
                    //noinspection ResultOfMethodCallIgnored
                    apk.delete();
                    throw new SecurityException(activity.getString(R.string.trg_update_hash_mismatch));
                }
                Log.i(TAG, "Update APK verified, sha256=" + actual);
                Tools.runOnUiThread(() -> {
                    dialog.dismiss();
                    requestInstall(activity, apk);
                });
            } catch (Exception e) {
                Log.w(TAG, "Update download failed", e);
                //noinspection ResultOfMethodCallIgnored
                apk.delete();
                final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                Tools.runOnUiThread(() -> {
                    dialog.dismiss();
                    new AlertDialog.Builder(activity)
                            .setTitle(R.string.trg_update_failed_title)
                            .setMessage(msg)
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                });
            }
        });
    }

    private interface ProgressCb { void onProgress(long done, long total); }

    private static String downloadHttps(String url, File out, ProgressCb cb) throws Exception {
        HttpURLConnection conn = openHttps(url, "application/octet-stream");
        try {
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            long total = conn.getContentLength();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long done = 0;
            long lastUi = 0;
            byte[] buf = new byte[65536];
            try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(out)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                    digest.update(buf, 0, n);
                    done += n;
                    long now = System.currentTimeMillis();
                    if (now - lastUi > 250) {
                        lastUi = now;
                        cb.onProgress(done, total);
                    }
                }
            }
            cb.onProgress(done, total);
            StringBuilder sb = new StringBuilder();
            for (byte b : digest.digest()) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    /** Launches the system package installer, asking for the "install unknown apps" permission if needed. */
    public static void requestInstall(Activity activity, File apk) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            sPendingInstall = apk;
            new AlertDialog.Builder(activity)
                    .setTitle(R.string.trg_update_permission_title)
                    .setMessage(R.string.trg_update_permission_message)
                    .setPositiveButton(R.string.trg_update_permission_open, (d, w) -> {
                        try {
                            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName()));
                            activity.startActivity(i);
                        } catch (Exception e) {
                            Toast.makeText(activity, R.string.trg_update_permission_failed, Toast.LENGTH_LONG).show();
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        launchInstaller(activity, apk);
    }

    /** Call from the launcher activity's onResume to continue after the permission screen. */
    public static void onResume(Activity activity) {
        File pending = sPendingInstall;
        if (pending == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) return;
        sPendingInstall = null;
        if (pending.isFile()) launchInstaller(activity, pending);
    }

    private static void launchInstaller(Activity activity, File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(activity, BuildConfig.APPLICATION_ID + ".trgupdates", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "Could not start installer", e);
            Toast.makeText(activity, activity.getString(R.string.trg_update_installer_failed, String.valueOf(e.getMessage())), Toast.LENGTH_LONG).show();
        }
    }
}
