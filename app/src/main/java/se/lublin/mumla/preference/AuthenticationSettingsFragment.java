package se.lublin.mumla.preference;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import androidx.preference.Preference;

import se.lublin.mumla.R;

public class AuthenticationSettingsFragment extends MumlaPreferenceFragment {
    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        setPreferencesFromResource(R.xml.settings_authentication, rootKey);
        bindExplicitActivity("certificateGenerate", CertificateGenerateActivity.class);
        bindExplicitActivity("certificateSelect", CertificateSelectActivity.class);
        bindExplicitActivity("certificateImport", CertificateImportActivity.class);
        bindExplicitActivity("certificateExport", CertificateExportActivity.class);
        bindExplicitActivity("clearTrust", ServerCertificateClearActivity.class);
    }

    private void bindExplicitActivity(String key, Class<? extends Activity> targetActivity) {
        Preference pref = findPreference(key);
        if (pref != null) {
            pref.setOnPreferenceClickListener(preference -> {
                if (isAdded() && getContext() != null) {
                    startActivity(new Intent(getContext(), targetActivity));
                }
                return true;
            });
        }
    }
}
