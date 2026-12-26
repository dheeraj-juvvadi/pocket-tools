package dev.dheeraj.pocket

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

enum class Feedback(val label: String) { Quiet("Off"), Pop("Pops"), Voice("Voice"), Shuffle("Mix") }

enum class CompanionVoice(val label: String, val greeting: Int, val save: Int, val alternate: Int,
                          val audition: Int, val line: String) {
    Pip("Pip", R.raw.voice_pip_0, R.raw.voice_pip_3, R.raw.voice_pip_4, R.raw.voice_pip_1, "Give me a flick."),
    Cherry("Cherry", R.raw.voice_cherry_0, R.raw.voice_cherry_3, R.raw.voice_cherry_3, R.raw.voice_cherry_1, "Got the page."),
    Iris("Iris", R.raw.voice_iris_0, R.raw.voice_iris_2, R.raw.voice_iris_1, R.raw.voice_iris_3, "Nice light."),
    Fig("Fig", R.raw.voice_fig_0, R.raw.voice_fig_1, R.raw.voice_fig_2, R.raw.voice_fig_3, "Ready to share."),
    Peach("Peach", R.raw.voice_peach_0, R.raw.voice_peach_1, R.raw.voice_peach_3, R.raw.voice_peach_4, "Beautiful."),
    Mango("Mango", R.raw.voice_mango_0, R.raw.voice_mango_1, R.raw.voice_mango_2, R.raw.voice_mango_3, "Safe and sound."),
    Plum("Plum", R.raw.voice_plum_0, R.raw.voice_plum_3, R.raw.voice_plum_3, R.raw.voice_plum_2, "Found it."),
    Buzz("Buzz", R.raw.voice_buzz_0, R.raw.voice_buzz_2, R.raw.voice_buzz_3, R.raw.voice_buzz_1, "Snapped into place."),
    Sol("Sol", R.raw.voice_sol_0, R.raw.voice_sol_3, R.raw.voice_sol_2, R.raw.voice_sol_4, "Nice one.");

    val art: String get() = name.lowercase()

    fun result(tool: String, second: Boolean) = when {
        this == Cherry && (tool == "scan" || tool == "images-to-pdf") -> R.raw.voice_cherry_2
        this == Sol && (tool == "download" || tool == "audio") -> R.raw.voice_sol_1
        this == Mango && tool == "photo" -> R.raw.voice_mango_4
        this == Fig && tool == "fit" -> R.raw.voice_fig_4
        this == Peach && tool == "qr-create" -> R.raw.voice_peach_2
        second -> alternate
        else -> save
    }
}

/** Decodes at most a few short clips. No sound engine is allocated on a quiet launch. */
class PocketSound(private val context: Context, private val preferences: SharedPreferences) {
    var mode by mutableStateOf(Feedback.entries.firstOrNull { it.name == preferences.getString("feedback", null) } ?: Feedback.Quiet)
        private set
    var voice by mutableStateOf(CompanionVoice.entries.firstOrNull { it.name == preferences.getString("voice", null) } ?: CompanionVoice.Pip)
        private set
    private val samples = LinkedHashMap<Int, Int>()
    private val prepared = mutableSetOf<Int>()
    private var pool: SoundPool? = null
    private var wanted = 0
    private var current = 0
    private var volume = .55f
    private var lastResult = -2500L
    private var previous: CompanionVoice? = null
    private var next = false
    var active = false
        set(value) {
            field = value
            if (!value) release()
        }

    fun choose(value: Feedback) {
        mode = value
        preferences.edit { putString("feedback", value.name) }
        if (value == Feedback.Quiet) release()
    }

    fun selectVoice(item: CompanionVoice) {
        voice = item
        preferences.edit { putString("voice", item.name) }
        choose(Feedback.Voice)
        play(item.audition, .72f)
    }

    fun sample() {
        when (mode) {
            Feedback.Quiet -> Unit
            Feedback.Pop -> play(R.raw.pocket_pop)
            Feedback.Voice -> play(voice.greeting, .7f)
            Feedback.Shuffle -> play(randomVoice().greeting, .7f)
        }
    }

    fun unpack() {
        if (mode != Feedback.Quiet) play(R.raw.pocket_open)
    }

    fun finished(tool: String) {
        val now = SystemClock.elapsedRealtime()
        if (!active || mode == Feedback.Quiet || now - lastResult < 2200) return
        val audio = context.getSystemService(AudioManager::class.java)
        if (audio.isMusicActive || audio.ringerMode != AudioManager.RINGER_MODE_NORMAL || audio.mode != AudioManager.MODE_NORMAL) return
        lastResult = now
        if (mode == Feedback.Pop) play(R.raw.pocket_pair)
        else {
            val selected = if (mode == Feedback.Shuffle) randomVoice() else voice
            next = !next
            play(selected.result(tool, next), .59f)
        }
    }

    private fun randomVoice(): CompanionVoice {
        val picked = CompanionVoice.entries.filter { it != previous }.random()
        previous = picked
        return picked
    }

    private fun play(resource: Int, level: Float = .48f) {
        if (!active) return
        val audio = pool ?: SoundPool.Builder().setMaxStreams(1)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .build().apply {
                setOnLoadCompleteListener { source, id, status ->
                    if (pool !== source || id !in samples.values) return@setOnLoadCompleteListener
                    if (status == 0) {
                        prepared.add(id)
                        if (active && id == wanted) current = source.play(id, volume, volume, 1, 0, 1f)
                    } else samples.entries.removeAll { it.value == id }
                }
                pool = this
            }
        volume = level
        if (current != 0) audio.stop(current)
        val id = samples.getOrPut(resource) { audio.load(context, resource, 1) }
        wanted = id
        if (id in prepared) current = audio.play(id, volume, volume, 1, 0, 1f)
        if (samples.size > 5) {
            val first = samples.keys.first()
            samples.remove(first)?.let { old -> audio.unload(old); prepared.remove(old) }
        }
    }

    fun release() {
        wanted = 0
        current = 0
        prepared.clear()
        samples.clear()
        pool?.release()
        pool = null
    }
}
