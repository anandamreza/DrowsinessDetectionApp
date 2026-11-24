package com.example.drowsinessdetectionapp

import kotlin.math.atan2
import kotlin.math.sqrt

/** Intensitas gerakan ponsel dalam satu selang frame. NaN bila sensornya tidak ada atau belum ada sampel. */
class MotionSample(
    /** RMS kecepatan putar ponsel (giroskop), derajat/detik. */
    val gyroDps: Double,
    /** RMS percepatan setelah gravitasi dibuang (akselerometer), m/s². */
    val accMs2: Double,
    /**
     * Kemiringan ponsel dari arah gravitasi (derajat): pitch = condong ke depan/belakang (0 = tegak, 90 = layar
     * menghadap atas), roll = condong ke kiri/kanan. Dipakai memisahkan holder yang bergeser dari gerak kepala.
     */
    val pitchDeg: Double = Double.NaN,
    val rollDeg: Double = Double.NaN
)

/**
 * Mengakumulasi data giroskop dan akselerometer di antara dua frame, lalu [take] mengembalikan RMS-nya.
 * Murni Kotlin (diuji di JVM); MotionMeter.kt yang menyambungkannya ke sensor Android.
 *
 * Gravitasi dibuang dengan rata-rata bergerak eksponensial (alpha 0,01 pada ±200 Hz -> konstanta waktu ±0,5 s),
 * sehingga yang tersisa adalah getaran dan guncangan, bukan kemiringan ponsel.
 * Catatan: sensor ponsel dibaca maks ±200 Hz; getaran mesin di atas ±100 Hz tidak terukur penuh (aliasing),
 * tetapi energinya tetap ikut menaikkan RMS.
 */
class MotionStats(private val gravityAlpha: Double = 0.01) {
    private var gSum = 0.0
    private var gN = 0
    private var aSum = 0.0
    private var aN = 0
    private val grav = DoubleArray(3)
    private var gravInit = false

    /** Kecepatan sudut dalam rad/s (satuan bawaan Android). */
    @Synchronized
    fun addGyro(x: Double, y: Double, z: Double) {
        val dps = Math.toDegrees(sqrt(x * x + y * y + z * z))
        gSum += dps * dps
        gN++
    }

    /** Percepatan dalam m/s² termasuk gravitasi (satuan bawaan Android TYPE_ACCELEROMETER). */
    @Synchronized
    fun addAccel(x: Double, y: Double, z: Double) {
        if (!gravInit) { grav[0] = x; grav[1] = y; grav[2] = z; gravInit = true }
        grav[0] += gravityAlpha * (x - grav[0])
        grav[1] += gravityAlpha * (y - grav[1])
        grav[2] += gravityAlpha * (z - grav[2])
        val dx = x - grav[0]
        val dy = y - grav[1]
        val dz = z - grav[2]
        aSum += dx * dx + dy * dy + dz * dz
        aN++
    }

    /** RMS sejak pemanggilan sebelumnya, lalu akumulator dikosongkan. */
    @Synchronized
    fun take(): MotionSample {
        val s = MotionSample(
            if (gN > 0) sqrt(gSum / gN) else Double.NaN,
            if (aN > 0) sqrt(aSum / aN) else Double.NaN,
            if (gravInit) Math.toDegrees(atan2(grav[2], grav[1])) else Double.NaN,
            if (gravInit) Math.toDegrees(atan2(grav[0], grav[1])) else Double.NaN
        )
        gSum = 0.0; gN = 0; aSum = 0.0; aN = 0
        return s
    }
}
