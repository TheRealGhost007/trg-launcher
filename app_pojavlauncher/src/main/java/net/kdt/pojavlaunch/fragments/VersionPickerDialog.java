package net.kdt.pojavlaunch.fragments;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.DialogFragment;

import net.kdt.pojavlaunch.JMinecraftVersionList;
import net.kdt.pojavlaunch.JavaGUILauncherActivity;
import net.kdt.pojavlaunch.PojavApplication;
import net.kdt.pojavlaunch.R;
import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.extra.ExtraConstants;
import net.kdt.pojavlaunch.extra.ExtraCore;
import net.kdt.pojavlaunch.modloaders.FabricVersion;
import net.kdt.pojavlaunch.modloaders.FabriclikeUtils;
import net.kdt.pojavlaunch.modloaders.ForgeDownloadTask;
import net.kdt.pojavlaunch.modloaders.ForgeUtils;
import net.kdt.pojavlaunch.modloaders.ModloaderDownloadListener;
import net.kdt.pojavlaunch.progresskeeper.ProgressKeeper;
import net.kdt.pojavlaunch.utils.DownloadUtils;
import net.kdt.pojavlaunch.value.launcherprofiles.LauncherProfiles;
import net.kdt.pojavlaunch.value.launcherprofiles.MinecraftProfile;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * TRG Launcher: a version picker that opens straight from the main screen.
 * Lets the user pick a vanilla Minecraft release (or snapshot), or install
 * Fabric, Forge or Quilt for a chosen Minecraft version, without going
 * through the profile editor. The choice is saved to the current profile.
 */
public class VersionPickerDialog extends DialogFragment {
    public static final String TAG = "VersionPickerDialog";

    public interface OnVersionChangedListener {
        void onVersionChanged();
    }

    private enum Loader { VANILLA, FABRIC, FORGE, QUILT }
    private CheckBox mPerfModsCheckbox;

    private static class Entry {
        final String id;       // version id to select / install for
        final String label;    // text shown in the list
        final boolean snapshot;
        Entry(String id, String label, boolean snapshot) {
            this.id = id; this.label = label; this.snapshot = snapshot;
        }
    }

    private OnVersionChangedListener mListener;
    private Loader mLoader = Loader.VANILLA;
    private final List<Entry> mVanillaEntries = new ArrayList<>();
    private final List<Entry> mFabricEntries = new ArrayList<>();
    private final List<Entry> mQuiltEntries = new ArrayList<>();
    private final List<Entry> mForgeEntries = new ArrayList<>();
    private List<String> mForgeVersions = null;
    private boolean mVanillaRequested = false;

    private TextView mCurrentText, mStatus, mHint;
    private ProgressBar mProgress;
    private ListView mList;
    private EditText mSearch;
    private CheckBox mSnapshots;
    private final TextView[] mChips = new TextView[4];
    private final EntryAdapter mAdapter = new EntryAdapter();
    private int mLoadGeneration = 0;

    public void setOnVersionChangedListener(OnVersionChangedListener l) { mListener = l; }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        Context ctx = requireContext();
        View view = LayoutInflater.from(ctx).inflate(R.layout.dialog_trg_version_picker, null);
        mCurrentText = view.findViewById(R.id.trg_picker_current);
        mStatus = view.findViewById(R.id.trg_picker_status);
        mHint = view.findViewById(R.id.trg_picker_hint);
        mProgress = view.findViewById(R.id.trg_picker_progress);
        mList = view.findViewById(R.id.trg_picker_list);
        mSearch = view.findViewById(R.id.trg_picker_search);
        mSnapshots = view.findViewById(R.id.trg_picker_snapshots);
        mChips[0] = view.findViewById(R.id.trg_chip_vanilla);
        mChips[1] = view.findViewById(R.id.trg_chip_fabric);
        mChips[2] = view.findViewById(R.id.trg_chip_forge);
        mChips[3] = view.findViewById(R.id.trg_chip_quilt);

        mList.setAdapter(mAdapter);
        mChips[0].setOnClickListener(v -> selectLoader(Loader.VANILLA));
        mChips[1].setOnClickListener(v -> selectLoader(Loader.FABRIC));
        mChips[2].setOnClickListener(v -> selectLoader(Loader.FORGE));
        mChips[3].setOnClickListener(v -> selectLoader(Loader.QUILT));
        mPerfModsCheckbox = view.findViewById(R.id.trg_picker_perf_mods);
        if (mPerfModsCheckbox != null) {
            mPerfModsCheckbox.setChecked(net.kdt.pojavlaunch.prefs.LauncherPreferences.DEFAULT_PREF
                    .getBoolean(net.kdt.pojavlaunch.trg.TrgPerformanceMods.PREF_INSTALL_ON_CREATE, true));
        }
        mSnapshots.setOnCheckedChangeListener((b, checked) -> refreshList());
        mSearch.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) { refreshList(); }
            public void afterTextChanged(Editable s) {}
        });
        mList.setOnItemClickListener((parent, v, position, id) -> onEntryClicked(mAdapter.getItem(position)));

        updateCurrentText();
        selectLoader(Loader.VANILLA);

        return new AlertDialog.Builder(ctx)
                .setTitle(R.string.trg_picker_title)
                .setView(view)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
    }

    private String currentVersionId() {
        try {
            LauncherProfiles.load();
            MinecraftProfile p = LauncherProfiles.getCurrentProfile();
            return p.lastVersionId == null ? "" : p.lastVersionId;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void updateCurrentText() {
        if (mCurrentText != null)
            mCurrentText.setText(getString(R.string.trg_picker_current, describeVersion(currentVersionId())));
    }

    /** Turns raw version ids like "fabric-loader-0.16.9-1.21.1" into "Fabric 1.21.1". */
    public static String describeVersion(String id) {
        if (id == null || id.isEmpty()) return "?";
        String lower = id.toLowerCase(Locale.ROOT);
        if (lower.startsWith("fabric-loader-")) {
            String rest = id.substring("fabric-loader-".length());
            int dash = rest.indexOf('-');
            return "Fabric " + (dash >= 0 ? rest.substring(dash + 1) : rest);
        }
        if (lower.startsWith("quilt-loader-")) {
            String rest = id.substring("quilt-loader-".length());
            int dash = rest.indexOf('-');
            return "Quilt " + (dash >= 0 ? rest.substring(dash + 1) : rest);
        }
        if (lower.contains("forge")) {
            // e.g. 1.20.1-forge-47.2.0 or 1.7.10-Forge10.13.4.1614-1.7.10
            String mc = id.substring(0, lower.indexOf("forge")).replaceAll("-$", "");
            return "Forge " + (mc.isEmpty() ? id : mc);
        }
        if (lower.contains("neoforge") || lower.startsWith("neoforge-")) return "NeoForge " + id;
        return "Vanilla " + id;
    }

    private void selectLoader(Loader loader) {
        mLoader = loader;
        Loader[] all = Loader.values();
        for (int i = 0; i < all.length; i++) mChips[i].setSelected(all[i] == loader);
        switch (loader) {
            case VANILLA: mHint.setText(R.string.trg_picker_hint_vanilla); break;
            case FABRIC: mHint.setText(R.string.trg_picker_hint_fabric); break;
            case QUILT: mHint.setText(R.string.trg_picker_hint_quilt); break;
            case FORGE: mHint.setText(R.string.trg_picker_hint_forge); break;
        }
        mSnapshots.setVisibility(loader == Loader.VANILLA ? View.VISIBLE : View.GONE);
        if (mPerfModsCheckbox != null) {
            mPerfModsCheckbox.setVisibility(loader == Loader.FABRIC || loader == Loader.QUILT ? View.VISIBLE : View.GONE);
        }
        loadEntries();
    }

    private List<Entry> currentEntries() {
        switch (mLoader) {
            case FABRIC: return mFabricEntries;
            case FORGE: return mForgeEntries;
            case QUILT: return mQuiltEntries;
            default: return mVanillaEntries;
        }
    }

    private void loadEntries() {
        final int generation = ++mLoadGeneration;
        final Loader loader = mLoader;
        if (!currentEntries().isEmpty()) {
            showLoading(false);
            refreshList();
            return;
        }
        showLoading(true);
        mAdapter.setEntries(Collections.emptyList(), "");
        PojavApplication.sExecutorService.execute(() -> {
            List<Entry> loaded = new ArrayList<>();
            try {
                switch (loader) {
                    case VANILLA: loaded = loadVanilla(); break;
                    case FABRIC: loaded = loadFabricLike(FabriclikeUtils.FABRIC_UTILS); break;
                    case QUILT: loaded = loadFabricLike(FabriclikeUtils.QUILT_UTILS); break;
                    case FORGE: loaded = loadForge(); break;
                }
            } catch (Exception e) {
                loaded = new ArrayList<>();
            }
            final List<Entry> result = loaded;
            Tools.runOnUiThread(() -> {
                if (!isAdded() || generation != mLoadGeneration) return;
                currentEntriesFor(loader).clear();
                currentEntriesFor(loader).addAll(result);
                showLoading(false);
                refreshList();
                if (result.isEmpty()) showStatus(getString(R.string.trg_picker_offline));
            });
        });
    }

    private List<Entry> currentEntriesFor(Loader loader) {
        switch (loader) {
            case FABRIC: return mFabricEntries;
            case FORGE: return mForgeEntries;
            case QUILT: return mQuiltEntries;
            default: return mVanillaEntries;
        }
    }

    private List<Entry> loadVanilla() {
        List<Entry> out = new ArrayList<>();
        JMinecraftVersionList list = (JMinecraftVersionList) ExtraCore.getValue(ExtraConstants.RELEASE_TABLE);
        if (list != null && list.versions != null) {
            for (JMinecraftVersionList.Version v : list.versions) {
                boolean release = "release".equals(v.type);
                out.add(new Entry(v.id, release ? v.id : v.id + "  (" + v.type.replace("old_", "").replace('_', ' ') + ")", !release));
            }
        }
        if (out.isEmpty()) {
            // Fall back to the version list cached by AsyncVersionList.
            File cached = new File(Tools.DIR_CACHE, "version_list.json");
            if (cached.isFile()) {
                try {
                    JMinecraftVersionList c = Tools.GLOBAL_GSON.fromJson(Tools.read(cached.getAbsolutePath()), JMinecraftVersionList.class);
                    if (c != null && c.versions != null) {
                        for (JMinecraftVersionList.Version v : c.versions) {
                            boolean release = "release".equals(v.type);
                            out.add(new Entry(v.id, release ? v.id : v.id + "  (" + v.type.replace("old_", "").replace('_', ' ') + ")", !release));
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        if (out.isEmpty()) {
            // Version list not loaded yet (e.g. offline at startup): try Mojang directly.
            try {
                String json = DownloadUtils.downloadString("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json");
                JMinecraftVersionList fetched = Tools.GLOBAL_GSON.fromJson(json, JMinecraftVersionList.class);
                if (fetched != null && fetched.versions != null) {
                    for (JMinecraftVersionList.Version v : fetched.versions) {
                        boolean release = "release".equals(v.type);
                        out.add(new Entry(v.id, release ? v.id : v.id + "  (" + v.type.replace("old_", "").replace('_', ' ') + ")", !release));
                    }
                }
            } catch (Exception ignored) {}
        }
        // Always offer versions that are already installed locally.
        String[] installed = new File(Tools.DIR_HOME_VERSION).list();
        if (installed != null) {
            Set<String> known = new HashSet<>();
            for (Entry e : out) known.add(e.id);
            for (String s : installed) {
                if (!known.contains(s) && new File(Tools.DIR_HOME_VERSION, s + "/" + s + ".json").isFile())
                    out.add(0, new Entry(s, s, false));
            }
        }
        return out;
    }

    private List<Entry> loadFabricLike(FabriclikeUtils utils) throws IOException {
        List<Entry> out = new ArrayList<>();
        FabricVersion[] versions = utils.downloadGameVersions();
        if (versions != null) {
            for (FabricVersion v : versions) {
                if (v.stable) out.add(new Entry(v.version, v.version, false));
            }
        }
        return out;
    }

    private List<Entry> loadForge() throws IOException {
        List<Entry> out = new ArrayList<>();
        List<String> versions = ForgeUtils.downloadForgeVersions();
        if (versions == null) return out;
        mForgeVersions = versions;
        Set<String> seen = new HashSet<>();
        // Forge lists oldest first; show newest Minecraft versions first.
        for (int i = versions.size() - 1; i >= 0; i--) {
            String full = versions.get(i);
            int dash = full.indexOf('-');
            if (dash <= 0) continue;
            String mc = full.substring(0, dash);
            if (seen.add(mc)) out.add(new Entry(mc, mc, false));
        }
        return out;
    }

    private void refreshList() {
        String query = mSearch.getText().toString().trim().toLowerCase(Locale.ROOT);
        boolean snapshots = mSnapshots.isChecked();
        List<Entry> shown = new ArrayList<>();
        for (Entry e : currentEntries()) {
            if (mLoader == Loader.VANILLA && e.snapshot && !snapshots && !e.id.equals(currentVersionId())) continue;
            if (!query.isEmpty() && !e.id.toLowerCase(Locale.ROOT).contains(query)) continue;
            shown.add(e);
        }
        mAdapter.setEntries(shown, currentVersionId());
        if (mProgress.getVisibility() != View.VISIBLE) {
            if (shown.isEmpty() && !currentEntries().isEmpty()) showStatus(getString(R.string.trg_picker_none));
            else if (!shown.isEmpty()) mStatus.setVisibility(View.GONE);
        }
    }

    private void showLoading(boolean loading) {
        mProgress.setVisibility(loading ? View.VISIBLE : View.GONE);
        if (loading) {
            mStatus.setText(R.string.trg_picker_loading);
            mStatus.setVisibility(View.VISIBLE);
        } else {
            mStatus.setVisibility(View.GONE);
        }
    }

    private void showStatus(String text) {
        mStatus.setText(text);
        mStatus.setVisibility(View.VISIBLE);
    }

    private void onEntryClicked(Entry entry) {
        if (entry == null) return;
        switch (mLoader) {
            case VANILLA:
                setCurrentProfileVersion(entry.id);
                notifyChanged();
                dismissAllowingStateLoss();
                break;
            case FABRIC:
                installFabricLike(FabriclikeUtils.FABRIC_UTILS, entry.id);
                break;
            case QUILT:
                installFabricLike(FabriclikeUtils.QUILT_UTILS, entry.id);
                break;
            case FORGE:
                installForge(entry.id);
                break;
        }
    }

    private void setCurrentProfileVersion(String versionId) {
        LauncherProfiles.load();
        MinecraftProfile p = LauncherProfiles.getCurrentProfile();
        p.lastVersionId = versionId;
        LauncherProfiles.write();
    }

    private void notifyChanged() {
        if (mListener != null) mListener.onVersionChanged();
    }

    private boolean busy() {
        if (ProgressKeeper.hasOngoingTasks()) {
            Toast.makeText(requireContext(), R.string.trg_picker_busy, Toast.LENGTH_LONG).show();
            return true;
        }
        return false;
    }

    /** Installs the newest stable Fabric/Quilt loader for the chosen game version into the current profile. */
    private void installFabricLike(FabriclikeUtils utils, String gameVersion) {
        if (busy()) return;
        final Context appCtx = requireContext().getApplicationContext();
        final String loaderName = utils.getName();
        Toast.makeText(appCtx, getString(R.string.trg_picker_installing, loaderName, gameVersion), Toast.LENGTH_SHORT).show();
        dismissAllowingStateLoss();
        PojavApplication.sExecutorService.execute(() -> {
            try {
                FabricVersion[] loaders = utils.downloadLoaderVersions(gameVersion);
                if (loaders == null || loaders.length == 0) throw new IOException("No " + loaderName + " loader for " + gameVersion);
                String loaderVersion = loaders[0].version;
                for (FabricVersion lv : loaders) {
                    if (lv.stable) { loaderVersion = lv.version; break; }
                }
                String json = DownloadUtils.downloadString(utils.createJsonDownloadUrl(gameVersion, loaderVersion));
                String versionId;
                try {
                    versionId = new JSONObject(json).getString("id");
                } catch (JSONException e) {
                    throw new IOException("Bad " + loaderName + " metadata", e);
                }
                File dir = new File(Tools.DIR_HOME_VERSION, versionId);
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                Tools.write(new File(dir, versionId + ".json").getAbsolutePath(), json);
                final boolean perf = mPerfModsCheckbox != null && mPerfModsCheckbox.isChecked();
                Tools.runOnUiThread(() -> {
                    setCurrentProfileVersion(versionId);
                    // TRG Launcher: download performance mods into the current profile's mods folder.
                    if (perf) {
                        LauncherProfiles.load();
                        net.kdt.pojavlaunch.trg.TrgPerformanceMods.installAsync(appCtx, LauncherProfiles.getCurrentProfile(), null);
                    }
                    notifyChanged();
                    Toast.makeText(appCtx, appCtx.getString(R.string.trg_picker_installed, loaderName, gameVersion), Toast.LENGTH_LONG).show();
                });
            } catch (Exception e) {
                Tools.runOnUiThread(() -> Toast.makeText(appCtx, appCtx.getString(R.string.trg_picker_install_failed, loaderName, gameVersion), Toast.LENGTH_LONG).show());
            }
        });
    }

    /** Downloads the newest Forge installer for the chosen game version and runs it (same as the built-in Forge installer). */
    private void installForge(String gameVersion) {
        if (busy()) return;
        final Context ctx = requireContext();
        final Context appCtx = ctx.getApplicationContext();
        List<String> versions = mForgeVersions;
        String best = null;
        if (versions != null) {
            // The list is oldest first, so the last match is the newest Forge build.
            for (String full : versions) {
                if (full.startsWith(gameVersion + "-")) best = full;
            }
        }
        if (best == null) {
            Toast.makeText(ctx, getString(R.string.trg_picker_no_forge, gameVersion), Toast.LENGTH_LONG).show();
            return;
        }
        final String forgeVersion = best;
        Toast.makeText(appCtx, getString(R.string.trg_picker_installing, "Forge", gameVersion), Toast.LENGTH_SHORT).show();
        dismissAllowingStateLoss();
        ForgeDownloadTask task = new ForgeDownloadTask(new ModloaderDownloadListener() {
            @Override
            public void onDownloadFinished(File downloadedFile) {
                Tools.runOnUiThread(() -> {
                    Intent intent = new Intent(appCtx, JavaGUILauncherActivity.class);
                    ForgeUtils.addAutoInstallArgs(intent, downloadedFile, true);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    appCtx.startActivity(intent);
                });
            }
            @Override
            public void onDataNotAvailable() {
                Tools.runOnUiThread(() -> Toast.makeText(appCtx, appCtx.getString(R.string.trg_picker_no_forge, gameVersion), Toast.LENGTH_LONG).show());
            }
            @Override
            public void onDownloadError(Exception e) {
                Tools.runOnUiThread(() -> Toast.makeText(appCtx, appCtx.getString(R.string.trg_picker_install_failed, "Forge", gameVersion), Toast.LENGTH_LONG).show());
            }
        }, forgeVersion);
        new Thread(task, "TRG-Forge-Download").start();
    }

    private class EntryAdapter extends BaseAdapter {
        private List<Entry> mItems = new ArrayList<>();
        private String mCurrent = "";

        void setEntries(List<Entry> items, String current) {
            mItems = items;
            mCurrent = current == null ? "" : current;
            notifyDataSetChanged();
        }

        @Override public int getCount() { return mItems.size(); }
        @Override public Entry getItem(int position) { return mItems.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null)
                convertView = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_trg_version, parent, false);
            Entry e = mItems.get(position);
            ((TextView) convertView.findViewById(R.id.trg_version_name)).setText(e.label);
            boolean isCurrent = e.id.equals(mCurrent)
                    || (mLoader != Loader.VANILLA && describeVersion(mCurrent).equals(loaderPrefix() + e.id));
            convertView.findViewById(R.id.trg_version_badge).setVisibility(isCurrent ? View.VISIBLE : View.GONE);
            return convertView;
        }

        private String loaderPrefix() {
            switch (mLoader) {
                case FABRIC: return "Fabric ";
                case QUILT: return "Quilt ";
                case FORGE: return "Forge ";
                default: return "Vanilla ";
            }
        }
    }
}
