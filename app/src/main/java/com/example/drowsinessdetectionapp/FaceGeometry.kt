package com.example.drowsinessdetectionapp

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Geometri wajah dari landmark MediaPipe Face Landmarker. MURNI Kotlin (tanpa Android/OpenCV/MediaPipe),
 * sehingga bisa diuji di JVM dan dipakai ulang untuk video uji.
 *
 * Ide utama (kontribusi v5):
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
 * Konvensi koordinat (sama dengan v4): x kanan citra, y bawah, z menjauhi kamera (kanan-tangan).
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

    /** Semua indeks yang dipakai, untuk menyimpan subset kecil per frame (hemat memori saat kalibrasi). */
    val USED: IntArray = (RIGID + RIGHT_EYE + LEFT_EYE + UPPER + LOWER).distinct().sorted().toIntArray()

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

/** Konfigurasi gerbang sudut pandang mata. */
data class ViewGate(
    val farEyeMaxAzDeg: Double = 30.0,  // mata sisi jauh mulai tertutup hidung di atas sudut ini
    val maxAzDeg: Double = 70.0,
    val maxElDeg: Double = 60.0,
    val maxFitError: Double = 0.08      // fitError di atas ini = landmark tidak konsisten, frame mata dibuang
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
        val e = Rot3.euler(rel)
        val ce = Rot3.euler(ht)

        // Arah ke kamera (proyeksi lemah: -z kamera) dinyatakan di kerangka kepala
        val w = Geo.mulTVec(ht, doubleArrayOf(0.0, 0.0, -1.0))
        // Azimut = sudut lateral murni (asin komponen x), tidak ikut membesar saat kamera jauh di bawah wajah.
        val az = Math.toDegrees(asin(w[0].coerceIn(-1.0, 1.0)))
        val el = Math.toDegrees(atan2(w[1], -w[2]))

        val fitErr = Geo.rmsResidual(ref, cur, rd) / eyeSpan
        val okFit = fitErr <= gate.maxFitError
        val bothOk = okFit && abs(az) <= gate.maxAzDeg && abs(el) <= gate.maxElDeg
        // Mata kanan subjek ada di x<0 kerangka kepala (side = -1); kamera di sisi kiri subjek (az>0) -> mata kanan = jauh.
        val rightOk = bothOk && !(az > 0 && az > gate.farEyeMaxAzDeg)
        val leftOk = bothOk && !(az < 0 && -az > gate.farEyeMaxAzDeg)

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
            return NeutralModel(acc, h0, Rot3.euler(h0), span, finishAxes(rAcc), finishAxes(lAcc))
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

/** Aljabar kecil 3x3 / titik. Matriks row-major DoubleArray(9). */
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

    fun mulTVec(a: DoubleArray, v: DoubleArray) = Rot3.mulTVec(a, v)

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
        return Rot3.fromQuat(q)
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
