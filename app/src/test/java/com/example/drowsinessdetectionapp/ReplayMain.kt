package com.example.drowsinessdetectionapp

import java.io.File
import java.util.Locale

/**
 * Putar ulang rekaman landmark (lm_*.csv dari HP) melalui DrowsinessEngine untuk SEMUA mode, lalu bandingkan
 * dengan label kebenaran dasar. Ini membuat ablation berpasangan: setiap mode melihat frame yang identik.
 *
 * Pemakaian:  ReplayMain <lm_xxx.csv> [labels.txt]
 * labels.txt: satu kejadian per baris "mulai_detik,akhir_detik,JENIS" dengan JENIS = EYE atau NOD,
 *             detik dihitung dari baris data pertama. Baris diawali # diabaikan.
 *
 * Rekaman v5.3 berisi baris "#EV,tMs,START_FULL|START_QUICK|CANCEL" (tombol pengguna). Bila ada, mesin diputar
 * dalam mode manual dan tombol "ditekan ulang" pada frame yang sama, sehingga kalibrasi mulai di titik yang sama
 * dengan di HP. Rekaman lama (tanpa #EV) diputar dengan kalibrasi otomatis seperti v5.2.
 *
 * Metrik tingkat kejadian (event-level, sesuai Bab 3.3.2 proposal):
 *  - kejadian terdeteksi bila alarm jenis yang sesuai berbunyi dalam [mulai, akhir + toleransi];
 *  - alarm palsu = total detik alarm di luar semua kejadian (+ toleransi), dilaporkan per menit.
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
        val tolMs = 1500L
        for ((name, cfg) in modes) {
            val eng = DrowsinessEngine(cfg)
            val eyeOn = ArrayList<Long>(); val nodOn = ArrayList<Long>()
            var prevT = t0
            var falseMs = 0L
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
                val dt = t - prevT; prevT = t
                val rel = t - t0
                if (r.alarmEye) eyeOn.add(rel)
                if (r.alarmNod) nodOn.add(rel)
                if (r.alarm && labels.none { rel >= it.startMs && rel <= it.endMs + tolMs }) falseMs += dt
            }
            val eyeEv = labels.filter { it.kind == "EYE" }
            val nodEv = labels.filter { it.kind == "NOD" }
            val eyeHit = eyeEv.count { e -> (eyeOn + nodOn).any { it in e.startMs..(e.endMs + tolMs) } }
            val nodHit = nodEv.count { e -> (nodOn + eyeOn).any { it in e.startMs..(e.endMs + tolMs) } }
            println(String.format(l, "%-44s | microsleep %d/%d | menunduk %d/%d | alarm palsu %.1f s/menit | %s",
                name, eyeHit, eyeEv.size, nodHit, nodEv.size, falseMs / 1000.0 / durMin.coerceAtLeast(1e-6),
                eng.calibSummary.substringAfter("posisi kamera ").substringBefore(" |")))
        }
    }
}

class Label(val startMs: Long, val endMs: Long, val kind: String)

fun readLabels(f: File): List<Label> = f.readLines()
    .map { it.trim() }
    .filter { it.isNotEmpty() && !it.startsWith("#") }
    .map { line ->
        val p = line.split(',').map { it.trim() }
        Label((p[0].toDouble() * 1000).toLong(), (p[1].toDouble() * 1000).toLong(), p[2].uppercase())
    }

/** frames = (tMs, landmark/null); events = (indeks frame berikutnya, NAMA tombol). */
class LandmarkLog(val frames: List<Pair<Long, FacePoints?>>, val events: List<Pair<Int, String>>)

fun readLandmarks(f: File): List<Pair<Long, FacePoints?>> = readLandmarkLog(f).frames

fun readLandmarkLog(f: File): LandmarkLog {
    val lines = f.readLines()
    val header = lines.first()
    require(header.startsWith("#USED=")) { "Bukan file lm_*.csv" }
    val used = header.removePrefix("#USED=").trim().split(' ').map { it.toInt() }
    require(used == FaceIdx.USED.toList()) { "Daftar indeks landmark berbeda dengan versi aplikasi ini" }
    val frames = ArrayList<Pair<Long, FacePoints?>>()
    val events = ArrayList<Pair<Int, String>>()
    for (line in lines.drop(1)) {
        if (line.isBlank()) continue
        if (line.startsWith("#EV,")) { events.add(frames.size to line.split(',')[2].trim()); continue }
        if (line.startsWith("#")) continue
        val p = line.split(',')
        val t = p[0].toLong()
        frames.add(if (p[1] == "0") t to null else t to FacePoints(DoubleArray(p.size - 2) { p[it + 2].toDouble() }))
    }
    return LandmarkLog(frames, events)
}
