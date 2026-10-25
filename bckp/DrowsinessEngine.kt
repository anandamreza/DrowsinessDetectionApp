package com.example.drowsinessdetectionapp

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Logika temporal deteksi kantuk. Sengaja MURNI Kotlin (tanpa Android/OpenCV) supaya:
 *  - bisa diuji di JVM (unit test) tanpa HP,
 *  - bisa dipakai untuk memutar ulang video uji (Video File Stream Feed, Bab 3.3.1): waktu selalu
 *    datang dari parameter `tMs` (timestamp frame), bukan dari jam dinding.
 */

/** Penanda "belum diset". Pakai -1 (bukan 0) karena timestamp video uji bisa mulai dari 0. */
private const val NONE = -1L

/** Semua parameter tuning di satu tempat. Angka = nilai awal, bukan final: tuning empiris & laporkan di Bab 4. */
data class DrowsyConfig(
    // ---- Kalibrasi (pitch baseline + R_open dalam satu jendela) ----
    val calibMs: Long = 4000L,          // proposal: 3-5 detik pertama
    val calibMaxMs: Long = 10000L,      // batas tunggu bila sampel belum cukup
    val minPitchSamples: Int = 15,
    val minEyeSamples: Int = 20,        // per mata

    // ---- Menunduk (head nodding) ----
    val pitchAlpha: Double = 0.3,       // EMA; ganti One Euro Filter bila masih jitter
    val nodSign: Double = +1.0,         // +1: pitch OpenCV positif = menunduk (lihat catatan di ImageProcessor)
    val nodEnterDeg: Double = 20.0,     // delta terhadap baseline untuk MASUK status menunduk
    val nodExitDeg: Double = 15.0,      // delta untuk KELUAR (hysteresis)
    val nodDurationMs: Long = 2000L,    // proposal: >= 2,0 s
    val faceLostResetMs: Long = 1000L,  // wajah hilang selama ini (tanpa indikasi menunduk) -> reset state
    val faceLostAssumeDeg: Double = 15.0,   // wajah hilang saat delta terakhir >= ini -> dianggap masih menunduk
    val faceLostNodHoldMs: Long = 5000L,    // batas "anggapan menunduk" saat wajah hilang

    // ---- Mata terpejam ----
    val openPercentile: Double = 70.0,  // R_open = persentil ke-P dari R_hw saat kalibrasi (kebal kedipan)
    val closeEnter: Double = 0.55,      // Pers. 3.7: tertutup bila R_hw < 0,55 * R_open
    val closeExit: Double = 0.65,       // hysteresis: baru dianggap terbuka lagi bila > 0,65 * R_open
    val closedDurationMs: Long = 1500L, // proposal: terpejam >= 1,5 s
    val openDebounceMs: Long = 150L,    // terbuka < ini TIDAK mereset timer (toleransi 1-2 frame salah klasifikasi)
    val eyeHoldMs: Long = 300L,         // pengukuran mata tidak valid <= ini: pertahankan state terakhir
    val eyeMaxAbsYawDeg: Double = 35.0, // di atas ini salah satu mata terlalu miring -> ukuran mata diabaikan
    val ratioSaneMin: Double = 0.05,    // R_hw di luar rentang ini dianggap outlier saat kalibrasi
    val ratioSaneMax: Double = 1.5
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

    private var nodStartMs = NONE
    private var lastPoseMs = NONE
    private var lastDelta = 0.0

    fun setBaseline(b: Double) {
        baseline = b
    }

    fun clearCalibration() {
        baseline = Double.NaN
        lastPoseMs = NONE
        resetTemporal()
    }

    fun resetTemporal() {
        smoothed = Double.NaN
        delta = Double.NaN
        nodCandidate = false
        assumedByFaceLoss = false
        nodStartMs = NONE
        lastDelta = 0.0
    }

    /** EMA pada pitch mentah. Dipakai juga saat kalibrasi. */
    fun smooth(raw: Double): Double {
        smoothed = if (smoothed.isNaN()) raw else cfg.pitchAlpha * raw + (1.0 - cfg.pitchAlpha) * smoothed
        return smoothed
    }

    /** Dipanggil saat pose valid dan baseline sudah ada. */
    fun onPose(tMs: Long, rawPitch: Double) {
        lastPoseMs = tMs
        val s = smooth(rawPitch)
        delta = cfg.nodSign * (s - baseline)
        lastDelta = delta
        assumedByFaceLoss = false

        val threshold = if (nodCandidate) cfg.nodExitDeg else cfg.nodEnterDeg
        val now = delta > threshold
        if (now) {
            if (nodStartMs == NONE) nodStartMs = tMs
        } else {
            nodStartMs = NONE
        }
        nodCandidate = now
    }

    /**
     * Dipanggil saat tidak ada pose (wajah hilang atau PnP gagal).
     * Menunduk dalam sering membuat YuNet kehilangan wajah; jangan anggap itu "aman".
     */
    fun onNoPose(tMs: Long) {
        if (lastPoseMs == NONE) return
        val gap = tMs - lastPoseMs
        val wasGoingDown = nodCandidate || lastDelta >= cfg.faceLostAssumeDeg
        if (wasGoingDown && gap <= cfg.faceLostNodHoldMs) {
            if (nodStartMs == NONE) nodStartMs = lastPoseMs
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
 * Dua mata diberi indeks A/B mengikuti urutan landmark YuNet (A = landmark pertama = kiri-citra).
 * Tiap mata punya R_open sendiri karena bentuk kedua mata tidak identik dan yaw membuat keduanya
 * tampak berbeda. Skor frame = rata-rata R_hw / R_open dari mata yang valid.
 */
class EyeClosureDetector(private val cfg: DrowsyConfig) {

    var rOpenA = Double.NaN
        private set
    var rOpenB = Double.NaN
        private set
    var enabled = false
        private set
    var state = EyeState.UNKNOWN
        private set
    var score = Double.NaN
        private set
    var summary = ""
        private set

    private var closedStartMs = NONE
    private var openSinceMs = NONE
    private var lastValidMs = NONE

    fun clear() {
        rOpenA = Double.NaN
        rOpenB = Double.NaN
        enabled = false
        summary = ""
        resetTemporal()
    }

    private fun resetTemporal() {
        state = EyeState.UNKNOWN
        score = Double.NaN
        closedStartMs = NONE
        openSinceMs = NONE
        lastValidMs = NONE
    }

    /** R_open = persentil ke-P dari sampel R_hw mata terbuka. Gagal (sampel kurang) -> mata itu nonaktif. */
    fun calibrate(a: List<Double>, b: List<Double>) {
        rOpenA = if (a.size >= cfg.minEyeSamples) percentile(a, cfg.openPercentile) else Double.NaN
        rOpenB = if (b.size >= cfg.minEyeSamples) percentile(b, cfg.openPercentile) else Double.NaN
        enabled = !rOpenA.isNaN() || !rOpenB.isNaN()
        resetTemporal()
        summary = "R_open(P%.0f) A=%s B=%s".format(Locale.US, cfg.openPercentile, describe(a, rOpenA), describe(b, rOpenB))
    }

    private fun describe(v: List<Double>, rOpen: Double): String =
        if (v.isEmpty()) "n=0" else String.format(
            Locale.US, "%.3f [n=%d p10=%.2f p50=%.2f p90=%.2f]",
            rOpen, v.size, percentile(v, 10.0), percentile(v, 50.0), percentile(v, 90.0)
        )

    /** rA/rB = R_hw mentah (null bila pengukuran tidak valid atau mata diabaikan). */
    fun update(tMs: Long, rA: Double?, rB: Double?) {
        if (!enabled) return

        var sum = 0.0
        var n = 0
        if (rA != null && !rOpenA.isNaN()) { sum += rA / rOpenA; n++ }
        if (rB != null && !rOpenB.isNaN()) { sum += rB / rOpenB; n++ }

        if (n > 0) {
            score = sum / n
            lastValidMs = tMs
            val closed = if (state == EyeState.CLOSED) score < cfg.closeExit else score < cfg.closeEnter
            state = if (closed) EyeState.CLOSED else EyeState.OPEN
        } else {
            score = Double.NaN
            // Fallback pengukuran tidak valid: tahan state terakhir sebentar, lewat itu jadi UNKNOWN (timer reset).
            if (lastValidMs == NONE || tMs - lastValidMs > cfg.eyeHoldMs) {
                state = EyeState.UNKNOWN
                closedStartMs = NONE
                openSinceMs = NONE
                return
            }
        }

        when (state) {
            EyeState.CLOSED -> {
                if (closedStartMs == NONE) closedStartMs = tMs
                openSinceMs = NONE
            }
            EyeState.OPEN -> if (closedStartMs != NONE) {
                if (openSinceMs == NONE) openSinceMs = tMs
                if (tMs - openSinceMs >= cfg.openDebounceMs) {
                    closedStartMs = NONE
                    openSinceMs = NONE
                }
            }
            EyeState.UNKNOWN -> Unit
        }
    }

    fun closedDurationMs(tMs: Long): Long = if (closedStartMs == NONE) 0L else tMs - closedStartMs

    fun isAlarm(tMs: Long): Boolean = closedStartMs != NONE && closedDurationMs(tMs) >= cfg.closedDurationMs
}

// =====================================================================
// 3. Engine: kalibrasi bersama + fusi OR (Persamaan 3.8)
// =====================================================================
class DrowsinessEngine(val cfg: DrowsyConfig = DrowsyConfig()) {

    enum class Phase { WAITING_FACE, CALIBRATING, RUNNING }

    class Result(
        val phase: Phase,
        val calibProgress: Double,
        val deltaPitch: Double?,
        val nodMs: Long,
        val nodAssumed: Boolean,
        val eyeState: EyeState,
        val eyeScore: Double?,
        val closedMs: Long,
        val eyeEnabled: Boolean,
        val alarmNod: Boolean,
        val alarmEye: Boolean
    ) {
        val alarm: Boolean get() = alarmNod || alarmEye
    }

    val nod = PitchNodDetector(cfg)
    val eye = EyeClosureDetector(cfg)

    var phase = Phase.WAITING_FACE
        private set
    var calibSummary = ""
        private set

    private var calibStartMs = NONE
    private var lastFaceMs = NONE
    private val pitchSamples = ArrayList<Double>()
    private val ratioA = ArrayList<Double>()
    private val ratioB = ArrayList<Double>()

    /** Apakah ukuran mata layak dihitung pada yaw ini? (MainActivity memakai ini untuk menghemat CPU.) */
    fun eyesUsable(yaw: Double?): Boolean = yaw != null && abs(yaw) <= cfg.eyeMaxAbsYawDeg

    /** Panggil dari thread yang sama dengan update(). */
    fun recalibrate() = restartCalibration()

    private fun restartCalibration() {
        phase = Phase.WAITING_FACE
        calibStartMs = NONE
        pitchSamples.clear()
        ratioA.clear()
        ratioB.clear()
        nod.clearCalibration()
        eye.clear()
    }

    /**
     * @param tMs        timestamp frame (ms), monoton.
     * @param rawPitch   pitch mentah dari PnP, null bila tidak ada wajah / pose gagal.
     * @param yaw        yaw dari PnP (untuk gerbang pengukuran mata).
     * @param rEyeA/B    R_hw mentah tiap mata, null bila tidak valid / tidak diukur.
     */
    fun update(
        tMs: Long,
        faceVisible: Boolean,
        rawPitch: Double?,
        yaw: Double?,
        rEyeA: Double?,
        rEyeB: Double?
    ): Result {
        if (faceVisible) lastFaceMs = tMs
        val poseOk = rawPitch != null
        val eyeOk = poseOk && eyesUsable(yaw)
        val a = if (eyeOk) rEyeA else null
        val b = if (eyeOk) rEyeB else null

        if (phase == Phase.WAITING_FACE && poseOk) {
            phase = Phase.CALIBRATING
            calibStartMs = tMs
        }

        if (phase == Phase.CALIBRATING) {
            if (!faceVisible && lastFaceMs != NONE && tMs - lastFaceMs > cfg.faceLostResetMs) {
                restartCalibration() // kalibrasi hanya boleh memakai data berkesinambungan
            } else {
                if (rawPitch != null) pitchSamples.add(nod.smooth(rawPitch))
                if (a != null && a >= cfg.ratioSaneMin && a <= cfg.ratioSaneMax) ratioA.add(a)
                if (b != null && b >= cfg.ratioSaneMin && b <= cfg.ratioSaneMax) ratioB.add(b)
                val elapsed = tMs - calibStartMs
                if (elapsed >= cfg.calibMs) tryFinishCalibration(elapsed)
            }
        } else if (phase == Phase.RUNNING) {
            if (rawPitch != null) nod.onPose(tMs, rawPitch) else nod.onNoPose(tMs)
            eye.update(tMs, a, b)
        }

        val running = phase == Phase.RUNNING
        return Result(
            phase = phase,
            calibProgress = when (phase) {
                Phase.RUNNING -> 1.0
                Phase.CALIBRATING -> ((tMs - calibStartMs).toDouble() / cfg.calibMs).coerceIn(0.0, 1.0)
                Phase.WAITING_FACE -> 0.0
            },
            deltaPitch = if (running && poseOk && !nod.delta.isNaN()) nod.delta else null,
            nodMs = if (running) nod.nodDurationMs(tMs) else 0L,
            nodAssumed = running && nod.assumedByFaceLoss,
            eyeState = eye.state,
            eyeScore = if (eye.score.isNaN()) null else eye.score,
            closedMs = eye.closedDurationMs(tMs),
            eyeEnabled = eye.enabled,
            alarmNod = running && nod.isAlarm(tMs),
            alarmEye = running && eye.isAlarm(tMs)
        )
    }

    private fun tryFinishCalibration(elapsed: Long) {
        val pitchOk = pitchSamples.size >= cfg.minPitchSamples
        val eyeOk = ratioA.size >= cfg.minEyeSamples || ratioB.size >= cfg.minEyeSamples
        if (pitchOk && (eyeOk || elapsed >= cfg.calibMaxMs)) {
            val base = percentile(pitchSamples, 50.0) // median
            nod.setBaseline(base)
            nod.resetTemporal()
            eye.calibrate(ratioA, ratioB) // sampel kurang -> modul mata nonaktif, pose tetap jalan
            calibSummary = String.format(
                Locale.US, "baselinePitch=%.1f (n=%d) | %s | mata=%s",
                base, pitchSamples.size, eye.summary, if (eye.enabled) "AKTIF" else "NONAKTIF"
            )
            phase = Phase.RUNNING
        } else if (elapsed >= cfg.calibMaxMs) {
            restartCalibration() // pitch tidak cukup sampai batas waktu: ulangi dari awal
        }
    }
}
