package code.name.monkey.retromusic.animatedcover

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** What the user picked for one song in the cover picker (long press on the Blur player cover). */
enum class CoverChoice { SPOTIFY_IMAGE, APPLE_IMAGE, ORIGINAL, SPOTIFY_VIDEO, APPLE_VIDEO, CUSTOM }

/** The per-song choices, and the files behind them. A song without a choice follows the settings. */
object CoverChoiceStore {

    /** [fullScreen]: a video, or a portrait picture. Other pictures stay a square cover. */
    class Custom(val file: File, val isVideo: Boolean, val fullScreen: Boolean)

    // asked for on every frame of the player: keep the answers in memory
    private val customMemo = ConcurrentHashMap<Long, Any>()
    private val none = Any()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("cover_choices", Context.MODE_PRIVATE)

    fun dir(context: Context) =
        File(context.applicationContext.filesDir, "cover_choices").apply { mkdirs() }

    fun spotifyImage(context: Context, songId: Long) = File(dir(context), "${songId}_spotify.jpg")

    fun appleImage(context: Context, songId: Long) = File(dir(context), "${songId}_apple.jpg")

    fun choice(context: Context, songId: Long): CoverChoice? {
        val name = prefs(context).getString("c_$songId", null) ?: return null
        return CoverChoice.values().find { it.name == name }
    }

    fun setChoice(context: Context, songId: Long, choice: CoverChoice) {
        prefs(context).edit().putString("c_$songId", choice.name).apply()
    }

    /** The uploaded picture or video of the song (kept even while another choice is selected). */
    fun custom(context: Context, songId: Long): Custom? {
        customMemo[songId]?.let { return it as? Custom }
        val parts = prefs(context).getString("u_$songId", null)?.split('|')
        val found = parts?.takeIf { it.size == 3 }?.let {
            val file = File(dir(context), it[2])
            if (file.exists()) Custom(file, it[0] == "1", it[1] == "1") else null
        }
        customMemo[songId] = found ?: none
        return found
    }

    /** Replaces the song's upload and selects it. [file] must already be in [dir]. */
    fun setCustom(context: Context, songId: Long, file: File, isVideo: Boolean, fullScreen: Boolean) {
        custom(context, songId)?.file?.takeIf { it != file }?.delete()
        fun flag(on: Boolean) = if (on) "1" else "0"
        prefs(context).edit()
            .putString("u_$songId", "${flag(isVideo)}|${flag(fullScreen)}|${file.name}")
            .putString("c_$songId", CoverChoice.CUSTOM.name)
            .apply()
        customMemo.remove(songId)
    }

    fun removeCustom(context: Context, songId: Long) {
        custom(context, songId)?.file?.delete()
        val edit = prefs(context).edit().remove("u_$songId")
        if (choice(context, songId) == CoverChoice.CUSTOM) edit.remove("c_$songId")
        edit.apply()
        customMemo.remove(songId)
    }

    /** The picture that replaces the square cover of the song, or null for its own artwork. */
    fun coverFile(context: Context, songId: Long): File? = when (choice(context, songId)) {
        CoverChoice.SPOTIFY_IMAGE -> spotifyImage(context, songId).takeIf { it.exists() }
        CoverChoice.APPLE_IMAGE -> appleImage(context, songId).takeIf { it.exists() }
        CoverChoice.CUSTOM ->
            custom(context, songId)?.takeIf { !it.isVideo && !it.fullScreen }?.file
        else -> null
    }

    /** The upload that takes the full-screen place of the video, if it is the selected choice. */
    fun fullScreenCustom(context: Context, songId: Long): Custom? =
        if (choice(context, songId) != CoverChoice.CUSTOM) null
        else custom(context, songId)?.takeIf { it.isVideo || it.fullScreen }

    /** The video sources to try for the song, first one first. */
    fun sources(context: Context, songId: Long, fromSettings: List<VideoSource>): List<VideoSource> =
        when (choice(context, songId)) {
            null -> fromSettings
            CoverChoice.SPOTIFY_VIDEO -> listOf(VideoSource.SPOTIFY)
            CoverChoice.APPLE_VIDEO -> listOf(VideoSource.APPLE)
            CoverChoice.CUSTOM -> if (custom(context, songId) == null) fromSettings else emptyList()
            else -> emptyList()
        }
}
