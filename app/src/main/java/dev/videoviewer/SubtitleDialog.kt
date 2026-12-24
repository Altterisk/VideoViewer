package dev.videoviewer

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import kotlin.math.roundToInt

/** Subtitle timing and look, changed live while the video plays. */
object SubtitleDialog {
    val COLORS = intArrayOf(Color.WHITE, 0xFFFFEB3B.toInt(), 0xFF80DEEA.toInt(), 0xFFB9F6CA.toInt(), 0xFFF8BBD0.toInt())
    private val COLOR_NAMES = arrayOf("White", "Yellow", "Cyan", "Green", "Pink")
    private val EDGES = intArrayOf(CaptionStyleCompat.EDGE_TYPE_OUTLINE, CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, CaptionStyleCompat.EDGE_TYPE_NONE)
    private val EDGE_NAMES = arrayOf("Outline", "Shadow", "None")

    /** Applies the saved look to the player's subtitles. */
    fun applyStyle(view: SubtitleView?, prefs: Prefs) {
        view ?: return
        view.setApplyEmbeddedStyles(prefs.subFileStyles)
        view.setApplyEmbeddedFontSizes(false)   // the size setting always wins
        view.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * prefs.subScale)
        view.setBottomPaddingFraction(prefs.subPosition / 100f)
        view.setStyle(CaptionStyleCompat(
            COLORS[prefs.subColor.coerceIn(COLORS.indices)],
            Color.argb((prefs.subBackground * 255 / 100).coerceIn(0, 255), 0, 0, 0),
            Color.TRANSPARENT,
            EDGES[prefs.subEdge.coerceIn(EDGES.indices)],
            Color.BLACK,
            if (prefs.subBold) Typeface.DEFAULT_BOLD else null,
        ))
    }

    /**
     * [videoKey] is the playing video, [hasFile] whether it has a subtitle file (timing only moves those).
     * [onStyle] re-applies the look; [onTiming] reloads the video with the new timing.
     */
    fun show(activity: Activity, prefs: Prefs, videoKey: String?, hasFile: Boolean,
             onStyle: () -> Unit, onTiming: () -> Unit, onDismiss: () -> Unit): androidx.appcompat.app.AlertDialog {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).roundToInt()
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(16), dp(24), dp(4)) }
        fun title(text: String, top: Int = 14) = TextView(activity).apply {
            this.text = text
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            setPadding(0, dp(top), 0, dp(2))
        }.also { root.addView(it) }
        fun note(text: String) = TextView(activity).apply {
            this.text = text
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            alpha = 0.75f
        }.also { root.addView(it) }

        // ---- timing ----
        val main = Handler(Looper.getMainLooper())
        var pending = false
        val reload = Runnable { pending = false; onTiming() }
        var delay = videoKey?.let { prefs.subtitleDelay(it) } ?: 0L
        title(activity.getString(R.string.sub_timing), top = 0)
        val delayText = TextView(activity).apply {
            textSize = 20f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            minWidth = dp(76)
        }
        fun showDelay() { delayText.text = if (delay == 0L) "0.0 s" else "%+.1f s".format(delay / 1000f) }
        fun step(ms: Long) {
            val key = videoKey ?: return
            delay = if (ms == 0L) 0L else (delay + ms).coerceIn(-600_000L, 600_000L)
            prefs.setSubtitleDelay(key, delay)
            showDelay()
            main.removeCallbacks(reload)
            pending = true
            main.postDelayed(reload, 700)   // wait for the last tap: each change reloads the video
        }
        fun button(text: String, ms: Long) = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            this.text = text
            minWidth = 0; minimumWidth = 0; insetTop = 0; insetBottom = 0
            setPadding(dp(10), 0, dp(10), 0)
            isEnabled = hasFile && videoKey != null
            setOnClickListener { step(ms) }
        }
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val lp = { LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) } }
        row.addView(button("−1 s", -1000), lp())
        row.addView(button("−0.1", -100), lp())
        row.addView(delayText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(button("+0.1", 100), lp().apply { marginStart = dp(4) })
        row.addView(button("+1 s", 1000), lp())
        root.addView(row)
        showDelay()
        if (!hasFile) note(activity.getString(R.string.sub_timing_no_file))
        else note(activity.getString(R.string.sub_timing_hint))
        if (hasFile) root.addView(MaterialButton(activity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = activity.getString(R.string.sub_timing_reset)
            setOnClickListener { step(0) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ---- look ----
        val sliders = ArrayList<() -> Unit>()   // refresh after "reset style"
        fun slider(name: String, from: Float, to: Float, stepSize: Float, get: () -> Float, label: (Float) -> String, set: (Float) -> Unit) {
            val head = title("")
            fun caption(v: Float) { head.text = "$name   ${label(v)}" }
            val s = Slider(activity).apply {
                valueFrom = from; valueTo = to; this.stepSize = stepSize
                value = get().coerceIn(from, to).let { (it / stepSize).roundToInt() * stepSize }
                setLabelFormatter { label(it) }
                addOnChangeListener { _, v, fromUser -> if (fromUser) { set(v); caption(v); onStyle() } }
            }
            caption(s.value)
            root.addView(s)
            sliders += { s.value = get().coerceIn(from, to).let { (it / stepSize).roundToInt() * stepSize }; caption(s.value) }
        }
        slider(activity.getString(R.string.sub_size), 50f, 300f, 10f, { prefs.subScale * 100 }, { "${it.roundToInt()}%" }) { prefs.subScale = it / 100f }
        slider(activity.getString(R.string.sub_position), 0f, 40f, 1f, { prefs.subPosition.toFloat() },
            { "${it.roundToInt()}%" }) { prefs.subPosition = it.roundToInt() }
        slider(activity.getString(R.string.sub_background), 0f, 100f, 5f, { prefs.subBackground.toFloat() },
            { if (it == 0f) "Off" else "${it.roundToInt()}%" }) { prefs.subBackground = it.roundToInt() }

        fun chips(name: String, names: Array<String>, get: () -> Int, set: (Int) -> Unit) {
            title(name)
            val group = ChipGroup(activity).apply { isSingleSelection = true; isSelectionRequired = true }
            names.forEachIndexed { i, n ->
                group.addView(Chip(activity).apply {
                    text = n; id = View.generateViewId(); isCheckable = true; isChecked = i == get()
                    setOnClickListener { set(i); onStyle() }
                })
            }
            root.addView(group)
            sliders += { for (i in 0 until group.childCount) (group.getChildAt(i) as Chip).isChecked = i == get() }
        }
        chips(activity.getString(R.string.sub_color), COLOR_NAMES, { prefs.subColor }) { prefs.subColor = it }
        chips(activity.getString(R.string.sub_edge), EDGE_NAMES, { prefs.subEdge }) { prefs.subEdge = it }

        fun switch(name: String, get: () -> Boolean, set: (Boolean) -> Unit) {
            val sw = MaterialSwitch(activity).apply {
                text = name; isChecked = get()
                setOnCheckedChangeListener { _, on -> set(on); onStyle() }
            }
            root.addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
            sliders += { sw.isChecked = get() }
        }
        switch(activity.getString(R.string.sub_bold), { prefs.subBold }) { prefs.subBold = it }
        switch(activity.getString(R.string.sub_file_styles), { prefs.subFileStyles }) { prefs.subFileStyles = it }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.subtitle_settings)
            .setView(ScrollView(activity).apply { addView(root) })
            .setPositiveButton(R.string.done, null)
            .setNeutralButton(R.string.sub_reset_style, null)
            .setOnDismissListener {
                if (pending) { main.removeCallbacks(reload); pending = false; onTiming() }
                onDismiss()
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                prefs.resetSubtitleStyle(); sliders.forEach { it() }; onStyle()
            }
        }
        dialog.show()
        // Keep the video and its subtitles visible beside or above the dialog.
        dialog.window?.apply {
            setDimAmount(0f)
            val landscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val m = activity.resources.displayMetrics
            if (landscape) {
                // Top right, leaving the bottom strip where subtitles sit uncovered.
                setGravity(Gravity.TOP or Gravity.END)
                setLayout((m.widthPixels * 0.46f).roundToInt(), (m.heightPixels * 0.72f).roundToInt())
            } else {
                setGravity(Gravity.TOP)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (m.heightPixels * 0.5f).roundToInt())
            }
        }
        return dialog
    }
}
