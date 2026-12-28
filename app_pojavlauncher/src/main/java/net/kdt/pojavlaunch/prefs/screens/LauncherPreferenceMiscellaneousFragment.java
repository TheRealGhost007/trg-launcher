package net.kdt.pojavlaunch.prefs.screens;

import android.content.pm.PackageManager;
import android.os.Bundle;

import androidx.preference.Preference;

import net.kdt.pojavlaunch.R;
import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.utils.GLInfoUtils;

public class LauncherPreferenceMiscellaneousFragment extends LauncherPreferenceFragment {
    @Override
    public void onCreatePreferences(Bundle b, String str) {
        addPreferencesFromResource(R.xml.pref_misc);
        Preference driverPreference = requirePreference("zinkPreferSystemDriver");
        PackageManager packageManager = driverPreference.getContext().getPackageManager();
        boolean supportsTurnip = Tools.checkVulkanSupport(packageManager) && GLInfoUtils.getGlInfo().isAdreno();
        driverPreference.setVisible(supportsTurnip);
        // TRG Launcher: force a full library/asset verification on the next PLAY
        Preference verifyFiles = findPreference("trg_verify_game_files");
        if (verifyFiles != null) {
            verifyFiles.setOnPreferenceClickListener(preference -> {
                net.kdt.pojavlaunch.trg.TrgVerifiedCache.requestFullVerify();
                android.widget.Toast.makeText(preference.getContext(), R.string.trg_verify_files_done, android.widget.Toast.LENGTH_LONG).show();
                return true;
            });
        }
    }
}
