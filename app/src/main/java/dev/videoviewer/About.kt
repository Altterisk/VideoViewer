package dev.videoviewer

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.Log
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Change log, crash logs and what the app shows about itself on launch. */
object About {

    // ---- launch ----

    /** One dialog at most: a crash report, else what's new after an update, else an available update. */
    fun onLaunch(activity: Activity) {
        val prefs = Prefs(activity)
        val version = Updates.currentVersion(activity)
        val crash = Crashes.unseen(activity)
        val pkg = activity.packageManager.getPackageInfo(activity.packageName, 0)
        // A fresh install is not an update; 1.1.0 and older did not record the version, so fall back on the install times.
        val firstRun = prefs.lastVersion == null && pkg.firstInstallTime == pkg.lastUpdateTime
        val updated = !firstRun && prefs.lastVersion != version
        if (prefs.lastVersion != version) { prefs.lastVersion = version; Updates.cleanUp(activity) }
        when {
            crash != null -> { Crashes.markSeen(activity); showCrashPrompt(activity, crash) }
            updated -> showChangelog(activity, onlyLatest = true)
            firstRun -> {}   // already the latest, and the media permission prompt is showing
            else -> Updates.autoCheck(activity)
        }
    }

    // ---- change log ----

    /** CHANGELOG.md, bundled at build time: "## 1.2.0 (2026-12-23)" sections, newest first. */
    private fun changelog(ctx: Context): String =
        runCatching { ctx.assets.open("CHANGELOG.md").bufferedReader().use { it.readText() } }.getOrDefault("")

    fun showChangelog(activity: Activity, onlyLatest: Boolean = false) {
        val all = changelog(activity).substringAfter("\n## ", "").let { if (it.isEmpty()) "" else "## $it" }
        val text = if (onlyLatest) all.split(Regex("\n(?=## )")).first() else all
        MaterialAlertDialogBuilder(activity)
            .setTitle(if (onlyLatest) activity.getString(R.string.whats_new_in, Updates.currentVersion(activity)) else activity.getString(R.string.changelog))
            .setView(notesView(activity, null, text.ifBlank { "-" }))
            .setPositiveButton(R.string.ok, null)
            .apply { if (onlyLatest) setNeutralButton(R.string.changelog_all) { _, _ -> showChangelog(activity) } }
            .show()
    }

    // ---- crash logs ----

    private fun showCrashPrompt(activity: Activity, file: File) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.crash_title)
            .setMessage(R.string.crash_message)
            .setPositiveButton(R.string.crash_report) { _, _ -> report(activity, file.readText()) }
            .setNeutralButton(R.string.crash_view) { _, _ -> showCrash(activity, file) }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    fun showCrashList(activity: Activity, onChange: () -> Unit) {
        val files = Crashes.list(activity)
        if (files.isEmpty()) { Toast.makeText(activity, R.string.crash_none, Toast.LENGTH_SHORT).show(); return }
        val names = files.map { Crashes.title(it) }.toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.crash_logs)
            .setItems(names) { _, i -> showCrash(activity, files[i]) }
            .setNegativeButton(R.string.close, null)
            .setNeutralButton(R.string.crash_clear) { _, _ -> Crashes.clear(activity); onChange() }
            .show()
    }

    private fun showCrash(activity: Activity, file: File) {
        val text = file.readText()
        val tv = TextView(activity).apply {
            this.text = text
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(Crashes.title(file))
            .setView(ScrollView(activity).apply { addView(tv) })
            .setPositiveButton(R.string.crash_report) { _, _ -> report(activity, text) }
            .setNeutralButton(R.string.copy) { _, _ ->
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Video Viewer crash log", text))
                Toast.makeText(activity, R.string.copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.share) { _, _ ->
                activity.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "Video Viewer crash log").putExtra(Intent.EXTRA_TEXT, text), null))
            }
            .show()
    }

    /** Opens a new GitHub issue with the log filled in; the user reviews it before sending. */
    fun report(activity: Activity, log: String?) {
        val title = log?.lineSequence()?.firstOrNull { it.startsWith("Exception: ") }?.removePrefix("Exception: ")
            ?.take(80)?.let { "Crash: $it" } ?: ""
        val body = buildString {
            append("**What happened**\n\n\n**Steps to reproduce**\n\n\n")
            if (log != null) append("**Crash log**\n```\n").append(log.take(6000).trimEnd()).append("\n```\n")
            else append("**Device**\n").append(Crashes.deviceInfo(activity)).append('\n')
        }
        activity.openUrl("${Updates.REPO_URL}/issues/new?title=${Uri.encode(title)}&body=${Uri.encode(body)}")
    }
}

/** Saves uncaught exceptions to files so they can be looked at and reported on the next launch. */
object Crashes {
    private const val KEEP = 10
    private fun dir(ctx: Context) = File(ctx.filesDir, "crashes")

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching { save(app, thread, e) }
            previous?.uncaughtException(thread, e)
        }
    }

    fun deviceInfo(ctx: Context) = buildString {
        append("App: Video Viewer ").append(Updates.currentVersion(ctx)).append('\n')
        append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
    }

    private fun save(ctx: Context, thread: Thread, e: Throwable) {
        val d = dir(ctx).apply { mkdirs() }
        val now = System.currentTimeMillis()
        var root = e
        while (root.cause != null && root.cause !== root) root = root.cause!!
        val text = buildString {
            append("Time: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(now))).append('\n')
            append(deviceInfo(ctx))
            append("Thread: ").append(thread.name).append('\n')
            append("Exception: ").append(root.javaClass.name).append(root.message?.let { ": " + it.take(200) } ?: "").append("\n\n")
            append(Log.getStackTraceString(e).trimEnd())
            val log = recentLog()
            if (log.isNotBlank()) append("\n\nRecent log:\n").append(log)
        }
        File(d, "crash-$now.txt").writeText(text)
        list(ctx).drop(KEEP).forEach { it.delete() }
    }

    /** This app's own last log lines (an app can only read its own); empty where logcat is unavailable. */
    private fun recentLog(): String = runCatching {
        val p = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "150", "--pid=${android.os.Process.myPid()}")
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor()
        out.lines().filterNot { it.startsWith("---------") }.joinToString("\n").trim()
    }.getOrDefault("")

    /** Newest first. */
    fun list(ctx: Context): List<File> =
        dir(ctx).listFiles { f -> f.name.startsWith("crash-") }?.sortedByDescending { time(it) } ?: emptyList()

    private fun time(f: File) = f.name.removePrefix("crash-").removeSuffix(".txt").toLongOrNull() ?: 0L

    fun title(f: File): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(time(f)))

    fun unseen(ctx: Context): File? {
        val newest = list(ctx).firstOrNull() ?: return null
        return if (time(newest) > Prefs(ctx).lastSeenCrash) newest else null
    }

    fun markSeen(ctx: Context) {
        list(ctx).firstOrNull()?.let { Prefs(ctx).lastSeenCrash = time(it) }
    }

    fun clear(ctx: Context) {
        dir(ctx).deleteRecursively()
    }
}

/** Release notes and the change log: headings, bullets, **bold** and `code` from Markdown. */
fun notesView(ctx: Context, intro: String?, markdown: String): View {
    val sb = SpannableStringBuilder()
    if (intro != null) sb.append(intro).append("\n\n")
    for (raw in markdown.replace("\r", "").trim().lines()) {
        val line = raw.trimEnd()
        val start = sb.length
        when {
            line.startsWith("#") -> {
                val t = line.trimStart('#').trim()
                if (start > 0 && !sb.endsWith("\n\n")) sb.append('\n')
                inline(sb, t)
                sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(if (line.startsWith("## ") || line.startsWith("# ")) 1.15f else 1.05f),
                    start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            line.trimStart().startsWith("- ") || line.trimStart().startsWith("* ") -> {
                val indent = line.length - line.trimStart().length
                sb.append("  ".repeat(indent / 2)).append("•  ")
                inline(sb, line.trimStart().substring(2))
            }
            else -> inline(sb, line)
        }
        sb.append('\n')
    }
    val tv = TextView(ctx).apply {
        text = sb.trimEnd()
        textSize = 14f
        setLineSpacing(0f, 1.15f)
        setTextIsSelectable(true)
        val pad = (24 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 3, pad, 0)
    }
    return ScrollView(ctx).apply { addView(tv) }
}

private fun inline(sb: SpannableStringBuilder, text: String) {
    val re = Regex("""\*\*(.+?)\*\*|`(.+?)`|\[(.+?)]\((.+?)\)""")
    var i = 0
    for (m in re.findAll(text)) {
        sb.append(text, i, m.range.first)
        val s = sb.length
        when {
            m.groups[1] != null -> { sb.append(m.groupValues[1]); sb.setSpan(StyleSpan(Typeface.BOLD), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            m.groups[2] != null -> { sb.append(m.groupValues[2]); sb.setSpan(TypefaceSpan("monospace"), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            else -> sb.append(m.groupValues[3])
        }
        i = m.range.last + 1
    }
    sb.append(text, i, text.length)
}
