package com.example.drowsinessdetectionapp

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * Aba-aba suara untuk mode uji (TextToSpeech bahasa Indonesia). Bila suara bahasa Indonesia tidak tersedia di ponsel,
 * [fallback] dipanggil (bunyi penanda), dan instruksi tetap tampil di layar.
 */
class VoiceCue(context: Context, private val fallback: () -> Unit) : TextToSpeech.OnInitListener {
    private val tts = TextToSpeech(context.applicationContext, this)
    @Volatile var ready = false
        private set

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) { Log.w(TAG, "TextToSpeech gagal dimulai"); return }
        val r = tts.setLanguage(Locale.forLanguageTag("id-ID"))
        ready = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        if (!ready) Log.w(TAG, "Suara bahasa Indonesia tidak tersedia; aba-aba memakai bunyi penanda")
    }

    /** Aman dipanggil dari thread mana pun. Aba-aba baru memotong aba-aba yang sedang diucapkan. */
    fun say(text: String) {
        if (ready) tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "cue") else fallback()
    }

    fun stop() { tts.stop() }

    fun release() { tts.shutdown() }

    private companion object { const val TAG = "VoiceCue" }
}
