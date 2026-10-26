package com.example.drowsinessdetectionapp

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Prapemrosesan cahaya ADAPTIF yang murah: koreksi gamma yang hanya aktif saat wajah gelap.
 *
 *  1. Kecerahan rata-rata diukur hanya di area wajah frame sebelumnya (Ī_ROI) dengan sampling grid 32×32 titik,
 *     bukan seluruh piksel -> hampir gratis saat cahaya cukup.
 *  2. Hysteresis: aktif bila Ī_ROI < [onBelow], mati bila Ī_ROI ≥ [offAbove], supaya tidak berkedip di sekitar ambang.
 *  3. Saat aktif: gamma ADAPTIF γ = ln(target)/ln(Ī/255) lewat tabel LUT 256 entri per kanal, satu lintasan.
 *
 * Mengapa gamma, bukan CLAHE: tanpa OpenCV, CLAHE mahal di Kotlin; dan pada paper Budiman dkk. (2026) CLAHE justru
 * bukan yang terbaik di low-light (HE 85,29%, GC 83,78%, CLAHE 82,51%). Mode dapat dimatikan untuk ablation.
 * Nilai 75/85 = nilai awal; tentukan ulang dari kolom iRoi di log_*.csv pada rekaman nyata.
 */
class LightGate(
    private val onBelow: Double = 75.0,
    private val offAbove: Double = 85.0,
    private val target: Double = 0.45,
    private val minGamma: Double = 0.35
) {
    var active = false
        private set
    var lastMean = 0.0
        private set
    var gamma = 1.0
        private set

    private var lutGamma = -1.0
    private val lut = IntArray(256)
    private var pixels = IntArray(0)

    /**
     * @param roi [x0,y0,x1,y1] ter-normalisasi (0..1) dari wajah frame sebelumnya, atau null (pakai tengah 50%).
     * @param enabled false = hanya mengukur (mode ablation tanpa prapemrosesan).
     * @return true bila bitmap diubah.
     */
    fun process(bmp: Bitmap, roi: FloatArray?, enabled: Boolean): Boolean {
        lastMean = meanLuma(bmp, roi)
        if (lastMean < onBelow) active = true else if (lastMean >= offAbove) active = false
        if (!enabled || !active) { gamma = 1.0; return false }

        val m = (lastMean / 255.0).coerceIn(0.02, 0.98)
        gamma = (ln(target) / ln(m)).coerceIn(minGamma, 1.0)
        if (gamma >= 0.98) return false
        if (kotlin.math.abs(gamma - lutGamma) > 0.02) {
            for (i in 0..255) lut[i] = (255.0 * (i / 255.0).pow(gamma)).roundToInt().coerceIn(0, 255)
            lutGamma = gamma
        }
        val w = bmp.width
        val h = bmp.height
        if (pixels.size != w * h) pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val c = pixels[i]
            pixels[i] = (c and -0x1000000) or
                (lut[(c shr 16) and 0xFF] shl 16) or
                (lut[(c shr 8) and 0xFF] shl 8) or
                lut[c and 0xFF]
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return true
    }

    private fun meanLuma(bmp: Bitmap, roi: FloatArray?): Double {
        val w = bmp.width
        val h = bmp.height
        var x0 = (w * 0.25).toInt(); var y0 = (h * 0.25).toInt()
        var x1 = (w * 0.75).toInt(); var y1 = (h * 0.75).toInt()
        if (roi != null) {
            val a = (roi[0] * w).toInt().coerceIn(0, w - 1)
            val b = (roi[1] * h).toInt().coerceIn(0, h - 1)
            val c = (roi[2] * w).toInt().coerceIn(0, w - 1)
            val d = (roi[3] * h).toInt().coerceIn(0, h - 1)
            if (c - a >= 8 && d - b >= 8) { x0 = a; y0 = b; x1 = c; y1 = d }
        }
        val n = 32
        var sum = 0.0
        var cnt = 0
        for (j in 0 until n) {
            val y = y0 + (y1 - y0) * j / n
            for (i in 0 until n) {
                val x = x0 + (x1 - x0) * i / n
                val c = bmp.getPixel(x, y)
                // Luminansi BT.601: Y = 0,299 R + 0,587 G + 0,114 B
                sum += 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                cnt++
            }
        }
        return sum / cnt
    }
}
