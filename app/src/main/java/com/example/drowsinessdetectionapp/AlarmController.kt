package com.example.drowsinessdetectionapp

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * Peringatan multimodal: bunyi berulang (stream ALARM, tetap terdengar walau mode senyap media) + getaran.
 * Untuk motor, getaran ponsel di holder jarang terasa; bunyi adalah kanal utama (pertimbangkan earphone/helm intercom).
 * [cue] = bunyi pendek penanda langkah kalibrasi (saat mata harus ditutup, layar tidak terlihat).
 * [tick] = bip hitung mundur 3-2-1 sebelum kalibrasi (v5.3).
 */
class AlarmController(context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private val tone: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_ALARM, 100)
    } catch (e: RuntimeException) {
        Log.w("Alarm", "ToneGenerator tidak tersedia", e); null
    }
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    @Volatile private var on = false

    private val beepLoop = object : Runnable {
        override fun run() {
            if (!on) return
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
            handler.postDelayed(this, 600)
        }
    }

    /** Aman dipanggil dari thread mana pun, setiap frame. */
    fun set(active: Boolean) {
        if (active == on) return
        on = active
        handler.post {
            if (active) {
                handler.removeCallbacks(beepLoop)
                handler.post(beepLoop)
                vibrate()
            } else {
                handler.removeCallbacks(beepLoop)
                tone?.stopTone()
                vibrator?.cancel()
            }
        }
    }

    fun cue() {
        handler.post { tone?.startTone(ToneGenerator.TONE_PROP_ACK, 250) }
    }

    /** Bip pendek untuk tiap angka hitung mundur 3-2-1 (berbeda dari [cue] yang menandai mulai/ganti langkah). */
    fun tick() {
        handler.post { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120) }
    }

    private fun vibrate() {
        val v = vibrator ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 200), 0))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(longArrayOf(0, 400, 200), 0)
        }
    }

    fun release() {
        set(false)
        handler.post { tone?.release() }
    }
}
