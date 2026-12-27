package code.name.monkey.retromusic.preferences

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.animatedcover.VideoSource
import code.name.monkey.retromusic.animatedcover.VideoSources
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** One row per video source: move it up or down, switch it on or off. */
object VideoSourcesDialog {

    fun show(context: Context, onSaved: () -> Unit) {
        val order = VideoSources.order(context).toMutableList()
        val enabled = VideoSource.values().filter { VideoSources.isEnabled(context, it) }.toMutableSet()
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val rows = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }

        fun render() {
            rows.removeAllViews()
            rows.addView(TextView(context).apply {
                setText(R.string.pref_video_sources_hint)
                textSize = 13f
                alpha = 0.7f
                setPadding(dp(8), 0, dp(8), dp(8))
            })
            order.forEachIndexed { index, source ->
                fun arrow(symbol: String, description: Int, to: Int) = TextView(context).apply {
                    text = symbol
                    textSize = 16f
                    gravity = Gravity.CENTER
                    contentDescription = context.getString(description)
                    val possible = to in order.indices
                    alpha = if (possible) 1f else 0.25f
                    isEnabled = possible
                    setOnClickListener {
                        order[index] = order[to]
                        order[to] = source
                        render()
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(48))
                }
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(arrow("▲", R.string.video_source_move_up, index - 1))
                row.addView(arrow("▼", R.string.video_source_move_down, index + 1))
                row.addView(SwitchCompat(context).apply {
                    text = source.label
                    textSize = 16f
                    isChecked = source in enabled
                    setPadding(dp(8), 0, dp(8), 0)
                    setOnCheckedChangeListener { _, on ->
                        if (on) enabled.add(source) else enabled.remove(source)
                    }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                rows.addView(row)
            }
        }
        render()

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.pref_title_video_sources)
            .setView(rows)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                VideoSources.save(context, order, enabled)
                onSaved()
            }
            .show()
    }
}
