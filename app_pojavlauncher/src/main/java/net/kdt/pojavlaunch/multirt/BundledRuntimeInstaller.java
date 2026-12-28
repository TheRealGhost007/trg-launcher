package net.kdt.pojavlaunch.multirt;

import static net.kdt.pojavlaunch.Architecture.archAsString;
import static net.kdt.pojavlaunch.Tools.NATIVE_LIB_DIR;

import android.content.res.AssetManager;
import android.util.Log;

import net.kdt.pojavlaunch.Tools;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * TRG Launcher: installs the Java runtimes that are bundled inside the APK.
 *
 * Upstream Amethyst expects its CI to drop the "binpack" JRE 8 into
 * assets/components/jre. Builds made outside that CI (like ours) shipped with no
 * runtime at all, so pressing PLAY failed with "Failed to autopick runtime!".
 *
 * TRG Launcher bundles the official AngelAuraMC Android JRE tarballs
 * (jre{8,17,21,25}-android-{arch}.tar.xz, the same files the launcher otherwise
 * downloads) under assets/components/trg-jre/. Every tarball has a pinned
 * SHA-256 below and is verified before it is unpacked, so a corrupted or
 * tampered runtime is never installed.
 *
 * Installed runtimes are named Bundled-8 / Bundled-17 / Bundled-21 / Bundled-25.
 * They deliberately do not use the "Internal-*" names, because NewJREUtil treats
 * those as binpacks and would look for (missing) binpack assets to update them.
 */
public final class BundledRuntimeInstaller {
    private static final String TAG = "BundledRuntime";
    private static final String ASSET_DIR = "components/trg-jre";
    private static final String MARKER_FILE = "trg_bundled_sha256";
    public static final int[] BUNDLED_JAVA_VERSIONS = {8, 17, 21, 25};

    /** "<javaVersion>-<arch>" -> lowercase hex SHA-256 of the bundled tarball. */
    private static final Map<String, String> PINNED_SHA256;
    static {
        Map<String, String> m = new HashMap<>();
        m.put("8-arm", "9dbee3b09af5f170e2ed9dd596bc81d0e573c88f8bf760c59c8fadbb9073d1e7");
        m.put("8-arm64", "9a59124d9791957d55c68be664ab76831f336cf2e1e1cd4414220c6fdbf0e06d");
        m.put("8-x86", "b96ce49fab52b28688dccc1a7d85dfc6d0f4048636aac826e1967524b28f75af");
        m.put("8-x86_64", "b1fbcef4965c17925894febe8216d089c6dd47b37950b5f945a89616443c1d0e");
        m.put("17-arm", "4a9134f1ebf6340dd855805d351712462cddab6f3c2684da7e7da10ccf06648d");
        m.put("17-arm64", "e162c860fe05ee4a4e4af7606437419879f6c748386a7b09fa77d10db6a64091");
        m.put("17-x86", "223a2d54606a9eb853c8451cf1d6bda1a8f09cb357f40b790140e57d45731ed7");
        m.put("17-x86_64", "893e27d2aed8b40407f29fe939e2a0f193e5d55f72892a303db634b0808a2b61");
        m.put("21-arm", "96c297487def64666e379a9a363d9955c05b1a0b091b0cf24af88359a66f394a");
        m.put("21-arm64", "8d41ec401ee59f7722df60ed991f81ad146e130452804bfdd8a05d3436f7bbfe");
        m.put("21-x86", "9b8c7d10c5f751acb3b33506593da44ece52a0fd03e0b3c283ba08a7f285a40f");
        m.put("21-x86_64", "cb88723961f5f9ad63afa1f212eb199816c27cabfd7dc66567bde1d8fb69713b");
        m.put("25-arm", "9ae13aee9cba7b2d2d8f40965061667e876d7380d866f37a992db3eff296ffb5");
        m.put("25-arm64", "d3eb7afe2240c26728a1bb440502c5f18ac3883e932d202dd7f0c9bcbbce4c37");
        m.put("25-x86_64", "7fca862ee1b2d5fe23cd9c9c3d9b7ad3c241947ad1a6cc9464ef2e674867105d");
        PINNED_SHA256 = Collections.unmodifiableMap(m);
    }

    private BundledRuntimeInstaller() {}

    public static String runtimeName(int javaVersion) {
        return "Bundled-" + javaVersion;
    }

    private static String assetName(int javaVersion, String arch) {
        return "jre" + javaVersion + "-android-" + arch + ".tar.xz";
    }

    /** @return true if this APK bundles a runtime for this Java version and the current device arch. */
    public static boolean isBundled(AssetManager am, int javaVersion) {
        String arch = archAsString(Tools.DEVICE_ARCHITECTURE);
        if (!PINNED_SHA256.containsKey(javaVersion + "-" + arch)) return false;
        try (InputStream ignored = am.open(ASSET_DIR + "/" + assetName(javaVersion, arch))) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Make sure every bundled runtime for this device is installed.
     * Safe to call from several threads; installs are serialized.
     */
    public static synchronized void installAll(AssetManager am) {
        for (int v : BUNDLED_JAVA_VERSIONS) {
            try {
                installIfNeeded(am, v);
            } catch (Throwable t) {
                Log.e(TAG, "Failed to install bundled Java " + v, t);
            }
        }
    }

    /**
     * Make sure a runtime that can run the given Java version is installed.
     * Installs the smallest bundled runtime >= requiredVersion when nothing suitable exists yet.
     */
    public static synchronized void ensureRuntimeFor(AssetManager am, int requiredVersion) {
        if (MultiRTUtils.getNearestJreName(Math.max(requiredVersion, 8)) != null) return;
        for (int v : BUNDLED_JAVA_VERSIONS) {
            if (v < requiredVersion) continue;
            try {
                if (installIfNeeded(am, v)) return;
            } catch (Throwable t) {
                Log.e(TAG, "Failed to install bundled Java " + v, t);
            }
        }
        // Nothing suitable bundled (e.g. a future Java version): fall back to installing everything we have.
        installAll(am);
    }

    /** @return true if the runtime is installed (already present or freshly unpacked). */
    private static boolean installIfNeeded(AssetManager am, int javaVersion) throws IOException {
        String arch = archAsString(Tools.DEVICE_ARCHITECTURE);
        String key = javaVersion + "-" + arch;
        String expected = PINNED_SHA256.get(key);
        if (expected == null) return false; // e.g. Java 25 on x86, which upstream does not build

        String name = runtimeName(javaVersion);
        File runtimeDir = new File(Tools.MULTIRT_HOME, name);
        File marker = new File(runtimeDir, MARKER_FILE);
        if (marker.isFile() && expected.equalsIgnoreCase(readSmall(marker))
                && MultiRTUtils.read(name).javaVersion != 0) {
            return true;
        }
        // Already installed by an earlier download under the same name? Keep it if it works.
        if (!marker.exists() && runtimeDir.isDirectory() && MultiRTUtils.read(name).javaVersion == javaVersion) {
            return true;
        }

        String assetPath = ASSET_DIR + "/" + assetName(javaVersion, arch);
        File tmp = new File(Tools.DIR_CACHE, assetName(javaVersion, arch));
        try {
            String actual;
            try (InputStream in = am.open(assetPath)) {
                actual = copyAndHash(in, tmp);
            } catch (IOException e) {
                Log.w(TAG, "Bundled runtime asset missing: " + assetPath);
                return false;
            }
            if (!expected.equalsIgnoreCase(actual)) {
                Log.e(TAG, "SHA-256 mismatch for bundled runtime " + key + ": expected " + expected + ", got " + actual);
                return false;
            }
            Log.i(TAG, "Verified SHA-256 for bundled runtime " + key + ", installing as " + name);
            MultiRTUtils.installRuntimeNamed(NATIVE_LIB_DIR, new FileInputStream(tmp), name);
            MultiRTUtils.postPrepare(name);
            Tools.write(marker.getAbsolutePath(), expected);
            MultiRTUtils.forceReread(name);
            Log.i(TAG, "Installed bundled runtime " + name + " (Java " + MultiRTUtils.read(name).versionString + ")");
            return MultiRTUtils.read(name).javaVersion != 0;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static String readSmall(File f) {
        try {
            return Tools.read(f.getAbsolutePath()).trim();
        } catch (IOException e) {
            return "";
        }
    }

    private static String copyAndHash(InputStream in, File out) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 algorithm unavailable", e);
        }
        byte[] buf = new byte[65536];
        try (FileOutputStream fos = new FileOutputStream(out)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
                fos.write(buf, 0, n);
            }
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest.digest()) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }
}
