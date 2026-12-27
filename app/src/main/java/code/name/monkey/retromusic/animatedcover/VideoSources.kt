package code.name.monkey.retromusic.animatedcover

import android.content.Context
import androidx.preference.PreferenceManager

/** The places the Blur player can take its video cover from. */
enum class VideoSource(val prefKey: String, val enabledByDefault: Boolean, val label: String) {
    SPOTIFY("spotify_canvas_enabled", false, "Spotify Canvas"),
    YOUTUBE("youtube_canvas_enabled", false, "YouTube"),
    APPLE("animated_cover_enabled", true, "Apple Music");
}

/** The user's choice: which sources are on, and in which order they are tried. */
object VideoSources {
    const val ORDER_KEY = "video_source_order"

    fun isSettingKey(key: String?) =
        key == ORDER_KEY || VideoSource.values().any { it.prefKey == key }

    /** All sources in the user's order (a source missing from the saved order goes last). */
    fun order(context: Context): List<VideoSource> {
        val saved = prefs(context).getString(ORDER_KEY, null).orEmpty().split(',')
            .mapNotNull { name -> VideoSource.values().find { it.name == name } }
        return (saved + VideoSource.values()).distinct()
    }

    fun isEnabled(context: Context, source: VideoSource) =
        prefs(context).getBoolean(source.prefKey, source.enabledByDefault)

    /** The sources to try, first one first. */
    fun active(context: Context) = order(context).filter { isEnabled(context, it) }

    fun save(context: Context, order: List<VideoSource>, enabled: Set<VideoSource>) {
        val edit = prefs(context).edit()
        edit.putString(ORDER_KEY, order.joinToString(",") { it.name })
        VideoSource.values().forEach { edit.putBoolean(it.prefKey, it in enabled) }
        edit.apply()
    }

    private fun prefs(context: Context) =
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
}
