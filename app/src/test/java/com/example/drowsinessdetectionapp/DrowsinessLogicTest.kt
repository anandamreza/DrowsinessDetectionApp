package com.example.drowsinessdetectionapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    // ===================== Kalibrasi ulang (tombol Kalibrasi / Kalib. cepat) =====================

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
        assertEquals((c + 0.4 * (1.0 - c)).coerceIn(0.55, 0.92), eng.eye.enterThr, 1e-9)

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

    // ===================== Regresi: kelopak menutup PENUH (EAR ≈ 0) =====================

    /**
     * Pada wajah nyata, landmark kelopak MediaPipe bisa menutup penuh sehingga 6 titik mata menjadi satu garis
     * (EAR ≈ 0). Versi lama membuang EAR < 0,05 sebagai "tidak masuk akal", sehingga mata terpejam dicatat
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

    // ===================== Mulai manual + hitung mundur =====================

    private val manualCfg = DrowsyConfig(manualStart = true)

    /** Satu frame wajah sintetis; pitch dalam derajat, open 1 = terbuka, 0 = terpejam. */
    private fun frame(face: SyntheticFace, m: SyntheticFace.Mount, pitch: Double = 0.0, open: Double = 1.0) =
        pts(face.render(m, SyntheticFace.head(pitch, 0.0, 0.0), open))

    /**
     * Tombol ditekan pada t0 sambil MENUNDUK 25° melihat layar; kepala kembali lurus 0,3 s setelah hitung mundur
     * selesai (lebih lambat dari seharusnya, untuk menguji pembuangan awal langkah 1). Mata dipejam setelah langkah 1.
     * Mengembalikan waktu saat fase RUNNING tercapai.
     */
    private fun runManualCalibration(eng: DrowsinessEngine, face: SyntheticFace, m: SyntheticFace.Mount, t0: Long,
                                     quick: Boolean = false): Long {
        var t = t0
        eng.startCountdown(t, quick)
        var closedSince = -1L
        while (eng.phase != DrowsinessEngine.Phase.RUNNING) {
            assertTrue("kalibrasi tidak selesai (fase ${eng.phase})", t - t0 < 15000)
            val sinceStart = t - t0
            val pitch = if (sinceStart < eng.cfg.countdownMs + 300) 25.0 else 0.0
            if (eng.phase == DrowsinessEngine.Phase.CALIBRATING_CLOSED && closedSince < 0) closedSince = t
            val open = if (closedSince >= 0) 0.0 else 1.0
            eng.update(t, frame(face, m, pitch, open))
            t += 66
        }
        return t
    }

    @Test
    fun manualModeIgnoresFramesUntilButtonPressed() {
        val face = SyntheticFace(40, 0.6)
        val m = SyntheticFace.Mount(0.0, 30.0, 0.0)
        val eng = DrowsinessEngine(manualCfg)
        var t = 0L
        while (t <= 8000) {
            // wajah terlihat, bahkan menunduk dan terpejam: tidak boleh ada kalibrasi atau alarm sebelum tombol
            val r = eng.update(t, frame(face, m, if (t > 4000) 30.0 else 0.0, if (t > 6000) 0.0 else 1.0))
            assertEquals(DrowsinessEngine.Phase.IDLE, r.phase)
            assertTrue(!r.alarm)
            t += 66
        }
    }

    @Test
    fun countdownShowsThreeTwoOneThenCalibratesAndDetects() {
        val face = SyntheticFace(41, 0.6)
        val m = SyntheticFace.Mount(0.0, 30.0, 0.0)
        val eng = DrowsinessEngine(manualCfg)
        var t = 1000L
        eng.startCountdown(t, quick = false)
        val seen = LinkedHashSet<Int>()
        while (t < 1000L + eng.cfg.countdownMs) {
            val r = eng.update(t, frame(face, m))
            assertEquals(DrowsinessEngine.Phase.COUNTDOWN, r.phase)
            seen.add(r.countdownSec)
            t += 66
        }
        assertEquals(listOf(3, 2, 1), seen.toList())
        val r = eng.update(t, frame(face, m))
        assertEquals(DrowsinessEngine.Phase.CALIBRATING, r.phase)

        val eng2 = DrowsinessEngine(manualCfg)
        t = runManualCalibration(eng2, face, m, 0L)
        assertTrue("langkah mata terpejam harus berhasil", !eng2.eye.closedRatio.isNaN())
        var nodHit = false
        var falseAlarm = false
        val tn = t
        while (t - tn <= 9000) {
            val sec = (t - tn) / 1000.0
            val pitch = if (sec >= 3 && sec < 6) 30.0 else 0.0
            val rr = eng2.update(t, frame(face, m, pitch))
            if (rr.alarmNod && sec >= 3 && sec < 7.5) nodHit = true
            if (rr.alarm && sec < 3) falseAlarm = true
            t += 66
        }
        assertTrue("menunduk tidak terdeteksi setelah kalibrasi manual", nodHit)
        assertTrue("alarm palsu saat kepala lurus", !falseAlarm)
    }

    /**
     * Kepala masih menunduk 25° selama 0,3 s pertama langkah 1 (pengguna terlambat kembali menatap jalan).
     * Catatan jujur: di simulasi, median/P70 kalibrasi sudah kebal terhadap beberapa frame awal ini; dengan atau tanpa
     * pembuangan 500 ms, Δ kepala lurus berbeda < 1°. calibSettleMs adalah margin tambahan, bukan penyelamat utama.
     */
    @Test
    fun headStillDownRightAfterCountdownDoesNotShiftBaseline() {
        val face = SyntheticFace(42, 0.6)
        val m = SyntheticFace.Mount(0.0, 30.0, 0.0)
        val eng = DrowsinessEngine(manualCfg)
        var t = runManualCalibration(eng, face, m, 0L)
        var r = eng.update(t, frame(face, m))
        repeat(15) { t += 66; r = eng.update(t, frame(face, m)) }
        assertTrue("kepala lurus terbaca Δ ${r.deltaPitch}°", kotlin.math.abs(r.deltaPitch!!) < 3.0)
    }

    @Test
    fun countdownWithoutFaceGoesBackToIdleWithNotice() {
        val eng = DrowsinessEngine(manualCfg)
        var t = 0L
        eng.startCountdown(t, quick = false)
        while (t <= eng.cfg.countdownMs + 500) { eng.update(t, null); t += 66 }
        assertEquals(DrowsinessEngine.Phase.IDLE, eng.phase)
        assertTrue(eng.consumeNotice()!!.contains("Wajah tidak terlihat"))
        assertEquals(null, eng.consumeNotice()) // pesan hanya sekali
    }

    @Test
    fun faceLostDuringCalibrationGoesBackToIdle() {
        val face = SyntheticFace(43, 0.6)
        val m = SyntheticFace.Mount(0.0, 30.0, 0.0)
        val eng = DrowsinessEngine(manualCfg)
        var t = 0L
        eng.startCountdown(t, quick = false)
        while (t <= eng.cfg.countdownMs + 1500) { eng.update(t, frame(face, m)); t += 66 }
        assertEquals(DrowsinessEngine.Phase.CALIBRATING, eng.phase)
        repeat(30) { eng.update(t, null); t += 66 } // wajah hilang 2 s
        assertEquals(DrowsinessEngine.Phase.IDLE, eng.phase)
        assertTrue(eng.consumeNotice() != null)
        repeat(30) { eng.update(t, frame(face, m)); t += 66 } // wajah kembali: TIDAK mulai sendiri
        assertEquals(DrowsinessEngine.Phase.IDLE, eng.phase)
    }

    @Test
    fun cancelDuringRecalibrationCountdownKeepsOldCalibration() {
        val face = SyntheticFace(44, 0.6)
        val m = SyntheticFace.Mount(0.0, 30.0, 0.0)
        val eng = DrowsinessEngine(manualCfg)
        var t = runManualCalibration(eng, face, m, 0L)
        val enter = eng.eye.enterThr
        assertTrue(eng.startCountdown(t, quick = true))
        repeat(10) { val r = eng.update(t, frame(face, m)); assertTrue(r.quickCalibration); t += 66 }
        eng.cancelCountdown()
        assertEquals(DrowsinessEngine.Phase.RUNNING, eng.phase)
        assertEquals(enter, eng.eye.enterThr, 1e-12)
        var nodHit = false
        val tn = t
        while (t - tn <= 4000) {
            if (eng.update(t, frame(face, m, 30.0)).alarmNod) nodHit = true
            t += 66
        }
        assertTrue("setelah Batal, deteksi dengan kalibrasi lama harus tetap jalan", nodHit)
    }

    @Test
    fun quickRecalibrationViaCountdownSkipsClosedStep() {
        val face = SyntheticFace(45, 0.6)
        val eng = DrowsinessEngine(manualCfg)
        var t = runManualCalibration(eng, face, SyntheticFace.Mount(0.0, 30.0, 0.0), 0L)
        val c = eng.eye.closedRatio
        var sawClosed = false
        val after = SyntheticFace.Mount(40.0, 25.0, 15.0)
        eng.startCountdown(t, quick = true)
        val tq = t
        while (eng.phase != DrowsinessEngine.Phase.RUNNING) {
            assertTrue(t - tq < 12000)
            if (eng.update(t, frame(face, after)).phase == DrowsinessEngine.Phase.CALIBRATING_CLOSED) sawClosed = true
            t += 66
        }
        assertTrue("kalibrasi cepat tidak boleh meminta mata terpejam", !sawClosed)
        assertEquals(c, eng.eye.closedRatio, 1e-12)
    }

    @Test
    fun recordedButtonPressesReplayToSamePhases() {
        // Rekam sesi "HP": layar awal, tombol, kalibrasi, menunduk, lalu Kalib. cepat yang dibatalkan.
        val dir = java.nio.file.Files.createTempDirectory("lm").toFile()
        val logger = DiagnosticsLogger(dir, "uji", enableCsv = false, enableLandmarks = true)
        val face = SyntheticFace(46, 0.6)
        val m = SyntheticFace.Mount(0.0, 30.0, 0.0)
        val live = DrowsinessEngine(manualCfg)
        val livePhases = ArrayList<DrowsinessEngine.Phase>()
        var closedSince = -1L
        var t = 0L
        while (t <= 22000) {
            when (t) {
                1980L -> { logger.event(t, "START_FULL"); live.startCountdown(t, false) }
                18018L -> { logger.event(t, "START_QUICK"); live.startCountdown(t, true) }
                19008L -> { logger.event(t, "CANCEL"); live.cancelCountdown() }
            }
            if (live.phase == DrowsinessEngine.Phase.CALIBRATING_CLOSED && closedSince < 0) closedSince = t
            val open = if (closedSince >= 0 && t - closedSince < 2600) 0.0 else 1.0
            val pitch = if (t in 13000L..16500L) 30.0 else 0.0
            val fp = frame(face, m, pitch, open)
            val r = live.update(t, fp)
            logger.record(t, 0.0, 1.0, fp, 10L, r)
            livePhases.add(r.phase)
            t += 66
        }
        logger.close()
        val rec = readLandmarkLog(dir.listFiles()!!.first { it.name.startsWith("lm_") })
        assertEquals(listOf("START_FULL", "START_QUICK", "CANCEL"), rec.events.map { it.second })

        val replay = DrowsinessEngine(manualCfg)
        var ev = 0
        val replayPhases = ArrayList<DrowsinessEngine.Phase>()
        for ((i, f) in rec.frames.withIndex()) {
            while (ev < rec.events.size && rec.events[ev].first == i) {
                when (rec.events[ev].second) {
                    "START_FULL" -> replay.startCountdown(f.first, false)
                    "START_QUICK" -> replay.startCountdown(f.first, true)
                    "CANCEL" -> replay.cancelCountdown()
                }
                ev++
            }
            replayPhases.add(replay.update(f.first, f.second).phase)
        }
        assertEquals(livePhases, replayPhases)
        assertTrue(livePhases.contains(DrowsinessEngine.Phase.RUNNING))
        dir.deleteRecursively()
    }

    // ===================== Teks layar =====================

    @Test
    fun statusTextMatchesPhaseAndAlarm() {
        val face = SyntheticFace(47, 0.6)
        val m = SyntheticFace.Mount(0.0, 30.0, 0.0)
        val eng = DrowsinessEngine(manualCfg)
        var t = runManualCalibration(eng, face, m, 0L)
        var r = eng.update(t, frame(face, m))
        assertEquals("Aman", StatusText.status(r))
        assertEquals(0x992E7D32.toInt(), StatusText.color(r)) // hijau transparan, sama dengan Color.argb(153, 46, 125, 50)
        val tn = t
        while (t - tn <= 3000) { t += 66; r = eng.update(t, frame(face, m, 30.0)) }
        assertEquals("BAHAYA: MENUNDUK", StatusText.status(r))
        assertEquals(0xE6C62828.toInt(), StatusText.color(r))
        val d = StatusText.detail(r, eng, 120.0, 1.0, usingGpu = true, vizOn = false, diag = "FPS 15")
        assertTrue(d.lines().size == 5 && d.contains("GPU") && d.endsWith("FPS 15"))
    }

    // ===================== Stabilitas: histeresis gerbang mata jauh =====================

    /** Persentase frame dengan KEDUA mata terukur, ponsel di sekitar batas mata jauh dan kepala bergoyang kecil. */
    private fun bothEyesMeasured(hystDeg: Double, mountAz: Double): Double {
        val face = SyntheticFace(48, 0.6)
        val m = SyntheticFace.Mount(mountAz, 30.0, 0.0)
        val eng = DrowsinessEngine(DrowsyConfig(viewGate = ViewGate(farEyeHystDeg = hystDeg)))
        var t = runFullCalibration(eng, face, m, 0L)
        val rnd = Random(5)
        var both = 0
        var n = 0
        repeat(300) {
            val yaw = (rnd.nextDouble() * 2 - 1) * 4.0 // goyangan ±4°, seperti tangan/stang
            val r = eng.update(t, pts(face.render(m, SyntheticFace.head(0.0, yaw, 0.0), 1.0)))
            if (r.earRight != null && r.earLeft != null) both++
            n++
            t += 66
        }
        return 100.0 * both / n
    }

    @Test
    fun farEyeHysteresisStopsEyeFlickerNearThreshold() {
        // Mount sintetis ±33° -> posisi kamera terukur ±28–29° saat kalibrasi (tepat di bawah batas 30°); goyangan
        // kepala ±4° membuatnya melintasi batas bolak-balik, seperti rekaman HP pada az ≈ -28°.
        for (az in listOf(33.0, -33.0)) {
            val off = bothEyesMeasured(0.0, az)
            val on = bothEyesMeasured(5.0, az)
            assertTrue("az $az: tanpa histeresis kedua mata $off%, seharusnya berkedip (< 90%)", off < 90.0)
            assertTrue("az $az: dengan histeresis kedua mata $on%, seharusnya stabil (> 97%)", on > 97.0)
        }
        // Jauh di luar batas: mata jauh tetap dilepas walau ada histeresis
        assertTrue(bothEyesMeasured(5.0, 50.0) < 5.0)
    }

    // ===================== Tampilan, sensor gerak, mode uji =====================

    @Test
    fun heldValueBridgesShortGapsOnly() {
        val h = HeldValue(500)
        assertEquals(0.8, h.update(0, 0.8)!!, 0.0)
        assertEquals(0.8, h.update(100, null)!!, 0.0)   // celah 1 frame: tetap tampil
        assertEquals(0.8, h.update(500, null)!!, 0.0)
        assertEquals(null, h.update(600, null))          // lewat 0,5 s: kosong
        assertEquals(null, h.update(700, null))
        assertEquals(0.5, h.update(800, 0.5)!!, 0.0)
    }

    @Test
    fun motionStatsGivesRmsAndRemovesGravity() {
        val m = MotionStats()
        repeat(200) { m.addGyro(0.0, 0.0, 1.0) }           // 1 rad/s
        repeat(400) { m.addAccel(0.0, 0.0, 9.81) }         // diam: hanya gravitasi
        var s = m.take()
        assertEquals(Math.toDegrees(1.0), s.gyroDps, 1e-9)
        assertTrue("diam terbaca ${s.accMs2} m/s²", s.accMs2 < 0.01)
        // getaran sinus 2 m/s² amplitudo, 25 Hz, dicuplik 200 Hz: RMS ≈ 2/√2
        for (i in 0 until 2000) m.addAccel(0.0, 0.0, 9.81 + 2.0 * Math.sin(2 * Math.PI * 25 * i / 200.0))
        s = m.take()
        assertEquals(2.0 / Math.sqrt(2.0), s.accMs2, 0.1)
        assertTrue(m.take().gyroDps.isNaN())                // akumulator dikosongkan
    }

    @Test
    fun testScriptHasBalancedRandomizedEvents() {
        val a = TestScript.build(seed = 1, reps = 4)
        val b = TestScript.build(seed = 2, reps = 4)
        for (s in listOf(a, b)) {
            assertEquals(4, s.count { it.kind == TestKind.EYE })
            assertEquals(4, s.count { it.kind == TestKind.NOD })
            assertEquals(4, s.count { it.kind == TestKind.GLANCE })
            for (i in 1 until s.size) assertEquals(s[i - 1].endMs, s[i].startMs) // tanpa celah
            assertTrue("durasi ${s.last().endMs} ms", s.last().endMs in 140_000L..200_000L)
            // kejadian tidak pernah berurutan langsung: selalu dipisah jeda normal
            for (i in 1 until s.size) assertTrue(s[i].kind == TestKind.NORMAL || s[i - 1].kind == TestKind.NORMAL)
        }
        assertTrue("urutan harus diacak", a.map { it.kind } != b.map { it.kind })
    }

    @Test
    fun testRunnerCuesLabelsAndScoresAlarms() {
        val steps = TestScript.build(seed = 3, reps = 2)
        val cues = ArrayList<String>()
        val run = TestRunner(steps) { cues.add(it) }
        val t0 = 50_000L
        run.start(t0)
        var t = t0
        // Sistem "sempurna": alarm 1 s setelah kejadian positif dimulai, sampai 0,5 s setelah selesai; tidak saat lirik.
        while (run.update(t, alarmEye = isOn(steps, t - t0, TestKind.EYE), alarmNod = isOn(steps, t - t0, TestKind.NOD))) t += 66
        assertTrue(run.finished)
        assertEquals("Uji dimulai. Tatap jalan.", cues.first())
        assertEquals("Uji selesai", cues.last())
        assertEquals(2, cues.count { it == "Pejamkan mata" })
        assertEquals(2, cues.count { it == "Buka mata" })
        val labels = run.labels(zeroMs = 40_000L)
        assertEquals(6, labels.size)
        val eye0 = steps.first { it.kind == TestKind.EYE }
        assertEquals(t0 + eye0.startMs - 40_000L, labels.first { it.kind == "EYE" }.startMs)
        val e = run.summary()
        assertEquals(2, e.eyeHit); assertEquals(2, e.eyeTotal)
        assertEquals(2, e.nodHit); assertEquals(2, e.nodTotal)
        assertEquals(0, e.negFalse); assertEquals(2, e.negTotal)
        assertEquals(0L, e.falseAlarmMs)
        assertTrue(e.eyeLatencyMs.all { it in 900L..1200L })
    }

    private fun isOn(steps: List<TestStep>, rel: Long, kind: TestKind) =
        steps.any { it.kind == kind && rel >= it.startMs + 1000 && rel <= it.endMs + 500 }

    @Test
    fun evaluatorCountsGlanceAlarmsAsFalse() {
        val labels = listOf(EventLabel(10_000, 13_000, "EYE"), EventLabel(30_000, 31_500, "NEG"))
        val samples = (0..600).map { i ->
            val t = i * 100L
            AlarmSample(t, eye = false, nod = t in 30_500L..31_000L) // alarm hanya saat lirik
        }
        val e = EventEvaluator.evaluate(labels, samples)
        assertEquals(0, e.eyeHit)
        assertEquals(1, e.negFalse)
        assertEquals(600L, e.falseAlarmMs) // 6 frame beralarm (30,5–31,0 s) × selang 100 ms
    }

    @Test
    fun landmarkReaderSkipsTruncatedLastLine() {
        val f = java.io.File.createTempFile("lm_", ".csv")
        val n = 3 * FaceIdx.USED.size
        val full = (0 until n).joinToString(",") { "1.00" }
        f.writeText("#USED=" + FaceIdx.USED.joinToString(" ") + "\n#EV,100,START_FULL\n100,1,$full\n166,0\n233,1,1.00,2.00\n")
        val rec = readLandmarkLog(f)
        assertEquals(2, rec.frames.size)
        assertEquals(1, rec.skipped)
        assertEquals(listOf(0 to "START_FULL"), rec.events)
        f.delete()
    }

    @Test
    fun loggerWritesLabelsRelativeToFirstFrame() {
        val dir = java.nio.file.Files.createTempDirectory("lab").toFile()
        val logger = DiagnosticsLogger(dir, "uji", enableCsv = true, enableLandmarks = true)
        val eng = DrowsinessEngine()
        logger.record(5_000L, 100.0, 1.0, null, 10L, eng.update(5_000L, null), motion = MotionSample(12.0, 0.5), testStep = "EYE")
        assertEquals(5_000L, logger.firstTMs)
        assertEquals(null, logger.writeLabels(listOf(EventLabel(1_000, 4_000, "EYE")), "catatan"))
        logger.close()
        val lab = java.io.File(dir, "labels_${logger.baseName}.txt")
        assertEquals(listOf(EventLabel(1_000, 4_000, "EYE")).map { it.toLine() }, readLabels(lab).map { it.toLine() })
        val csv = java.io.File(dir, "log_${logger.baseName}.csv").readLines()
        assertTrue(csv[0].endsWith(",gyroDps,accMs2,uji,eyeBlinkLeft,eyeBlinkRight,eyeLookDownLeft,eyeLookDownRight,phonePitch,phoneRoll"))
        assertTrue(csv[1].endsWith(",12.0,0.50,EYE,,,,,,"))   // blendshape & kemiringan kosong bila tidak ada
        assertEquals(csv[0].split(',').size, csv[1].split(',').size)
        dir.deleteRecursively()
    }

    // ===================== Perubahan 23 November =====================

    @Test
    fun extendedScheduleAddsPhoneAndMirrorAndStandardIsUnchanged() {
        val std = TestScript.build(seed = 7, reps = 4)
        val std2 = TestScript.build(seed = 7, reps = 4, extended = false)
        assertEquals(std.map { it.kind to it.startMs }, std2.map { it.kind to it.startMs }) // standar tidak berubah
        assertEquals(0, std.count { it.kind == TestKind.PHONE || it.kind == TestKind.MIRROR })
        val ext = TestScript.build(seed = 7, reps = 4, extended = true)
        for (k in listOf(TestKind.EYE, TestKind.NOD, TestKind.GLANCE, TestKind.PHONE, TestKind.MIRROR))
            assertEquals(4, ext.count { it.kind == k })
        assertTrue("durasi ${ext.last().endMs} ms", ext.last().endMs in 220_000L..300_000L)
        for (i in 1 until ext.size) assertTrue(ext[i].kind == TestKind.NORMAL || ext[i - 1].kind == TestKind.NORMAL)
    }

    @Test
    fun negativeSubtypesRoundTripAndAreReportedSeparately() {
        val labels = listOf(
            EventLabel(1_000, 4_000, "EYE"), EventLabel(10_000, 11_500, "NEG"),
            EventLabel(20_000, 23_000, "NEG", "PHONE"), EventLabel(30_000, 32_000, "NEG", "MIRROR")
        )
        val f = java.io.File.createTempFile("labels_", ".txt")
        f.writeText(labels.joinToString("\n") { it.toLine() })
        assertEquals("20.000,23.000,NEG,PHONE", labels[2].toLine())
        assertEquals(labels.map { it.kind + it.sub }, readLabels(f).map { it.kind + it.sub })
        f.delete()
        // alarm hanya saat PHONE
        val samples = (0..400).map { val t = it * 100L; AlarmSample(t, t in 20_500L..22_000L, false) }
        val e = EventEvaluator.evaluate(labels, samples)
        assertEquals(1, e.negFalse); assertEquals(3, e.negTotal)
        assertEquals(listOf(Triple("", 0, 1), Triple("MIRROR", 0, 1), Triple("PHONE", 1, 1)), e.negBySub)
        assertTrue(e.text(), e.text().contains("ponsel 1/1"))
        // tanpa subjenis: teks sama seperti versi lama
        assertTrue(EventEvaluator.evaluate(labels.take(2), samples).text().contains("lirik memicu alarm 0/1"))
    }

    @Test
    fun oldRecordingWithoutIrisIsStillReadableAndCalibNoteIsSeparated() {
        val oldUsed = FaceIdx.REQUIRED
        val f = java.io.File.createTempFile("lm_", ".csv")
        val vals = (0 until 3 * oldUsed.size).joinToString(",") { "%.2f".format(java.util.Locale.US, it.toDouble()) }
        f.writeText("#USED=" + oldUsed.joinToString(" ") + "\n#EV,100,START_FULL\n100,1,$vals\n#EV,166,CALIB,enter=0.600,exit=0.680\n166,0\n")
        val rec = readLandmarkLog(f)
        assertEquals(listOf(0 to "START_FULL"), rec.events)
        assertEquals(listOf(1 to "CALIB,enter=0.600,exit=0.680"), rec.notes)
        val p = rec.frames[0].second!!
        val k = oldUsed.indexOf(FaceIdx.OUTER_RIGHT)
        assertEquals(3.0 * k, p.x(FaceIdx.OUTER_RIGHT), 1e-9)       // dipetakan per indeks
        assertTrue(p.x(468).isNaN())                                   // iris tidak ada di rekaman lama
        f.delete()
    }

    @Test
    fun motionGateIsOffByDefaultAndInvalidatesEyeVotesWhenOn() {
        val face = SyntheticFace(); val m = SyntheticFace.Mount(0.0, 0.0, 0.0)
        fun run(cfg: DrowsyConfig, gyro: Double): Boolean {
            val eng = DrowsinessEngine(cfg)
            var t = 0L; var alarm = false
            while (t < 9000) {
                val open = if (eng.phase == DrowsinessEngine.Phase.RUNNING && t > 6000) 0.0 else 1.0
                val r = eng.update(t, frame(face, m, 0.0, open), gyro)
                if (r.alarmEye) alarm = true
                t += 66
            }
            return alarm
        }
        val base = DrowsyConfig(twoPointCalib = false)
        assertTrue(run(base, 500.0))                                    // bawaan: getaran tidak berpengaruh
        assertTrue(run(base.copy(motionGateDps = 600.0), 500.0))        // di bawah ambang: tetap alarm
        assertFalse(run(base.copy(motionGateDps = 60.0), 500.0))        // di atas ambang: mata tidak dinilai
    }

    @Test
    fun analysisStatisticsMatchReferenceValues() {
        val (lo, hi) = AnalysisMain.wilson(16, 16)
        assertEquals(0.806, lo, 0.001); assertEquals(1.0, hi, 1e-9)       // Wilson 95% untuk 16/16
        val (lo2, hi2) = AnalysisMain.wilson(10, 16)
        assertEquals(0.386, lo2, 0.001); assertEquals(0.815, hi2, 0.001)
        assertEquals(0.25, AnalysisMain.mcnemarExact(3, 0), 1e-9)         // 2 · (1/2)^3
        assertEquals(0.125, AnalysisMain.mcnemarExact(0, 4), 1e-9)        // 2 · (1/2)^4
        assertEquals(1.0, AnalysisMain.mcnemarExact(2, 2), 1e-9)
        assertEquals(1.0, AnalysisMain.mcnemarExact(0, 0), 1e-9)
    }

    @Test
    fun calibInfoReportsThresholds() {
        val face = SyntheticFace(); val m = SyntheticFace.Mount(0.0, 0.0, 0.0)
        val eng = DrowsinessEngine(DrowsyConfig(twoPointCalib = false))
        var t = 0L
        while (eng.phase != DrowsinessEngine.Phase.RUNNING && t < 20000) { eng.update(t, frame(face, m)); t += 66 }
        val info = eng.calibInfo()
        assertTrue(info, info.startsWith(String.format(java.util.Locale.US, "enter=%.3f,exit=%.3f,", eng.eye.enterThr, eng.eye.exitThr)))
        assertTrue(info, info.contains("nodEnter=20.0") && info.contains("quick=0"))
        assertFalse(info, info.contains(" "))
    }
}
