package com.example.drowsinessdetectionapp

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Geometri wajah dari landmark MediaPipe Face Landmarker. Murni Kotlin (tanpa Android/MediaPipe), sehingga bisa
 * diuji di JVM dan dipakai ulang untuk memutar ulang rekaman landmark.
 *
 * Ide utama:
 *  1. Pose kepala RELATIF terhadap pose netral pengendara, dihitung dengan Procrustes (Horn, 1987) pada ~25 titik
 *     wajah yang kaku. Tidak butuh model wajah 3D generik, tidak butuh intrinsik kamera, dan tidak memakai
 *     facialTransformationMatrix MediaPipe (yang dilaporkan melenceng saat wajah tidak di tengah frame).
 *     Karena relatif terhadap pose netral, posisi pemasangan ponsel (bawah, samping, miring) ikut "terkalibrasi".
 *  2. EAR terkompensasi pose (pose-compensated EAR): EAR 2D dikalikan faktor pemendekan perspektif
 *     F = |proyeksi sumbu horizontal mata| / |proyeksi sumbu vertikal mata|, yang dihitung dari rotasi kepala
 *     (stabil, dari ±25 titik) dan sumbu mata yang DIPELAJARI saat kalibrasi. Koordinat z kelopak yang berderau tidak
 *     dipakai per frame. Ini pengganti geometris untuk koreksi ambang linier T = T_cal - (a|yaw| + b|pitch| + c|roll|)
 *     yang koefisiennya harus di-grid-search per dataset.
 *     (Varian de-rotasi 3D penuh tetap dihitung untuk perbandingan, tetapi pada simulasi kalah karena derau z kelopak.)
 *
 * Konvensi koordinat: x kanan citra, y bawah, z menjauhi kamera (kanan-tangan).
 * Kerangka kepala: x dari sudut luar mata KANAN subjek (33) ke sudut luar mata KIRI (263), y ke arah dagu,
 * z masuk ke dalam wajah. Rotasi Euler: R = Rz(roll)·Ry(yaw)·Rx(pitch); pitch POSITIF = menunduk.
 */
object FaceIdx {
    /** Titik kaku: dahi, batang hidung, ujung hidung, pipi/pelipis, sudut mata. Tanpa kelopak, bibir, dagu. */
    val RIGID = intArrayOf(
        10, 151, 9, 8, 168, 6, 197, 195, 5, 4, 1,
        234, 454, 93, 323, 127, 356, 116, 345, 50, 280,
        33, 133, 362, 263
    )

    /** EAR 6 titik (p1..p6) standar untuk MediaPipe. Mata KANAN subjek (tampak di kiri citra, kamera tak dicermin). */
    val RIGHT_EYE = intArrayOf(33, 160, 158, 133, 153, 144)

    /** Mata KIRI subjek. */
    val LEFT_EYE = intArrayOf(362, 385, 387, 263, 373, 380)

    const val OUTER_RIGHT = 33
    const val OUTER_LEFT = 263
    const val NOSE_TIP = 1
    /** Sumbu y kepala: dari tengah sudut mata luar ke tengah sudut mulut (hanya dipakai pada rata-rata kalibrasi). */
    val UPPER = intArrayOf(33, 263)
    val LOWER = intArrayOf(61, 291)

    /**
     * Iris MediaPipe (468–472 satu mata, 473–477 mata lainnya; titik pertama = pusat iris). TIDAK dipakai deteksi;
     * hanya dicatat ke lm_*.csv agar arah pandang (melirik vs memejam) bisa dianalisis dari rekaman.
     */
    val IRIS = IntArray(10) { 468 + it }

    /** Indeks yang WAJIB ada agar rekaman bisa diputar ulang (rekaman lama tanpa iris tetap terbaca). */
    val REQUIRED: IntArray = (RIGID + RIGHT_EYE + LEFT_EYE + UPPER + LOWER).distinct().sorted().toIntArray()

    /** Semua indeks yang disimpan per frame (hemat memori saat kalibrasi). */
    val USED: IntArray = (REQUIRED + IRIS).distinct().sorted().toIntArray()

    /** Peta indeks MediaPipe (0..477) -> slot di array kompak; -1 bila tidak dipakai. */
    val SLOT: IntArray = IntArray(478) { -1 }.also { s -> USED.forEachIndexed { k, idx -> s[idx] = k } }
}

/**
 * Subset landmark satu frame dalam "piksel": (x·W, y·H, z·W). MediaPipe memberi z dengan skala kira-kira sama
 * dengan x, sehingga ketiganya sebanding. Hanya indeks di [FaceIdx.USED] yang disimpan.
 */
class FacePoints(val data: DoubleArray) {
    fun x(idx: Int) = data[3 * FaceIdx.SLOT[idx]]
    fun y(idx: Int) = data[3 * FaceIdx.SLOT[idx] + 1]
    fun z(idx: Int) = data[3 * FaceIdx.SLOT[idx] + 2]

    companion object {
        /**
         * @param lm landmark ter-normalisasi berurutan [x0,y0,z0, x1,y1,z1, ...] (minimal 468 titik).
         * @param w  lebar citra yang diberikan ke MediaPipe (setelah rotasi), h = tingginya.
         */
        fun fromNormalized(lm: FloatArray, w: Int, h: Int): FacePoints {
            val d = DoubleArray(3 * FaceIdx.USED.size)
            for ((k, idx) in FaceIdx.USED.withIndex()) {
                if (3 * idx + 2 >= lm.size) { // model tanpa iris (468 titik): slot iris diisi NaN
                    d[3 * k] = Double.NaN; d[3 * k + 1] = Double.NaN; d[3 * k + 2] = Double.NaN
                    continue
                }
                d[3 * k] = lm[3 * idx].toDouble() * w
                d[3 * k + 1] = lm[3 * idx + 1].toDouble() * h
                d[3 * k + 2] = lm[3 * idx + 2].toDouble() * w
            }
            return FacePoints(d)
        }
    }
}

/** Hasil geometri satu frame. Sudut dalam derajat. */
class HeadState(
    /** Sudut kepala RELATIF terhadap pose netral, di kerangka kepala. */
    val pitch: Double,
    val yaw: Double,
    val roll: Double,
    /** Sudut Euler kepala di kerangka KAMERA dikurangi offset kalibrasi (cara lama/paper pembanding). */
    val camPitchOffset: Double,
    val camYawOffset: Double,
    val camRollOffset: Double,
    /** Arah kamera dilihat dari wajah: azimut (+ = kamera di sisi kiri subjek) dan elevasi (+ = kamera di bawah). */
    val viewAz: Double,
    val viewEl: Double,
    /** EAR ter-derotasi (kerangka kepala) per mata; NaN bila mata ditolak gerbang sudut pandang. */
    val earRightHead: Double,
    val earLeftHead: Double,
    /** EAR 2D biasa (bidang citra) per mata, untuk pembanding/ablation. */
    val earRight2d: Double,
    val earLeft2d: Double,
    /** EAR terkompensasi pose (usulan) per mata; NaN bila mata ditolak gerbang sudut pandang. */
    val earRightComp: Double,
    val earLeftComp: Double,
    /** Galat RMS Procrustes relatif terhadap lebar mata-ke-mata (indikator landmark rusak). */
    val fitError: Double,
    /**
     * Kerangka kepala SEKARANG di koordinat kamera, row-major 3x3, kolom = sumbu kepala
     * (x: mata kanan -> kiri subjek, y: ke dagu, z: masuk ke wajah). Hanya untuk visualisasi.
     */
    val headFrame: DoubleArray
)

/** Konfigurasi gerbang sudut pandang mata dan pencocokan bentuk wajah. */
data class ViewGate(
    val farEyeMaxAzDeg: Double = 30.0,  // mata sisi jauh mulai tertutup hidung di atas sudut ini
    // Histeresis gerbang mata jauh: mata yang sedang dipakai baru dilepas di atas farEyeMaxAzDeg + ini, dan baru
    // dipakai lagi di bawah farEyeMaxAzDeg. Tanpa histeresis, posisi ponsel di sekitar ±30° membuat mata itu
    // hilang-timbul setiap kali tangan/stang bergoyang sedikit (terlihat di rekaman: 35% frame pada az ≈ -28°).
    val farEyeHystDeg: Double = 5.0,
    val maxAzDeg: Double = 70.0,
    val maxElDeg: Double = 60.0,
    // fitError di atas ini = landmark tidak konsisten, frame mata dibuang. Pada rekaman nyata, frame yang ditolak
    // terutama muncul saat kepala menoleh (jaring MediaPipe berubah bentuk secara menyeluruh, bukan 1-2 titik pencilan).
    // Nilai 0,08 belum divalidasi dengan data berlabel; tentukan ulang dari rekaman mode uji.
    val maxFitError: Double = 0.08
)

/**
 * Model pose netral pengendara. Dibangun sekali dari frame-frame kalibrasi, lalu dipakai per frame.
 */
class NeutralModel private constructor(
    private val ref: DoubleArray,      // bentuk netral titik kaku, terpusat (3·n)
    private val h0: DoubleArray,       // kerangka kepala netral di koordinat kamera, row-major 3x3 (kolom = sumbu)
    private val h0Euler: DoubleArray,  // Euler(H0) untuk metode offset
    private val eyeSpan: Double,       // jarak sudut luar mata netral (normalisasi galat)
    /** Sumbu horizontal & vertikal tiap mata di kerangka kepala, dipelajari dari rata-rata frame kalibrasi. */
    private val rightAxes: Array<DoubleArray>,
    private val leftAxes: Array<DoubleArray>
) {

    fun evaluate(f: FacePoints, gate: ViewGate = ViewGate()): HeadState {
        val cur = rigidCentered(f)
        val rd = Geo.procrustes(ref, cur)                 // netral -> sekarang, di kerangka kamera
        val ht = Geo.mul(rd, h0)                          // kerangka kepala sekarang (kolom = sumbu kepala)
        val rel = Geo.mul(Geo.transpose(h0), ht)          // H0ᵀ·Rd·H0 = rotasi kepala di kerangka kepala netral
        val e = Geo.euler(rel)
        val ce = Geo.euler(ht)

        // Arah ke kamera (proyeksi lemah: -z kamera) dinyatakan di kerangka kepala
        val w = Geo.mulTVec(ht, doubleArrayOf(0.0, 0.0, -1.0))
        // Azimut = sudut lateral murni (asin komponen x), tidak ikut membesar saat kamera jauh di bawah wajah.
        val az = Math.toDegrees(asin(w[0].coerceIn(-1.0, 1.0)))
        val el = Math.toDegrees(atan2(w[1], -w[2]))

        val fitErr = Geo.rmsResidual(ref, cur, rd) / eyeSpan
        val okFit = fitErr <= gate.maxFitError
        val bothOk = okFit && abs(az) <= gate.maxAzDeg && abs(el) <= gate.maxElDeg
        // Mata kanan subjek ada di x<0 kerangka kepala; kamera di sisi kiri subjek (az>0) -> mata kanan = jauh.
        // Di sini dipakai batas LUAR (dengan histeresis); batas dalam diterapkan DrowsinessEngine sesuai status mata.
        val farLimit = gate.farEyeMaxAzDeg + gate.farEyeHystDeg
        val rightOk = bothOk && az <= farLimit
        val leftOk = bothOk && -az <= farLimit

        return HeadState(
            pitch = e[0], yaw = e[1], roll = e[2],
            camPitchOffset = ce[0] - h0Euler[0],
            camYawOffset = ce[1] - h0Euler[1],
            camRollOffset = ce[2] - h0Euler[2],
            viewAz = az, viewEl = el,
            earRightHead = if (rightOk) Geo.earInFrame(f, FaceIdx.RIGHT_EYE, ht) else Double.NaN,
            earLeftHead = if (leftOk) Geo.earInFrame(f, FaceIdx.LEFT_EYE, ht) else Double.NaN,
            earRight2d = Geo.ear2d(f, FaceIdx.RIGHT_EYE),
            earLeft2d = Geo.ear2d(f, FaceIdx.LEFT_EYE),
            earRightComp = if (rightOk) compensated(f, FaceIdx.RIGHT_EYE, rightAxes, ht) else Double.NaN,
            earLeftComp = if (leftOk) compensated(f, FaceIdx.LEFT_EYE, leftAxes, ht) else Double.NaN,
            fitError = fitErr,
            headFrame = ht
        )
    }

    /**
     * EAR 2D × F, dengan F = |proyeksi sumbu horizontal mata| / |proyeksi sumbu vertikal mata| pada frame ini.
     * Saat mata dilihat miring, EAR 2D berubah karena pemendekan perspektif; F membatalkan perubahan itu.
     * Mata yang tampak hampir "dari samping" secara vertikal (proyeksi < 0,35) dianggap tidak terukur.
     */
    private fun compensated(f: FacePoints, eye: IntArray, axes: Array<DoubleArray>, ht: DoubleArray): Double {
        val h = Geo.rotateVec(ht, axes[0])
        val v = Geo.rotateVec(ht, axes[1])
        val lh = hypot(h[0], h[1])
        val lv = hypot(v[0], v[1])
        if (lv < 0.35 || lh < 0.35) return Double.NaN
        return Geo.ear2d(f, eye) * lh / lv
    }

    companion object {
        /**
         * Bangun pose netral dari frame kalibrasi (pengendara menatap lurus ke jalan).
         * Bentuk netral = rata-rata bentuk setelah tiap frame disejajarkan ke frame pertama (Procrustes satu iterasi),
         * sehingga derau landmark per frame teredam.
         */
        fun build(frames: List<FacePoints>): NeutralModel {
            require(frames.isNotEmpty()) { "frame kalibrasi kosong" }
            val first = rigidCentered(frames[0])
            val n = first.size
            val acc = DoubleArray(n)
            for (f in frames) {
                val c = rigidCentered(f)
                val r = Geo.procrustes(c, first)          // putar c agar sejajar first
                val aligned = Geo.rotatePoints(r, c)
                for (i in 0 until n) acc[i] += aligned[i]
            }
            for (i in 0 until n) acc[i] /= frames.size

            // Kerangka kepala netral dari rata-rata titik penanda (bukan dari satu frame)
            val mean = averagePoints(frames)
            val h0 = headFrame(mean)
            val span = Geo.dist(mean, FaceIdx.OUTER_RIGHT, FaceIdx.OUTER_LEFT).coerceAtLeast(1e-6)

            // Pass kedua: sumbu tiap mata di kerangka kepala, dirata-rata atas semua frame (derau z teredam ~1/sqrt(n)).
            val rAcc = Array(2) { DoubleArray(3) }
            val lAcc = Array(2) { DoubleArray(3) }
            for (f in frames) {
                val rd = Geo.procrustes(acc, rigidCentered(f))
                val ht = Geo.mul(rd, h0)
                accumulateEyeAxes(f, FaceIdx.RIGHT_EYE, ht, rAcc)
                accumulateEyeAxes(f, FaceIdx.LEFT_EYE, ht, lAcc)
            }
            return NeutralModel(acc, h0, Geo.euler(h0), span, finishAxes(rAcc), finishAxes(lAcc))
        }

        /** Sumbu horizontal = p1->p4 (sudut ke sudut); vertikal = tengah kelopak bawah -> tengah kelopak atas. */
        private fun accumulateEyeAxes(f: FacePoints, e: IntArray, ht: DoubleArray, acc: Array<DoubleArray>) {
            val hx = doubleArrayOf(f.x(e[3]) - f.x(e[0]), f.y(e[3]) - f.y(e[0]), f.z(e[3]) - f.z(e[0]))
            val vx = DoubleArray(3)
            vx[0] = (f.x(e[1]) + f.x(e[2]) - f.x(e[4]) - f.x(e[5])) / 2
            vx[1] = (f.y(e[1]) + f.y(e[2]) - f.y(e[4]) - f.y(e[5])) / 2
            vx[2] = (f.z(e[1]) + f.z(e[2]) - f.z(e[4]) - f.z(e[5])) / 2
            val hh = Geo.mulTVec(ht, hx)
            val vh = Geo.mulTVec(ht, vx)
            Geo.normalize(hh)
            Geo.normalize(vh)
            for (i in 0..2) { acc[0][i] += hh[i]; acc[1][i] += vh[i] }
        }

        private fun finishAxes(acc: Array<DoubleArray>): Array<DoubleArray> {
            val h = acc[0].copyOf()
            Geo.normalize(h)
            val v = acc[1].copyOf()
            val d = v[0] * h[0] + v[1] * h[1] + v[2] * h[2]
            for (i in 0..2) v[i] -= d * h[i]   // ortogonalkan terhadap sumbu horizontal
            Geo.normalize(v)
            return arrayOf(h, v)
        }

        private fun averagePoints(frames: List<FacePoints>): FacePoints {
            val d = DoubleArray(frames[0].data.size)
            for (f in frames) for (i in d.indices) d[i] += f.data[i]
            for (i in d.indices) d[i] /= frames.size
            return FacePoints(d)
        }

        /**
         * Sumbu kepala dari landmark: x = mata kanan-luar -> mata kiri-luar, y = dahi -> hidung (ortogonal ke x),
         * z = x × y. Bila z ternyata keluar dari wajah (citra tercermin), x dibalik agar konvensi tetap sama.
         */
        fun headFrame(f: FacePoints): DoubleArray {
            val x = Geo.sub(f, FaceIdx.OUTER_LEFT, FaceIdx.OUTER_RIGHT)
            Geo.normalize(x)
            val up = Geo.mean(f, FaceIdx.UPPER)
            val lo = Geo.mean(f, FaceIdx.LOWER)
            val y = doubleArrayOf(lo[0] - up[0], lo[1] - up[1], lo[2] - up[2])
            val d = y[0] * x[0] + y[1] * x[1] + y[2] * x[2]
            for (i in 0..2) y[i] -= d * x[i]
            Geo.normalize(y)
            var z = Geo.cross(x, y)
            // Uji arah z: dari ujung hidung ke titik tengah sudut mata luar harus "masuk" ke wajah
            val nose = doubleArrayOf(f.x(FaceIdx.NOSE_TIP), f.y(FaceIdx.NOSE_TIP), f.z(FaceIdx.NOSE_TIP))
            val mid = doubleArrayOf(
                (f.x(FaceIdx.OUTER_RIGHT) + f.x(FaceIdx.OUTER_LEFT)) / 2,
                (f.y(FaceIdx.OUTER_RIGHT) + f.y(FaceIdx.OUTER_LEFT)) / 2,
                (f.z(FaceIdx.OUTER_RIGHT) + f.z(FaceIdx.OUTER_LEFT)) / 2
            )
            val inward = doubleArrayOf(mid[0] - nose[0], mid[1] - nose[1], mid[2] - nose[2])
            if (z[0] * inward[0] + z[1] * inward[1] + z[2] * inward[2] < 0) {
                for (i in 0..2) x[i] = -x[i]
                z = Geo.cross(x, y)
            }
            // Kolom = sumbu -> row-major: baris i = (x_i, y_i, z_i)
            return doubleArrayOf(
                x[0], y[0], z[0],
                x[1], y[1], z[1],
                x[2], y[2], z[2]
            )
        }

        fun rigidCentered(f: FacePoints): DoubleArray {
            val idx = FaceIdx.RIGID
            val out = DoubleArray(3 * idx.size)
            var cx = 0.0
            var cy = 0.0
            var cz = 0.0
            for (i in idx) { cx += f.x(i); cy += f.y(i); cz += f.z(i) }
            cx /= idx.size; cy /= idx.size; cz /= idx.size
            for ((k, i) in idx.withIndex()) {
                out[3 * k] = f.x(i) - cx
                out[3 * k + 1] = f.y(i) - cy
                out[3 * k + 2] = f.z(i) - cz
            }
            return out
        }
    }
}
