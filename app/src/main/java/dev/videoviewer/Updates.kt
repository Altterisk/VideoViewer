package dev.videoviewer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/** Checks GitHub for a newer release and downloads and installs its APK. */
object Updates {
    const val REPO = "Altterisk/VideoViewer"
    const val REPO_URL = "https://github.com/$REPO"
    private const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private const val DAY = 24 * 60 * 60 * 1000L
    /** SHA-256 of the certificate the GitHub release APKs are signed with. */
    private const val RELEASE_CERT = "7481efb062bff7bf6ed6cc82464c871494efb6a5fcec96fc5f95077d5a7a3555"

    data class Release(val version: String, val name: String, val notes: String, val apkUrl: String?, val pageUrl: String)

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun currentVersion(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    @Suppress("DEPRECATION")
    private fun certs(info: PackageInfo?): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) info?.signingInfo?.let {
            if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory
        } else info?.signatures
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.orEmpty().map { sig -> md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }

    @Suppress("DEPRECATION")
    private val SIG_FLAGS = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    private fun installedCerts(ctx: Context) = runCatching { certs(ctx.packageManager.getPackageInfo(ctx.packageName, SIG_FLAGS)) }.getOrDefault(emptySet())

    /** Builds signed with another key (built from source) can't install the release APK over themselves. */
    fun isOfficialBuild(ctx: Context) = RELEASE_CERT in installedCerts(ctx)

    /** "v1.10.0" > "1.9.2"; missing parts count as 0. */
    fun isNewer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").split('.', '-').map { it.toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Once a day at most, when automatic checks are on; quiet unless there is an update not skipped. */
    fun autoCheck(activity: Activity) {
        val prefs = Prefs(activity)
        if (!prefs.autoUpdateCheck) return
        val now = System.currentTimeMillis()
        if (now - prefs.lastUpdateCheck < DAY) return
        prefs.lastUpdateCheck = now
        fetch(activity) { release ->
            if (release != null && isNewer(release.version, currentVersion(activity)) &&
                release.version != prefs.skippedVersion) offer(activity, release, auto = true)
        }
    }

    /** From Settings: always says what it found. */
    fun manualCheck(activity: Activity) {
        Toast.makeText(activity, R.string.update_checking, Toast.LENGTH_SHORT).show()
        fetch(activity) { release ->
            when {
                release == null -> Toast.makeText(activity, R.string.update_failed, Toast.LENGTH_LONG).show()
                isNewer(release.version, currentVersion(activity)) -> offer(activity, release, auto = false)
                else -> Toast.makeText(activity, activity.getString(R.string.update_none, currentVersion(activity)), Toast.LENGTH_LONG).show()
            }
            Prefs(activity).lastUpdateCheck = System.currentTimeMillis()
        }
    }

    private fun fetch(activity: Activity, onResult: (Release?) -> Unit) {
        io.execute {
            val release = runCatching {
                val conn = (URL(LATEST).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 15_000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "VideoViewer-Android")
                }
                try {
                    if (conn.responseCode != 200) return@runCatching null
                    val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    val assets = json.optJSONArray("assets")
                    var apk: String? = null
                    if (assets != null) for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").endsWith(".apk", true)) { apk = a.optString("browser_download_url"); break }
                    }
                    val tag = json.optString("tag_name")
                    Release(tag.removePrefix("v"), json.optString("name").ifBlank { tag }, json.optString("body"),
                        apk, json.optString("html_url").ifBlank { "$REPO_URL/releases" })
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            main.post { if (!activity.isFinishing && !activity.isDestroyed) onResult(release) }
        }
    }

    private fun offer(activity: Activity, release: Release, auto: Boolean) {
        val text = activity.getString(R.string.update_message, release.version, currentVersion(activity))
        val canInstall = release.apkUrl != null && isOfficialBuild(activity)
        val b = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.update_available)
            .setView(notesView(activity, text, release.notes))
            .setPositiveButton(if (canInstall) R.string.update_install else R.string.update_open_page) { _, _ ->
                if (canInstall) download(activity, release) else activity.openUrl(release.pageUrl)
            }
            .setNegativeButton(R.string.later, null)
        if (auto) b.setNeutralButton(R.string.update_skip) { _, _ -> Prefs(activity).skippedVersion = release.version }
        b.show()
    }

    private fun download(activity: Activity, release: Release) {
        val dir = File(activity.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, "VideoViewer-${release.version}.apk")
        val bar = LinearProgressIndicator(activity).apply { isIndeterminate = true; max = 100 }
        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(activity).apply { setPadding(pad, pad / 2, pad, 0); addView(bar) }
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.update_downloading, release.version))
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancel.set(true) }
            .show()
        io.execute {
            val ok = runCatching {
                var url = URL(release.apkUrl)
                var conn: HttpURLConnection
                var hops = 0
                while (true) {   // GitHub answers with a redirect to its file host
                    conn = (url.openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        setRequestProperty("User-Agent", "VideoViewer-Android")
                    }
                    val code = conn.responseCode
                    if (code in 300..399 && hops++ < 5) {
                        url = URL(url, conn.getHeaderField("Location")); conn.disconnect(); continue
                    }
                    if (code != 200) error("HTTP $code")
                    break
                }
                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var lastPct = -1
                        while (!cancel.get()) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val pct = (done * 100 / total).toInt()
                                if (pct != lastPct) { lastPct = pct; main.post { bar.isIndeterminate = false; bar.setProgressCompat(pct, true) } }
                            }
                        }
                    }
                }
                conn.disconnect()
                !cancel.get() && (total <= 0 || file.length() == total)
            }.getOrDefault(false)
            main.post {
                runCatching { dialog.dismiss() }
                if (cancel.get() || activity.isDestroyed) { file.delete(); return@post }
                if (ok && !matches(activity, file, release)) {
                    file.delete()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.update_bad_apk)
                        .setMessage(R.string.update_bad_apk_text)
                        .setPositiveButton(R.string.update_open_page) { _, _ -> activity.openUrl(release.pageUrl) }
                        .setNegativeButton(R.string.close, null)
                        .show()
                } else if (ok) install(activity, file)
                else {
                    file.delete()
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.update_download_failed)
                        .setMessage(R.string.update_download_failed_text)
                        .setPositiveButton(R.string.update_open_page) { _, _ -> activity.openUrl(release.pageUrl) }
                        .setNegativeButton(R.string.close, null)
                        .show()
                }
            }
        }
    }

    /** The download must be this app, the announced version, and signed with the same key as the installed app. */
    private fun matches(ctx: Context, file: File, release: Release): Boolean {
        val info = runCatching { ctx.packageManager.getPackageArchiveInfo(file.path, SIG_FLAGS) }.getOrNull() ?: return false
        if (info.packageName != ctx.packageName || info.versionName != release.version) return false
        val got = certs(info)
        // Some older Android versions can't read an archive's signature; the installer still refuses a mismatch.
        return got.isEmpty() || got == installedCerts(ctx)
    }

    private fun install(activity: Activity, file: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", file)
        // The system installer asks to allow installs from this app the first time.
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Toast.makeText(activity, R.string.update_install_failed, Toast.LENGTH_LONG).show() }
    }

    /** Removes a downloaded APK once the update is installed. */
    fun cleanUp(ctx: Context) {
        File(ctx.cacheDir, "updates").deleteRecursively()
    }
}

fun Activity.openUrl(url: String) {
    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        .onFailure { Toast.makeText(this, url, Toast.LENGTH_LONG).show() }
}
