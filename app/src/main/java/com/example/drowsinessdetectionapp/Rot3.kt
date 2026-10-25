package com.example.drowsinessdetectionapp

import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Matematika rotasi 3x3, murni Kotlin (tanpa OpenCV) supaya DrowsinessEngine tetap bisa diuji di JVM.
 * Matriks = DoubleArray(9) row-major: [r00 r01 r02 r10 r11 r12 r20 r21 r22].
 *
 * Konvensi (sama dengan HeadPoseEstimator): R = Rz(roll) * Ry(yaw) * Rx(pitch), pitch positif = menunduk.
 * R memetakan koordinat KEPALA ke koordinat KAMERA: X_kamera = R * X_kepala + t.
 */
object Rot3 {

    /** a^T * b. Dengan a = R_netral dan b = R_sekarang, hasilnya rotasi kepala di kerangka kepala netral. */
    fun mulT(a: DoubleArray, b: DoubleArray): DoubleArray {
        val o = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) {
            var s = 0.0
            for (k in 0..2) s += a[k * 3 + i] * b[k * 3 + j]
            o[i * 3 + j] = s
        }
        return o
    }

    /** a^T * v */
    fun mulTVec(a: DoubleArray, v: DoubleArray): DoubleArray = doubleArrayOf(
        a[0] * v[0] + a[3] * v[1] + a[6] * v[2],
        a[1] * v[0] + a[4] * v[1] + a[7] * v[2],
        a[2] * v[0] + a[5] * v[1] + a[8] * v[2]
    )

    /** [pitch, yaw, roll] dalam derajat. */
    fun euler(r: DoubleArray): DoubleArray {
        val pitch = atan2(r[7], r[8])
        val yaw = atan2(-r[6], hypot(r[0], r[3]))
        val roll = atan2(r[3], r[0])
        return doubleArrayOf(Math.toDegrees(pitch), Math.toDegrees(yaw), Math.toDegrees(roll))
    }

    /** Kuaternion [w, x, y, z] (metode Shepperd, stabil untuk semua orientasi). */
    fun toQuat(r: DoubleArray): DoubleArray {
        val tr = r[0] + r[4] + r[8]
        val w: Double
        val x: Double
        val y: Double
        val z: Double
        if (tr > 0.0) {
            val s = sqrt(tr + 1.0) * 2.0
            w = 0.25 * s
            x = (r[7] - r[5]) / s
            y = (r[2] - r[6]) / s
            z = (r[3] - r[1]) / s
        } else if (r[0] > r[4] && r[0] > r[8]) {
            val s = sqrt(1.0 + r[0] - r[4] - r[8]) * 2.0
            w = (r[7] - r[5]) / s
            x = 0.25 * s
            y = (r[1] + r[3]) / s
            z = (r[2] + r[6]) / s
        } else if (r[4] > r[8]) {
            val s = sqrt(1.0 + r[4] - r[0] - r[8]) * 2.0
            w = (r[2] - r[6]) / s
            x = (r[1] + r[3]) / s
            y = 0.25 * s
            z = (r[5] + r[7]) / s
        } else {
            val s = sqrt(1.0 + r[8] - r[0] - r[4]) * 2.0
            w = (r[3] - r[1]) / s
            x = (r[2] + r[6]) / s
            y = (r[5] + r[7]) / s
            z = 0.25 * s
        }
        return normalize(doubleArrayOf(w, x, y, z))
    }

    fun fromQuat(q0: DoubleArray): DoubleArray {
        val q = normalize(q0)
        val w = q[0]
        val x = q[1]
        val y = q[2]
        val z = q[3]
        return doubleArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
            2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
            2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)
        )
    }

    /**
     * Rotasi "median": kuaternion disejajarkan tandanya, median per komponen, dinormalkan.
     * Kebal terhadap outlier (mis. satu frame flip PnP) dan tidak butuh SVD.
     */
    fun medianRotation(rots: List<DoubleArray>): DoubleArray {
        require(rots.isNotEmpty()) { "rots kosong" }
        val qs = rots.map { toQuat(it) }
        val ref = qs[0]
        val aligned = qs.map { q ->
            val dot = q[0] * ref[0] + q[1] * ref[1] + q[2] * ref[2] + q[3] * ref[3]
            if (dot >= 0.0) q else doubleArrayOf(-q[0], -q[1], -q[2], -q[3])
        }
        val m = DoubleArray(4) { c -> median(DoubleArray(aligned.size) { aligned[it][c] }) }
        return fromQuat(m)
    }

    private fun normalize(q: DoubleArray): DoubleArray {
        val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        return if (n < 1e-12) doubleArrayOf(1.0, 0.0, 0.0, 0.0) else doubleArrayOf(q[0] / n, q[1] / n, q[2] / n, q[3] / n)
    }

    private fun median(v: DoubleArray): Double {
        val s = v.sortedArray()
        return if (s.size % 2 == 1) s[s.size / 2] else 0.5 * (s[s.size / 2 - 1] + s[s.size / 2])
    }
}
