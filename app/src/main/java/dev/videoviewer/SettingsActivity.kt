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
            val activity = requireActivity()
            fun click(key: String, action: () -> Unit) =
                findPreference<androidx.preference.Preference>(key)?.setOnPreferenceClickListener { action(); true }
            findPreference<androidx.preference.Preference>("check_now")?.summary =
                "Installed: " + Updates.currentVersion(activity)
            click("check_now") { Updates.manualCheck(activity) }
            click("changelog") { About.showChangelog(activity) }
            click("crash_logs") { About.showCrashList(activity) { updateCrashSummary() } }
            click("report_bug") { About.report(activity, null) }
            click("source") { activity.openUrl(Updates.REPO_URL) }
            updateCrashSummary()
        }

        private fun updateCrashSummary() {
            val n = Crashes.list(requireContext()).size
            findPreference<androidx.preference.Preference>("crash_logs")?.summary =
                if (n == 0) getString(R.string.crash_none) else "$n saved · newest " + Crashes.title(Crashes.list(requireContext()).first())
        }
    }
}
