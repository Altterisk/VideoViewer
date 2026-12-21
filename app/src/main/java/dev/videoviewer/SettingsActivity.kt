package dev.videoviewer

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceFragmentCompat

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        findViewById<View>(R.id.root).padForSystemBars()
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.container, Fragment()).commit()
        }
    }

    class Fragment : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.settings, rootKey)
            findPreference<androidx.preference.Preference>("unhide_folders")?.setOnPreferenceClickListener {
                Prefs(requireContext()).hiddenFolders = emptySet()
                Library.load(requireContext())
                android.widget.Toast.makeText(requireContext(), "All folders are shown again", android.widget.Toast.LENGTH_SHORT).show()
                true
            }
        }
    }
}
