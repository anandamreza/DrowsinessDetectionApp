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
}
