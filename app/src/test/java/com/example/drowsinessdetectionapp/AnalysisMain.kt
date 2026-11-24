package com.example.drowsinessdetectionapp

import java.io.File
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Alat analisis Bab 6: memutar ulang SEMUA rekaman di satu folder melalui mode pembanding (Tabel 3.4) dan ablasi,
 * lalu menulis ringkasan dengan interval kepercayaan Wilson 95% dan uji McNemar eksak berpasangan terhadap M1.
 *
 * Pemakaian (Android Studio: klik panah hijau di samping `fun main`, lalu isi "Program arguments"):
 *     AnalysisMain <folder_data> [folder_keluaran]
 * folder_data berisi berkas dari HP: lm_<nama>.csv (wajib), labels_<nama>.txt dan log_<nama>.csv (opsional).
 * Keluaran (bawaan <folder_data>/analisis): ringkasan.txt, kejadian.csv, rekaman.csv.
 * Ambang gerbang guncangan untuk varian A5 dapat diganti dengan -Dguncangan=80 (bawaan 60 °/s).
 *
 * Rekaman TANPA label (mis. berkendara sadar) tetap diputar: semua alarm di sana alarm palsu, dipisah antara
 * segmen bergerak dan diam bila log_*.csv tersedia (bergerak = median giroskop ±0,5 s > 15 °/s).
 * Semua varian melihat frame yang identik (perbandingan berpasangan). Varian M1 mereproduksi keputusan di HP.
 */
object AnalysisMain {
    private val L = Locale.US
    const val SKIP_EYE_START_MS = 600L    // frame 600 ms awal kejadian mata diabaikan pada galat tingkat frame
    const val MOVING_GYRO_DPS = 15.0

    /**
     * @param thrHook bila ada, dipanggil setiap kali deteksi mulai (kalibrasi selesai) untuk MENGGANTI ambang mata
     *                hasil kalibrasi. Hanya untuk studi ambang di putar ulang; aplikasi tidak memakainya.
     */
    class Variant(val name: String, val cfg: DrowsyConfig, val useMotion: Boolean = false,
                  val thrHook: ((EyeClosureDetector) -> Unit)? = null)

    // ---- Studi ambang 24 Nov (kandidat perbaikan dan pembanding ambang tetap) ----
    /** Posisi ambang masuk antara level tertutup c (0) dan terbuka (1). Sejak 25 Nov aplikasi memakai 0,4 (K1). */
    const val K1_ALPHA = 0.4
    /** Batas atas ambang masuk; setara c = 0,35. Kalibrasi dengan c di atas 0,35 diberi tanda "ulangi kalibrasi". */
    const val K2_MAX_ENTER = 0.675
    const val K2_MAX_C = 0.35
    /** Ambang EAR absolut untuk mode tanpa kalibrasi personal (nilai umum di literatur EAR). */
    val FIXED_EAR = listOf(0.20, 0.25)
    const val FIXED_GAP = 0.02

    /** Mengisi properti `private set` detektor mata lewat refleksi (hanya alat analisis, bukan aplikasi). */
    private fun setField(o: Any, name: String, v: Double) {
        val f = o.javaClass.getDeclaredField(name); f.isAccessible = true; f.setDouble(o, v)
    }

    private fun setThr(eye: EyeClosureDetector, enter: Double) {
        setField(eye, "enterThr", enter); setField(eye, "exitThr", minOf(0.97, enter + 0.08))
    }

    /** K1: ambang masuk = c + 0,4·(1 − c), dibatasi [0,55; 0,92]. Tanpa c (kalibrasi tutup gagal): tidak diubah. */
    fun hookK1(eye: EyeClosureDetector) {
        val c = eye.closedRatio
        if (!c.isNaN()) setThr(eye, (c + K1_ALPHA * (1 - c)).coerceIn(0.55, 0.92))
    }

    /** Pembanding: rumus sebelum 25 Nov, ambang masuk = titik tengah (1 + c)/2, dibatasi [0,55; 0,92]. */
    fun hookMidpoint(eye: EyeClosureDetector) {
        val c = eye.closedRatio
        if (!c.isNaN()) setThr(eye, ((1 + c) / 2).coerceIn(0.55, 0.92))
    }

    /** K2: ambang masuk dibatasi maksimal 0,675 (setara c = 0,35). */
    fun hookK2(eye: EyeClosureDetector) {
        if (eye.enterThr > K2_MAX_ENTER) setThr(eye, K2_MAX_ENTER)
    }

    /** Ambang tetap: skor = EAR terkompensasi absolut (EAR terbuka diisi 1), tertutup bila EAR < T. */
    fun hookFixed(t: Double): (EyeClosureDetector) -> Unit = { eye ->
        setField(eye, "rOpenRight", 1.0); setField(eye, "rOpenLeft", 1.0)
        setField(eye, "enterThr", t); setField(eye, "exitThr", t + FIXED_GAP)
    }

    fun variants(gateDps: Double): List<Variant> {
        val b = DrowsyConfig()
        return listOf(
            Variant("M1_usulan", b),
            Variant("M2_ear_tanpa_kompensasi", b.copy(eyeMode = EyeMode.RAW_2D)),
            Variant("M3_pembanding_offset", b.copy(poseMode = PoseMode.EULER_OFFSET, eyeMode = EyeMode.RAW_2D)),
            Variant("M4_pembanding_dynamic", b.copy(poseMode = PoseMode.EULER_OFFSET, eyeMode = EyeMode.DYNAMIC_THRESHOLD)),
            Variant("A1_tanpa_histeresis_mata_jauh", b.copy(viewGate = ViewGate(farEyeHystDeg = 0.0))),
            Variant("A2_tanpa_gerbang_mata_jauh", b.copy(viewGate = ViewGate(farEyeMaxAzDeg = 89.0, farEyeHystDeg = 0.0))),
            Variant("A3_tanpa_gerbang_galat", b.copy(viewGate = ViewGate(maxFitError = 9.0))),
            Variant("A4_tanpa_kalibrasi_tutup", b.copy(twoPointCalib = false)),
            Variant(String.format(L, "A5_gerbang_guncangan_%.0f", gateDps), b.copy(motionGateDps = gateDps), useMotion = true),
            Variant("T0_ambang_titik_tengah_lama", b, thrHook = ::hookMidpoint),
            Variant("K2_ambang_maks_0.675", b, thrHook = ::hookK2)
        ) + FIXED_EAR.map { t -> Variant(String.format(L, "F_ambang_tetap_EAR_%.2f", t), b, thrHook = hookFixed(t)) }
    }

    /** Hasil satu kejadian berlabel pada satu varian. */
    class EventOut(val run: String, val variant: String, val label: EventLabel, val detected: Boolean, val latMs: Long, val trigger: String)

    /** Ringkasan satu rekaman pada satu varian. */
    class RunOut(
        val run: String, val variant: String, val labeled: Boolean, val durMin: Double, val faceFrac: Double,
        val falseAlarmMs: Long, val tp: Int, val fn: Int, val fp: Int, val tn: Int,
        val alarmEpisodes: Int, val alarmEpisodesMoving: Int, val alarmSecMoving: Double, val movingMin: Double,
        val calib: String
    )

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isNotEmpty()) { "Pemakaian: AnalysisMain <folder_data> [folder_keluaran]" }
        val dataDir = File(args[0])
        val outDir = File(args.getOrNull(1) ?: File(dataDir, "analisis").path).also { it.mkdirs() }
        val gate = System.getProperty("guncangan")?.toDoubleOrNull() ?: 60.0
        val lms = dataDir.listFiles { f -> f.name.startsWith("lm_") && f.name.endsWith(".csv") }!!.sortedBy { it.name }
        require(lms.isNotEmpty()) { "Tidak ada lm_*.csv di ${dataDir.path}" }
        val vs = variants(gate)
        val events = ArrayList<EventOut>()
        val runs = ArrayList<RunOut>()
        val notes = StringBuilder()
        for (lm in lms) {
            val base = lm.name.removePrefix("lm_").removeSuffix(".csv")
            val rec = try { readLandmarkLog(lm) } catch (e: Exception) { notes.append("LEWATI ${lm.name}: ${e.message}\n"); continue }
            if (rec.frames.size < 30) { notes.append("LEWATI ${lm.name}: terlalu pendek\n"); continue }
            val labFile = File(dataDir, "labels_$base.txt")
            val labels = if (labFile.exists()) readLabels(labFile) else emptyList()
            val gyro = readGyro(File(dataDir, "log_$base.csv"))
            val run = shortName(base)
            rec.notes.filter { it.second.startsWith("CALIB") }.forEach { notes.append("$run tercatat di HP: ${it.second}\n") }
            for (v in vs) {
                val r = replay(rec, v, gyro)
                if (labels.isNotEmpty()) events += eventOutcomes(run, v.name, labels, r)
                runs += summarize(run, v.name, labels, r, gyro)
            }
        }
        writeCsv(outDir, events, runs)
        val text = report(vs, events, runs, notes.toString(), gate)
        File(outDir, "ringkasan.txt").writeText(text)
        println(text)
        println("Keluaran: ${outDir.absolutePath}")
    }

    // ------------------------------------------------------------------ pemutaran ulang

    class Replay(val t0: Long, val tRel: LongArray, val eye: BooleanArray, val nod: BooleanArray, val state: Array<EyeState>,
                 val running: BooleanArray, val face: BooleanArray, val calib: String)

    fun replay(rec: LandmarkLog, v: Variant, gyro: Map<Long, Double>): Replay {
        val n = rec.frames.size
        val cfg = v.cfg.copy(manualStart = rec.events.isNotEmpty())
        val eng = DrowsinessEngine(cfg)
        val t0 = rec.frames.first().first
        val tRel = LongArray(n); val eye = BooleanArray(n); val nod = BooleanArray(n); val run = BooleanArray(n); val face = BooleanArray(n)
        val st = arrayOfNulls<EyeState>(n)
        var e = 0
        var calib = ""
        for ((i, f) in rec.frames.withIndex()) {
            while (e < rec.events.size && rec.events[e].first == i) {
                when (rec.events[e].second) {
                    "START_FULL" -> eng.startCountdown(f.first, quick = false)
                    "START_QUICK" -> eng.startCountdown(f.first, quick = true)
                    "CANCEL" -> eng.cancelCountdown()
                }
                e++
            }
            val before = eng.phase
            val r = eng.update(f.first, f.second, if (v.useMotion) gyro[f.first] else null)
            if (before != DrowsinessEngine.Phase.RUNNING && r.phase == DrowsinessEngine.Phase.RUNNING) {
                v.thrHook?.invoke(eng.eye)
                calib += (if (calib.isEmpty()) "" else " | ") + eng.calibInfo()
            }
            tRel[i] = f.first - t0; eye[i] = r.alarmEye; nod[i] = r.alarmNod; st[i] = r.eyeState
            run[i] = r.phase == DrowsinessEngine.Phase.RUNNING; face[i] = f.second != null
        }
        @Suppress("UNCHECKED_CAST")
        return Replay(t0, tRel, eye, nod, st as Array<EyeState>, run, face, calib)
    }

    fun eventOutcomes(run: String, variant: String, labels: List<EventLabel>, r: Replay): List<EventOut> {
        val tol = EventEvaluator.TOL_MS
        return labels.map { l ->
            var hit = -1
            for (i in r.tRel.indices) if ((r.eye[i] || r.nod[i]) && r.tRel[i] in l.startMs..(l.endMs + tol)) { hit = i; break }
            val trig = if (hit < 0) "" else if (r.eye[hit] && r.nod[hit]) "keduanya" else if (r.eye[hit]) "mata" else "menunduk"
            EventOut(run, variant, l, hit >= 0, if (hit >= 0) r.tRel[hit] - l.startMs else -1, trig)
        }
    }

    fun summarize(run: String, variant: String, labels: List<EventLabel>, r: Replay, gyro: Map<Long, Double>): RunOut {
        val samples = r.tRel.indices.map { AlarmSample(r.tRel[it], r.eye[it], r.nod[it]) }
        val ev = EventEvaluator.evaluate(labels, samples)
        val tol = EventEvaluator.TOL_MS
        val eyeW = labels.filter { it.kind == "EYE" }
        var tp = 0; var fn = 0; var fp = 0; var tn = 0
        for (i in r.tRel.indices) {
            if (!r.running[i] || labels.isEmpty()) continue
            val t = r.tRel[i]
            val inEye = eyeW.any { t >= it.startMs + SKIP_EYE_START_MS && t <= it.endMs }
            val inAny = labels.any { t >= it.startMs && t <= it.endMs + tol }
            val closed = r.state[i] == EyeState.CLOSED
            if (inEye) { if (closed) tp++ else fn++ }
            else if (!inAny) { if (closed) fp++ else if (r.state[i] == EyeState.OPEN) tn++ }
        }
        // episode alarm (semua) dan pada segmen bergerak
        val moving = movingMask(r, gyro)
        var eps = 0; var epsMov = 0; var secMov = 0.0; var movMs = 0L
        for (i in 1 until r.tRel.size) {
            val a = r.eye[i] || r.nod[i]; val prev = r.eye[i - 1] || r.nod[i - 1]
            val dt = (r.tRel[i] - r.tRel[i - 1]).coerceAtMost(500L)
            if (moving[i] && r.running[i]) movMs += dt
            if (a && !prev) { eps++; if (moving[i]) epsMov++ }
            if (a && moving[i]) secMov += dt / 1000.0
        }
        val first = r.running.indexOfFirst { it }.coerceAtLeast(0)
        val durMin = (r.tRel.last() - r.tRel[first]) / 60000.0
        return RunOut(run, variant, labels.isNotEmpty(), durMin, r.face.count { it }.toDouble() / r.face.size,
            if (labels.isEmpty()) samples.indices.drop(1).filter { samples[it].eye || samples[it].nod }
                .sumOf { (samples[it].tRelMs - samples[it - 1].tRelMs).coerceAtMost(500L) } else ev.falseAlarmMs,
            tp, fn, fp, tn, eps, epsMov, secMov, movMs / 60000.0, r.calib)
    }

    /** Bergerak bila median RMS giroskop dalam ±0,5 s > 15 °/s. Tanpa log: semua false. */
    fun movingMask(r: Replay, gyro: Map<Long, Double>): BooleanArray {
        val n = r.tRel.size
        if (gyro.isEmpty()) return BooleanArray(n)
        val ts = gyro.keys.sorted()
        val gs = ts.map { gyro[it]!! }
        val rel = ts.map { it - r.t0 }
        val out = BooleanArray(n)
        var lo = 0; var hi = 0
        for (i in 0 until n) {
            val t = r.tRel[i]
            while (lo < rel.size && rel[lo] < t - 500) lo++
            while (hi < rel.size && rel[hi] <= t + 500) hi++
            if (hi > lo) {
                val w = gs.subList(lo, hi).sorted()
                out[i] = w[w.size / 2] > MOVING_GYRO_DPS
            }
        }
        return out
    }

    /** tMs -> RMS giroskop dari log_*.csv (kosong bila berkas tidak ada). */
    fun readGyro(f: File): Map<Long, Double> {
        if (!f.exists()) return emptyMap()
        val lines = f.readLines()
        if (lines.isEmpty()) return emptyMap()
        val h = lines.first().split(',')
        val it = h.indexOf("tMs"); val ig = h.indexOf("gyroDps")
        if (it < 0 || ig < 0) return emptyMap()
        val m = HashMap<Long, Double>()
        for (line in lines.drop(1)) {
            val p = line.split(',')
            val t = p.getOrNull(it)?.toLongOrNull() ?: continue
            val g = p.getOrNull(ig)?.toDoubleOrNull() ?: continue
            m[t] = g
        }
        return m
    }

    private fun shortName(base: String): String {
        val ts = Regex("_(\\d{10,})$").find(base)?.groupValues?.get(1) ?: ""
        val head = base.substringBefore("_HEAD_RELATIVE").substringBefore("_EULER_OFFSET")
        return if (ts.isEmpty()) head else "${head}_${ts.takeLast(6)}"
    }

    // ------------------------------------------------------------------ statistik

    /** Interval kepercayaan Wilson 95% untuk proporsi k/n. */
    fun wilson(k: Int, n: Int, z: Double = 1.96): Pair<Double, Double> {
        if (n == 0) return Double.NaN to Double.NaN
        val p = k.toDouble() / n
        val d = 1 + z * z / n
        val c = (p + z * z / (2 * n)) / d
        val h = z * sqrt(p * (1 - p) / n + z * z / (4.0 * n * n)) / d
        return (c - h).coerceAtLeast(0.0) to (c + h).coerceAtMost(1.0)
    }

    /** Uji McNemar eksak dua sisi: b = hanya A benar, c = hanya B benar. */
    fun mcnemarExact(b: Int, c: Int): Double {
        val n = b + c
        if (n == 0) return 1.0
        val k = minOf(b, c)
        var p = 0.0
        for (i in 0..k) p += exp(lnChoose(n, i) - n * ln(2.0))
        return (2 * p).coerceAtMost(1.0)
    }

    private fun lnChoose(n: Int, k: Int): Double {
        var s = 0.0
        for (i in 1..k) s += ln((n - k + i).toDouble()) - ln(i.toDouble())
        return s
    }

    // ------------------------------------------------------------------ keluaran

    private fun writeCsv(dir: File, events: List<EventOut>, runs: List<RunOut>) {
        val e = StringBuilder("rekaman,varian,jenis,subjenis,mulai_s,akhir_s,terdeteksi,tunda_ms,pemicu\n")
        for (x in events) e.append(String.format(L, "%s,%s,%s,%s,%.3f,%.3f,%d,%d,%s\n", x.run, x.variant, x.label.kind, x.label.sub,
            x.label.startMs / 1000.0, x.label.endMs / 1000.0, if (x.detected) 1 else 0, x.latMs, x.trigger))
        File(dir, "kejadian.csv").writeText(e.toString())
        val r = StringBuilder("rekaman,varian,berlabel,durasi_menit,wajah_frac,alarm_palsu_ms,tp,fn,fp,tn,episode_alarm,episode_alarm_bergerak,detik_alarm_bergerak,menit_bergerak,kalibrasi\n")
        for (x in runs) r.append(String.format(L, "%s,%s,%d,%.3f,%.3f,%d,%d,%d,%d,%d,%d,%d,%.1f,%.2f,\"%s\"\n", x.run, x.variant, if (x.labeled) 1 else 0,
            x.durMin, x.faceFrac, x.falseAlarmMs, x.tp, x.fn, x.fp, x.tn, x.alarmEpisodes, x.alarmEpisodesMoving, x.alarmSecMoving, x.movingMin, x.calib))
        File(dir, "rekaman.csv").writeText(r.toString())
    }

    fun report(vs: List<Variant>, events: List<EventOut>, runs: List<RunOut>, notes: String, gate: Double): String {
        val sb = StringBuilder()
        fun pct(a: Pair<Double, Double>) = String.format(L, "[%.0f-%.0f%%]", 100 * a.first, 100 * a.second)
        val labeledRuns = runs.filter { it.labeled }.map { it.run }.distinct()
        val unlabeledRuns = runs.filter { !it.labeled }.map { it.run }.distinct()
        sb.append("ANALISIS PUTAR ULANG - ${labeledRuns.size} rekaman berlabel, ${unlabeledRuns.size} rekaman tanpa label\n")
        sb.append(String.format(L, "A5: frame dengan RMS giroskop > %.0f deg/s tidak ikut voting mata.\n", gate))
        if (notes.isNotEmpty()) sb.append("\nCatatan:\n").append(notes)

        if (labeledRuns.isNotEmpty()) {
            sb.append("\n=== REKAMAN BERLABEL (gabungan) ===\n")
            sb.append(String.format(L, "%-32s %-22s %-22s %-22s %8s %6s %6s\n", "varian", "mata terdeteksi", "menunduk terdeteksi",
                "negatif memicu alarm", "FA s/mnt", "FN%", "FP%"))
            for (v in vs) {
                val ev = events.filter { it.variant == v.name }
                fun cnt(kind: String) = ev.filter { it.label.kind == kind }.let { l -> l.count { it.detected } to l.size }
                val (eh, en) = cnt("EYE"); val (nh, nn) = cnt("NOD"); val (gh, gn) = cnt("NEG")
                val rr = runs.filter { it.variant == v.name && it.labeled }
                val fa = rr.sumOf { it.falseAlarmMs } / 1000.0 / rr.sumOf { it.durMin }.coerceAtLeast(1e-9)
                val tp = rr.sumOf { it.tp }; val fn = rr.sumOf { it.fn }; val fp = rr.sumOf { it.fp }; val tn = rr.sumOf { it.tn }
                sb.append(String.format(L, "%-32s %-22s %-22s %-22s %8.2f %6.1f %6.1f\n", v.name,
                    "$eh/$en ${pct(wilson(eh, en))}", "$nh/$nn ${pct(wilson(nh, nn))}", "$gh/$gn ${pct(wilson(gh, gn))}",
                    fa, 100.0 * fn / (tp + fn).coerceAtLeast(1), 100.0 * fp / (fp + tn).coerceAtLeast(1)))
            }
            val subs = events.filter { it.label.kind == "NEG" }.map { it.label.sub }.distinct().sorted()
            if (subs.size > 1 || subs.any { it.isNotEmpty() }) {
                sb.append("\nKejadian negatif per subjenis (memicu alarm / total):\n")
                for (v in vs) {
                    val ev = events.filter { it.variant == v.name && it.label.kind == "NEG" }
                    sb.append(String.format(L, "  %-32s ", v.name))
                    for (s in subs) { val l = ev.filter { it.label.sub == s }; sb.append("${subName(s)} ${l.count { it.detected }}/${l.size}   ") }
                    sb.append('\n')
                }
            }
            sb.append("\nMcNemar eksak terhadap M1 (b = hanya M1 benar, c = hanya varian benar):\n")
            val m1 = events.filter { it.variant == vs.first().name }.associateBy { Triple(it.run, it.label.kind + it.label.sub, it.label.startMs) }
            for (v in vs.drop(1)) {
                var bp = 0; var cp = 0; var bn = 0; var cn = 0
                for (x in events.filter { it.variant == v.name }) {
                    val a = m1[Triple(x.run, x.label.kind + x.label.sub, x.label.startMs)] ?: continue
                    if (x.label.kind == "NEG") { // benar = tidak memicu alarm
                        if (!a.detected && x.detected) bn++; if (a.detected && !x.detected) cn++
                    } else {
                        if (a.detected && !x.detected) bp++; if (!a.detected && x.detected) cp++
                    }
                }
                sb.append(String.format(L, "  %-32s positif b=%d c=%d p=%.3f | negatif b=%d c=%d p=%.3f\n", v.name,
                    bp, cp, mcnemarExact(bp, cp), bn, cn, mcnemarExact(bn, cn)))
            }
            sb.append("\nPer rekaman (M1): mata / menunduk / negatif->alarm / alarm palsu (s)\n")
            for (run in labeledRuns) {
                val ev = events.filter { it.variant == vs.first().name && it.run == run }
                fun c(k: String) = ev.filter { it.label.kind == k }.let { l -> "${l.count { it.detected }}/${l.size}" }
                val r = runs.first { it.variant == vs.first().name && it.run == run }
                sb.append(String.format(L, "  %-48s %s  %s  %s  %.1f\n", run, c("EYE"), c("NOD"), c("NEG"), r.falseAlarmMs / 1000.0))
            }
        }
        if (unlabeledRuns.isNotEmpty()) {
            sb.append("\n=== REKAMAN TANPA LABEL (semua alarm dihitung alarm palsu) ===\n")
            sb.append(String.format(L, "%-32s %s\n", "varian", "per rekaman: episode total; episode/detik saat bergerak (menit bergerak)"))
            for (v in vs) {
                sb.append(String.format(L, "%-32s ", v.name))
                for (run in unlabeledRuns) {
                    val r = runs.first { it.variant == v.name && it.run == run }
                    sb.append(String.format(L, "%d; %d/%.1f s (%.1f) | ", r.alarmEpisodes, r.alarmEpisodesMoving, r.alarmSecMoving, r.movingMin))
                }
                sb.append('\n')
            }
            sb.append("Rekaman: ").append(unlabeledRuns.joinToString(" | ")).append('\n')
        }
        sb.append("\nAmbang hasil kalibrasi (M1, dari putar ulang):\n")
        for (r in runs.filter { it.variant == vs.first().name }) {
            val cs = Regex("c=([0-9.]+)").findAll(r.calib).map { it.groupValues[1].toDouble() }.toList()
            val flag = if (cs.any { it > K2_MAX_C }) String.format(L, "  [K2: c > %.2f, ulangi kalibrasi]", K2_MAX_C) else ""
            sb.append("  ${r.run}: ${r.calib}$flag\n")
        }
        return sb.toString()
    }
}
