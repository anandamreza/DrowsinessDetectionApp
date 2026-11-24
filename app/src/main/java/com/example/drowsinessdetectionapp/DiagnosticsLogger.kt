package com.example.drowsinessdetectionapp

import java.io.BufferedWriter
import java.io.File
import java.util.Locale

/**
 * Keluaran untuk analisis hasil pengujian:
 *  1. log_*.csv  : satu baris per frame (sudut, EAR, keputusan, latensi) untuk analisis/grafik.
 *  2. lm_*.csv   : landmark mentah subset (FacePoints) per frame. File ini bisa DIPUTAR ULANG di laptop dengan
 *                  test/ReplayMain.kt untuk menjalankan semua mode (usulan vs pembanding) pada frame yang SAMA PERSIS
 *                  -> ablation berpasangan tanpa merekam ulang.
 *  3. labels_*.txt: label kejadian dari mode uji (lihat TestMode.kt), berpasangan dengan lm_*.csv bernama sama.
 * Lokasi: Android/data/<package>/files/. Dipakai dari satu thread (thread hasil MediaPipe).
 * Kelas ini sengaja tidak memakai API Android supaya ikut terkompilasi di JVM.
 */
class DiagnosticsLogger(dir: File?, tag: String, enableCsv: Boolean, enableLandmarks: Boolean) {

    companion object {
        private const val WIN = 60
        private const val HEADER =
            "tMs,phase,iRoi,gamma,face,inferMs,pitch,yaw,roll,dPitch,viewAz,viewEl,fitErr," +
                "earR,earL,eyeScore,eyeState,closedFrac,nodMs,alarmNod,alarmEye,viz,gyroDps,accMs2,uji," +
                "eyeBlinkLeft,eyeBlinkRight,eyeLookDownLeft,eyeLookDownRight,phonePitch,phoneRoll"
    }

    private val dir: File? = dir
    /** Bagian nama file setelah awalan "lm_"/"log_": <tag>_<waktu>. */
    val baseName = "${tag}_${System.currentTimeMillis()}"
    /** tMs frame pertama yang dicatat (titik nol label); -1 bila belum ada frame. */
    var firstTMs = -1L
        private set

    private var csv: BufferedWriter? = null
    private var lm: BufferedWriter? = null
    private var rows = 0
    var lastError: String? = null
        private set

    // ring statistik untuk ringkasan layar
    private val ringT = LongArray(WIN)
    private val ringFace = BooleanArray(WIN)
    private val ringInfer = LongArray(WIN)
    private val ringEyes = IntArray(WIN)
    private var idx = 0
    private var filled = 0

    init {
        if (dir != null && enableCsv) csv = open(File(dir, "log_$baseName.csv"), HEADER)
        if (dir != null && enableLandmarks) {
            lm = open(File(dir, "lm_$baseName.csv"), "#USED=" + FaceIdx.USED.joinToString(" "))
        }
    }

    private fun open(f: File, header: String): BufferedWriter? = try {
        f.bufferedWriter().also { it.write(header); it.newLine() }
    } catch (e: Exception) {
        lastError = "Gagal membuka ${f.name}: ${e.message}"; null
    }

    fun record(
        tMs: Long, iRoi: Double, gamma: Double, face: FacePoints?, inferMs: Long,
        r: DrowsinessEngine.Result,
        /** true bila overlay visualisasi sedang menyala (untuk mengukur bebannya: bandingkan FPS/latensi viz=0 vs 1). */
        viz: Boolean = false,
        /** Intensitas getaran ponsel sejak frame sebelumnya (null bila sensor tidak dipakai). */
        motion: MotionSample? = null,
        /** Langkah mode uji yang sedang berjalan (NORMAL/EYE/NOD/NEG/NEG_PHONE/NEG_MIRROR), kosong bila tidak uji. */
        testStep: String = "",
        /** Blendshape MediaPipe [eyeBlinkLeft, eyeBlinkRight, eyeLookDownLeft, eyeLookDownRight]; null bila mati. */
        blend: FloatArray? = null
    ) {
        if (firstTMs < 0) firstTMs = tMs
        ringT[idx] = tMs
        ringFace[idx] = face != null
        ringInfer[idx] = inferMs
        ringEyes[idx] = (if (r.earRight != null) 1 else 0) + (if (r.earLeft != null) 1 else 0)
        idx = (idx + 1) % WIN
        if (filled < WIN) filled++

        lm?.let { w ->
            try {
                val sb = StringBuilder(1200)
                sb.append(tMs)
                if (face == null) sb.append(",0") else {
                    sb.append(",1")
                    for (v in face.data) sb.append(',').append(String.format(Locale.US, "%.2f", v))
                }
                w.write(sb.toString()); w.newLine()
            } catch (e: Exception) { lastError = e.message; lm = null }
        }

        csv?.let { w ->
            try {
                val sb = StringBuilder(200)
                sb.append(tMs).append(',').append(r.phase.name).append(',')
                sb.append(num(iRoi, 1)).append(',').append(num(gamma, 2)).append(',')
                sb.append(if (face != null) 1 else 0).append(',').append(inferMs).append(',')
                sb.append(num(r.pitch, 1)).append(',').append(num(r.yaw, 1)).append(',').append(num(r.roll, 1)).append(',')
                sb.append(num(r.deltaPitch, 1)).append(',').append(num(r.viewAz, 1)).append(',').append(num(r.viewEl, 1)).append(',')
                sb.append(num(r.fitError, 3)).append(',')
                sb.append(num(r.earRight, 3)).append(',').append(num(r.earLeft, 3)).append(',')
                sb.append(num(r.eyeScore, 2)).append(',').append(r.eyeState.name).append(',')
                sb.append(num(r.closedFraction, 2)).append(',').append(r.nodMs).append(',')
                sb.append(if (r.alarmNod) 1 else 0).append(',').append(if (r.alarmEye) 1 else 0)
                sb.append(',').append(if (viz) 1 else 0)
                sb.append(',').append(num(motion?.gyroDps, 1)).append(',').append(num(motion?.accMs2, 2))
                sb.append(',').append(testStep)
                for (i in 0 until 4) sb.append(',').append(num(blend?.getOrNull(i)?.toDouble(), 3))
                sb.append(',').append(num(motion?.pitchDeg, 1)).append(',').append(num(motion?.rollDeg, 1))
                w.write(sb.toString()); w.newLine()
            } catch (e: Exception) { lastError = e.message; csv = null }
        }
        if (++rows % 30 == 0) { csv?.flush(); lm?.flush() }
    }

    /**
     * Catat masukan pengguna (tombol) ke lm_*.csv sebagai baris "#EV,tMs,NAMA" SEBELUM frame dengan tMs yang sama,
     * supaya ReplayMain bisa menekan "tombol" yang sama pada frame yang sama. NAMA: START_FULL, START_QUICK, CANCEL.
     * Selain tombol, "CALIB,<kunci=nilai,...>" mencatat ambang hasil kalibrasi (lihat DrowsinessEngine.calibInfo).
     */
    fun event(tMs: Long, name: String) {
        lm?.let { w ->
            try { w.write("#EV,$tMs,$name"); w.newLine() } catch (e: Exception) { lastError = e.message; lm = null }
        }
    }

    private fun num(v: Double?, digits: Int): String =
        if (v == null || v.isNaN()) "" else String.format(Locale.US, "%.${digits}f", v)

    /** Ringkasan 60 frame terakhir untuk layar. */
    fun summary(): String {
        if (filled < 2) return "diag: mengumpulkan..."
        val newest = (idx - 1 + WIN) % WIN
        val oldest = if (filled < WIN) 0 else idx
        val spanMs = (ringT[newest] - ringT[oldest]).coerceAtLeast(1L)
        val fps = (filled - 1) * 1000.0 / spanMs
        var faces = 0; var inf = 0L; var eyes = 0
        for (i in 0 until filled) { if (ringFace[i]) faces++; inf += ringInfer[i]; eyes += ringEyes[i] }
        return String.format(
            Locale.US, "FPS %.1f | latensi %.0f ms | wajah %d%% | mata terukur %d%%",
            fps, inf.toDouble() / filled, faces * 100 / filled, eyes * 50 / filled
        )
    }

    /**
     * Tambahkan label kejadian ke labels_<baseName>.txt (dibuat bila belum ada). Waktu label relatif [firstTMs].
     * @return pesan galat, atau null bila berhasil.
     */
    fun writeLabels(labels: List<EventLabel>, note: String): String? {
        val d = dir ?: return "folder log tidak tersedia"
        return try {
            val f = File(d, "labels_$baseName.txt")
            val fresh = !f.exists()
            f.appendText(buildString {
                if (fresh) append("# mulai_detik,akhir_detik,JENIS (detik dari frame pertama lm_$baseName.csv)\n")
                append("# ").append(note).append('\n')
                for (l in labels) append(l.toLine()).append('\n')
            })
            null
        } catch (e: Exception) {
            e.message ?: "gagal menulis label"
        }
    }

    /** Tulis isi buffer ke disk (dipanggil saat aplikasi ke latar belakang, supaya data tidak hilang bila dimatikan). */
    fun flush() {
        try { csv?.flush(); lm?.flush() } catch (_: Exception) {}
    }

    fun close() {
        try { csv?.flush(); csv?.close() } catch (_: Exception) {}
        try { lm?.flush(); lm?.close() } catch (_: Exception) {}
        csv = null; lm = null
    }
}
