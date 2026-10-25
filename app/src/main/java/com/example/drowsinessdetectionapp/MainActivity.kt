package com.example.drowsinessdetectionapp

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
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
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * v5.1: MediaPipe Face Landmarker + pose kepala relatif (Procrustes) + EAR terkompensasi pose + kalibrasi 2 titik.
 * Alur per frame:
 *   CameraX (RGBA) -> putar ke tegak -> LightGate (gamma adaptif bila gelap) -> MediaPipe (async, maks 1 frame)
 *   -> FacePoints -> DrowsinessEngine -> alarm + UI + log (+ OverlayView bila tombol Visual menyala).
 *
 * Perubahan v5.3 (alur mulai):
 *  - Tidak ada kalibrasi otomatis. Layar awal: pratinjau kamera digelapkan + teks + tombol "Mulai kalibrasi".
 *    MediaPipe belum berjalan di layar awal (tanpa beban baterai/panas).
 *  - Setiap kalibrasi (awal, Kalibrasi, Kalib. cepat) didahului hitung mundur 3-2-1 berbunyi, dengan tombol Batal.
 *  - Rincian, tombol, dan visualisasi baru tampil setelah kalibrasi selesai.
 *  - Tombol dicatat ke lm_*.csv (#EV) supaya ReplayMain bisa memutar ulang dengan titik mulai kalibrasi yang sama.
 *
 * Perubahan v5.1 (tampilan saja, logika deteksi sama dengan v5):
 *  - Tombol "Kalibrasi" (lengkap: mata terbuka lalu terpejam) dan "Kalib. cepat" (mata terbuka saja, setelah ponsel dipindah).
 *  - Tombol "Visual": overlay titik MediaPipe, sumbu kepala, batang EAR/menunduk/cahaya. Default mati.
 *  - Tombol "Rincian": sembunyikan/tampilkan panel angka kecil.
 *  - Status dipisah: satu baris besar di atas, rincian kecil di bawah, supaya wajah tidak tertutup.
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
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var setupExecutor: ExecutorService

    private lateinit var helper: FaceLandmarkerHelper
    private lateinit var engine: DrowsinessEngine
    private lateinit var alarm: AlarmController
    private lateinit var logger: DiagnosticsLogger
    private val lightGate = LightGate()

    // Bitmap kerja yang dipakai ulang (aman karena maksimal 1 frame sedang diproses MediaPipe)
    @Volatile private var frameBmp: Bitmap? = null
    private val rotMatrix = Matrix()
    private val rect = RectF()

    @Volatile private var lastFaceRoi: FloatArray? = null
    /** Permintaan kalibrasi dari tombol (thread UI), dieksekusi di thread hasil MediaPipe bersama engine.update(). */
    private val recalRequest = AtomicInteger(RECAL_NONE)
    @Volatile private var vizOn = false
    /** false di layar awal: frame kamera tidak dikirim ke MediaPipe. */
    @Volatile private var analysisOn = false
    /** Fase terakhir yang dilihat thread hasil (dibaca thread UI saat Batal ditekan sebelum frame pertama). */
    @Volatile private var phaseSeen = DrowsinessEngine.Phase.IDLE
    private var lastCountdownSec = 0
    private var uiMode = UiMode.INTRO
    private var detailOn = true
    @Volatile private var lastIRoi = 0.0
    @Volatile private var lastGamma = 1.0
    private var lastSentMs = 0L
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
        logger = DiagnosticsLogger(
            getExternalFilesDir(null), "${POSITION_TAG}_${POSE_MODE.name}_${EYE_MODE.name}",
            ENABLE_CSV_LOG, ENABLE_LANDMARK_LOG
        )
        logger.lastError?.let { Log.w(TAG, it) }

        helper = FaceLandmarkerHelper(this, this, preferGpu = PREFER_GPU)
        setupExecutor.execute { helper.setup() }

        if (allPermissionsGranted()) startCamera()
        else ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, REQUEST_CODE_PERMISSIONS)
    }

    private fun setupButtons() {
        btnStart.setOnClickListener { requestStart(RECAL_FULL) }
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
            val src = proxy.toBitmap()
            val bmp = uprightCopy(src, proxy.imageInfo.rotationDegrees)
            src.recycle()
            lightGate.process(bmp, lastFaceRoi, LIGHT_GATE_ENABLED)
            lastIRoi = lightGate.lastMean
            lastGamma = lightGate.gamma
            if (helper.detectAsync(bmp)) lastSentMs = now
        } catch (e: Throwable) {
            Log.e(TAG, "Gagal memproses frame", e)
        } finally {
            proxy.close()
        }
    }

    /** Putar ke orientasi tegak ke bitmap kerja yang dipakai ulang (tanpa cermin: kamera analisis tidak tercermin). */
    private fun uprightCopy(src: Bitmap, rotation: Int): Bitmap {
        val w = if (rotation % 180 == 0) src.width else src.height
        val h = if (rotation % 180 == 0) src.height else src.width
        var out = frameBmp
        if (out == null || out.width != w || out.height != h) {
            out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            frameBmp = out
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

    override fun onFace(landmarks: FloatArray?, imgW: Int, imgH: Int, tMs: Long, inferenceMs: Long) {
        // Tombol dicatat ke lm_*.csv SEBELUM frame ini, lalu dijalankan pada frame yang sama (bisa diputar ulang).
        when (recalRequest.getAndSet(RECAL_NONE)) {
            RECAL_FULL -> { logger.event(tMs, "START_FULL"); engine.startCountdown(tMs, quick = false) }
            RECAL_QUICK -> {
                logger.event(tMs, "START_QUICK")
                if (!engine.startCountdown(tMs, quick = true)) {
                    runOnUiThread { toast("Belum ada kalibrasi lengkap: dijalankan sebagai kalibrasi lengkap.") }
                }
            }
            RECAL_CANCEL -> { logger.event(tMs, "CANCEL"); engine.cancelCountdown() }
        }
        val face = landmarks?.let { FacePoints.fromNormalized(it, imgW, imgH) }
        lastFaceRoi = landmarks?.let { roiOf(it) }

        val r = engine.update(tMs, face)
        phaseSeen = r.phase
        val notice = engine.consumeNotice()
        if (r.phase != lastPhase) {
            // Bunyi penanda: mulai langkah 1 (setelah 3-2-1), mulai pejam (langkah 2), selesai kalibrasi.
            // Tidak berbunyi saat Batal kembali ke deteksi.
            val fromCountdown = lastPhase == DrowsinessEngine.Phase.COUNTDOWN
            if (r.phase == DrowsinessEngine.Phase.CALIBRATING ||
                r.phase == DrowsinessEngine.Phase.CALIBRATING_CLOSED ||
                (r.phase == DrowsinessEngine.Phase.RUNNING && !fromCountdown)) alarm.cue()
            if (r.phase == DrowsinessEngine.Phase.RUNNING && !fromCountdown) Log.i(TAG, "Kalibrasi selesai: ${engine.calibSummary}")
            if (r.phase == DrowsinessEngine.Phase.IDLE) analysisOn = false // kembali ke layar awal: MediaPipe berhenti
            lastCountdownSec = 0
            lastPhase = r.phase
            val mode = uiModeFor(r.phase)
            val status = statusText(r)
            val color = statusColor(r)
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
        alarm.set(r.phase == DrowsinessEngine.Phase.RUNNING && r.alarm)
        val viz = vizOn
        logger.record(tMs, lastIRoi, lastGamma, face, inferenceMs, r, viz)

        // Bitmap yang baru diproses MediaPipe masih utuh di sini: kamera tidak menulis frame baru sebelum callback ini selesai.
        if (viz && r.phase == DrowsinessEngine.Phase.RUNNING) frameBmp?.let { overlay.submit(it, overlayInfo(landmarks, r)) }

        val calibOrRun = r.phase == DrowsinessEngine.Phase.RUNNING || r.phase == DrowsinessEngine.Phase.CALIBRATING ||
            r.phase == DrowsinessEngine.Phase.CALIBRATING_CLOSED || r.phase == DrowsinessEngine.Phase.WAITING_FACE
        if (calibOrRun && tMs - lastUiMs >= 160) {
            lastUiMs = tMs
            val status = statusText(r)
            val color = statusColor(r)
            val detail = detailText(r)
            val quickOk = engine.canQuickRecalibrate
            runOnUiThread {
                tvStatus.text = status
                tvStatus.setBackgroundColor(color)
                if (detailOn) tvDetail.text = detail
                btnQuick.isEnabled = quickOk
            }
        }
    }

    override fun onError(message: String) {
        runOnUiThread { toast(message) }
    }

    private fun overlayInfo(lm: FloatArray?, r: DrowsinessEngine.Result) = OverlayView.Info(
        landmarks = lm,
        headAxes = r.headAxes,
        phase = r.phase,
        eyeScore = r.eyeScore,
        eyeEnter = engine.eye.enterThr,
        eyeExit = engine.eye.exitThr,
        eyeEnabled = r.eyeEnabled,
        closedFraction = r.closedFraction,
        voteRatio = engine.cfg.closeVoteRatio,
        deltaPitch = r.deltaPitch,
        nodEnter = engine.nod.effectiveEnterDeg,
        nodMs = r.nodMs,
        nodNeedMs = engine.cfg.nodDurationMs,
        iRoi = lastIRoi,
        gamma = lastGamma,
        alarmEye = r.alarmEye,
        alarmNod = r.alarmNod,
        eyeNote = r.eyeNote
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

    /** Lapis 1: satu status besar. */
    private fun statusText(r: DrowsinessEngine.Result): String {
        val p = (r.calibProgress * 100).toInt()
        return when (r.phase) {
            DrowsinessEngine.Phase.IDLE -> ""
            DrowsinessEngine.Phase.COUNTDOWN -> "Bersiap ${r.countdownSec}"
            DrowsinessEngine.Phase.WAITING_FACE -> "Menunggu wajah · motor diam, tatap jalan"
            DrowsinessEngine.Phase.CALIBRATING ->
                if (r.quickCalibration) "Kalibrasi cepat $p% · tatap lurus KE JALAN"
                else "Kalibrasi 1/2 $p% · tatap lurus KE JALAN, mata terbuka"
            DrowsinessEngine.Phase.CALIBRATING_CLOSED -> "Kalibrasi 2/2 $p% · PEJAMKAN MATA sampai bunyi"
            DrowsinessEngine.Phase.RUNNING -> when {
                r.alarmEye && r.alarmNod -> "BAHAYA: MATA TERPEJAM + MENUNDUK"
                r.alarmEye -> "BAHAYA: MATA TERPEJAM"
                r.alarmNod -> if (r.nodAssumed) "BAHAYA: MENUNDUK (wajah hilang)" else "BAHAYA: MENUNDUK"
                else -> "Aman"
            }
        }
    }

    private fun statusColor(r: DrowsinessEngine.Result): Int = when (r.phase) {
        DrowsinessEngine.Phase.IDLE, DrowsinessEngine.Phase.COUNTDOWN,
        DrowsinessEngine.Phase.WAITING_FACE -> Color.argb(153, 0, 0, 0)
        DrowsinessEngine.Phase.CALIBRATING, DrowsinessEngine.Phase.CALIBRATING_CLOSED -> Color.argb(204, 141, 110, 0)
        DrowsinessEngine.Phase.RUNNING -> if (r.alarm) Color.argb(230, 198, 40, 40) else Color.argb(153, 46, 125, 50)
    }

    /** Lapis 2: rincian kecil (baris pendek supaya tidak membungkus di layar sempit). */
    private fun detailText(r: DrowsinessEngine.Result): String {
        fun f(v: Double?, d: Int = 0) = v?.let { String.format(Locale.US, "%.${d}f", it) } ?: "-"
        return buildString {
            append("Kepala P ").append(f(r.pitch)).append(" Y ").append(f(r.yaw)).append(" R ").append(f(r.roll))
                .append(" | Δ ").append(f(r.deltaPitch, 1)).append('/').append(f(engine.nod.effectiveEnterDeg)).append("°\n")
            append("Kamera az ").append(f(r.viewAz)).append("° el ").append(f(r.viewEl)).append("° | fit ")
                .append(f(r.fitError, 3)).append('\n')
            append("Mata ").append(r.eyeState.name).append(" skor ").append(f(r.eyeScore, 2)).append('/')
                .append(f(engine.eye.enterThr, 2)).append(" | tutup ").append(f(r.closedFraction * 100)).append('%')
            if (r.phase == DrowsinessEngine.Phase.RUNNING && !r.eyeEnabled) append(" [MATA NONAKTIF]")
            else r.eyeNote?.let { append(" [").append(it).append(']') }
            append('\n')
            append("Cahaya Ī ").append(f(lastIRoi)).append(" γ ").append(f(lastGamma, 2)).append(" | ")
                .append(if (helper.usingGpu) "GPU" else "CPU").append(" | visual ").append(if (vizOn) "nyala" else "mati")
                .append('\n')
            append(logger.summary())
        }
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

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        setupExecutor.execute { helper.close() }
        setupExecutor.shutdown()
        alarm.release()
        logger.close()
    }

    companion object {
        private const val TAG = "Skripsi"
        private const val REQUEST_CODE_PERMISSIONS = 10
        private val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)

        private const val RECAL_NONE = 0
        private const val RECAL_FULL = 1
        private const val RECAL_QUICK = 2
        private const val RECAL_CANCEL = 3

        /** Lama hitung mundur sebelum kalibrasi. Naikkan ke 5000 bila pada uji nyata terasa terburu-buru. */
        private const val COUNTDOWN_MS = 3000L

        // ---- Mode (usulan = HEAD_RELATIVE + POSE_COMPENSATED). Ganti untuk ablation, atau pakai ReplayMain. ----
        private val POSE_MODE = PoseMode.HEAD_RELATIVE
        private val EYE_MODE = EyeMode.POSE_COMPENSATED
        private const val TWO_POINT_CALIB = true

        // ---- Performa ponsel kelas bawah ----
        private const val PREFER_GPU = true        // otomatis jatuh ke CPU bila gagal
        private const val MAX_FPS = 15             // batas atas; > ini tidak menambah akurasi tapi menambah panas
        private const val LIGHT_GATE_ENABLED = true

        // ---- Eksperimen & log ----
        /** Ubah setiap kali ponsel dipindah (mis. "depan", "stang_tengah", "stang_kiri"). Masuk ke nama file log. */
        private const val POSITION_TAG = "stang_tengah"
        private const val ENABLE_CSV_LOG = true
        private const val ENABLE_LANDMARK_LOG = true
    }
}

/** Tahap tampilan layar. PREPARING = tombol sudah ditekan, menunggu frame pertama sebelum hitung mundur. */
private enum class UiMode { INTRO, PREPARING, COUNTDOWN, CALIBRATING, RUNNING }
