package org.pocketdrop.app

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.speech.tts.TextToSpeech
import java.util.Locale

internal class Feedback(private val context: Context) {
    private val prefs = context.getSharedPreferences("pocket-drop", Context.MODE_PRIVATE)
    private val pool = SoundPool.Builder().setMaxStreams(1).setAudioAttributes(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
    private val clips = HashMap<String, Int>()
    private val ready = HashSet<Int>()
    private var voiceReady = false
    private var pending = 0
    private var closed = false
    private val voice = TextToSpeech(context) { status ->
        voiceReady = status == TextToSpeech.SUCCESS
    }

    init {
        pool.setOnLoadCompleteListener { player, id, status ->
            if (closed) return@setOnLoadCompleteListener
            if (status == 0) {
                ready.add(id)
                if (id == pending) player.play(id, .65f, .65f, 1, 0, 1f)
            }
            if (pending == id) pending = 0
        }
        for ((name, resource) in mapOf("connected" to R.raw.connected, "sent" to R.raw.sent,
            "received" to R.raw.received, "error" to R.raw.error)) {
            clips[name] = pool.load(context, resource, 1)
        }
    }

    fun enabled(key: String) = prefs.getBoolean(key, true)
    fun toggle(key: String) { prefs.edit().putBoolean(key, !enabled(key)).apply() }

    fun event(name: String, phrase: String) {
        if (closed) return
        if (enabled("effects")) {
            val clip = clips[name] ?: return
            if (clip in ready) pool.play(clip, .65f, .65f, 1, 0, 1f) else pending = clip
        }
        if (enabled("voice") && voiceReady && name != "error" && name != "received" && phrase.isNotBlank()) {
            voice.language = Locale.getDefault()
            voice.setSpeechRate(1.03f)
            voice.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "drop-feedback")
        }
    }

    fun close() {
        closed = true
        pool.release()
        voice.stop()
        voice.shutdown()
    }
}
