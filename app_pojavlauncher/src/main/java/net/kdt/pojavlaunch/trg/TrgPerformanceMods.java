package net.kdt.pojavlaunch.trg;

import android.content.Context;
import android.util.Log;
import android.widget.Toast;

import net.kdt.pojavlaunch.R;
import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.value.launcherprofiles.MinecraftProfile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * TRG Launcher: downloads performance mods for Fabric/Quilt profiles from Modrinth at runtime.
 * Mod jars are never bundled in the APK (Sodium's license restricts redistribution).
 *
 * Sodium is intentionally NOT installed by default: this launcher treats Sodium as unsupported.
 * Pressing PLAY with Sodium installed stops on a warning whose only action is
 * "Delete Sodium and Launch", unless the experimental "Run sodium forcefully" switch is on.
 */
public final class TrgPerformanceMods {
    private static final String TAG = "TrgPerfMods";
    public static final String PREF_INSTALL_ON_CREATE = "trg_perf_mods_on_create";

    private static final class Mod {
        final String slug;       // Modrinth project slug
        final String modId;      // fabric.mod.json id
        final String filePrefix; // lowercase filename prefix
        final String label;
        Mod(String slug, String modId, String filePrefix, String label) {
            this.slug = slug; this.modId = modId; this.filePrefix = filePrefix; this.label = label;
        }
    }

    private static final Mod[] MODS = {
            new Mod("ferrite-core", "ferritecore", "ferritecore", "FerriteCore"),
            new Mod("modernfix", "modernfix", "modernfix", "ModernFix"),
    };

    private TrgPerformanceMods() {}

    /** True for Fabric or Quilt version ids, e.g. "fabric-loader-0.20.1-26.2". */
    public static boolean isFabricLike(String versionId) {
        if (versionId == null) return false;
        String v = versionId.toLowerCase(Locale.ROOT);
        return v.startsWith("fabric-loader-") || v.startsWith("quilt-loader-") || v.contains("fabric") || v.contains("quilt");
    }

    /** Finds the Minecraft version a Fabric/Quilt profile runs, from the version json's inheritsFrom. */
    public static String resolveGameVersion(String versionId) {
        if (versionId == null) return null;
        try {
            File json = new File(Tools.DIR_HOME_VERSION + "/" + versionId + "/" + versionId + ".json");
            if (json.isFile()) {
                JSONObject o = new JSONObject(Tools.read(json.getAbsolutePath()));
                String inherits = o.optString("inheritsFrom", "");
                if (!inherits.isEmpty()) return inherits;
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not read version json for " + versionId, e);
        }
        // Fallback: parse "fabric-loader-<loader>-<mc>" / "quilt-loader-<loader>-<mc>".
        for (String p : new String[]{"fabric-loader-", "quilt-loader-"}) {
            if (versionId.startsWith(p)) {
                String rest = versionId.substring(p.length());
                int dash = rest.indexOf('-');
                if (dash >= 0 && dash + 1 < rest.length()) return rest.substring(dash + 1);
            }
        }
        return versionId;
    }

    public interface Done { void onDone(String summary); }

    /** Installs the performance mods into the profile's mods folder on a background thread. */
    public static void installAsync(Context ctx, MinecraftProfile profile, Done done) {
        final Context app = ctx.getApplicationContext();
        final File modsDir = new File(Tools.getGameDirPath(profile), "mods");
        final String versionId = profile.lastVersionId;
        new Thread(() -> {
            String summary = install(app, modsDir, versionId);
            Tools.runOnUiThread(() -> {
                Toast.makeText(app, summary, Toast.LENGTH_LONG).show();
                if (done != null) done.onDone(summary);
            });
        }, "trg-perf-mods").start();
    }

    static String install(Context app, File modsDir, String versionId) {
        String mc = resolveGameVersion(versionId);
        boolean quilt = versionId != null && versionId.toLowerCase(Locale.ROOT).contains("quilt");
        //noinspection ResultOfMethodCallIgnored
        modsDir.mkdirs();
        List<String> installed = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> present = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Mod mod : MODS) {
            try {
                if (alreadyPresent(modsDir, mod)) {
                    Log.i(TAG, mod.label + " is already in " + modsDir + ", not overwriting");
                    present.add(mod.label);
                    continue;
                }
                JSONObject version = findVersion(mod.slug, quilt ? "quilt" : "fabric", mc);
                if (version == null && quilt) version = findVersion(mod.slug, "fabric", mc);
                if (version == null) {
                    Log.i(TAG, "No " + mod.label + " build for Minecraft " + mc + ", skipping");
                    skipped.add(mod.label);
                    continue;
                }
                JSONArray files = version.getJSONArray("files");
                JSONObject file = files.getJSONObject(0);
                for (int i = 0; i < files.length(); i++) {
                    if (files.getJSONObject(i).optBoolean("primary", false)) { file = files.getJSONObject(i); break; }
                }
                String filename = new File(file.getString("filename")).getName();
                String sha512 = file.getJSONObject("hashes").optString("sha512", "");
                String url = file.getString("url");
                if (sha512.isEmpty()) throw new IOException("Modrinth gave no sha512 for " + filename);
                File dest = new File(modsDir, filename);
                if (dest.exists()) {
                    Log.i(TAG, filename + " already exists, not overwriting");
                    present.add(mod.label);
                    continue;
                }
                File tmp = new File(modsDir, filename + ".trgpart");
                String actual = download(url, tmp);
                if (!sha512.equalsIgnoreCase(actual)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    throw new SecurityException("SHA-512 mismatch for " + filename);
                }
                if (!tmp.renameTo(dest)) throw new IOException("Could not save " + filename);
                Log.i(TAG, "Installed " + mod.label + " " + version.optString("version_number") + " for Minecraft " + mc + " (sha512 verified)");
                installed.add(mod.label);
            } catch (Exception e) {
                Log.w(TAG, "Could not install " + mod.label, e);
                failed.add(mod.label);
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!installed.isEmpty()) sb.append(app.getString(R.string.trg_perf_installed, join(installed)));
        if (!present.isEmpty()) sb.append(sb.length() > 0 ? " " : "").append(app.getString(R.string.trg_perf_present, join(present)));
        if (!skipped.isEmpty()) sb.append(sb.length() > 0 ? " " : "").append(app.getString(R.string.trg_perf_skipped, join(skipped), mc));
        if (!failed.isEmpty()) sb.append(sb.length() > 0 ? " " : "").append(app.getString(R.string.trg_perf_failed, join(failed)));
        if (sb.length() == 0) sb.append(app.getString(R.string.trg_perf_nothing));
        return sb.toString();
    }

    private static String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (String s : l) { if (sb.length() > 0) sb.append(", "); sb.append(s); }
        return sb.toString();
    }

    /** Looks for an existing copy by filename prefix or by the mod id inside the jar. */
    private static boolean alreadyPresent(File modsDir, Mod mod) {
        File[] files = modsDir.listFiles();
        if (files == null) return false;
        for (File f : files) {
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (!f.isFile() || !(n.endsWith(".jar") || n.endsWith(".jar.disabled"))) continue;
            if (n.startsWith(mod.filePrefix) || n.contains(mod.filePrefix)) return true;
            if (n.endsWith(".jar") && jarHasModId(f, mod.modId)) return true;
        }
        return false;
    }

    private static boolean jarHasModId(File jar, String modId) {
        try (ZipFile z = new ZipFile(jar)) {
            ZipEntry e = z.getEntry("fabric.mod.json");
            if (e == null) e = z.getEntry("quilt.mod.json");
            if (e == null) return false;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream in = z.getInputStream(e)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            }
            String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            JSONObject o = new JSONObject(text);
            String id = o.optString("id", "");
            if (id.isEmpty()) id = o.optJSONObject("quilt_loader") != null ? o.optJSONObject("quilt_loader").optString("id", "") : "";
            return modId.equalsIgnoreCase(id);
        } catch (Exception e) {
            return false;
        }
    }

    private static JSONObject findVersion(String slug, String loader, String mc) throws IOException {
        String url = "https://api.modrinth.com/v2/project/" + slug + "/version?loaders="
                + URLEncoder.encode("[\"" + loader + "\"]", "UTF-8")
                + "&game_versions=" + URLEncoder.encode("[\"" + mc + "\"]", "UTF-8");
        String body = get(url);
        try {
            JSONArray arr = new JSONArray(body);
            if (arr.length() == 0) return null;
            // Modrinth returns newest first; prefer the newest release, else the newest build.
            for (int i = 0; i < arr.length(); i++) {
                JSONObject v = arr.getJSONObject(i);
                if ("release".equals(v.optString("version_type"))) return v;
            }
            return arr.getJSONObject(0);
        } catch (Exception e) {
            throw new IOException("Bad Modrinth response for " + slug, e);
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        String current = url;
        for (int i = 0; i < 6; i++) {
            if (!current.toLowerCase(Locale.ROOT).startsWith("https://")) throw new IOException("Refusing non-HTTPS URL");
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "TRG-Launcher (github.com/TheRealGhost007/trg-launcher)");
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IOException("Redirect without Location");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code != 200) { c.disconnect(); throw new IOException("HTTP " + code + " for " + current); }
            return c;
        }
        throw new IOException("Too many redirects");
    }

    private static String get(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = new BufferedInputStream(c.getInputStream())) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    /** Downloads to out and returns the lowercase hex SHA-512 of the downloaded bytes. */
    private static String download(String url, File out) throws Exception {
        HttpURLConnection c = open(url);
        MessageDigest md = MessageDigest.getInstance("SHA-512");
        try (InputStream in = new BufferedInputStream(c.getInputStream()); FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                fos.write(buf, 0, n);
                md.update(buf, 0, n);
            }
        } finally {
            c.disconnect();
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }
}
