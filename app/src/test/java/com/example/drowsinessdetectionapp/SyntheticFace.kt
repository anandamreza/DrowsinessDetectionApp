package com.example.drowsinessdetectionapp

import java.util.Random
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Wajah sintetis 3D + kamera perspektif untuk menguji FaceGeometry/DrowsinessEngine tanpa HP.
 * Keluaran meniru format MediaPipe: x,y ter-normalisasi lebar/tinggi citra; z = kedalaman relatif pusat kepala,
 * berskala seperti x. Hanya indeks yang dipakai aplikasi yang diisi.
 *
 * Kerangka kepala (mm): x ke sisi KIRI subjek, y ke bawah, z masuk ke wajah, origin di ujung hidung.
 * BATASAN: geometri kasar (bukan pindaian wajah), derau Gaussian, tanpa oklusi helm/bayangan. Hasil simulasi
 * = bukti konsistensi matematis, BUKAN pengganti uji di perangkat dan data nyata.
 */
class SyntheticFace(seed: Long = 7, private val closedResidual: Double = 0.45) {

    private val rnd = Random(seed)
    private val pts = HashMap<Int, DoubleArray>()

    init {
        val rigid = mapOf(
            10 to d(0, -75, 30), 151 to d(0, -62, 22), 9 to d(0, -48, 18), 8 to d(0, -40, 20),
            168 to d(0, -35, 20), 6 to d(0, -25, 14), 197 to d(0, -15, 9), 195 to d(0, -8, 5),
            5 to d(0, -3, 2), 4 to d(0, 0, 1), 1 to d(0, 0, 0),
            234 to d(-70, -20, 70), 454 to d(70, -20, 70), 93 to d(-68, 5, 65), 323 to d(68, 5, 65),
            127 to d(-72, -40, 75), 356 to d(72, -40, 75), 116 to d(-45, -15, 40), 345 to d(45, -15, 40),
            50 to d(-35, 0, 32), 280 to d(35, 0, 32),
            33 to d(-45, -35, 38), 133 to d(-15, -35, 32), 362 to d(15, -35, 32), 263 to d(45, -35, 38),
            61 to d(-25, 35, 30), 291 to d(25, 35, 30)
        )
        pts.putAll(rigid)
    }

    private fun d(x: Int, y: Int, z: Int) = doubleArrayOf(x.toDouble(), y.toDouble(), z.toDouble())

    /**
     * Titik kelopak untuk bukaan [open] (1 = terbuka penuh, 0 = "tertutup" versi landmark).
     * Landmark MediaPipe jarang menutup penuh, jadi tertutup dimodelkan sebagai bukaan sisa [closedResidual].
     */
    private fun lids(open: Double): Map<Int, DoubleArray> {
        val k = closedResidual + (1 - closedResidual) * open
        val up = 5.0 * k
        val lo = 4.0 * k
        val m = HashMap<Int, DoubleArray>()
        // Mata kanan subjek: 33 (luar, x=-45) .. 133 (dalam, x=-15); p2=160, p3=158 atas; p6=144, p5=153 bawah
        m[160] = doubleArrayOf(-37.0, -35.0 - up, 33.0)
        m[158] = doubleArrayOf(-23.0, -35.0 - up, 31.0)
        m[144] = doubleArrayOf(-37.0, -35.0 + lo, 35.0)
        m[153] = doubleArrayOf(-23.0, -35.0 + lo, 33.0)
        // Mata kiri subjek (cermin): 362 dalam (x=15) .. 263 luar (x=45); p2=385, p3=387 atas; p6=380, p5=373 bawah
        m[385] = doubleArrayOf(23.0, -35.0 - up, 31.0)
        m[387] = doubleArrayOf(37.0, -35.0 - up, 33.0)
        m[380] = doubleArrayOf(23.0, -35.0 + lo, 33.0)
        m[373] = doubleArrayOf(37.0, -35.0 + lo, 35.0)
        // Titik bantu kerangka (UPPER/LOWER sudah termasuk titik kaku)
        return m
    }

    /** Kamera dipasang pada azimut [azDeg] (+ = sisi kiri subjek), elevasi [elDeg] (+ = di bawah wajah), roll ponsel. */
    class Mount(val azDeg: Double, val elDeg: Double, val rollDeg: Double, val distMm: Double = 550.0) {
        val r: DoubleArray
        val t: DoubleArray

        init {
            val a = Math.toRadians(azDeg)
            val b = Math.toRadians(elDeg)
            val c = doubleArrayOf(distMm * sin(a) * cos(b), distMm * sin(b), -distMm * cos(a) * cos(b))
            val z = norm(doubleArrayOf(-c[0], -c[1], -c[2]))
            val x = norm(Geo.cross(doubleArrayOf(0.0, 1.0, 0.0), z))
            val y = Geo.cross(z, x)
            val base = doubleArrayOf(x[0], x[1], x[2], y[0], y[1], y[2], z[0], z[1], z[2]) // baris = sumbu kamera
            r = Geo.mul(rotZ(rollDeg), base)
            val rc = Geo.rotatePoints(r, c)
            t = doubleArrayOf(-rc[0], -rc[1], -rc[2])
        }

        override fun toString() = "az%+.0f el%+.0f roll%+.0f".format(azDeg, elDeg, rollDeg)
    }

    /**
     * Render satu frame. [headRot] = rotasi kepala di kerangka kepala (R = Rz·Ry·Rx dari Rot), [open] bukaan mata.
     * Mengembalikan FloatArray 478·3 ter-normalisasi seperti keluaran MediaPipe.
     */
    fun render(
        mount: Mount, headRot: DoubleArray, open: Double,
        w: Int = 480, h: Int = 640, f: Double = 520.0,
        xyNoisePx: Double = 1.0, zNoisePx: Double = 3.0
    ): FloatArray {
        val out = FloatArray(478 * 3)
        val all = HashMap(pts)
        all.putAll(lids(open))
        val noseCam = camPoint(mount, headRot, doubleArrayOf(0.0, 0.0, 30.0)) // kira-kira pusat kepala-depan
        for ((idx, p) in all) {
            val pc = camPoint(mount, headRot, p)
            val u = f * pc[0] / pc[2] + w / 2.0 + rnd.nextGaussian() * xyNoisePx
            val v = f * pc[1] / pc[2] + h / 2.0 + rnd.nextGaussian() * xyNoisePx
            val zpx = (pc[2] - noseCam[2]) * f / noseCam[2] + rnd.nextGaussian() * zNoisePx
            out[3 * idx] = (u / w).toFloat()
            out[3 * idx + 1] = (v / h).toFloat()
            out[3 * idx + 2] = (zpx / w).toFloat()
        }
        return out
    }

    private fun camPoint(m: Mount, headRot: DoubleArray, p: DoubleArray): DoubleArray {
        val ph = Geo.rotatePoints(headRot, p)
        val pc = Geo.rotatePoints(m.r, ph)
        return doubleArrayOf(pc[0] + m.t[0], pc[1] + m.t[1], pc[2] + m.t[2])
    }

    companion object {
        fun norm(v: DoubleArray): DoubleArray {
            val n = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
            return doubleArrayOf(v[0] / n, v[1] / n, v[2] / n)
        }

        fun rotX(deg: Double): DoubleArray {
            val a = Math.toRadians(deg); val c = cos(a); val s = sin(a)
            return doubleArrayOf(1.0, 0.0, 0.0, 0.0, c, -s, 0.0, s, c)
        }

        fun rotY(deg: Double): DoubleArray {
            val a = Math.toRadians(deg); val c = cos(a); val s = sin(a)
            return doubleArrayOf(c, 0.0, s, 0.0, 1.0, 0.0, -s, 0.0, c)
        }

        fun rotZ(deg: Double): DoubleArray {
            val a = Math.toRadians(deg); val c = cos(a); val s = sin(a)
            return doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0)
        }

        /** Rotasi kepala R = Rz(roll)·Ry(yaw)·Rx(pitch); pitch + = menunduk. */
        fun head(pitch: Double, yaw: Double, roll: Double): DoubleArray =
            Geo.mul(rotZ(roll), Geo.mul(rotY(yaw), rotX(pitch)))
    }
}
