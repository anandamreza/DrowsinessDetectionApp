package com.example.drowsinessdetectionapp

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Aljabar kecil 3x3, kuaternion, dan EAR. Murni Kotlin supaya seluruh logika deteksi bisa diuji di JVM.
 *
 * Matriks = DoubleArray(9) row-major: [r00 r01 r02 r10 r11 r12 r20 r21 r22].
 * Euler: R = Rz(roll)·Ry(yaw)·Rx(pitch), pitch POSITIF = menunduk (konvensi kerangka kepala di FaceGeometry.kt).
 */
object Geo {

    fun mul(a: DoubleArray, b: DoubleArray): DoubleArray {
        val o = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) {
            var s = 0.0
            for (k in 0..2) s += a[i * 3 + k] * b[k * 3 + j]
            o[i * 3 + j] = s
        }
        return o
    }

    fun rotateVec(a: DoubleArray, v: DoubleArray) = doubleArrayOf(
        a[0] * v[0] + a[1] * v[1] + a[2] * v[2],
        a[3] * v[0] + a[4] * v[1] + a[5] * v[2],
        a[6] * v[0] + a[7] * v[1] + a[8] * v[2]
    )

    fun transpose(a: DoubleArray) = doubleArrayOf(a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8])

    /** aᵀ·v */
    fun mulTVec(a: DoubleArray, v: DoubleArray) = doubleArrayOf(
        a[0] * v[0] + a[3] * v[1] + a[6] * v[2],
        a[1] * v[0] + a[4] * v[1] + a[7] * v[2],
        a[2] * v[0] + a[5] * v[1] + a[8] * v[2]
    )

    /** [pitch, yaw, roll] dalam derajat dari R = Rz(roll)·Ry(yaw)·Rx(pitch). */
    fun euler(r: DoubleArray): DoubleArray {
        val pitch = atan2(r[7], r[8])
        val yaw = atan2(-r[6], hypot(r[0], r[3]))
        val roll = atan2(r[3], r[0])
        return doubleArrayOf(Math.toDegrees(pitch), Math.toDegrees(yaw), Math.toDegrees(roll))
    }

    /** Matriks rotasi dari kuaternion [w, x, y, z] (dinormalkan dulu). */
    fun fromQuat(q0: DoubleArray): DoubleArray {
        val n = sqrt(q0[0] * q0[0] + q0[1] * q0[1] + q0[2] * q0[2] + q0[3] * q0[3])
        val q = if (n < 1e-12) doubleArrayOf(1.0, 0.0, 0.0, 0.0) else DoubleArray(4) { q0[it] / n }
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

    fun rotatePoints(r: DoubleArray, p: DoubleArray): DoubleArray {
        val o = DoubleArray(p.size)
        var i = 0
        while (i < p.size) {
            val x = p[i]; val y = p[i + 1]; val z = p[i + 2]
            o[i] = r[0] * x + r[1] * y + r[2] * z
            o[i + 1] = r[3] * x + r[4] * y + r[5] * z
            o[i + 2] = r[6] * x + r[7] * y + r[8] * z
            i += 3
        }
        return o
    }

    /**
     * Rotasi R (row-major) yang meminimalkan Σ|b_i − s·R·a_i|², dengan a dan b sudah terpusat.
     * Metode kuaternion Horn (1987): eigenvektor nilai-eigen terbesar matriks simetris 4x4 N, via Jacobi.
     */
    fun procrustes(a: DoubleArray, b: DoubleArray): DoubleArray {
        var sxx = 0.0; var sxy = 0.0; var sxz = 0.0
        var syx = 0.0; var syy = 0.0; var syz = 0.0
        var szx = 0.0; var szy = 0.0; var szz = 0.0
        var i = 0
        while (i < a.size) {
            val ax = a[i]; val ay = a[i + 1]; val az = a[i + 2]
            val bx = b[i]; val by = b[i + 1]; val bz = b[i + 2]
            sxx += ax * bx; sxy += ax * by; sxz += ax * bz
            syx += ay * bx; syy += ay * by; syz += ay * bz
            szx += az * bx; szy += az * by; szz += az * bz
            i += 3
        }
        val n = doubleArrayOf(
            sxx + syy + szz, syz - szy, szx - sxz, sxy - syx,
            syz - szy, sxx - syy - szz, sxy + syx, szx + sxz,
            szx - sxz, sxy + syx, -sxx + syy - szz, syz + szy,
            sxy - syx, szx + sxz, syz + szy, -sxx - syy + szz
        )
        val q = maxEigenvector4(n)
        return fromQuat(q)
    }

    /** Eigenvektor nilai-eigen terbesar matriks simetris 4x4 (Jacobi siklik). */
    fun maxEigenvector4(m0: DoubleArray): DoubleArray {
        val a = m0.copyOf()
        val v = DoubleArray(16).also { for (k in 0..3) it[k * 4 + k] = 1.0 }
        repeat(50) {
            var off = 0.0
            for (p in 0..3) for (q in p + 1..3) off += a[p * 4 + q] * a[p * 4 + q]
            if (off < 1e-24) return@repeat
            for (p in 0..3) for (q in p + 1..3) {
                val apq = a[p * 4 + q]
                if (abs(apq) < 1e-300) continue
                val app = a[p * 4 + p]
                val aqq = a[q * 4 + q]
                val theta = (aqq - app) / (2 * apq)
                val t = (if (theta >= 0) 1.0 else -1.0) / (abs(theta) + sqrt(theta * theta + 1))
                val c = 1 / sqrt(t * t + 1)
                val s = t * c
                for (k in 0..3) {
                    val akp = a[k * 4 + p]
                    val akq = a[k * 4 + q]
                    a[k * 4 + p] = c * akp - s * akq
                    a[k * 4 + q] = s * akp + c * akq
                }
                for (k in 0..3) {
                    val apk = a[p * 4 + k]
                    val aqk = a[q * 4 + k]
                    a[p * 4 + k] = c * apk - s * aqk
                    a[q * 4 + k] = s * apk + c * aqk
                }
                for (k in 0..3) {
                    val vkp = v[k * 4 + p]
                    val vkq = v[k * 4 + q]
                    v[k * 4 + p] = c * vkp - s * vkq
                    v[k * 4 + q] = s * vkp + c * vkq
                }
            }
        }
        var best = 0
        for (k in 1..3) if (a[k * 4 + k] > a[best * 4 + best]) best = k
        return doubleArrayOf(v[best], v[4 + best], v[8 + best], v[12 + best])
    }

    /** RMS |b − s·R·a| dengan s optimal, untuk mendeteksi landmark yang tidak konsisten. */
    fun rmsResidual(a: DoubleArray, b: DoubleArray, r: DoubleArray): Double {
        val ra = rotatePoints(r, a)
        var num = 0.0
        var den = 0.0
        for (i in ra.indices) { num += ra[i] * b[i]; den += ra[i] * ra[i] }
        val s = if (den > 0) num / den else 1.0
        var sum = 0.0
        for (i in ra.indices) { val d = b[i] - s * ra[i]; sum += d * d }
        return sqrt(sum / (ra.size / 3))
    }

    /**
     * EAR dihitung di kerangka kepala: setiap titik mata dikurangi pusat mata lalu diputar dengan Hᵀ,
     * sehingga yang diukur adalah bukaan kelopak "seperti dilihat dari depan wajah".
     */
    fun earInFrame(f: FacePoints, eye: IntArray, h: DoubleArray): Double {
        val cx = (f.x(eye[0]) + f.x(eye[3])) / 2
        val cy = (f.y(eye[0]) + f.y(eye[3])) / 2
        val cz = (f.z(eye[0]) + f.z(eye[3])) / 2
        val px = DoubleArray(6)
        val py = DoubleArray(6)
        for (k in 0..5) {
            val v = mulTVec(h, doubleArrayOf(f.x(eye[k]) - cx, f.y(eye[k]) - cy, f.z(eye[k]) - cz))
            px[k] = v[0]
            py[k] = v[1]
        }
        return earFrom(px, py)
    }

    /** EAR standar Soukupová & Čech pada bidang citra (2D). */
    fun ear2d(f: FacePoints, eye: IntArray): Double {
        val px = DoubleArray(6) { f.x(eye[it]) }
        val py = DoubleArray(6) { f.y(eye[it]) }
        return earFrom(px, py)
    }

    private fun earFrom(px: DoubleArray, py: DoubleArray): Double {
        val v1 = hypot(px[1] - px[5], py[1] - py[5])
        val v2 = hypot(px[2] - px[4], py[2] - py[4])
        val hz = hypot(px[0] - px[3], py[0] - py[3])
        return if (hz < 1e-9) Double.NaN else (v1 + v2) / (2 * hz)
    }

    fun sub(f: FacePoints, a: Int, b: Int) =
        doubleArrayOf(f.x(a) - f.x(b), f.y(a) - f.y(b), f.z(a) - f.z(b))

    fun mean(f: FacePoints, idx: IntArray): DoubleArray {
        val m = DoubleArray(3)
        for (i in idx) { m[0] += f.x(i); m[1] += f.y(i); m[2] += f.z(i) }
        for (k in 0..2) m[k] /= idx.size
        return m
    }

    fun dist(f: FacePoints, a: Int, b: Int): Double {
        val d = sub(f, a, b)
        return sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
    }

    fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0]
    )

    fun normalize(v: DoubleArray) {
        val n = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (n > 1e-12) for (i in 0..2) v[i] /= n
    }
}
