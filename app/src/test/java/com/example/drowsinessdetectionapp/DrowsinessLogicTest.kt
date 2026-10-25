package com.example.drowsinessdetectionapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.sqrt

/**
 * Uji unit JVM (tanpa HP). Letakkan di app/src/test/java/com/example/drowsinessdetectionapp/ bersama
 * SyntheticFace.kt, lalu jalankan dari Android Studio (klik kanan -> Run 'DrowsinessLogicTest').
 * Angka batas di sini longgar: tujuannya menangkap regresi logika, bukan mengklaim akurasi di dunia nyata.
 */
class DrowsinessLogicTest {

    private fun pts(a: FloatArray) = FacePoints.fromNormalized(a, 480, 640)

    @Test
    fun procrustesRecoversRotation() {
        val rnd = Random(1)
        repeat(50) {
            val r = SyntheticFace.head(rnd.nextGaussian() * 30, rnd.nextGaussian() * 30, rnd.nextGaussian() * 30)
            val a = DoubleArray(30) { rnd.nextGaussian() * 50 }
            val c = DoubleArray(3); for (i in a.indices) c[i % 3] += a[i] / 10; for (i in a.indices) a[i] -= c[i % 3]
            val est = Geo.procrustes(a, Geo.rotatePoints(r, a))
            for (i in 0..8) assertEquals(r[i], est[i], 1e-9)
        }
    }

    @Test
    fun nodAngleIsIndependentOfCameraMount() {
        val face = SyntheticFace(11)
        val rnd = Random(5)
        for (m in listOf(SyntheticFace.Mount(0.0, 30.0, 0.0), SyntheticFace.Mount(40.0, 25.0, 15.0), SyntheticFace.Mount(-35.0, 35.0, -10.0))) {
            val nm = NeutralModel.build((0 until 60).map { pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), 1.0)) })
            val err = ArrayList<Double>()
            repeat(100) {
                val yaw = (if (rnd.nextBoolean()) 1 else -1) * (15 + 10 * rnd.nextDouble())
                val s = nm.evaluate(pts(face.render(m, SyntheticFace.head(20.0, yaw, (rnd.nextDouble() * 2 - 1) * 8), 1.0)))
                err.add(s.pitch - 20.0)
            }
            val rms = sqrt(err.sumOf { it * it } / err.size)
            assertTrue("RMS galat pitch $rms° pada $m", rms < 3.0)
        }
    }

    @Test
    fun pitchSignPositiveWhenNoddingDown() {
        val face = SyntheticFace(2)
        val m = SyntheticFace.Mount(30.0, 30.0, 0.0)
        val nm = NeutralModel.build((0 until 20).map { pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), 1.0, xyNoisePx = 0.0, zNoisePx = 0.0)) })
        val s = nm.evaluate(pts(face.render(m, SyntheticFace.head(25.0, 0.0, 0.0), 1.0, xyNoisePx = 0.0, zNoisePx = 0.0)))
        assertTrue("pitch ${s.pitch}", s.pitch > 20.0)
    }

    @Test
    fun ridingScenarioAlarmsOnlyOnEvents() {
        val m = SyntheticFace.Mount(40.0, 25.0, 15.0)
        val face = SyntheticFace(33, 0.6)
        val rnd = Random(77)
        val eng = DrowsinessEngine()
        var t = 0L
        var eyeHit = false
        var nodHit = false
        var falseMs = 0L
        var nextBlink = 8000L
        while (t <= 50000) {
            val sec = t / 1000.0
            var pitch = 3 * kotlin.math.sin(sec * 0.7) + rnd.nextGaussian() * 0.5
            var yaw = 6 * kotlin.math.sin(sec * 0.45)
            var open = 1.0
            if (t >= nextBlink && t < nextBlink + 150) open = 0.0
            if (t >= nextBlink + 150) nextBlink += 3500 + rnd.nextInt(1000)
            if (sec < 6.5) { pitch = 0.0; yaw = 0.0 }
            if (sec >= 4.0 && sec < 6.5) open = 0.0       // kalibrasi langkah 2
            if (sec >= 15 && sec < 16.5) yaw = 40.0        // cek spion
            if (sec >= 22 && sec < 24.5) pitch = 18.0      // lirik spidometer, mata terbuka
            if (sec >= 30 && sec < 32.5) open = 0.0        // microsleep
            if (sec >= 40 && sec < 43) pitch = 30.0        // menunduk
            val r = eng.update(t, pts(face.render(m, SyntheticFace.head(pitch, yaw, 0.0), open)))
            if (r.alarmEye && t in 30000..34500) eyeHit = true
            if (r.alarmNod && t in 40000..45000) nodHit = true
            if (r.alarm && !(t in 30000..34500 || t in 40000..45000)) falseMs += 66
            t += 66
        }
        assertTrue("microsleep tidak terdeteksi", eyeHit)
        assertTrue("menunduk tidak terdeteksi", nodHit)
        assertTrue("alarm palsu ${falseMs} ms", falseMs <= 500)
    }

    @Test
    fun calibrationRestartsWhenFaceLost() {
        val face = SyntheticFace(4)
        val m = SyntheticFace.Mount(0.0, 30.0, 0.0)
        val eng = DrowsinessEngine()
        var t = 0L
        repeat(20) { eng.update(t, pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), 1.0))); t += 66 }
        assertEquals(DrowsinessEngine.Phase.CALIBRATING, eng.phase)
        repeat(30) { eng.update(t, null); t += 66 } // wajah hilang 2 s
        assertEquals(DrowsinessEngine.Phase.WAITING_FACE, eng.phase)
    }

    // ===================== Kalibrasi ulang (tombol, v5.1) =====================

    /** Kalibrasi lengkap pada posisi m: 0–4 s mata terbuka, 4–6,5 s terpejam, lalu terbuka. Mengembalikan waktu akhir. */
    private fun runFullCalibration(eng: DrowsinessEngine, face: SyntheticFace, m: SyntheticFace.Mount, t0: Long): Long {
        var t = t0
        while (t - t0 <= 7000) {
            val sec = (t - t0) / 1000.0
            val open = if (sec >= 4.0 && sec < 6.5) 0.0 else 1.0
            eng.update(t, pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), open)))
            t += 66
        }
        return t
    }

    @Test
    fun movingPhoneWithoutRecalibrationShiftsAngles() {
        // Alasan tombol kalibrasi: setelah ponsel dipindah, "nol" lama tidak berlaku lagi.
        val face = SyntheticFace(20, 0.6)
        val eng = DrowsinessEngine()
        var t = runFullCalibration(eng, face, SyntheticFace.Mount(0.0, 30.0, 0.0), 0L)
        val moved = SyntheticFace.Mount(40.0, 25.0, 15.0)
        var r = eng.update(t, pts(face.render(moved, SyntheticFace.head(0.0, 0.0, 0.0), 1.0)))
        repeat(10) { t += 66; r = eng.update(t, pts(face.render(moved, SyntheticFace.head(0.0, 0.0, 0.0), 1.0))) }
        val shift = maxOf(kotlin.math.abs(r.pitch!!), kotlin.math.abs(r.yaw!!), kotlin.math.abs(r.roll!!))
        assertTrue("kepala lurus tetapi sudut bergeser $shift°", shift > 10.0)
    }

    @Test
    fun quickRecalibrationAfterPhoneMovedSkipsClosedStepAndStillDetectsNod() {
        val face = SyntheticFace(21, 0.6)
        val eng = DrowsinessEngine()
        val before = SyntheticFace.Mount(0.0, 30.0, 0.0)
        val after = SyntheticFace.Mount(40.0, 25.0, 15.0) // ponsel digeser ke samping
        var t = runFullCalibration(eng, face, before, 0L)
        assertEquals(DrowsinessEngine.Phase.RUNNING, eng.phase)
        val c = eng.eye.closedRatio
        assertTrue("langkah mata terpejam pada kalibrasi lengkap harus berhasil", !c.isNaN())
        assertTrue(eng.canQuickRecalibrate)

        assertTrue(eng.recalibrateQuick())
        var sawClosedStep = false
        val tq = t
        while (t - tq <= 5000) {
            val r = eng.update(t, pts(face.render(after, SyntheticFace.head(0.0, 0.0, 0.0), 1.0)))
            if (r.phase == DrowsinessEngine.Phase.CALIBRATING_CLOSED) sawClosedStep = true
            if (r.phase == DrowsinessEngine.Phase.CALIBRATING) assertTrue(r.quickCalibration)
            t += 66
        }
        assertTrue("kalibrasi cepat tidak boleh meminta mata terpejam", !sawClosedStep)
        assertEquals(DrowsinessEngine.Phase.RUNNING, eng.phase)
        assertEquals(c, eng.eye.closedRatio, 1e-12)
        assertEquals((1.0 + c) / 2, eng.eye.enterThr, 1e-9)

        // Pada posisi baru: lurus = aman, menunduk 30° selama 3 s = alarm
        var nodHit = false
        var falseNod = false
        val tn = t
        while (t - tn <= 8000) {
            val sec = (t - tn) / 1000.0
            val pitch = if (sec >= 3 && sec < 6) 30.0 else 0.0
            val r = eng.update(t, pts(face.render(after, SyntheticFace.head(pitch, 0.0, 0.0), 1.0)))
            if (r.alarmNod && sec >= 3 && sec < 7.5) nodHit = true
            if (r.alarmNod && sec < 3) falseNod = true
            t += 66
        }
        assertTrue("menunduk di posisi baru tidak terdeteksi", nodHit)
        assertTrue("posisi baru terbaca menunduk", !falseNod)
    }

    @Test
    fun quickRecalibrationWithoutPriorFullFallsBackToFull() {
        val eng = DrowsinessEngine()
        assertTrue(!eng.canQuickRecalibrate)
        assertTrue(!eng.recalibrateQuick())
        val face = SyntheticFace(22, 0.6)
        val m = SyntheticFace.Mount(0.0, 30.0, 0.0)
        var sawClosedStep = false
        var t = 0L
        while (t <= 7000) {
            val sec = t / 1000.0
            val open = if (sec >= 4.0 && sec < 6.5) 0.0 else 1.0
            val r = eng.update(t, pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), open)))
            if (r.phase == DrowsinessEngine.Phase.CALIBRATING_CLOSED) sawClosedStep = true
            t += 66
        }
        assertTrue("tanpa kalibrasi lengkap sebelumnya, langkah mata terpejam harus tetap ada", sawClosedStep)
    }

    // ===================== Regresi bug v5.1: kelopak menutup PENUH (EAR ≈ 0) =====================

    /**
     * Pada wajah nyata, landmark kelopak MediaPipe bisa menutup penuh sehingga 6 titik mata menjadi satu garis
     * (EAR ≈ 0). v5/v5.1 membuang EAR < 0,05 sebagai "tidak masuk akal", sehingga mata terpejam dicatat
     * TAK TERUKUR: skor kosong, voting kosong, tidak ada alarm. Tes ini memakai kelopak yang menutup penuh.
     */
    @Test
    fun fullyClosedEyelidsAreMeasuredAndAlarm() {
        for (m in listOf(SyntheticFace.Mount(0.0, 30.0, 0.0), SyntheticFace.Mount(40.0, 25.0, 15.0))) {
            val face = SyntheticFace(30, 0.0) // bukaan sisa 0: kelopak atas menempel kelopak bawah
            val eng = DrowsinessEngine()
            var t = runFullCalibration(eng, face, m, 0L)
            assertEquals(DrowsinessEngine.Phase.RUNNING, eng.phase)
            assertTrue("langkah kalibrasi mata terpejam harus berhasil pada $m", !eng.eye.closedRatio.isNaN())

            var measured = 0
            var frames = 0
            var alarm = false
            val t0 = t
            while (t - t0 <= 3000) { // mata terpejam 3 s
                val r = eng.update(t, pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), 0.0)))
                frames++
                if (r.eyeScore != null) measured++
                if (r.alarmEye) alarm = true
                t += 66
            }
            assertTrue("mata terpejam penuh tak terukur di $measured/$frames frame pada $m", measured >= frames * 9 / 10)
            assertTrue("mata terpejam penuh 3 s tidak membunyikan alarm pada $m", alarm)

            // Seperti di HP: derau landmark kecil, 6 titik mata benar-benar segaris (EAR ≈ 0,01)
            var flatMeasured = 0
            var flatFrames = 0
            repeat(30) {
                val r = eng.update(t, pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), 0.0, xyNoisePx = 0.2, zNoisePx = 0.5)))
                flatFrames++
                if (r.eyeScore != null) flatMeasured++
                t += 66
            }
            assertTrue("kelopak segaris tak terukur di ${flatFrames - flatMeasured}/$flatFrames frame pada $m", flatMeasured >= flatFrames * 9 / 10)
        }
    }
}
