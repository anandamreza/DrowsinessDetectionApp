package com.example.drowsinessdetectionapp

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Layar utama: kamera, MediaPipe, mesin deteksi, alarm, tampilan, dan log.
 *
 * Alur per frame:
 *   CameraX (RGBA) -> putar ke tegak -> LightGate (gamma adaptif bila gelap) -> MediaPipe (async, maks 1 frame)
 *   -> FacePoints -> DrowsinessEngine -> alarm + teks layar (StatusText) + log (+ OverlayView bila Visual menyala).
 *
 * Alur layar (UiMode):
 *   INTRO       : pratinjau digelapkan + teks + isian sesi (ID partisipan, kondisi, catatan, LightGate)
 *                 + tombol "Mulai kalibrasi". MediaPipe belum berjalan.
 *   PREPARING   : tombol sudah ditekan, menunggu frame pertama (pemanasan MediaPipe).
 *   COUNTDOWN   : 3-2-1 berbunyi + tombol Batal.
 *   CALIBRATING : hanya instruksi kalibrasi di atas layar.
 *   RUNNING     : status Aman/BAHAYA, rincian, tombol Kalibrasi / Kalib. cepat / Visual / Rincian.
 *
 * Sesi: isian di layar awal menentukan nama file log (<ID>_<kondisi>_<catatan>_LG1/LG0_<mode>) dan apakah LightGate
 * aktif. Isian hanya dapat diubah di layar awal; satu set isian = satu berkas log. Untuk sesi baru (partisipan,
 * kondisi, atau LightGate lain), tutup lalu buka kembali aplikasi, atau ubah isian sebelum kalibrasi pertama.
 * Tombol kalibrasi dicatat ke lm_*.csv (#EV) supaya ReplayMain bisa memutar ulang dengan titik mulai yang sama.
 * Tombol "Uji" menjalankan mode uji terjadwal (TestMode.kt): aba-aba suara, label otomatis, ringkasan hasil.
 * Jadwal uji dipilih di layar awal: standar (Tabel 3.1) atau diperluas (+lihat layar ponsel, +lihat spion kanan).
 * Saat kalibrasi selesai, ambang hasil kalibrasi dicatat ke lm_*.csv sebagai "#EV,tMs,CALIB,...".
 * Getaran ponsel (MotionMeter) dicatat ke log untuk analisis; belum dipakai untuk keputusan alarm.
 *
 * Pipeline frame: dua bitmap kerja bergantian. FaceLandmarkerHelper melepas status sibuk begitu hasil keluar,
 * sehingga kamera bisa menyiapkan frame berikutnya selagi hasil sebelumnya diproses di sini.
 * Memutar ponsel membuat Activity dibuat ulang (kembali ke layar awal); ini disengaja karena ponsel yang diputar
 * berarti posisinya berubah dan harus dikalibrasi ulang.
 */
class MainActivity : ComponentActivity(), FaceLandmarkerHelper.Listener {

    private lateinit var viewFinder: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var tvStatus: TextView
    private lateinit var tvDetail: TextView
    private lateinit var btnCalib: Button
    private lateinit var btnQuick: Button
    private lateinit var btnViz: Button
    private lateinit var btnDetail: Button
    private lateinit var bottomPanel: View
    private lateinit var introPanel: View
    private lateinit var tvIntroNote: TextView
    private lateinit var btnStart: Button
    private lateinit var countdownPanel: View
    private lateinit var tvCountdown: TextView
    private lateinit var tvCountdownHint: TextView
    private lateinit var btnCancel: Button
    private lateinit var btnTest: Button
    private lateinit var etParticipant: EditText
    private lateinit var etNote: EditText
    private lateinit var btnCondition: Button
    private lateinit var btnLightGate: Button
    private lateinit var btnSchedule: Button
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var setupExecutor: ExecutorService

    private lateinit var helper: FaceLandmarkerHelper
    private lateinit var engine: DrowsinessEngine
    private lateinit var alarm: AlarmController
    /** Log sesi aktif (dipakai di thread hasil). null sampai "Mulai kalibrasi" pertama ditekan. */
    @Volatile private var logger: DiagnosticsLogger? = null
    /** Log sesi baru dari layar awal; dipasang di thread hasil pada frame pertama sesudahnya. */
    private val pendingLogger = AtomicReference<DiagnosticsLogger?>(null)
    /** Tag sesi yang lognya sudah dibuat (thread UI). */
    private var sessionTag: String? = null
    /** Ringkasan sesi untuk teks rincian di layar. */
    @Volatile private var sessionLabel = ""
    /** Pilihan di layar awal (thread UI). */
    private var conditionIdx = 0
    private var lightGateChoice = true
    /** LightGate untuk sesi berjalan; ditetapkan saat "Mulai kalibrasi" ditekan, dibaca thread kamera. */
    @Volatile private var lightGateOn = true
    /** Jadwal mode uji: false = standar (Tabel 3.1), true = diperluas (+lihat ponsel, +lihat spion). */
    private var scheduleChoice = false
    @Volatile private var testExtended = false
    private lateinit var motion: MotionMeter
    private lateinit var voice: VoiceCue
    private val lightGate = LightGate()

    // Dua bitmap kerja bergantian + kecerahan/gamma milik masing-masing (lihat komentar kelas).
    private val frameBufs = arrayOfNulls<Bitmap>(2)
    private val bufIRoi = DoubleArray(2)
    private val bufGamma = DoubleArray(2) { 1.0 }
    private var nextBuf = 0
    private val rotMatrix = Matrix()
    private val rect = RectF()

    @Volatile private var lastFaceRoi: FloatArray? = null
    /** Permintaan kalibrasi dari tombol (thread UI), dieksekusi di thread hasil MediaPipe bersama engine.update(). */
    private val recalRequest = AtomicInteger(RECAL_NONE)
    @Volatile private var vizOn = false
    /** false di layar awal: frame kamera tidak dikirim ke MediaPipe. */
    @Volatile private var analysisOn = false
    /** true saat aplikasi di latar belakang: alarm tidak boleh berbunyi tanpa pengguna melihat aplikasi. */
    @Volatile private var paused = false
    /** Fase terakhir yang dilihat thread hasil (dibaca thread UI saat Batal ditekan sebelum frame pertama). */
    @Volatile private var phaseSeen = DrowsinessEngine.Phase.IDLE
    private var lastCountdownSec = 0
    private var uiMode = UiMode.INTRO
    private var detailOn = true
    private var lastSentMs = 0L
    /** Mode uji (diakses hanya di thread hasil). Permintaan mulai/berhenti dari tombol lewat [testRequest]. */
    private var test: TestRunner? = null
    private val testRequest = AtomicInteger(TEST_NONE)
    @Volatile private var lastTestSummary: String? = null
    /** Status tombol Uji di thread UI (true = sedang uji, tombol bertuliskan "Stop uji"). */
    private var testUi = false
    /** Penahan tampilan batang (bukan keputusan): kedipan data 1-2 frame tidak membuat batang kosong. */
    private val eyeShown = HeldValue(DISPLAY_HOLD_MS)
    private val pitchShown = HeldValue(DISPLAY_HOLD_MS)
    private var lastUiMs = 0L
    private var lastPhase: DrowsinessEngine.Phase? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        viewFinder = findViewById(R.id.viewFinder)
        overlay = findViewById(R.id.overlay)
        tvStatus = findViewById(R.id.tvStatus)
        tvDetail = findViewById(R.id.tvDetail)
        btnCalib = findViewById(R.id.btnCalib)
        btnQuick = findViewById(R.id.btnQuick)
        btnViz = findViewById(R.id.btnViz)
        btnDetail = findViewById(R.id.btnDetail)
        bottomPanel = findViewById(R.id.bottomPanel)
        introPanel = findViewById(R.id.introPanel)
        tvIntroNote = findViewById(R.id.tvIntroNote)
        btnStart = findViewById(R.id.btnStart)
        countdownPanel = findViewById(R.id.countdownPanel)
        tvCountdown = findViewById(R.id.tvCountdown)
        tvCountdownHint = findViewById(R.id.tvCountdownHint)
        btnCancel = findViewById(R.id.btnCancel)
        btnTest = findViewById(R.id.btnTest)
        etParticipant = findViewById(R.id.etParticipant)
        etNote = findViewById(R.id.etNote)
        btnCondition = findViewById(R.id.btnCondition)
        btnLightGate = findViewById(R.id.btnLightGate)
        btnSchedule = findViewById(R.id.btnSchedule)
        loadSessionPrefs()
        cameraExecutor = Executors.newSingleThreadExecutor()
        setupExecutor = Executors.newSingleThreadExecutor()

        engine = DrowsinessEngine(
            DrowsyConfig(
                poseMode = POSE_MODE,
                eyeMode = EYE_MODE,
                twoPointCalib = TWO_POINT_CALIB,
                manualStart = true,
                countdownMs = COUNTDOWN_MS
            )
        )
        setupButtons()
        applyUi(UiMode.INTRO)

        alarm = AlarmController(this)
        motion = MotionMeter(this)
        voice = VoiceCue(this) { alarm.cue() }

        helper = FaceLandmarkerHelper(this, this, preferGpu = PREFER_GPU)
        setupExecutor.execute { helper.setup() }

        if (allPermissionsGranted()) startCamera()
        else ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, REQUEST_CODE_PERMISSIONS)
    }

    private fun setupButtons() {
        btnStart.setOnClickListener {
            prepareSession()
            requestStart(RECAL_FULL)
        }
        btnCondition.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Kondisi pengujian")
                .setSingleChoiceItems(CONDITION_LABELS, conditionIdx) { d, which ->
                    conditionIdx = which
                    updateSessionButtons()
                    d.dismiss()
                }
                .setNegativeButton("Batal", null)
                .show()
        }
        btnSchedule.setOnClickListener {
            scheduleChoice = !scheduleChoice
            updateSessionButtons()
        }
        btnLightGate.setOnClickListener {
            lightGateChoice = !lightGateChoice
            updateSessionButtons()
        }
        btnCalib.setOnClickListener { requestStart(RECAL_FULL) }
        btnQuick.setOnClickListener {
            if (engine.canQuickRecalibrate) requestStart(RECAL_QUICK)
            else toast("Kalibrasi cepat butuh satu kalibrasi lengkap yang berhasil. Tekan \"Kalibrasi\" dulu.")
        }
        btnCancel.setOnClickListener {
            // Belum sampai ke mesin (frame pertama belum selesai diproses)? Batalkan langsung di sini.
            val notSent = recalRequest.compareAndSet(RECAL_FULL, RECAL_NONE) ||
                recalRequest.compareAndSet(RECAL_QUICK, RECAL_NONE)
            if (notSent) {
                if (phaseSeen == DrowsinessEngine.Phase.RUNNING) applyUi(UiMode.RUNNING)
                else { analysisOn = false; applyUi(UiMode.INTRO) }
            } else {
                recalRequest.set(RECAL_CANCEL)
            }
        }
        btnViz.setOnClickListener {
            vizOn = !vizOn
            btnViz.text = if (vizOn) "Visual: nyala" else "Visual: mati"
            if (vizOn && uiMode == UiMode.RUNNING) {
                overlay.visibility = View.VISIBLE
            } else {
                overlay.visibility = View.GONE
                overlay.clear()
            }
        }
        btnDetail.setOnClickListener {
            detailOn = !detailOn
            tvDetail.visibility = if (detailOn) View.VISIBLE else View.GONE
        }
        btnTest.setOnClickListener {
            if (!testUi) {
                testUi = true
                testRequest.set(TEST_START)
                btnTest.text = getString(R.string.btn_test_stop)
                toast("Mode uji ±3 menit: ikuti aba-aba suara. Alarm tidak berbunyi selama uji (hanya dicatat).")
            } else {
                testRequest.set(TEST_STOP)
            }
        }
    }

    private fun updateSessionButtons() {
        btnCondition.text = "Kondisi: ${CONDITION_LABELS[conditionIdx]}"
        btnLightGate.text = if (lightGateChoice) "LightGate: aktif" else "LightGate: nonaktif"
        btnSchedule.text = if (scheduleChoice) "Jadwal uji: diperluas (+ponsel, +spion)" else "Jadwal uji: standar"
    }

    private fun loadSessionPrefs() {
        val p = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        etParticipant.setText(p.getString(PREF_ID, "") ?: "")
        etNote.setText(p.getString(PREF_NOTE, "") ?: "")
        conditionIdx = p.getInt(PREF_COND, 0).coerceIn(0, CONDITION_CODES.size - 1)
        lightGateChoice = p.getBoolean(PREF_LG, true)
        scheduleChoice = p.getBoolean(PREF_SCHED, false)
        updateSessionButtons()
    }

    /** Bagian nama file: huruf, angka, dan tanda hubung saja. */
    private fun cleanPart(s: String) = s.trim().replace(Regex("[^A-Za-z0-9-]+"), "-").trim('-').take(40)

    /**
     * Dipanggil saat "Mulai kalibrasi" ditekan di layar awal. Menyimpan isian, menetapkan LightGate, dan membuat
     * berkas log baru bila isian berbeda dari sesi sebelumnya (atau belum ada log).
     */
    private fun prepareSession() {
        currentFocus?.let {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
        }
        val id = cleanPart(etParticipant.text.toString())
        val note = cleanPart(etNote.text.toString())
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREF_ID, id).putString(PREF_NOTE, note)
            .putInt(PREF_COND, conditionIdx).putBoolean(PREF_LG, lightGateChoice).putBoolean(PREF_SCHED, scheduleChoice)
            .apply()
        lightGateOn = lightGateChoice
        testExtended = scheduleChoice
        val tag = listOf(id.ifEmpty { "tanpaID" }, CONDITION_CODES[conditionIdx], note, if (lightGateChoice) "LG1" else "LG0")
            .filter { it.isNotEmpty() }.joinToString("_")
        if (tag == sessionTag) return
        sessionTag = tag
        sessionLabel = "Sesi: $tag"
        val next = DiagnosticsLogger(
            getExternalFilesDir(null), "${tag}_${POSE_MODE.name}_${EYE_MODE.name}",
            ENABLE_CSV_LOG, ENABLE_LANDMARK_LOG
        )
        next.lastError?.let { Log.w(TAG, it); toast(it) }
        pendingLogger.getAndSet(next)?.close() // sesi yang belum sempat dipakai (Batal sebelum frame pertama)
    }

    /** Tombol kalibrasi apa pun: tampilkan panel hitung mundur dan nyalakan analisis. Hitung mundur dimulai di frame berikutnya. */
    private fun requestStart(kind: Int) {
        tvIntroNote.visibility = View.GONE
        recalRequest.set(kind)
        analysisOn = true
        applyUi(UiMode.PREPARING)
    }

    /** Tampilan per tahap. Dipanggil di thread UI. */
    private fun applyUi(mode: UiMode) {
        uiMode = mode
        fun show(v: View, on: Boolean) { v.visibility = if (on) View.VISIBLE else View.GONE }
        show(introPanel, mode == UiMode.INTRO)
        show(countdownPanel, mode == UiMode.PREPARING || mode == UiMode.COUNTDOWN)
        show(tvStatus, mode == UiMode.CALIBRATING || mode == UiMode.RUNNING)
        show(bottomPanel, mode == UiMode.RUNNING)
        show(tvDetail, detailOn)
        val vizVisible = mode == UiMode.RUNNING && vizOn
        show(overlay, vizVisible)
        if (!vizVisible) overlay.clear()
        if (mode == UiMode.PREPARING) {
            tvCountdown.text = "…"
            tvCountdownHint.text = "Menyiapkan kamera…"
        }
    }

    private fun uiModeFor(p: DrowsinessEngine.Phase): UiMode = when (p) {
        DrowsinessEngine.Phase.IDLE -> UiMode.INTRO
        DrowsinessEngine.Phase.COUNTDOWN -> UiMode.COUNTDOWN
        DrowsinessEngine.Phase.WAITING_FACE, DrowsinessEngine.Phase.CALIBRATING,
        DrowsinessEngine.Phase.CALIBRATING_CLOSED -> UiMode.CALIBRATING
        DrowsinessEngine.Phase.RUNNING -> UiMode.RUNNING
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(viewFinder.surfaceProvider) }
            // Resolusi analisis default CameraX (640x480) sudah cukup: MediaPipe memotong wajah ke 256x256.
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also { it.setAnalyzer(cameraExecutor, ::analyze) }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Log.e(TAG, "Gagal bind kamera", e)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Thread kamera: siapkan bitmap tegak lalu kirim ke MediaPipe. Frame dibuang bila MediaPipe masih sibuk. */
    private fun analyze(proxy: ImageProxy) {
        try {
            val now = android.os.SystemClock.uptimeMillis()
            if (!analysisOn || helper.isBusy() || now - lastSentMs < 1000L / MAX_FPS) return
            val k = nextBuf
            val src = proxy.toBitmap()
            val bmp = uprightCopy(src, proxy.imageInfo.rotationDegrees, k)
            src.recycle()
            lightGate.process(bmp, lastFaceRoi, lightGateOn)
            bufIRoi[k] = lightGate.lastMean
            bufGamma[k] = lightGate.gamma
            if (helper.detectAsync(bmp)) {
                lastSentMs = now
                nextBuf = 1 - k
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Gagal memproses frame", e)
        } finally {
            proxy.close()
        }
    }

    /** Putar ke orientasi tegak ke bitmap kerja ke-[k] (tanpa cermin: kamera analisis tidak tercermin). */
    private fun uprightCopy(src: Bitmap, rotation: Int, k: Int): Bitmap {
        val w = if (rotation % 180 == 0) src.width else src.height
        val h = if (rotation % 180 == 0) src.height else src.width
        var out = frameBufs[k]
        if (out == null || out.width != w || out.height != h) {
            out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            frameBufs[k] = out
        }
        rotMatrix.reset()
        rotMatrix.postRotate(rotation.toFloat())
        rect.set(0f, 0f, src.width.toFloat(), src.height.toFloat())
        rotMatrix.mapRect(rect)
        rotMatrix.postTranslate(-rect.left, -rect.top)
        Canvas(out).drawBitmap(src, rotMatrix, null)
        return out
    }

    // ===================== Callback MediaPipe (thread hasil, berurutan) =====================

    override fun onFace(
        landmarks: FloatArray?, imgW: Int, imgH: Int, tMs: Long, inferenceMs: Long, frame: Bitmap?, blend: FloatArray?
    ) {
        val k = if (frame != null && frame === frameBufs[1]) 1 else 0
        val iRoi = bufIRoi[k]
        val gamma = bufGamma[k]
        // Sesi baru dari layar awal: tutup log lama, pakai log baru mulai frame ini.
        pendingLogger.getAndSet(null)?.let { next -> logger?.close(); logger = next }
        val log = logger
        // Tombol dicatat ke lm_*.csv SEBELUM frame ini, lalu dijalankan pada frame yang sama (bisa diputar ulang).
        when (recalRequest.getAndSet(RECAL_NONE)) {
            RECAL_FULL -> { log?.event(tMs, "START_FULL"); engine.startCountdown(tMs, quick = false) }
            RECAL_QUICK -> {
                log?.event(tMs, "START_QUICK")
                if (!engine.startCountdown(tMs, quick = true)) {
                    runOnUiThread { toast("Belum ada kalibrasi lengkap: dijalankan sebagai kalibrasi lengkap.") }
                }
            }
            RECAL_CANCEL -> { log?.event(tMs, "CANCEL"); engine.cancelCountdown() }
        }
        val face = landmarks?.let { FacePoints.fromNormalized(it, imgW, imgH) }
        lastFaceRoi = landmarks?.let { roiOf(it) }

        // Getaran diambil sebelum mesin: gerbang guncangan (DrowsyConfig.motionGateDps) bawaannya mati.
        val mot = motion.stats.take()
        val r = engine.update(tMs, face, mot.gyroDps.takeUnless { it.isNaN() })
        phaseSeen = r.phase
        val notice = engine.consumeNotice()
        if (r.phase != lastPhase) {
            // Bunyi penanda: mulai langkah 1 (setelah 3-2-1), mulai pejam (langkah 2), selesai kalibrasi.
            // Tidak berbunyi saat Batal kembali ke deteksi.
            val fromCountdown = lastPhase == DrowsinessEngine.Phase.COUNTDOWN
            if (r.phase == DrowsinessEngine.Phase.CALIBRATING ||
                r.phase == DrowsinessEngine.Phase.CALIBRATING_CLOSED ||
                (r.phase == DrowsinessEngine.Phase.RUNNING && !fromCountdown)) alarm.cue()
            if (r.phase == DrowsinessEngine.Phase.RUNNING && !fromCountdown) {
                Log.i(TAG, "Kalibrasi selesai: ${engine.calibSummary}")
                log?.event(tMs, "CALIB," + engine.calibInfo()) // ambang sesi ini, dibaca alat analisis
            }
            if (r.phase == DrowsinessEngine.Phase.IDLE) analysisOn = false // kembali ke layar awal: MediaPipe berhenti
            lastCountdownSec = 0
            lastPhase = r.phase
            val mode = uiModeFor(r.phase)
            val status = StatusText.status(r)
            val color = StatusText.color(r)
            runOnUiThread {
                applyUi(mode)
                tvStatus.text = status
                tvStatus.setBackgroundColor(color)
            }
        }
        if (notice != null) {
            Log.i(TAG, notice)
            runOnUiThread {
                toast(notice)
                tvIntroNote.text = notice
                tvIntroNote.visibility = View.VISIBLE
            }
        }
        if (r.phase == DrowsinessEngine.Phase.COUNTDOWN) {
            if (r.countdownSec != lastCountdownSec) {
                lastCountdownSec = r.countdownSec
                alarm.tick()
            }
            val sec = r.countdownSec.toString()
            val hint = if (r.faceSeen) "Tatap lurus ke jalan, mata terbuka" else "Wajah belum terlihat: atur posisi ponsel"
            runOnUiThread {
                tvCountdown.text = sec
                tvCountdownHint.text = hint
            }
        }
        updateTest(tMs, r)
        val testing = test != null
        // Selama mode uji alarm tidak berbunyi (aba-aba tetap terdengar dan subjek tidak "dilatih" oleh alarm);
        // alarm tetap dihitung dan dicatat di log.
        alarm.set(!paused && !testing && r.phase == DrowsinessEngine.Phase.RUNNING && r.alarm)
        val viz = vizOn
        log?.record(tMs, iRoi, gamma, face, inferenceMs, r, viz, mot, test?.current?.kind?.logCode ?: "", blend)
        val eyeDisp = eyeShown.update(tMs, r.eyeScore)
        val pitchDisp = pitchShown.update(tMs, r.deltaPitch)

        // Bitmap milik hasil ini tidak ditimpa kamera sebelum callback ini selesai (dua bitmap bergantian).
        if (viz && r.phase == DrowsinessEngine.Phase.RUNNING) frame?.let { overlay.submit(it, overlayInfo(landmarks, r, iRoi, gamma, eyeDisp, pitchDisp)) }

        val calibOrRun = r.phase == DrowsinessEngine.Phase.RUNNING || r.phase == DrowsinessEngine.Phase.CALIBRATING ||
            r.phase == DrowsinessEngine.Phase.CALIBRATING_CLOSED || r.phase == DrowsinessEngine.Phase.WAITING_FACE
        if (calibOrRun && tMs - lastUiMs >= 160) {
            lastUiMs = tMs
            val status = test?.let { StatusText.testStatus(it, r) } ?: StatusText.status(r)
            val color = StatusText.color(r)
            val detail = StatusText.detail(
                r, engine, iRoi, gamma, helper.usingGpu, vizOn, log?.summary() ?: "diag: log tidak aktif", mot,
                lastTestSummary?.let { "Uji terakhir: $it" }
            ) + "\n" + sessionLabel + (if (helper.blendshapesOn) " · blendshape: aktif" else " · blendshape: mati")
            val quickOk = engine.canQuickRecalibrate
            runOnUiThread {
                tvStatus.text = status
                tvStatus.setBackgroundColor(color)
                if (detailOn) tvDetail.text = detail
                btnQuick.isEnabled = quickOk
            }
        }
    }

    /** Mulai/hentikan/lanjutkan mode uji. Dipanggil di thread hasil setiap frame. */
    private fun updateTest(tMs: Long, r: DrowsinessEngine.Result) {
        when (testRequest.getAndSet(TEST_NONE)) {
            TEST_START -> if (r.phase == DrowsinessEngine.Phase.RUNNING && test == null) {
                logger?.event(tMs, "TEST_START")
                test = TestRunner(TestScript.build(seed = tMs, reps = TEST_REPS, extended = testExtended)) { voice.say(it) }
                    .also { it.start(tMs) }
            } else if (test == null) {
                runOnUiThread {
                    toast("Mode uji hanya bisa dimulai setelah kalibrasi selesai.")
                    testUi = false
                    btnTest.text = getString(R.string.btn_test)
                }
            }
            TEST_STOP -> test?.let { finishTest(tMs, "dihentikan") }
        }
        val t = test ?: return
        if (r.phase != DrowsinessEngine.Phase.RUNNING) { finishTest(tMs, "dihentikan karena kalibrasi"); return }
        if (!t.update(tMs, r.alarmEye, r.alarmNod)) finishTest(tMs, "selesai")
    }

    private fun finishTest(tMs: Long, how: String) {
        val t = test ?: return
        test = null
        val lg = logger
        lg?.event(tMs, "TEST_END")
        val labels = t.labels(lg?.firstTMs ?: tMs)
        val s = t.summary()
        val text = s.text()
        val err = when {
            labels.isEmpty() -> null
            lg == null -> "log tidak aktif"
            else -> lg.writeLabels(labels, "uji $how: $text")
        }
        lastTestSummary = text
        Log.i(TAG, "Uji $how: $text (${labels.size} label -> labels_${lg?.baseName}.txt)")
        if (how != "selesai") voice.stop()
        runOnUiThread {
            testUi = false
            btnTest.text = getString(R.string.btn_test)
            toast("Uji $how. $text" + (err?.let { " (label gagal disimpan: $it)" } ?: ""))
        }
    }

    override fun onError(message: String) {
        runOnUiThread { toast(message) }
    }

    private fun overlayInfo(
        lm: FloatArray?, r: DrowsinessEngine.Result, iRoi: Double, gamma: Double, eyeDisp: Double?, pitchDisp: Double?
    ) = OverlayView.Info(
        landmarks = lm,
        headAxes = r.headAxes,
        eyeScore = eyeDisp,
        eyeEnter = engine.eye.enterThr,
        eyeExit = engine.eye.exitThr,
        eyeEnabled = r.eyeEnabled,
        closedFraction = r.closedFraction,
        voteRatio = engine.cfg.closeVoteRatio,
        deltaPitch = pitchDisp,
        nodEnter = engine.nod.effectiveEnterDeg,
        nodMs = r.nodMs,
        nodNeedMs = engine.cfg.nodDurationMs,
        iRoi = iRoi,
        gamma = gamma,
        alarmEye = r.alarmEye,
        alarmNod = r.alarmNod,
        eyeNote = if (eyeDisp == null) r.eyeNote else null
    )

    private fun roiOf(lm: FloatArray): FloatArray {
        var x0 = 1f; var y0 = 1f; var x1 = 0f; var y1 = 0f
        var i = 0
        while (i < lm.size) {
            val x = lm[i]; val y = lm[i + 1]
            if (x < x0) x0 = x; if (x > x1) x1 = x
            if (y < y0) y0 = y; if (y > y1) y1 = y
            i += 3
        }
        return floatArrayOf(x0, y0, x1, y1)
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            if (allPermissionsGranted()) startCamera()
            else { Toast.makeText(this, "Izin kamera diperlukan", Toast.LENGTH_LONG).show(); finish() }
        }
    }

    override fun onResume() {
        super.onResume()
        paused = false
        motion.start()
    }

    /**
     * Ke latar belakang (Home, layar mati, panggilan masuk): CameraX berhenti mengirim frame, jadi alarm yang sedang
     * menyala tidak akan pernah dimatikan oleh frame berikutnya. Matikan di sini, dan simpan log ke disk.
     */
    override fun onPause() {
        super.onPause()
        paused = true
        alarm.set(false)
        motion.stop()
        if (test != null) testRequest.set(TEST_STOP) // diproses di frame pertama setelah kembali
        voice.stop()
        logger?.flush()
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        setupExecutor.execute { helper.close() }
        setupExecutor.shutdown()
        alarm.release()
        voice.release()
        pendingLogger.getAndSet(null)?.close()
        logger?.close()
    }

    companion object {
        private const val TAG = "Skripsi"
        private const val REQUEST_CODE_PERMISSIONS = 10
        private val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)

        private const val RECAL_NONE = 0
        private const val RECAL_FULL = 1
        private const val RECAL_QUICK = 2
        private const val RECAL_CANCEL = 3

        private const val TEST_NONE = 0
        private const val TEST_START = 1
        private const val TEST_STOP = 2
        /** Jumlah putaran mode uji (tiap putaran: 1 pejam, 1 menunduk, 1 lirik). 4 putaran ±2,7 menit. */
        private const val TEST_REPS = 4
        /** Lama batang di layar menahan nilai terakhir saat data hilang sesaat (tampilan saja). */
        private const val DISPLAY_HOLD_MS = 500L

        /** Lama hitung mundur sebelum kalibrasi. Naikkan ke 5000 bila pada uji nyata terasa terburu-buru. */
        private const val COUNTDOWN_MS = 3000L

        // ---- Mode (usulan = HEAD_RELATIVE + POSE_COMPENSATED). Ganti untuk ablation, atau pakai ReplayMain. ----
        private val POSE_MODE = PoseMode.HEAD_RELATIVE
        private val EYE_MODE = EyeMode.POSE_COMPENSATED
        private const val TWO_POINT_CALIB = true

        // ---- Performa ponsel kelas bawah ----
        private const val PREFER_GPU = true        // otomatis jatuh ke CPU bila gagal
        private const val MAX_FPS = 15             // batas atas; > ini tidak menambah akurasi tapi menambah panas

        // ---- Eksperimen & log ----
        // LightGate aktif/nonaktif, ID partisipan, kondisi, dan catatan dipilih di layar awal (lihat prepareSession).
        /** Kondisi pengujian sesuai Tabel 3.2 (kode masuk ke nama file log). */
        private val CONDITION_CODES = arrayOf(
            "pendahuluan",
            "diam-tengah", "diam-kiri", "diam-kanan",
            "diam-mesin-goyang",
            "jalan-sadar-tengah", "jalan-sadar-kiri", "jalan-sadar-kanan",
            "jalan-penumpang",
            "malam-jalan-sadar",
            "redup-diam"
        )
        private val CONDITION_LABELS = arrayOf<CharSequence>(
            "Uji pendahuluan (penulis)",
            "Motor diam, kamera tengah", "Motor diam, kamera kiri", "Motor diam, kamera kanan",
            "Motor diam, mesin menyala, kemudi digoyang",
            "Motor berjalan, sadar, kamera tengah", "Motor berjalan, sadar, kamera kiri",
            "Motor berjalan, sadar, kamera kanan",
            "Motor berjalan, partisipan penumpang",
            "Malam, motor berjalan, pengendara sadar",
            "Cahaya rendah, motor diam"
        )
        private const val PREFS = "sesi"
        private const val PREF_ID = "id"
        private const val PREF_NOTE = "catatan"
        private const val PREF_COND = "kondisi"
        private const val PREF_LG = "lightgate"
        private const val PREF_SCHED = "jadwal_diperluas"
        private const val ENABLE_CSV_LOG = true
        private const val ENABLE_LANDMARK_LOG = true
    }
}

/** Tahap tampilan layar. PREPARING = tombol sudah ditekan, menunggu frame pertama sebelum hitung mundur. */
private enum class UiMode { INTRO, PREPARING, COUNTDOWN, CALIBRATING, RUNNING }
