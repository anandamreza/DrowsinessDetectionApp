package com.example.drowsinessdetectionapp

import java.io.File
import java.util.Locale

/**
 * Putar ulang rekaman landmark (lm_*.csv dari HP) melalui DrowsinessEngine untuk SEMUA mode, lalu bandingkan
 * dengan label kebenaran dasar. Ini membuat ablation berpasangan: setiap mode melihat frame yang identik.
 *
 * Pemakaian:  ReplayMain <lm_xxx.csv> [labels.txt]
 * labels.txt: satu kejadian per baris "mulai_detik,akhir_detik,JENIS" dengan JENIS = EYE, NOD, atau NEG (kejadian yang
 *             TIDAK boleh memicu alarm, mis. lirik ke bawah sebentar); detik dihitung dari baris data pertama.
 *             Baris diawali # diabaikan. Mode uji di aplikasi menulis file ini otomatis (labels_<nama>.txt).
 *
 * Rekaman berisi baris "#EV,tMs,START_FULL|START_QUICK|CANCEL" (tombol pengguna). Bila ada, mesin diputar dalam
 * mode manual dan tombol "ditekan ulang" pada frame yang sama, sehingga kalibrasi mulai di titik yang sama dengan
 * di HP. Rekaman tanpa #EV (dibuat sebelum ada layar awal) diputar dengan kalibrasi otomatis di wajah pertama.
 *
 * Metrik tingkat kejadian dihitung oleh [EventEvaluator] (sama persis dengan ringkasan mode uji di aplikasi).
 */
object ReplayMain {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isNotEmpty()) { "Pemakaian: ReplayMain <lm_xxx.csv> [labels.txt]" }
        val rec = readLandmarkLog(File(args[0]))
        val frames = rec.frames
        val labels = if (args.size > 1) readLabels(File(args[1])) else emptyList()
        val l = Locale.US
        val t0 = frames.first().first
        val durMin = (frames.last().first - t0) / 60000.0
        println(String.format(l, "Rekaman: %d frame, %.1f menit, wajah terdeteksi %.0f%%; label: %d kejadian",
            frames.size, durMin, 100.0 * frames.count { it.second != null } / frames.size, labels.size))

        val modes = listOf(
            "USULAN  HEAD_RELATIVE + POSE_COMPENSATED" to DrowsyConfig(),
            "        HEAD_RELATIVE + RAW_2D" to DrowsyConfig(eyeMode = EyeMode.RAW_2D),
            "BASELINE EULER_OFFSET + RAW_2D (static)" to DrowsyConfig(poseMode = PoseMode.EULER_OFFSET, eyeMode = EyeMode.RAW_2D),
            "PAPER-6  EULER_OFFSET + DYNAMIC_THRESHOLD" to DrowsyConfig(poseMode = PoseMode.EULER_OFFSET, eyeMode = EyeMode.DYNAMIC_THRESHOLD)
        ).map { (n, c) -> n to c.copy(manualStart = rec.events.isNotEmpty()) }
        if (rec.events.isNotEmpty()) println("Tombol terekam: " + rec.events.joinToString { it.second })
        if (rec.skipped > 0) println("Dilewati ${rec.skipped} baris terpotong (aplikasi ditutup saat menulis).")
        if (labels.isEmpty()) println("PERHATIAN: tanpa label, SEMUA alarm (termasuk saat sengaja memejam/menunduk) dihitung alarm palsu.")
        for ((name, cfg) in modes) {
            val eng = DrowsinessEngine(cfg)
            val samples = ArrayList<AlarmSample>(frames.size)
            var ev = 0
            for ((i, f) in frames.withIndex()) {
                val (t, fp) = f
                while (ev < rec.events.size && rec.events[ev].first == i) {
                    when (rec.events[ev].second) {
                        "START_FULL" -> eng.startCountdown(t, quick = false)
                        "START_QUICK" -> eng.startCountdown(t, quick = true)
                        "CANCEL" -> eng.cancelCountdown()
                    }
                    ev++
                }
                val r = eng.update(t, fp)
                samples.add(AlarmSample(t - t0, r.alarmEye, r.alarmNod))
            }
            val e = EventEvaluator.evaluate(labels, samples)
            println(String.format(l, "%-44s | %s | %s", name, e.text(),
                eng.calibSummary.substringAfter("posisi kamera ").substringBefore(" |")))
        }
    }
}

/**
 * frames = (tMs, landmark/null); events = (indeks frame berikutnya, NAMA tombol: START_FULL/START_QUICK/CANCEL);
 * notes = baris #EV lain (mis. "CALIB,enter=...") dengan indeks frame yang sama.
 */
class LandmarkLog(
    val frames: List<Pair<Long, FacePoints?>>, val events: List<Pair<Int, String>>, val skipped: Int = 0,
    val notes: List<Pair<Int, String>> = emptyList()
)

private val BUTTONS = setOf("START_FULL", "START_QUICK", "CANCEL")

fun readLandmarks(f: File): List<Pair<Long, FacePoints?>> = readLandmarkLog(f).frames

/**
 * Baca lm_*.csv. Baris yang terpotong (aplikasi ditutup paksa saat menulis) dilewati dan dihitung di [LandmarkLog.skipped].
 */
fun readLandmarkLog(f: File): LandmarkLog {
    val lines = f.readLines()
    require(lines.isNotEmpty()) { "${f.name} kosong (aplikasi ditutup sebelum sempat menulis)" }
    val header = lines.first()
    require(header.startsWith("#USED=")) { "Bukan file lm_*.csv" }
    val used = header.removePrefix("#USED=").trim().split(' ').map { it.toInt() }
    // Rekaman boleh berisi indeks lebih banyak/sedikit dari versi aplikasi ini (mis. rekaman lama tanpa iris),
    // asal semua indeks wajib ada. Nilai dipetakan per indeks; slot yang tidak ada di rekaman diisi NaN.
    val missing = FaceIdx.REQUIRED.filter { it !in used }
    require(missing.isEmpty()) { "Rekaman tidak memuat landmark wajib: $missing" }
    val colOf = IntArray(FaceIdx.USED.size) { k -> used.indexOf(FaceIdx.USED[k]) }
    val frames = ArrayList<Pair<Long, FacePoints?>>()
    val events = ArrayList<Pair<Int, String>>()
    val notes = ArrayList<Pair<Int, String>>()
    val nValues = 3 * used.size
    var skipped = 0
    for (line in lines.drop(1)) {
        if (line.isBlank()) continue
        if (line.startsWith("#EV,")) {
            val p = line.split(',', limit = 3)
            val name = p.getOrNull(2)?.trim() ?: ""
            if (name in BUTTONS) events.add(frames.size to name) else notes.add(frames.size to name)
            continue
        }
        if (line.startsWith("#")) continue
        val p = line.split(',')
        val t = p[0].toLongOrNull()
        val ok = t != null && ((p.size == 2 && p[1] == "0") || (p.size == 2 + nValues && p[1] == "1"))
        if (!ok) { skipped++; continue }
        frames.add(if (p[1] == "0") t!! to null else t!! to FacePoints(DoubleArray(3 * FaceIdx.USED.size) { i ->
            val c = colOf[i / 3]
            if (c < 0) Double.NaN else p[2 + 3 * c + i % 3].toDouble()
        }))
    }
    return LandmarkLog(frames, events, skipped, notes)
}
