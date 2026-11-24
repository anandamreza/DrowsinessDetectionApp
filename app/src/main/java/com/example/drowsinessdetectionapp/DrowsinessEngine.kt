package com.example.drowsinessdetectionapp

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Logika temporal deteksi kantuk. Murni Kotlin (tanpa Android/MediaPipe) supaya:
 *  - bisa diuji di JVM (test/DrowsinessLogicTest.kt, test/SimMain.kt),
 *  - bisa memutar ulang landmark rekaman (waktu selalu dari parameter tMs, bukan jam dinding).
 *
 * Masukan per frame = [FacePoints] (subset landmark MediaPipe dalam piksel). Semua geometri ada di FaceGeometry.kt.
 *
 * Kalibrasi (dilakukan saat motor masih DIAM, sebelum berangkat):
 *  1. Mata TERBUKA ±4 s, menatap lurus ke jalan -> pose netral (NeutralModel; semua sudut kepala diukur relatif
 *     terhadapnya, apa pun posisi ponsel), baseline EAR terbuka per mata (P70, kebal kedipan), derau pitch & EAR.
 *  2. (opsional, default aktif) Mata TERTUTUP ±2,5 s -> rasio EAR tertutup/terbuka c; ambang masuk = c + 0,4(1 − c).
 *     Rasio ini berbeda antar orang (ada yang kelopaknya menutup penuh, ada yang tersisa ±40–65%), jadi langkah ini
 *     menaikkan recall. Bila gagal (beda buka-tutup terlalu kecil), sistem kembali ke ambang tetap closeEnter.
 *
 * Mode mata usulan = POSE_COMPENSATED (EAR 2D × faktor pemendekan perspektif dari rotasi kepala).
 *
 * Dua cara memulai kalibrasi:
 *  - manualStart = true (dipakai aplikasi): fase IDLE sampai tombol ditekan -> COUNTDOWN 3 s -> langkah 1 (500 ms awal
 *    dibuang) -> langkah 2 -> RUNNING. Gagal (wajah hilang/kurang terlihat) -> kembali ke IDLE dengan pesan.
 *  - manualStart = false (default): kalibrasi otomatis saat wajah pertama terlihat. Dipakai simulasi (SimMain) dan
 *    putar ulang rekaman yang tidak berisi catatan tombol.
 *
 * Mode pembanding (ablation):
 *  - EyeMode.DEROTATED_3D  : de-rotasi 3D penuh titik kelopak (memakai z kelopak; kalah di simulasi karena derau z).
 *  - PoseMode.EULER_OFFSET : sudut Euler kerangka kamera dikurangi offset kalibrasi (cara lama / paper pembanding).
 *  - EyeMode.RAW_2D        : EAR 2D biasa dengan ambang tetap relatif baseline.
 *  - EyeMode.DYNAMIC_THRESHOLD : EAR 2D + ambang diturunkan a|yaw| + b|pitch| + c|roll| (formulasi paper ke-6).
 */

/** Penanda "belum diset". Pakai -1 (bukan 0) karena timestamp video uji bisa mulai dari 0. */
private const val NONE = -1L

enum class PoseMode { HEAD_RELATIVE, EULER_OFFSET }
enum class EyeMode { POSE_COMPENSATED, DEROTATED_3D, RAW_2D, DYNAMIC_THRESHOLD }

/** Semua parameter tuning di satu tempat. Angka = nilai awal, bukan final: tentukan ulang dari rekaman nyata. */
data class DrowsyConfig(
    // ---- Mode (usulan = HEAD_RELATIVE + POSE_COMPENSATED) ----
    val poseMode: PoseMode = PoseMode.HEAD_RELATIVE,
    val eyeMode: EyeMode = EyeMode.POSE_COMPENSATED,

    // ---- Kalibrasi ----
    val calibMs: Long = 4000L,
    val calibMaxMs: Long = 10000L,
    val minPitchSamples: Int = 15,      // dipakai juga sebagai minimum frame pose kalibrasi
    val minEyeSamples: Int = 15,        // per mata
    val maxCalibFrames: Int = 300,
    val twoPointCalib: Boolean = true,  // langkah 2: pejamkan mata
    val closedCalibMs: Long = 2500L,    // durasi langkah 2 (termasuk jeda reaksi)
    val closedGraceMs: Long = 600L,     // sampel 600 ms pertama langkah 2 diabaikan (waktu reaksi menutup mata)
    val minClosedRatioGap: Double = 0.10, // level tertutup harus <= 1 - ini (relatif terbuka) agar dipakai

    // ---- Mulai manual: kalibrasi hanya dimulai lewat tombol, didahului hitung mundur ----
    // false = kalibrasi otomatis saat wajah pertama terlihat (simulasi & rekaman tanpa catatan tombol).
    val manualStart: Boolean = false,
    val countdownMs: Long = 3000L,      // hitung mundur 3-2-1 setelah tombol ditekan
    // Hanya mode manual: sampel 500 ms pertama langkah 1 dibuang (kepala masih bergerak kembali ke posisi lurus
    // setelah menunduk menekan tombol). Durasi pengumpulan sampel tetap calibMs. Di simulasi efeknya kecil (< 1°)
    // karena median/P70 sudah kebal frame awal; ini margin tambahan.
    val calibSettleMs: Long = 500L,

    // ---- Menunduk (head nodding) ----
    val pitchAlpha: Double = 0.3,       // EMA setelah median
    val pitchMedianN: Int = 5,          // median prefilter (ganjil)
    val nodSign: Double = +1.0,         // +1: pitch positif = menunduk (konvensi FaceGeometry)
    val nodEnterDeg: Double = 20.0,     // batas BAWAH ambang masuk (ambang efektif = max(ini, nodNoiseK · sigma))
    val nodExitDeg: Double = 15.0,      // batas bawah ambang keluar (hysteresis)
    val nodNoiseK: Double = 4.0,
    val nodDurationMs: Long = 2000L,    // menunduk dianggap kantuk bila >= 2,0 s
    val nodOffDebounceMs: Long = 150L,
    val faceLostResetMs: Long = 1000L,
    val faceLostAssumeDeg: Double = 15.0,
    val faceLostNodHoldMs: Long = 5000L,

    // ---- Mata terpejam (EAR relatif terhadap baseline mata terbuka) ----
    val openPercentile: Double = 70.0,
    // Rasio EAR tertutup/terbuka berbeda antar wajah: pada sebagian orang kelopak landmark tidak menutup penuh
    // (rasio ±0,4–0,65), pada yang lain menutup penuh menjadi garis (EAR ≈ 0). Kalibrasi 2 titik menyesuaikan keduanya.
    // Ambang tetap 0,72 (dipakai bila kalibrasi tutup gagal) mengikuti rentang paper pembanding (±0,64–0,90).
    val closeEnter: Double = 0.72,
    val closeExit: Double = 0.82,       // HARUS > closeEnter
    val closeEnterFloor: Double = 0.55,
    val eyeSigmaK: Double = 3.0,
    val closedDurationMs: Long = 1500L, // panjang JENDELA voting (mata terpejam >= 1,5 s)
    val closeVoteRatio: Double = 0.7,
    val closeVoteReleaseRatio: Double = 0.4,
    val closeMinValidFrac: Double = 0.5,
    val closeMinValidFrames: Int = 4,
    val eyeHoldMs: Long = 300L,
    val eyeMaxAbsYawDeg: Double = 35.0, // mode RAW_2D / DYNAMIC: gerbang yaw (relatif offset) untuk kedua mata
    val eyeMaxRelYawDeg: Double = 45.0, // mode POSE_COMPENSATED/DEROTATED_3D: menoleh lebih jauh dari ini -> mata diabaikan
    // Rentang EAR (relatif) yang dianggap sah. Batas bawah HARUS 0: kelopak yang menutup penuh memberi EAR ≈ 0, dan itu
    // bukti mata tertutup, bukan nilai rusak (batas 0,05 pernah membuat mata terpejam penuh tak terdeteksi; lihat tes
    // fullyClosedEyelidsAreMeasuredAndAlarm). Landmark rusak disaring gerbang lain (fitError, sudut kamera, sumbu mata).
    val ratioSaneMin: Double = 0.0,
    val ratioSaneMax: Double = 1.0,
    val viewGate: ViewGate = ViewGate(),
    /**
     * Gerbang guncangan (ablasi, saran dospem P1): frame dengan RMS giroskop di atas nilai ini (°/s) tidak ikut
     * voting mata (dianggap tidak valid). Bawaan tak hingga = MATI, sehingga perilaku aplikasi tidak berubah.
     * Dipakai alat analisis (AnalysisMain) untuk menguji apakah gerbang ini menurunkan alarm palsu.
     */
    val motionGateDps: Double = Double.POSITIVE_INFINITY,

    // ---- Koefisien formulasi dynamic threshold paper pembanding (EAR mutlak per derajat) ----
    val dynAlphaYaw: Double = 0.00032,
    val dynBetaPitch: Double = 0.00032,
    val dynGammaRoll: Double = 0.00003
)

/** Persentil dengan interpolasi linear. p dalam 0..100. */
fun percentile(values: List<Double>, p: Double): Double {
    require(values.isNotEmpty()) { "values kosong" }
    val s = values.sorted()
    val rank = (p.coerceIn(0.0, 100.0) / 100.0) * (s.size - 1)
    val lo = floor(rank).toInt()
    val hi = ceil(rank).toInt()
    return s[lo] + (s[hi] - s[lo]) * (rank - lo)
}

/** Simpangan baku robust (MAD · 1,4826): kebal kedipan / gerakan sesaat saat kalibrasi. */
fun robustSd(values: List<Double>): Double {
    if (values.size < 5) return 0.0
    val med = percentile(values, 50.0)
    return 1.4826 * percentile(values.map { abs(it - med) }, 50.0)
}

// =====================================================================
// 1. Menunduk
// =====================================================================
class PitchNodDetector(private val cfg: DrowsyConfig) {

    var baseline = Double.NaN
        private set
    val calibrated: Boolean get() = !baseline.isNaN()

    var smoothed = Double.NaN
        private set

    /** Selisih terhadap baseline; POSITIF = menunduk (setelah nodSign). */
    var delta = Double.NaN
        private set

    var nodCandidate = false
        private set

    /** true bila status menunduk dipertahankan karena wajah hilang tepat setelah kepala turun. */
    var assumedByFaceLoss = false
        private set

    /** Ambang efektif (derajat) setelah disesuaikan dengan derau kalibrasi. */
    var effectiveEnterDeg = cfg.nodEnterDeg
        private set
    var effectiveExitDeg = cfg.nodExitDeg
        private set

    private var nodStartMs = NONE
    private var belowSinceMs = NONE
    private var lastPoseMs = NONE
    private var lastDelta = 0.0
    private val recent = ArrayDeque<Double>()

    /** noiseSd = sigma robust pitch (ter-filter) selama kalibrasi. */
    fun setBaseline(b: Double, noiseSd: Double) {
        baseline = b
        effectiveEnterDeg = maxOf(cfg.nodEnterDeg, cfg.nodNoiseK * noiseSd)
        effectiveExitDeg = minOf(effectiveEnterDeg - 1.0, maxOf(cfg.nodExitDeg, 0.6 * effectiveEnterDeg))
    }

    fun clearCalibration() {
        baseline = Double.NaN
        effectiveEnterDeg = cfg.nodEnterDeg
        effectiveExitDeg = cfg.nodExitDeg
        lastPoseMs = NONE
        resetTemporal()
    }

    fun resetTemporal() {
        smoothed = Double.NaN
        delta = Double.NaN
        nodCandidate = false
        assumedByFaceLoss = false
        nodStartMs = NONE
        belowSinceMs = NONE
        lastDelta = 0.0
        recent.clear()
    }

    /** Median N frame (membuang lonjakan satu-dua frame), lalu EMA. Dipakai juga saat kalibrasi. */
    fun smooth(raw: Double): Double {
        recent.addLast(raw)
        while (recent.size > cfg.pitchMedianN) recent.removeFirst()
        val sorted = recent.sorted()
        val med = sorted[sorted.size / 2]
        smoothed = if (smoothed.isNaN()) med else cfg.pitchAlpha * med + (1.0 - cfg.pitchAlpha) * smoothed
        return smoothed
    }

    /** Dipanggil saat pose valid dan baseline sudah ada. */
    fun onPose(tMs: Long, rawPitch: Double) {
        lastPoseMs = tMs
        val s = smooth(rawPitch)
        delta = cfg.nodSign * (s - baseline)
        lastDelta = delta
        assumedByFaceLoss = false

        val threshold = if (nodCandidate) effectiveExitDeg else effectiveEnterDeg
        if (delta > threshold) {
            if (nodStartMs == NONE) nodStartMs = tMs
            belowSinceMs = NONE
            nodCandidate = true
        } else if (nodStartMs != NONE) {
            // Di bawah ambang: beri toleransi singkat sebelum timer di-reset
            if (belowSinceMs == NONE) belowSinceMs = tMs
            if (tMs - belowSinceMs >= cfg.nodOffDebounceMs) {
                nodStartMs = NONE
                belowSinceMs = NONE
                nodCandidate = false
            }
        } else {
            nodCandidate = false
        }
    }

    /**
     * Dipanggil saat tidak ada pose (wajah tidak terdeteksi).
     * Menunduk dalam bisa membuat detektor kehilangan wajah; jangan anggap itu "aman".
     */
    fun onNoPose(tMs: Long) {
        if (lastPoseMs == NONE) return
        val gap = tMs - lastPoseMs
        val wasGoingDown = nodCandidate || lastDelta >= cfg.faceLostAssumeDeg
        if (wasGoingDown && gap <= cfg.faceLostNodHoldMs) {
            if (nodStartMs == NONE) nodStartMs = lastPoseMs
            belowSinceMs = NONE
            nodCandidate = true
            assumedByFaceLoss = true
        } else if (gap > cfg.faceLostResetMs) {
            resetTemporal()
        }
        // selain itu: hilang singkat tanpa indikasi menunduk -> pertahankan state
    }

    fun nodDurationMs(tMs: Long): Long = if (nodStartMs == NONE) 0L else tMs - nodStartMs

    fun isAlarm(tMs: Long): Boolean = nodCandidate && nodDurationMs(tMs) >= cfg.nodDurationMs
}

// =====================================================================
// 2. Mata terpejam
// =====================================================================
enum class EyeState { UNKNOWN, OPEN, CLOSED }

/**
 * Tiap mata (kanan/kiri subjek) punya baseline EAR terbuka sendiri (rOpenRight/rOpenLeft).
 * Skor frame = rata-rata EAR / EAR_terbuka dari mata yang valid (1,0 = sama terbukanya dengan saat kalibrasi).
 *
 * Keputusan alarm = voting pada jendela geser selebar closedDurationMs:
 *   alarm bila >= closeVoteRatio dari frame VALID di jendela berstatus tertutup,
 *   jendela sudah terisi (>= 85% panjangnya), dan >= closeMinValidFrac frame valid.
 * Alarm dilepas bila fraksi tertutup < closeVoteReleaseRatio atau data valid tidak cukup.
 */
class EyeClosureDetector(private val cfg: DrowsyConfig) {

    var rOpenRight = Double.NaN
        private set
    var rOpenLeft = Double.NaN
        private set
    var enabled = false
        private set
    var state = EyeState.UNKNOWN
        private set
    var score = Double.NaN
        private set
    var summary = ""
        private set

    /** Ambang efektif (relatif terhadap EAR terbuka) setelah disesuaikan dengan derau kalibrasi. */
    var enterThr = cfg.closeEnter
        private set
    var exitThr = cfg.closeExit
        private set
    var sigmaRel = 0.0
        private set

    var closedFraction = 0.0
        private set
    var validFraction = 0.0
        private set

    /** Rasio EAR tertutup/terbuka hasil kalibrasi 2 titik (NaN bila belum/gagal). */
    var closedRatio = Double.NaN
        private set

    private var lastValidMs = NONE
    private val winT = ArrayDeque<Long>()
    private val winV = ArrayDeque<Int>() // 1 = tertutup, 0 = terbuka, -1 = tidak valid
    private var alarmLatched = false

    fun clear() {
        rOpenRight = Double.NaN
        rOpenLeft = Double.NaN
        closedRatio = Double.NaN
        enabled = false
        summary = ""
        enterThr = cfg.closeEnter
        exitThr = cfg.closeExit
        sigmaRel = 0.0
        resetTemporal()
    }

    fun resetTemporal() {
        state = EyeState.UNKNOWN
        score = Double.NaN
        lastValidMs = NONE
        winT.clear()
        winV.clear()
        alarmLatched = false
        closedFraction = 0.0
        validFraction = 0.0
    }

    /** EAR terbuka = persentil ke-P dari sampel mata terbuka. Sampel kurang -> mata itu nonaktif. */
    fun calibrate(right: List<Double>, left: List<Double>) {
        rOpenRight = if (right.size >= cfg.minEyeSamples) percentile(right, cfg.openPercentile) else Double.NaN
        rOpenLeft = if (left.size >= cfg.minEyeSamples) percentile(left, cfg.openPercentile) else Double.NaN
        enabled = !rOpenRight.isNaN() || !rOpenLeft.isNaN()

        // Derau relatif sinyal mata saat kalibrasi (mata terbuka; kedipan jadi outlier -> MAD kebal)
        val rel = ArrayList<Double>()
        if (!rOpenRight.isNaN()) for (v in right) rel.add(v / rOpenRight)
        if (!rOpenLeft.isNaN()) for (v in left) rel.add(v / rOpenLeft)
        sigmaRel = robustSd(rel)
        enterThr = minOf(cfg.closeEnter, maxOf(cfg.closeEnterFloor, 1.0 - cfg.eyeSigmaK * sigmaRel))
        exitThr = maxOf(cfg.closeExit, minOf(0.95, enterThr + 0.10))

        resetTemporal()
        summary = "EAR_open(P%.0f) kanan=%s kiri=%s sigmaRel=%.2f".format(
            Locale.US, cfg.openPercentile, describe(right, rOpenRight), describe(left, rOpenLeft), sigmaRel
        )
    }

    /**
     * Langkah 2 kalibrasi: right/left = sampel EAR mata kanan/kiri saat ditutup. Ambang masuk menjadi c + 0,4(1 − c).
     * @return true bila level tertutup dipakai.
     */
    fun calibrateClosed(right: List<Double>, left: List<Double>): Boolean {
        val rel = ArrayList<Double>()
        if (!rOpenRight.isNaN()) right.forEach { rel.add(it / rOpenRight) }
        if (!rOpenLeft.isNaN()) left.forEach { rel.add(it / rOpenLeft) }
        if (rel.size < cfg.minEyeSamples / 2) return false
        val c = percentile(rel, 50.0)
        if (c > 1.0 - cfg.minClosedRatioGap) return false
        applyClosedRatio(c)
        return true
    }

    /**
     * Pasang ambang dari rasio tertutup/terbuka c: ambang masuk = c + 0,4(1 − c), yaitu 40% dari level tertutup ke
     * level terbuka (sebelum 25 Nov: titik tengah (1 + c)/2). Posisi 0,4 dari uji pendahuluan 24 Nov: margin ke
     * sebaran mata terbuka lebih lebar tanpa kehilangan deteksi mata tertutup.
     * Dipakai langkah 2 kalibrasi lengkap, dan oleh kalibrasi cepat (c dari kalibrasi lengkap sebelumnya).
     */
    fun applyClosedRatio(c: Double) {
        closedRatio = c
        enterThr = (c + 0.4 * (1.0 - c)).coerceIn(cfg.closeEnterFloor, 0.92)
        exitThr = minOf(0.97, enterThr + 0.08)
        summary += String.format(Locale.US, " | tutup/buka=%.2f -> ambang %.2f/%.2f", c, enterThr, exitThr)
    }

    private fun describe(v: List<Double>, rOpen: Double): String =
        if (v.isEmpty()) "n=0" else String.format(
            Locale.US, "%.3f [n=%d p10=%.2f p50=%.2f p90=%.2f]",
            rOpen, v.size, percentile(v, 10.0), percentile(v, 50.0), percentile(v, 90.0)
        )

    /**
     * earRight/earLeft = EAR mata kanan/kiri (null bila tidak valid).
     * thrOffset = penurunan ambang (dalam satuan rasio terhadap baseline), dipakai mode DYNAMIC_THRESHOLD pembanding.
     */
    fun update(tMs: Long, earRight: Double?, earLeft: Double?, thrOffset: Double = 0.0) {
        if (!enabled) return

        var sum = 0.0
        var n = 0
        if (earRight != null && !rOpenRight.isNaN()) { sum += earRight / rOpenRight; n++ }
        if (earLeft != null && !rOpenLeft.isNaN()) { sum += earLeft / rOpenLeft; n++ }

        var vote = -1
        if (n > 0) {
            score = sum / n
            lastValidMs = tMs
            val closed = if (state == EyeState.CLOSED) score < exitThr - thrOffset else score < enterThr - thrOffset
            state = if (closed) EyeState.CLOSED else EyeState.OPEN
            vote = if (closed) 1 else 0
        } else {
            score = Double.NaN
            // Tampilan: tahan state terakhir sebentar; lewat itu UNKNOWN. Voting tetap mencatat frame tidak valid.
            if (lastValidMs == NONE || tMs - lastValidMs > cfg.eyeHoldMs) state = EyeState.UNKNOWN
        }
        pushVote(tMs, vote)
    }

    private fun pushVote(tMs: Long, vote: Int) {
        winT.addLast(tMs)
        winV.addLast(vote)
        while (winT.isNotEmpty() && tMs - winT.first() > cfg.closedDurationMs) {
            winT.removeFirst()
            winV.removeFirst()
        }

        var closed = 0
        var valid = 0
        for (v in winV) {
            if (v >= 0) valid++
            if (v == 1) closed++
        }
        val total = winV.size
        validFraction = if (total > 0) valid.toDouble() / total else 0.0
        closedFraction = if (valid > 0) closed.toDouble() / valid else 0.0

        val spanOk = total > 1 && (winT.last() - winT.first()) >= 0.85 * cfg.closedDurationMs
        val enough = valid >= cfg.closeMinValidFrames && validFraction >= cfg.closeMinValidFrac
        alarmLatched = if (alarmLatched) {
            enough && closedFraction >= cfg.closeVoteReleaseRatio
        } else {
            spanOk && enough && closedFraction >= cfg.closeVoteRatio
        }
    }

    /** Perkiraan lama tertutup dalam jendela (fraksi tertutup x rentang jendela). */
    fun closedDurationMs(tMs: Long): Long =
        if (winT.isEmpty()) 0L else (closedFraction * (winT.last() - winT.first())).toLong()

    fun isAlarm(tMs: Long): Boolean =
        alarmLatched && winT.isNotEmpty() && tMs - winT.last() <= cfg.eyeHoldMs
}

// =====================================================================
// 3. Engine: kalibrasi pose netral + baseline mata, lalu fusi OR (alarm = menunduk ATAU mata terpejam)
// =====================================================================
class DrowsinessEngine(val cfg: DrowsyConfig = DrowsyConfig()) {

    /**
     * IDLE      : (mode manual) belum dikalibrasi / kalibrasi gagal atau dibatalkan; menunggu tombol. Frame diabaikan.
     * COUNTDOWN : (mode manual) hitung mundur setelah tombol ditekan. Deteksi berhenti, kalibrasi lama masih disimpan.
     * WAITING_FACE : (mode otomatis lama) menunggu wajah pertama untuk memulai kalibrasi.
     */
    enum class Phase { IDLE, COUNTDOWN, WAITING_FACE, CALIBRATING, CALIBRATING_CLOSED, RUNNING }

    class Result(
        val phase: Phase,
        val calibProgress: Double,
        /** Sudut kepala yang dipakai mode aktif (relatif netral atau Euler-offset). null bila tidak ada pose. */
        val pitch: Double?,
        val yaw: Double?,
        val roll: Double?,
        val deltaPitch: Double?,
        val viewAz: Double?,
        val viewEl: Double?,
        val fitError: Double?,
        val earRight: Double?,
        val earLeft: Double?,
        val nodMs: Long,
        val nodAssumed: Boolean,
        val eyeState: EyeState,
        val eyeScore: Double?,
        val closedFraction: Double,
        val eyeEnabled: Boolean,
        val alarmNod: Boolean,
        val alarmEye: Boolean,
        /** Kerangka kepala sekarang (row-major 3x3, kolom = sumbu) untuk visualisasi; null bila belum ada pose. */
        val headAxes: DoubleArray? = null,
        /** true selama kalibrasi yang sedang berjalan adalah kalibrasi cepat. */
        val quickCalibration: Boolean = false,
        /** Alasan kedua mata tak terukur pada frame ini (untuk layar); null bila terukur atau belum dikalibrasi. */
        val eyeNote: String? = null,
        /** Sisa hitung mundur dalam detik bulat (3, 2, 1); 0 di luar fase COUNTDOWN. */
        val countdownSec: Int = 0,
        /** true bila frame ini berisi wajah (untuk petunjuk "wajah terlihat" saat hitung mundur). */
        val faceSeen: Boolean = false
    ) {
        val alarm: Boolean get() = alarmNod || alarmEye
    }

    val nod = PitchNodDetector(cfg)
    val eye = EyeClosureDetector(cfg)

    var phase = if (cfg.manualStart) Phase.IDLE else Phase.WAITING_FACE
        private set
    var calibSummary = ""
        private set
    var neutral: NeutralModel? = null
        private set

    private var calibStartMs = NONE
    private var lastFaceMs = NONE
    private val calibFrames = ArrayList<FacePoints>()
    private var closedStartMs = NONE
    private val closedA = ArrayList<Double>()
    private val closedB = ArrayList<Double>()
    private var openMean = 0.3 // rata-rata baseline EAR terbuka kedua mata (untuk konversi koefisien dynamic threshold)

    /** Status gerbang mata sisi jauh (histeresis), lihat [farEyeAllowed]. */
    private var rightEyeOn = true
    private var leftEyeOn = true

    // ---- Hitung mundur (mode manual) ----
    private var countdownStartMs = NONE
    private var countdownLastFaceMs = NONE
    private var countdownQuick = false
    private var phaseBeforeCountdown = Phase.IDLE
    private var notice: String? = null

    /** Pesan sekali-tampil untuk pengguna (kalibrasi gagal/dibatalkan); null bila tidak ada. Dibaca lalu dihapus. */
    fun consumeNotice(): String? = notice.also { notice = null }

    /**
     * Mode manual: tombol kalibrasi ditekan. Mulai hitung mundur cfg.countdownMs; kalibrasi baru dimulai sesudahnya,
     * dan hanya bila wajah terlihat pada detik terakhir hitung mundur. Kalibrasi lama (bila ada) TIDAK dihapus sampai
     * kalibrasi baru benar-benar dimulai, sehingga [cancelCountdown] bisa kembali ke deteksi.
     * @param quick kalibrasi cepat (hanya langkah mata terbuka); diabaikan bila belum pernah ada kalibrasi lengkap.
     * @return true bila permintaan kalibrasi cepat dipenuhi (selalu true untuk kalibrasi lengkap).
     */
    fun startCountdown(tMs: Long, quick: Boolean): Boolean {
        val quickOk = quick && canQuickRecalibrate
        if (phase == Phase.RUNNING) {
            phaseBeforeCountdown = Phase.RUNNING
        } else if (phase != Phase.COUNTDOWN) {
            restartCalibration() // kalibrasi setengah jalan / gagal: buang
            phaseBeforeCountdown = Phase.IDLE
        }
        phase = Phase.COUNTDOWN
        countdownStartMs = tMs
        countdownLastFaceMs = NONE
        countdownQuick = quickOk
        return quickOk || !quick
    }

    /** Tombol Batal saat hitung mundur: kembali ke deteksi (bila sudah pernah dikalibrasi) atau ke layar awal. */
    fun cancelCountdown() {
        if (phase != Phase.COUNTDOWN) return
        phase = phaseBeforeCountdown
        if (phase == Phase.RUNNING) {
            nod.resetTemporal()
            eye.resetTemporal()
        }
        countdownStartMs = NONE
    }

    private fun failToIdle(msg: String) {
        restartCalibration()
        quickClosedRatio = Double.NaN
        phase = Phase.IDLE
        notice = msg
    }

    /**
     * Rasio EAR tertutup/terbuka yang akan dipakai ulang oleh kalibrasi cepat yang sedang berjalan;
     * NaN = kalibrasi lengkap. Tidak di-reset oleh restartCalibration() internal (mis. wajah hilang saat kalibrasi),
     * supaya kalibrasi cepat tetap cepat walau sempat terulang.
     */
    private var quickClosedRatio = Double.NaN

    /** true bila kalibrasi cepat bisa dipakai: sudah pernah ada kalibrasi lengkap dengan langkah mata tertutup yang berhasil. */
    val canQuickRecalibrate: Boolean get() = !eye.closedRatio.isNaN() || !quickClosedRatio.isNaN()

    /** Kalibrasi ULANG LENGKAP (langkah 1 mata terbuka + langkah 2 mata terpejam). Panggil dari thread update(). */
    fun recalibrate() {
        quickClosedRatio = Double.NaN
        restartCalibration()
    }

    /**
     * Kalibrasi ulang CEPAT: hanya langkah 1 (±4 s, mata terbuka, tatap jalan). Pose netral, sumbu mata, dan EAR terbuka
     * diukur ulang; rasio tertutup/terbuka diambil dari kalibrasi lengkap sebelumnya (ciri wajah, tidak bergantung
     * posisi ponsel). Cocok setelah ponsel dipindah.
     * @return false bila belum pernah ada kalibrasi lengkap yang berhasil -> berjalan sebagai kalibrasi lengkap.
     */
    fun recalibrateQuick(): Boolean {
        val c = if (!quickClosedRatio.isNaN()) quickClosedRatio else eye.closedRatio
        restartCalibration()
        quickClosedRatio = c
        return !c.isNaN()
    }

    private fun restartCalibration() {
        phase = if (cfg.manualStart) Phase.IDLE else Phase.WAITING_FACE
        rightEyeOn = true
        leftEyeOn = true
        calibStartMs = NONE
        calibFrames.clear()
        closedStartMs = NONE
        closedA.clear()
        closedB.clear()
        neutral = null
        nod.clearCalibration()
        eye.clear()
    }

    /** Sudut [pitch, yaw, roll] sesuai mode pose aktif. */
    private fun angles(h: HeadState): DoubleArray = when (cfg.poseMode) {
        PoseMode.HEAD_RELATIVE -> doubleArrayOf(h.pitch, h.yaw, h.roll)
        PoseMode.EULER_OFFSET -> doubleArrayOf(h.camPitchOffset, h.camYawOffset, h.camRollOffset)
    }

    /**
     * Gerbang mata sisi jauh dengan histeresis. Kamera di sisi kiri subjek (viewAz > 0) -> mata kanan jauh.
     * strict = true (sampel kalibrasi): batas dalam saja, tanpa status. strict = false: mata yang sedang dipakai baru
     * dilepas di atas batas luar, mata yang sedang dilepas baru dipakai lagi di bawah batas dalam.
     */
    private fun farEyeAllowed(h: HeadState, strict: Boolean): BooleanArray {
        val enter = cfg.viewGate.farEyeMaxAzDeg
        val exit = enter + cfg.viewGate.farEyeHystDeg
        if (strict) return booleanArrayOf(h.viewAz <= enter, -h.viewAz <= enter)
        rightEyeOn = h.viewAz <= if (rightEyeOn) exit else enter
        leftEyeOn = -h.viewAz <= if (leftEyeOn) exit else enter
        return booleanArrayOf(rightEyeOn, leftEyeOn)
    }

    /** EAR [kanan, kiri] sesuai mode mata aktif; null bila mata ini tidak boleh dipakai pada frame ini. */
    private fun eyeRatios(h: HeadState, strict: Boolean = false): Array<Double?> {
        val ok = { v: Double -> !v.isNaN() && v >= cfg.ratioSaneMin && v <= cfg.ratioSaneMax }
        return when (cfg.eyeMode) {
            EyeMode.POSE_COMPENSATED -> {
                if (abs(h.yaw) > cfg.eyeMaxRelYawDeg) arrayOf(null, null)
                else {
                    val far = farEyeAllowed(h, strict)
                    arrayOf(h.earRightComp.takeIf { far[0] && ok(it) }, h.earLeftComp.takeIf { far[1] && ok(it) })
                }
            }
            EyeMode.DEROTATED_3D -> {
                if (abs(h.yaw) > cfg.eyeMaxRelYawDeg) arrayOf(null, null)
                else {
                    val far = farEyeAllowed(h, strict)
                    arrayOf(h.earRightHead.takeIf { far[0] && ok(it) }, h.earLeftHead.takeIf { far[1] && ok(it) })
                }
            }
            EyeMode.RAW_2D, EyeMode.DYNAMIC_THRESHOLD -> {
                if (abs(h.camYawOffset) > cfg.eyeMaxAbsYawDeg) arrayOf(null, null)
                else arrayOf(h.earRight2d.takeIf(ok), h.earLeft2d.takeIf(ok))
            }
        }
    }

    /**
     * Alasan kedua mata tak terukur pada frame ini (untuk layar/overlay, bukan untuk keputusan); null bila minimal
     * satu mata terukur. Urutan pemeriksaan sama dengan urutan gerbang di eyeRatios() dan NeutralModel.evaluate().
     */
    private fun eyeNote(h: HeadState?, ratios: Array<Double?>): String? {
        if (ratios[0] != null || ratios[1] != null) return null
        if (h == null) return "wajah tidak terdeteksi"
        val yawTooFar: Boolean
        val a: Double
        val b: Double
        when (cfg.eyeMode) {
            EyeMode.POSE_COMPENSATED -> { yawTooFar = abs(h.yaw) > cfg.eyeMaxRelYawDeg; a = h.earRightComp; b = h.earLeftComp }
            EyeMode.DEROTATED_3D -> { yawTooFar = abs(h.yaw) > cfg.eyeMaxRelYawDeg; a = h.earRightHead; b = h.earLeftHead }
            else -> { yawTooFar = abs(h.camYawOffset) > cfg.eyeMaxAbsYawDeg; a = h.earRight2d; b = h.earLeft2d }
        }
        return when {
            yawTooFar -> "kepala menoleh terlalu jauh"
            h.fitError > cfg.viewGate.maxFitError -> "titik wajah tidak konsisten"
            a.isNaN() && b.isNaN() -> "sudut kamera terlalu miring"
            else -> "nilai EAR di luar batas"
        }
    }

    /** Penurunan ambang (satuan rasio) untuk mode DYNAMIC_THRESHOLD; 0 untuk mode lain. */
    private fun thrOffset(h: HeadState): Double {
        if (cfg.eyeMode != EyeMode.DYNAMIC_THRESHOLD) return 0.0
        val d = cfg.dynAlphaYaw * abs(h.camYawOffset) + cfg.dynBetaPitch * abs(h.camPitchOffset) +
            cfg.dynGammaRoll * abs(h.camRollOffset)
        return d / openMean
    }

    /**
     * @param tMs  timestamp frame (ms), monoton.
     * @param face subset landmark frame ini, null bila wajah tidak terdeteksi.
     */
    /**
     * @param motionDps RMS giroskop ponsel (°/s) pada selang frame ini; null bila tidak ada. Hanya dipakai bila
     *                  [DrowsyConfig.motionGateDps] diaktifkan (bawaan mati).
     */
    fun update(tMs: Long, face: FacePoints?, motionDps: Double? = null): Result {
        if (face != null) lastFaceMs = tMs

        if (phase == Phase.WAITING_FACE && face != null && !cfg.manualStart) {
            phase = Phase.CALIBRATING
            calibStartMs = tMs
        }

        if (phase == Phase.COUNTDOWN) {
            if (face != null) countdownLastFaceMs = tMs
            if (tMs - countdownStartMs >= cfg.countdownMs) {
                val faceRecent = countdownLastFaceMs != NONE && tMs - countdownLastFaceMs <= cfg.faceLostResetMs
                if (!faceRecent) {
                    // Jangan kalibrasi tanpa wajah. Kalibrasi lama (bila ada) tetap dipakai.
                    cancelCountdown()
                    notice = "Wajah tidak terlihat saat hitung mundur selesai. Atur posisi ponsel lalu ulangi."
                } else {
                    if (countdownQuick) recalibrateQuick() else recalibrate()
                    phase = Phase.CALIBRATING
                    calibStartMs = tMs
                }
                countdownStartMs = NONE
            }
        }
        // Mode manual membuang awal langkah 1 (kepala kembali dari menunduk menekan tombol)
        val settle = if (cfg.manualStart) cfg.calibSettleMs else 0L

        var state: HeadState? = null
        var ang: DoubleArray? = null
        var ratios: Array<Double?> = arrayOf(null, null)

        if (phase == Phase.CALIBRATING) {
            if (face == null && lastFaceMs != NONE && tMs - lastFaceMs > cfg.faceLostResetMs) {
                // kalibrasi hanya boleh memakai data berkesinambungan
                if (cfg.manualStart) failToIdle("Kalibrasi gagal: wajah hilang lebih dari 1 detik. Tekan tombol untuk mengulang.")
                else restartCalibration()
            } else {
                val elapsed = tMs - calibStartMs - settle
                if (face != null && elapsed >= 0 && calibFrames.size < cfg.maxCalibFrames) calibFrames.add(face)
                if (elapsed >= cfg.calibMs) tryFinishCalibration(elapsed)
            }
        } else if (phase == Phase.CALIBRATING_CLOSED) {
            val nm = neutral!!
            if (face != null) {
                state = nm.evaluate(face, cfg.viewGate)
                ratios = eyeRatios(state)
                if (tMs - closedStartMs >= cfg.closedGraceMs) {
                    ratios[0]?.let { closedA.add(it) }
                    ratios[1]?.let { closedB.add(it) }
                }
            }
            if (tMs - closedStartMs >= cfg.closedCalibMs) {
                val used = eye.calibrateClosed(closedA, closedB)
                calibSummary += if (used) " | kalibrasi tutup OK" else " | kalibrasi tutup GAGAL -> ambang tetap"
                closedA.clear(); closedB.clear()
                phase = Phase.RUNNING
            }
        } else if (phase == Phase.RUNNING) {
            val nm = neutral!!
            if (face != null) {
                state = nm.evaluate(face, cfg.viewGate)
                ang = angles(state)
                ratios = eyeRatios(state)
                nod.onPose(tMs, ang[0])
                val shaky = motionDps != null && motionDps > cfg.motionGateDps
                if (shaky) eye.update(tMs, null, null) else eye.update(tMs, ratios[0], ratios[1], thrOffset(state))
            } else {
                nod.onNoPose(tMs)
                eye.update(tMs, null, null)
            }
        }

        val running = phase == Phase.RUNNING
        return Result(
            phase = phase,
            calibProgress = when (phase) {
                Phase.RUNNING -> 1.0
                Phase.CALIBRATING -> ((tMs - calibStartMs).toDouble() / (cfg.calibMs + settle)).coerceIn(0.0, 1.0)
                Phase.COUNTDOWN -> ((tMs - countdownStartMs).toDouble() / cfg.countdownMs).coerceIn(0.0, 1.0)
                Phase.IDLE -> 0.0
                Phase.CALIBRATING_CLOSED -> ((tMs - closedStartMs).toDouble() / cfg.closedCalibMs).coerceIn(0.0, 1.0)
                Phase.WAITING_FACE -> 0.0
            },
            pitch = ang?.get(0),
            yaw = ang?.get(1),
            roll = ang?.get(2),
            deltaPitch = if (running && ang != null && !nod.delta.isNaN()) nod.delta else null,
            viewAz = state?.viewAz,
            viewEl = state?.viewEl,
            fitError = state?.fitError,
            earRight = ratios[0],
            earLeft = ratios[1],
            nodMs = if (running) nod.nodDurationMs(tMs) else 0L,
            nodAssumed = running && nod.assumedByFaceLoss,
            eyeState = eye.state,
            eyeScore = if (eye.score.isNaN()) null else eye.score,
            closedFraction = eye.closedFraction,
            eyeEnabled = eye.enabled,
            alarmNod = running && nod.isAlarm(tMs),
            alarmEye = running && eye.isAlarm(tMs),
            headAxes = state?.headFrame,
            quickCalibration = if (phase == Phase.COUNTDOWN) countdownQuick else !running && !quickClosedRatio.isNaN(),
            eyeNote = if (running || phase == Phase.CALIBRATING_CLOSED) eyeNote(state, ratios) else null,
            countdownSec = if (phase == Phase.COUNTDOWN)
                ceil((cfg.countdownMs - (tMs - countdownStartMs)).coerceAtLeast(1L) / 1000.0).toInt() else 0,
            faceSeen = face != null
        )
    }

    /**
     * Hasil kalibrasi yang berlaku, satu baris "kunci=nilai" dipisah koma. Dicatat ke lm_*.csv sebagai
     * "#EV,tMs,CALIB,..." saat deteksi mulai, supaya ambang tiap sesi dapat dibaca tanpa memutar ulang.
     */
    fun calibInfo(): String = String.format(
        Locale.US,
        "enter=%.3f,exit=%.3f,c=%.3f,sigmaRel=%.3f,openR=%.4f,openL=%.4f,nodEnter=%.1f,nodExit=%.1f,quick=%d,cam=%s",
        eye.enterThr, eye.exitThr, eye.closedRatio, eye.sigmaRel, eye.rOpenRight, eye.rOpenLeft,
        nod.effectiveEnterDeg, nod.effectiveExitDeg, if (countdownQuick) 1 else 0,
        calibSummary.substringAfter("posisi kamera ", "").substringBefore(" |").replace(",", ";").replace(" ", "").replace("°", "")
    )

    private fun tryFinishCalibration(elapsed: Long) {
        if (calibFrames.size < cfg.minPitchSamples) {
            if (elapsed >= cfg.calibMaxMs) {
                if (cfg.manualStart) failToIdle("Kalibrasi gagal: wajah kurang terlihat. Atur posisi ponsel lalu ulangi.")
                else restartCalibration()
            }
            return
        }
        val nm = NeutralModel.build(calibFrames)
        val states = calibFrames.map { nm.evaluate(it, cfg.viewGate) }
        val pitchSeries = states.map { angles(it)[0] }
        val rightSeries = ArrayList<Double>()
        val leftSeries = ArrayList<Double>()
        for (s in states) {
            val r = eyeRatios(s, strict = true)
            r[0]?.let { rightSeries.add(it) }
            r[1]?.let { leftSeries.add(it) }
        }
        val eyeOk = rightSeries.size >= cfg.minEyeSamples || leftSeries.size >= cfg.minEyeSamples
        if (!eyeOk && elapsed < cfg.calibMaxMs) return // tunggu sampel mata sampai batas waktu

        neutral = nm
        val base = percentile(pitchSeries, 50.0)
        val tmp = PitchNodDetector(cfg) // lewatkan filter yang sama untuk menaksir derau efektif
        val sd = robustSd(pitchSeries.map { tmp.smooth(it) })
        nod.setBaseline(base, sd)
        nod.resetTemporal()
        eye.calibrate(rightSeries, leftSeries) // sampel kurang -> modul mata nonaktif, pose tetap jalan
        val opens = listOf(eye.rOpenRight, eye.rOpenLeft).filter { !it.isNaN() }
        openMean = if (opens.isEmpty()) 0.3 else opens.average()

        val v = states.map { it.viewAz }
        // Status awal gerbang mata jauh mengikuti posisi kamera saat kalibrasi (batas dalam).
        val azCal = percentile(v, 50.0)
        rightEyeOn = azCal <= cfg.viewGate.farEyeMaxAzDeg
        leftEyeOn = -azCal <= cfg.viewGate.farEyeMaxAzDeg
        val e = states.map { it.viewEl }
        calibSummary = String.format(
            Locale.US,
            "mode %s/%s | posisi kamera az %.0f° el %.0f° | n=%d | sigma pitch=%.1f -> ambang %.1f/%.1f | %s | mata=%s ambang %.2f/%.2f",
            cfg.poseMode.name, cfg.eyeMode.name, percentile(v, 50.0), percentile(e, 50.0), calibFrames.size,
            sd, nod.effectiveEnterDeg, nod.effectiveExitDeg, eye.summary,
            if (eye.enabled) "AKTIF" else "NONAKTIF", eye.enterThr, eye.exitThr
        )
        calibFrames.clear()
        val quickC = quickClosedRatio
        quickClosedRatio = Double.NaN
        if (!quickC.isNaN()) {
            // Kalibrasi cepat: lewati langkah mata terpejam, pakai rasio tutup/buka dari kalibrasi lengkap terakhir.
            if (eye.enabled) eye.applyClosedRatio(quickC)
            calibSummary += String.format(
                Locale.US, " | kalibrasi CEPAT: rasio tutup/buka lama %.2f -> ambang mata %.2f/%.2f",
                quickC, eye.enterThr, eye.exitThr
            )
            phase = Phase.RUNNING
        } else if (cfg.twoPointCalib && eye.enabled) {
            phase = Phase.CALIBRATING_CLOSED
            closedStartMs = lastFaceMs
        } else {
            phase = Phase.RUNNING
        }
    }
}
