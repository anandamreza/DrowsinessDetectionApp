package com.example.drowsinessdetectionapp

import java.io.File
import java.util.Locale
import java.util.Random

/**
 * Mode uji terjadwal: aplikasi memberi aba-aba suara sesuai jadwal (pejamkan mata, menunduk, lirik ke bawah sebentar),
 * mencatat waktu tiap kejadian sebagai LABEL, lalu menilai alarm terhadap label itu. Murni Kotlin (bisa diuji di JVM).
 *
 * Jenis kejadian:
 *  - EYE    : mata dipejam 3 s          -> alarm HARUS berbunyi (mata atau menunduk).
 *  - NOD    : kepala ditundukkan 4 s    -> alarm HARUS berbunyi.
 *  - GLANCE : lirik ke bawah 1,5 s      -> alarm TIDAK boleh berbunyi (kejadian negatif, menguji alarm palsu).
 *  - PHONE  : lihat layar ponsel 3 s    -> negatif (jadwal diperluas saja): kepala sedikit turun + mata melirik.
 *  - MIRROR : toleh ke spion kanan 2 s  -> negatif (jadwal diperluas saja): kepala menoleh (±30°), menguji kompensasi pose.
 *  - NORMAL : jeda 8–12 s (acak)        -> alarm di sini dihitung alarm palsu.
 *
 * Label ditulis ke labels_<nama>.txt dengan format yang sama dengan yang dibaca ReplayMain:
 * "mulai_detik,akhir_detik,JENIS", detik dihitung dari frame pertama file lm_<nama>.csv.
 * Kejadian negatif jadwal diperluas memakai kolom ke-4 sebagai subjenis: "...,NEG,PHONE" atau "...,NEG,MIRROR".
 * Pembaca lama yang hanya membaca 3 kolom tetap menganggapnya NEG.
 */
enum class TestKind(
    val label: String, val instruction: String, val cueStart: String, val cueEnd: String?,
    /** Subjenis kejadian negatif di berkas label (kosong = tanpa kolom ke-4, format lama). */
    val sub: String = ""
) {
    NORMAL("NORMAL", "tatap jalan", "Tatap jalan", null),
    EYE("EYE", "PEJAMKAN MATA", "Pejamkan mata", "Buka mata"),
    NOD("NOD", "TUNDUKKAN KEPALA", "Tundukkan kepala", "Angkat kepala"),
    GLANCE("NEG", "lirik ke bawah sebentar", "Lirik ke bawah sebentar", "Kembali tatap jalan"),
    PHONE("NEG", "lihat layar ponsel", "Lihat layar ponsel", "Kembali tatap jalan", "PHONE"),
    MIRROR("NEG", "toleh ke spion kanan", "Toleh ke spion kanan", "Kembali tatap jalan", "MIRROR");

    /** Isi kolom "uji" di log_*.csv: sama dengan label, kecuali subjenis baru (NEG_PHONE, NEG_MIRROR). */
    val logCode: String get() = if (sub.isEmpty()) label else "${label}_$sub"
}

/** Satu langkah jadwal; waktu dalam ms relatif terhadap awal uji. */
class TestStep(val kind: TestKind, val startMs: Long, val endMs: Long)

/** Label kejadian; waktu dalam ms relatif terhadap frame pertama rekaman. kind = EYE, NOD, atau NEG; sub = subjenis NEG. */
class EventLabel(val startMs: Long, val endMs: Long, val kind: String, val sub: String = "")

object TestScript {
    const val EYE_MS = 3000L
    const val NOD_MS = 4000L
    const val GLANCE_MS = 1500L
    const val PHONE_MS = 3000L
    const val MIRROR_MS = 2000L
    const val WARMUP_MS = 8000L
    const val COOLDOWN_MS = 6000L
    const val GAP_MIN_MS = 8000L
    const val GAP_MAX_MS = 12000L

    /**
     * Jadwal: pemanasan normal, lalu [reps] putaran berisi EYE, NOD, dan GLANCE dalam urutan acak, masing-masing
     * dipisah jeda normal acak 8–12 s (supaya subjek tidak bisa menebak kapan aba-aba datang). [seed] menentukan acakan.
     * Dengan reps = 4: ±2,7 menit.
     * [extended] = jadwal diperluas: tiap putaran ditambah PHONE dan MIRROR (reps = 4: ±4,3 menit). Jadwal standar
     * (extended = false) identik dengan versi sebelumnya untuk seed yang sama.
     */
    fun build(seed: Long, reps: Int = 4, extended: Boolean = false): List<TestStep> {
        val rnd = Random(seed)
        val steps = ArrayList<TestStep>()
        var t = 0L
        fun add(kind: TestKind, dur: Long) { steps.add(TestStep(kind, t, t + dur)); t += dur }
        add(TestKind.NORMAL, WARMUP_MS)
        repeat(reps) {
            val order = mutableListOf(TestKind.EYE, TestKind.NOD, TestKind.GLANCE)
            if (extended) { order.add(TestKind.PHONE); order.add(TestKind.MIRROR) }
            java.util.Collections.shuffle(order, rnd)
            for (k in order) {
                add(k, when (k) {
                    TestKind.EYE -> EYE_MS; TestKind.NOD -> NOD_MS
                    TestKind.PHONE -> PHONE_MS; TestKind.MIRROR -> MIRROR_MS
                    else -> GLANCE_MS
                })
                add(TestKind.NORMAL, GAP_MIN_MS + (rnd.nextDouble() * (GAP_MAX_MS - GAP_MIN_MS)).toLong())
            }
        }
        // Jeda terakhir diganti pendinginan yang tetap
        val last = steps.removeAt(steps.size - 1)
        steps.add(TestStep(TestKind.NORMAL, last.startMs, last.startMs + COOLDOWN_MS))
        return steps
    }
}

/** Status alarm satu frame; tRelMs relatif terhadap titik nol yang sama dengan label. */
class AlarmSample(val tRelMs: Long, val eye: Boolean, val nod: Boolean)

/** Hasil penilaian satu rekaman/uji. */
class EvalSummary(
    val eyeHit: Int, val eyeTotal: Int,
    val nodHit: Int, val nodTotal: Int,
    val negFalse: Int, val negTotal: Int,
    val falseAlarmMs: Long, val durationMs: Long,
    val eyeLatencyMs: List<Long>, val nodLatencyMs: List<Long>,
    /** Rincian kejadian negatif per subjenis (subjenis, memicu alarm, total); kosong bila semua tanpa subjenis. */
    val negBySub: List<Triple<String, Int, Int>> = emptyList()
) {
    val falseAlarmSecPerMin: Double get() = if (durationMs <= 0) 0.0 else falseAlarmMs / 1000.0 / (durationMs / 60000.0)

    fun text(): String {
        fun lat(v: List<Long>) = if (v.isEmpty()) "-" else String.format(Locale.US, "%.1f s", v.sorted()[v.size / 2] / 1000.0)
        if (negBySub.isNotEmpty()) {
            val parts = negBySub.joinToString(" · ") { (s, k, n) -> "${subName(s)} $k/$n" }
            return String.format(
                Locale.US,
                "mata %d/%d (tunda %s) · menunduk %d/%d (tunda %s) · negatif memicu alarm %d/%d (%s) · alarm palsu %.1f s/menit",
                eyeHit, eyeTotal, lat(eyeLatencyMs), nodHit, nodTotal, lat(nodLatencyMs), negFalse, negTotal, parts,
                falseAlarmSecPerMin
            )
        }
        return String.format(
            Locale.US,
            "mata %d/%d (tunda %s) · menunduk %d/%d (tunda %s) · lirik memicu alarm %d/%d · alarm palsu %.1f s/menit",
            eyeHit, eyeTotal, lat(eyeLatencyMs), nodHit, nodTotal, lat(nodLatencyMs), negFalse, negTotal, falseAlarmSecPerMin
        )
    }
}

/**
 * Penilaian tingkat kejadian (event-level), dipakai aplikasi (mode uji) dan ReplayMain (rekaman):
 *  - EYE/NOD terdeteksi bila alarm apa pun berbunyi dalam [mulai, akhir + toleransi]; tunda = alarm pertama - mulai.
 *  - NEG (lirik) dihitung "memicu alarm" bila alarm apa pun berbunyi dalam [mulai, akhir + toleransi].
 *  - Alarm palsu = total waktu alarm di luar semua jendela EYE/NOD (+ toleransi), termasuk saat NEG.
 * Toleransi 1,5 s menampung waktu reaksi subjek terhadap aba-aba dan tunda keputusan alarm.
 */
object EventEvaluator {
    const val TOL_MS = 1500L

    fun evaluate(labels: List<EventLabel>, samples: List<AlarmSample>, tolMs: Long = TOL_MS): EvalSummary {
        fun firstAlarm(l: EventLabel) = samples.firstOrNull { (it.eye || it.nod) && it.tRelMs in l.startMs..(l.endMs + tolMs) }
        val eye = labels.filter { it.kind == "EYE" }
        val nod = labels.filter { it.kind == "NOD" }
        val neg = labels.filter { it.kind == "NEG" }
        val eyeLat = eye.mapNotNull { l -> firstAlarm(l)?.let { it.tRelMs - l.startMs } }
        val nodLat = nod.mapNotNull { l -> firstAlarm(l)?.let { it.tRelMs - l.startMs } }
        val positive = eye + nod
        var falseMs = 0L
        for (i in 1 until samples.size) {
            val s = samples[i]
            if ((s.eye || s.nod) && positive.none { s.tRelMs in it.startMs..(it.endMs + tolMs) }) {
                falseMs += (s.tRelMs - samples[i - 1].tRelMs).coerceAtMost(500L)
            }
        }
        val dur = if (samples.size < 2) 0L else samples.last().tRelMs - samples.first().tRelMs
        val bySub = if (neg.all { it.sub.isEmpty() }) emptyList() else
            neg.groupBy { it.sub }.toSortedMap().map { (s, v) -> Triple(s, v.count { firstAlarm(it) != null }, v.size) }
        return EvalSummary(
            eyeLat.size, eye.size, nodLat.size, nod.size,
            neg.count { firstAlarm(it) != null }, neg.size,
            falseMs, dur, eyeLat, nodLat, bySub
        )
    }
}

/**
 * Menjalankan jadwal uji mengikuti waktu frame (tMs yang sama dengan mesin deteksi), sehingga label sejajar persis
 * dengan rekaman. [cue] dipanggil saat aba-aba harus diucapkan (dari thread pemanggil update()).
 */
class TestRunner(private val steps: List<TestStep>, private val cue: (String) -> Unit) {
    private var startMs = -1L
    private var idx = -1
    private val samples = ArrayList<AlarmSample>()

    val stepCount: Int get() = steps.count { it.kind != TestKind.NORMAL }
    /** Nomor kejadian (bukan jeda) yang sedang/terakhir berjalan, 0 sebelum kejadian pertama. */
    val eventNo: Int get() = if (idx < 0) 0 else steps.take(idx + 1).count { it.kind != TestKind.NORMAL }
    val current: TestStep? get() = steps.getOrNull(idx)
    val finished: Boolean get() = startMs >= 0 && idx >= steps.size
    val totalMs: Long get() = steps.last().endMs

    fun start(tMs: Long) {
        startMs = tMs
        idx = -1
        samples.clear()
        cue("Uji dimulai. Tatap jalan.")
    }

    /** Panggil setiap frame. @return true selama uji masih berjalan. */
    fun update(tMs: Long, alarmEye: Boolean, alarmNod: Boolean): Boolean {
        if (startMs < 0 || finished) return false
        val rel = tMs - startMs
        samples.add(AlarmSample(rel, alarmEye, alarmNod))
        while (idx < steps.size && (idx < 0 || rel >= steps[idx].endMs)) {
            steps.getOrNull(idx)?.kind?.cueEnd?.let(cue)
            idx++
            val s = steps.getOrNull(idx)
            if (s == null) cue("Uji selesai")
            else if (s.kind != TestKind.NORMAL) cue(s.kind.cueStart)
        }
        return !finished
    }

    /**
     * Label kejadian yang SUDAH selesai (berguna juga bila uji dihentikan di tengah jalan).
     * @param zeroMs titik nol label (tMs frame pertama file lm).
     */
    fun labels(zeroMs: Long): List<EventLabel> {
        if (startMs < 0) return emptyList()
        val done = steps.take(idx.coerceAtLeast(0))
        return done.filter { it.kind != TestKind.NORMAL }
            .map { EventLabel(startMs + it.startMs - zeroMs, startMs + it.endMs - zeroMs, it.kind.label, it.kind.sub) }
    }

    /** Penilaian uji dari alarm yang terekam selama uji (label relatif awal uji). */
    fun summary(): EvalSummary = EventEvaluator.evaluate(labels(startMs), samples)
}

/** Format satu baris file label: detik dengan 3 desimal. */
fun EventLabel.toLine(): String = String.format(Locale.US, "%.3f,%.3f,%s", startMs / 1000.0, endMs / 1000.0, kind) +
    (if (sub.isEmpty()) "" else ",$sub")

/** Nama subjenis kejadian negatif untuk teks ringkasan. */
fun subName(sub: String): String = when (sub) { "" -> "lirik"; "PHONE" -> "ponsel"; "MIRROR" -> "spion"; else -> sub.lowercase() }

/** Baca labels_*.txt: "mulai_detik,akhir_detik,JENIS" per baris; baris diawali # diabaikan. */
fun readLabels(f: File): List<EventLabel> = f.readLines()
    .map { it.trim() }
    .filter { it.isNotEmpty() && !it.startsWith("#") }
    .map { line ->
        val p = line.split(',').map { it.trim() }
        EventLabel((p[0].toDouble() * 1000).toLong(), (p[1].toDouble() * 1000).toLong(), p[2].uppercase(),
            p.getOrNull(3)?.uppercase() ?: "")
    }
