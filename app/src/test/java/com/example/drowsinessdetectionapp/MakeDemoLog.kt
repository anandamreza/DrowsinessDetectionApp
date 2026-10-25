package com.example.drowsinessdetectionapp

import java.io.File
import java.util.Random

/**
 * Membuat rekaman sintetis lm_*.csv + labels.txt memakai DiagnosticsLogger yang sama dengan di HP,
 * untuk menguji format file dan ReplayMain ujung-ke-ujung. Pemakaian: MakeDemoLog <folder_keluaran>
 */
object MakeDemoLog {
    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args.getOrElse(0) { "." }).also { it.mkdirs() }
        val mount = SyntheticFace.Mount(40.0, 25.0, 15.0)
        val face = SyntheticFace(5, 0.6)
        val rnd = Random(3)
        val logger = DiagnosticsLogger(dir, "demo", enableCsv = false, enableLandmarks = true)
        val eng = DrowsinessEngine() // hanya agar Result tersedia untuk logger
        var t = 1_000_000L // timestamp uptime tidak mulai dari 0
        var nextBlink = 9000L
        for (k in 0..(60_000 / 66)) {
            val rel = k * 66L
            val sec = rel / 1000.0
            var pitch = 3 * kotlin.math.sin(sec * 0.7) + rnd.nextGaussian() * 0.5
            var yaw = 6 * kotlin.math.sin(sec * 0.45)
            var open = 1.0
            if (rel >= nextBlink && rel < nextBlink + 150) open = 0.0
            if (rel >= nextBlink + 150) nextBlink += 3500 + rnd.nextInt(1000)
            if (sec < 6.5) { pitch = 0.0; yaw = 0.0 }
            if (sec >= 4.0 && sec < 6.5) open = 0.0
            if (sec >= 15 && sec < 16.5) yaw = 40.0
            if (sec >= 22 && sec < 24.5) pitch = 18.0
            if (sec >= 30 && sec < 32.5) open = 0.0
            if (sec >= 40 && sec < 43) pitch = 30.0
            val lostFace = sec >= 50 && sec < 50.5 // wajah sempat hilang sebentar
            val fp = if (lostFace) null else FacePoints.fromNormalized(
                face.render(mount, SyntheticFace.head(pitch, yaw, 3 * kotlin.math.sin(sec * 0.3)), open), 480, 640)
            val r = eng.update(t, fp)
            logger.record(t, 120.0, 1.0, fp, 30, r)
            t += 66
        }
        logger.close()
        File(dir, "labels.txt").writeText("# mulai,akhir,jenis (detik dari frame pertama)\n30,32.5,EYE\n40,43,NOD\n")
        println("Rekaman demo ditulis ke ${dir.absolutePath}")
    }
}
