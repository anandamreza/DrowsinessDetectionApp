package com.example.drowsinessdetectionapp

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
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

/**
 * v5: MediaPipe Face Landmarker + pose kepala relatif (Procrustes) + EAR terkompensasi pose + kalibrasi 2 titik.
 * Tanpa OpenCV. Alur per frame:
 *   CameraX (RGBA) -> putar ke tegak -> LightGate (gamma adaptif bila gelap) -> MediaPipe (async, maks 1 frame)
 *   -> FacePoints -> DrowsinessEngine -> alarm + UI + log.
 * Tekan lama teks status = kalibrasi ulang.
 */
class MainActivity : ComponentActivity(), FaceLandmarkerHelper.Listener {

    private lateinit var viewFinder: PreviewView
    private lateinit var tvStatus: TextView
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var setupExecutor: ExecutorService

    private lateinit var helper: FaceLandmarkerHelper
    private lateinit var engine: DrowsinessEngine
    private lateinit var alarm: AlarmController
    private lateinit var logger: DiagnosticsLogger
    private val lightGate = LightGate()

    // Bitmap kerja yang dipakai ulang (aman karena maksimal 1 frame sedang diproses MediaPipe)
    private var frameBmp: Bitmap? = null
    private val rotMatrix = Matrix()
    private val rect = RectF()

    @Volatile private var lastFaceRoi: FloatArray? = null
    @Volatile private var recalRequested = false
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
        tvStatus = findViewById(R.id.tvStatus)
        cameraExecutor = Executors.newSingleThreadExecutor()
        setupExecutor = Executors.newSingleThreadExecutor()

        tvStatus.setOnLongClickListener {
            recalRequested = true
            Toast.makeText(this, "Kalibrasi ulang: motor diam, tatap lurus KE JALAN", Toast.LENGTH_SHORT).show()
            true
        }

        engine = DrowsinessEngine(
            DrowsyConfig(
                poseMode = POSE_MODE,
                eyeMode = EYE_MODE,
                twoPointCalib = TWO_POINT_CALIB
            )
        )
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
            if (helper.isBusy() || now - lastSentMs < 1000L / MAX_FPS) return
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
        if (recalRequested) {
            recalRequested = false
            engine.recalibrate()
        }
        val face = landmarks?.let { FacePoints.fromNormalized(it, imgW, imgH) }
        lastFaceRoi = landmarks?.let { roiOf(it) }

        val r = engine.update(tMs, face)
        if (r.phase != lastPhase) {
            // Bunyi penanda: mulai pejam (langkah 2) dan selesai kalibrasi (boleh buka mata / mulai jalan)
            if (r.phase == DrowsinessEngine.Phase.CALIBRATING_CLOSED || r.phase == DrowsinessEngine.Phase.RUNNING) alarm.cue()
            lastPhase = r.phase
        }
        alarm.set(r.phase == DrowsinessEngine.Phase.RUNNING && r.alarm)
        logger.record(tMs, lastIRoi, lastGamma, face, inferenceMs, r)

        if (tMs - lastUiMs >= 160) {
            lastUiMs = tMs
            val text = uiText(r)
            runOnUiThread { tvStatus.text = text }
        }
    }

    override fun onError(message: String) {
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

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

    private fun uiText(r: DrowsinessEngine.Result): String {
        val status = when (r.phase) {
            DrowsinessEngine.Phase.WAITING_FACE -> "Menunggu wajah... (motor diam, tatap lurus ke jalan)"
            DrowsinessEngine.Phase.CALIBRATING -> "Kalibrasi 1/2: ${(r.calibProgress * 100).toInt()}% - tatap lurus KE JALAN, mata terbuka"
            DrowsinessEngine.Phase.CALIBRATING_CLOSED -> "Kalibrasi 2/2: PEJAMKAN MATA sampai bunyi ${(r.calibProgress * 100).toInt()}%"
            DrowsinessEngine.Phase.RUNNING -> when {
                r.alarmEye && r.alarmNod -> "BAHAYA: MATA TERPEJAM + MENUNDUK!"
                r.alarmEye -> "BAHAYA: MATA TERPEJAM!"
                r.alarmNod -> if (r.nodAssumed) "BAHAYA: MENUNDUK (wajah hilang)!" else "BAHAYA: MENUNDUK!"
                else -> "Aman"
            }
        }
        fun f(v: Double?, d: Int = 0) = v?.let { String.format(Locale.US, "%.${d}f", it) } ?: "-"
        return buildString {
            append(status).append('\n')
            append("Kepala (relatif netral): P ").append(f(r.pitch)).append(" Y ").append(f(r.yaw))
                .append(" R ").append(f(r.roll)).append(" | Δ menunduk ").append(f(r.deltaPitch, 1))
                .append(" (ambang ").append(f(engine.nod.effectiveEnterDeg)).append("°)\n")
            append("Posisi kamera thd wajah: az ").append(f(r.viewAz)).append("° el ").append(f(r.viewEl)).append("°\n")
            append("Mata: ").append(r.eyeState.name).append(" skor ").append(f(r.eyeScore, 2))
                .append(" (ambang ").append(f(engine.eye.enterThr, 2)).append(") tertutup ")
                .append(f(r.closedFraction * 100)).append("%")
            if (r.phase == DrowsinessEngine.Phase.RUNNING && !r.eyeEnabled) append("  [MODUL MATA NONAKTIF]")
            append('\n')
            append("Cahaya Ī_ROI ").append(f(lastIRoi)).append(" | gamma ").append(f(lastGamma, 2))
                .append(" | ").append(if (helper.usingGpu) "GPU" else "CPU").append('\n')
            append(logger.summary())
            if (r.phase == DrowsinessEngine.Phase.RUNNING) append('\n').append(engine.calibSummary)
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
