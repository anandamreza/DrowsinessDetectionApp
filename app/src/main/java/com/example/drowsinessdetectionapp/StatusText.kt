package com.example.drowsinessdetectionapp

import java.util.Locale

/**
 * Teks dan warna layar dibuat dari [DrowsinessEngine.Result]. Murni Kotlin (tanpa Android) supaya bisa diuji di JVM
 * dan MainActivity hanya mengurus kamera dan tampilan.
 *  - [status] : lapis 1, satu baris besar di atas (instruksi kalibrasi / Aman / BAHAYA).
 *  - [color]  : warna latar lapis 1 (ARGB).
 *  - [detail] : lapis 2, rincian angka kecil di bawah (baris pendek supaya tidak membungkus di layar sempit).
 *  - [testStatus] : lapis 1 saat mode uji berjalan.
 */
object StatusText {

    fun status(r: DrowsinessEngine.Result): String {
        val p = (r.calibProgress * 100).toInt()
        return when (r.phase) {
            DrowsinessEngine.Phase.IDLE -> ""
            DrowsinessEngine.Phase.COUNTDOWN -> "Bersiap ${r.countdownSec}"
            DrowsinessEngine.Phase.WAITING_FACE -> "Menunggu wajah · motor diam, tatap jalan"
            DrowsinessEngine.Phase.CALIBRATING ->
                if (r.quickCalibration) "Kalibrasi cepat $p% · tatap lurus KE JALAN"
                else "Kalibrasi 1/2 $p% · tatap lurus KE JALAN, mata terbuka"
            DrowsinessEngine.Phase.CALIBRATING_CLOSED -> "Kalibrasi 2/2 $p% · PEJAMKAN MATA sampai bunyi"
            DrowsinessEngine.Phase.RUNNING -> when {
                r.alarmEye && r.alarmNod -> "BAHAYA: MATA TERPEJAM + MENUNDUK"
                r.alarmEye -> "BAHAYA: MATA TERPEJAM"
                r.alarmNod -> if (r.nodAssumed) "BAHAYA: MENUNDUK (wajah hilang)" else "BAHAYA: MENUNDUK"
                else -> "Aman"
            }
        }
    }

    fun color(r: DrowsinessEngine.Result): Int = when (r.phase) {
        DrowsinessEngine.Phase.IDLE, DrowsinessEngine.Phase.COUNTDOWN,
        DrowsinessEngine.Phase.WAITING_FACE -> argb(153, 0, 0, 0)                     // abu-abu gelap
        DrowsinessEngine.Phase.CALIBRATING, DrowsinessEngine.Phase.CALIBRATING_CLOSED -> argb(204, 141, 110, 0) // kuning tua
        DrowsinessEngine.Phase.RUNNING ->
            if (r.alarm) argb(230, 198, 40, 40) else argb(153, 46, 125, 50)          // merah / hijau
    }

    /**
     * @param iRoi    kecerahan wajah Ī_ROI dari LightGate.
     * @param gamma   gamma yang sedang dipakai LightGate (1 = tidak aktif).
     * @param diag    ringkasan FPS/latensi dari DiagnosticsLogger.summary().
     */
    fun detail(
        r: DrowsinessEngine.Result, engine: DrowsinessEngine, iRoi: Double, gamma: Double,
        usingGpu: Boolean, vizOn: Boolean, diag: String, motion: MotionSample? = null, extra: String? = null
    ): String {
        fun f(v: Double?, d: Int = 0) = v?.let { String.format(Locale.US, "%.${d}f", it) } ?: "-"
        return buildString {
            append("Kepala P ").append(f(r.pitch)).append(" Y ").append(f(r.yaw)).append(" R ").append(f(r.roll))
                .append(" | Δ ").append(f(r.deltaPitch, 1)).append('/').append(f(engine.nod.effectiveEnterDeg)).append("°\n")
            append("Kamera az ").append(f(r.viewAz)).append("° el ").append(f(r.viewEl)).append("° | fit ")
                .append(f(r.fitError, 3)).append('\n')
            append("Mata ").append(r.eyeState.name).append(" skor ").append(f(r.eyeScore, 2)).append('/')
                .append(f(engine.eye.enterThr, 2)).append(" | tutup ").append(f(r.closedFraction * 100)).append('%')
            if (r.phase == DrowsinessEngine.Phase.RUNNING && !r.eyeEnabled) append(" [MATA NONAKTIF]")
            else r.eyeNote?.let { append(" [").append(it).append(']') }
            append('\n')
            append("Cahaya Ī ").append(f(iRoi)).append(" γ ").append(f(gamma, 2)).append(" | ")
                .append(if (usingGpu) "GPU" else "CPU").append(" | visual ").append(if (vizOn) "nyala" else "mati")
                .append('\n')
            append(diag)
            if (motion != null && !(motion.gyroDps.isNaN() && motion.accMs2.isNaN())) {
                append("\nGetar: putar ").append(f(motion.gyroDps.takeIf { !it.isNaN() })).append("°/s | percepatan ")
                    .append(f(motion.accMs2.takeIf { !it.isNaN() }, 1)).append(" m/s²")
            }
            extra?.let { append('\n').append(it) }
        }
    }

    /** Status besar saat mode uji: nomor kejadian + instruksi, ditambah tanda bila alarm sedang menyala. */
    fun testStatus(t: TestRunner, r: DrowsinessEngine.Result): String {
        val step = t.current
        val instr = step?.kind?.instruction ?: "selesai"
        val no = if (step?.kind == TestKind.NORMAL || step == null) "" else " ${t.eventNo}/${t.stepCount}"
        return "UJI$no · $instr" + if (r.alarm) " · ALARM" else ""
    }

    /** Sama dengan android.graphics.Color.argb, tanpa bergantung pada Android. */
    private fun argb(a: Int, r: Int, g: Int, b: Int): Int = (a shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * Menahan nilai terakhir selama [holdMs] saat data hilang sesaat (1-2 frame), supaya batang di layar tidak berkedip.
 * Hanya untuk TAMPILAN; keputusan alarm tetap memakai nilai mentah. Lewat [holdMs], nilai menjadi null (kosong).
 */
class HeldValue(private val holdMs: Long) {
    private var value: Double? = null
    private var lastMs = 0L

    fun update(tMs: Long, v: Double?): Double? {
        if (v != null) { value = v; lastMs = tMs; return v }
        if (value != null && tMs - lastMs <= holdMs) return value
        value = null
        return null
    }

    fun reset() { value = null }
}
