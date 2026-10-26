package com.example.drowsinessdetectionapp

import java.util.Locale
import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Simulasi JVM untuk logika deteksi (tanpa HP). Jalankan lewat ReportTest.simulasi() di Android Studio;
 * keluaran acuan tersimpan di src/test/resources/hasil_simulasi.txt.
 *  T0  uji kebenaran (Procrustes, tanda pitch, invariansi EAR tanpa derau)
 *  E1  galat sudut menunduk: HEAD_RELATIVE vs EULER_OFFSET, pada berbagai posisi kamera + kepala menoleh/miring
 *  E2  klasifikasi mata per frame: DEROTATED vs RAW_2D vs DYNAMIC_THRESHOLD (paper ke-6, diberi kalibrasi 2 titik)
 *  E3  skenario berkendara utuh lewat DrowsinessEngine (alarm benar vs alarm palsu)
 */
fun main() {
    val l = Locale.US
    t0()
    e1(l)
    e2(l)
    e3(l)
}

private val MOUNTS = listOf(
    SyntheticFace.Mount(0.0, 0.0, 0.0),     // frontal (asumsi paper-paper acuan)
    SyntheticFace.Mount(0.0, 30.0, 0.0),    // holder di stang, tengah, di bawah wajah
    SyntheticFace.Mount(30.0, 30.0, 0.0),   // holder kanan/kiri stang
    SyntheticFace.Mount(40.0, 25.0, 15.0),  // samping + ponsel miring
    SyntheticFace.Mount(-35.0, 35.0, -10.0),
    SyntheticFace.Mount(55.0, 35.0, 20.0)   // ekstrem
)

private fun pts(arr: FloatArray) = FacePoints.fromNormalized(arr, 480, 640)

private fun calibrate(face: SyntheticFace, m: SyntheticFace.Mount, n: Int = 60): NeutralModel =
    NeutralModel.build((0 until n).map { pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), 1.0)) })

private fun t0() {
    println("=== T0 Uji kebenaran ===")
    // Procrustes memulihkan rotasi acak
    val rnd = Random(1)
    var worst = 0.0
    repeat(200) {
        val r = SyntheticFace.head(rnd.nextGaussian() * 30, rnd.nextGaussian() * 30, rnd.nextGaussian() * 30)
        val a = DoubleArray(30) { rnd.nextGaussian() * 50 }
        val c = DoubleArray(3); for (i in a.indices) c[i % 3] += a[i] / 10; for (i in a.indices) a[i] -= c[i % 3]
        val b = Geo.rotatePoints(r, a)
        val est = Geo.procrustes(a, b)
        for (i in 0..8) worst = maxOf(worst, abs(est[i] - r[i]))
    }
    println("  Procrustes: galat elemen matriks maks = %.2e (harus ~0)".format(worst))

    val face = SyntheticFace(3)
    for (m in listOf(MOUNTS[0], MOUNTS[3])) {
        // tanpa derau
        val nm = NeutralModel.build((0 until 5).map {
            pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), 1.0, xyNoisePx = 0.0, zNoisePx = 0.0))
        })
        val nodState = nm.evaluate(pts(face.render(m, SyntheticFace.head(20.0, 0.0, 0.0), 1.0, xyNoisePx = 0.0, zNoisePx = 0.0)))
        val e0 = nm.evaluate(pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), 1.0, xyNoisePx = 0.0, zNoisePx = 0.0)))
        val e1 = nm.evaluate(pts(face.render(m, SyntheticFace.head(15.0, 25.0, 8.0), 1.0, xyNoisePx = 0.0, zNoisePx = 0.0)))
        println(
            "  %-22s menunduk 20° terbaca pitch=%.1f | EAR kanan kepala netral %.3f vs kepala (p15,y25,r8) %.3f | 2D %.3f vs %.3f | view az %.0f el %.0f".format(
                m.toString(), nodState.pitch, e0.earRightHead, e1.earRightHead, e0.earRight2d, e1.earRight2d, e0.viewAz, e0.viewEl
            )
        )
    }
}

private fun e1(l: Locale) {
    println("\n=== E1 Galat sudut menunduk (derau xy 1 px, z 3 px; 150 percobaan per kondisi) ===")
    println("posisi kamera            | tanpa menunduk, kepala menoleh ±15–25° & miring ±8°: RMS pitch palsu | menunduk 20° + menoleh: bias / RMS")
    println("                         |   HEAD_RELATIVE      EULER_OFFSET                                  |   HEAD_RELATIVE        EULER_OFFSET")
    val face = SyntheticFace(11)
    val rnd = Random(5)
    for (m in MOUNTS) {
        val nm = calibrate(face, m)
        val r0 = ArrayList<Double>(); val o0 = ArrayList<Double>()
        val r1 = ArrayList<Double>(); val o1 = ArrayList<Double>()
        repeat(150) {
            val yaw = (if (rnd.nextBoolean()) 1 else -1) * (15 + 10 * rnd.nextDouble())
            val roll = (rnd.nextDouble() * 2 - 1) * 8
            for ((th, rr, oo) in listOf(Triple(0.0, r0, o0), Triple(20.0, r1, o1))) {
                val s = nm.evaluate(pts(face.render(m, SyntheticFace.head(th, yaw, roll), 1.0)))
                rr.add(s.pitch - th); oo.add(s.camPitchOffset - th)
            }
        }
        println(
            String.format(
                l, "%-24s |   %5.1f°             %5.1f°                                         |   %+5.1f / %4.1f°        %+5.1f / %4.1f°",
                m.toString(), rms(r0), rms(o0), r1.average(), rms(r1), o1.average(), rms(o1)
            )
        )
    }
}

private fun e2(l: Locale) {
    for (res in listOf(0.45, 0.65)) e2(l, res)
}

/**
 * Semua metode memakai kalibrasi DUA TITIK yang sama (mata buka lalu tutup, posisi netral), sehingga yang
 * dibandingkan murni cara menangani pose: kompensasi geometris (usulan) vs ambang linier (paper ke-6) vs tanpa koreksi.
 */
private fun e2(l: Locale, residual: Double) {
    println("\n=== E2 Klasifikasi mata per frame (tanpa jendela waktu); bukaan sisa saat 'tertutup' = %.0f%% ===".format(residual * 100))
    println("Kalibrasi 2 titik untuk SEMUA metode. Gerak kepala acak: yaw ±25°, pitch −10..+20° (melirik spidometer), roll ±8°.")
    println("salah-tutup = mata TERBUKA dibaca tertutup; lolos = mata TERTUTUP dibaca terbuka; tak-terukur = mata ditolak gerbang sudut.")
    println("posisi kamera            | POSE_COMPENSATED (usulan)       | RAW_2D static (baseline)        | DYNAMIC_THRESHOLD (paper ke-6)  | DEROTATED_3D (varian)")
    println("                         | salah-tutup  lolos  tak-terukur | salah-tutup  lolos  tak-terukur | salah-tutup  lolos  tak-terukur | salah-tutup  lolos  tak-terukur")
    val face = SyntheticFace(21, residual)
    val rnd = Random(9)
    val cfg = DrowsyConfig()
    for (m in MOUNTS) {
        val nm = calibrate(face, m)
        val cO = (0 until 60).map { nm.evaluate(pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), 1.0))) }
        val cC = (0 until 60).map { nm.evaluate(pts(face.render(m, SyntheticFace.head(0.0, 0.0, 0.0), 0.0))) }
        // ambang dua titik per metode: titik tengah median buka & median tutup
        fun mid(sel: (HeadState) -> List<Double>): Double {
            val o = cO.flatMap(sel).filter { !it.isNaN() }
            val c = cC.flatMap(sel).filter { !it.isNaN() }
            return if (o.isEmpty() || c.isEmpty()) Double.NaN else (percentile(o, 50.0) + percentile(c, 50.0)) / 2
        }
        val tComp = mid { listOf(it.earRightComp, it.earLeftComp) }
        val t2d = mid { listOf(it.earRight2d, it.earLeft2d) }
        val tHead = mid { listOf(it.earRightHead, it.earLeftHead) }

        val stat = Array(4) { IntArray(5) }
        repeat(400) {
            val pitch = -10 + 30 * rnd.nextDouble()
            val yaw = (rnd.nextDouble() * 2 - 1) * 25
            val roll = (rnd.nextDouble() * 2 - 1) * 8
            for (closed in listOf(false, true)) {
                val s = nm.evaluate(pts(face.render(m, SyntheticFace.head(pitch, yaw, roll), if (closed) 0.0 else 1.0)))
                val okRel = abs(s.yaw) <= cfg.eyeMaxRelYawDeg
                val okOff = abs(s.camYawOffset) <= cfg.eyeMaxAbsYawDeg
                val cv = listOf(s.earRightComp, s.earLeftComp).filter { !it.isNaN() }
                tally(stat[0], closed, if (okRel && cv.isNotEmpty() && !tComp.isNaN()) cv.average() < tComp else null)
                val rv = listOf(s.earRight2d, s.earLeft2d).average()
                tally(stat[1], closed, if (okOff) rv < t2d else null)
                val td = t2d - (cfg.dynAlphaYaw * abs(s.camYawOffset) + cfg.dynBetaPitch * abs(s.camPitchOffset) +
                    cfg.dynGammaRoll * abs(s.camRollOffset))
                tally(stat[2], closed, if (okOff) rv < td else null)
                val dv = listOf(s.earRightHead, s.earLeftHead).filter { !it.isNaN() }
                tally(stat[3], closed, if (okRel && dv.isNotEmpty() && !tHead.isNaN()) dv.average() < tHead else null)
            }
        }
        val cells = stat.joinToString("|") {
            String.format(l, "   %5.1f%%   %5.1f%%    %5.1f%%    ", 100.0 * it[0] / maxOf(1, it[1]), 100.0 * it[2] / maxOf(1, it[3]), 100.0 * it[4] / 800)
        }
        println(String.format(l, "%-24s |%s", m.toString(), cells))
    }
}

/** stat = [salahTutup, nTerbukaTerukur, lolos, nTertutupTerukur, takTerukur]; decision null = tidak terukur. */
private fun tally(stat: IntArray, closed: Boolean, decisionClosed: Boolean?) {
    if (decisionClosed == null) { stat[4]++; return }
    if (closed) { stat[3]++; if (!decisionClosed) stat[2]++ } else { stat[1]++; if (decisionClosed) stat[0]++ }
}

private fun e3(l: Locale) {
    println("\n=== E3 Skenario berkendara utuh via DrowsinessEngine (15 fps, derau xy 1 px, z 3 px, bukaan sisa tertutup 60%) ===")
    println("Kalibrasi 0–4 s mata buka, 4–6,5 s mata tutup (2 titik). Lalu: kedip tiap ~4 s; cek spion yaw 40° (15–16,5 s);")
    println("lirik spidometer pitch +18° mata TERBUKA 2,5 s (22–24,5 s); MICROSLEEP mata tertutup 30–32,5 s; MENUNDUK 30° 40–43 s.")
    val modes = listOf(
        "usulan HEAD_RELATIVE+POSE_COMPENSATED" to DrowsyConfig(),
        "baseline EULER_OFFSET+RAW_2D" to DrowsyConfig(poseMode = PoseMode.EULER_OFFSET, eyeMode = EyeMode.RAW_2D),
        "paper-6 EULER_OFFSET+DYNAMIC" to DrowsyConfig(poseMode = PoseMode.EULER_OFFSET, eyeMode = EyeMode.DYNAMIC_THRESHOLD)
    )
    for (m in listOf(MOUNTS[0], MOUNTS[1], MOUNTS[3], MOUNTS[4], MOUNTS[5])) {
        println("\nPosisi kamera: $m")
        for ((name, cfg) in modes) {
            var totFalseEye = 0.0; var totFalseNod = 0.0; var hitEye = 0; var hitNod = 0
            val runs = 10
            var example = ""
            for (run in 0 until runs) {
                val face = SyntheticFace(33L + run, 0.60)
                val rnd = Random(77L + run)
                val eng = DrowsinessEngine(cfg)
                var t = 0L
                val eyeAlarm = ArrayList<Long>(); val nodAlarm = ArrayList<Long>()
                var nextBlink = 8000L
                while (t <= 50000) {
                    val sec = t / 1000.0
                    var pitch = 3 * kotlin.math.sin(sec * 0.7 + run) + rnd.nextGaussian() * 0.5
                    var yaw = 6 * kotlin.math.sin(sec * 0.45 + run) + rnd.nextGaussian() * 0.5
                    val roll = 4 * kotlin.math.sin(sec * 0.3 + run)
                    var open = 1.0
                    if (t >= nextBlink && t < nextBlink + 150) open = 0.0
                    if (t >= nextBlink + 150) nextBlink += 3500 + rnd.nextInt(1000)
                    if (sec >= 15 && sec < 16.5) yaw = 40.0
                    if (sec >= 22 && sec < 24.5) pitch = 18.0
                    if (sec >= 30 && sec < 32.5) open = 0.0
                    if (sec >= 40 && sec < 43) pitch = 30.0
                    if (sec < 6.5) { pitch = rnd.nextGaussian() * 0.5; yaw = rnd.nextGaussian() * 0.5 }
                    if (sec >= 4.0 && sec < 6.5) open = 0.0 // langkah 2 kalibrasi
                    val r = eng.update(t, pts(face.render(m, SyntheticFace.head(pitch, yaw, roll), open)))
                    if (r.alarmEye) eyeAlarm.add(t)
                    if (r.alarmNod) nodAlarm.add(t)
                    t += 66
                }
                // alarm mata saat kejadian menunduk (40–45 s) bukan alarm palsu: pengendara memang sedang mengantuk
                totFalseEye += eyeAlarm.count { !(it in 30000..34500 || it in 40000..45000) } * 0.066
                totFalseNod += nodAlarm.count { it < 40000 || it > 45000 } * 0.066
                if (eyeAlarm.any { it in 30000..34500 }) hitEye++
                if (nodAlarm.any { it in 40000..45000 }) hitNod++
                if (run == 0) example = "contoh run#0: mata " + spans(eyeAlarm, l) + " ; menunduk " + spans(nodAlarm, l) + " ; " + eng.calibSummary.substringAfterLast("|").trim()
            }
            println(String.format(l, "  %-38s microsleep terdeteksi %2d/%d | menunduk terdeteksi %2d/%d | alarm palsu rata-rata: mata %.2f s, menunduk %.2f s per 50 s",
                name, hitEye, runs, hitNod, runs, totFalseEye / runs, totFalseNod / runs))
            println("      $example")
        }
    }
}

private fun spans(v: List<Long>, l: Locale): String {
    if (v.isEmpty()) return "-"
    val out = ArrayList<String>()
    var s = v[0]; var p = v[0]
    for (x in v.drop(1)) { if (x - p > 200) { out.add(String.format(l, "%.1f–%.1f", s / 1000.0, p / 1000.0)); s = x }; p = x }
    out.add(String.format(l, "%.1f–%.1f", s / 1000.0, p / 1000.0))
    return out.joinToString(", ")
}

private fun rms(v: List<Double>) = sqrt(v.sumOf { it * it } / v.size)
