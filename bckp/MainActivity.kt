package com.example.drowsinessdetectionapp

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.opencv.android.OpenCVLoader
import org.opencv.core.Rect
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    private lateinit var viewFinder: PreviewView
    private lateinit var tvStatus: TextView
    private lateinit var cameraExecutor: ExecutorService

    // Modul Skripsi
    private lateinit var faceDetector: YuNetFaceDetector
    private lateinit var imageProcessor: ImageProcessor
    private lateinit var eyeAnalyzer: EyeRoiAnalyzer
    private lateinit var engine: DrowsinessEngine

    private var isYuNetInitialized = false
    private var lastFaceRect: Rect? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        viewFinder = findViewById(R.id.viewFinder)
        tvStatus = findViewById(R.id.tvStatus)
        cameraExecutor = Executors.newSingleThreadExecutor()

        if (OpenCVLoader.initDebug()) {
            Log.d("OpenCV", "OpenCV terinisialisasi!")
            imageProcessor = ImageProcessor()
            eyeAnalyzer = EyeRoiAnalyzer()

            // Konfigurasi parameter mesin waktu (bisa disesuaikan di DrowsyConfig)
            val config = DrowsyConfig(
                nodSign = 1.0,               // Sumbu pitch yang sudah kamu temukan pas
                nodEnterDeg = 12.0,
                nodExitDeg = 8.0,
                nodDurationMs = 300L,        // Respon menunduk lebih cepat
                closeEnter = 0.65,           // Naikkan sedikit (misal 0.60) agar lebih sensitif mendeteksi mata menyipit/merem
                closedDurationMs = 800L      // Durasi mata terpejam sebelum alarm bunyi (ms)
            )
            engine = DrowsinessEngine(config)
            faceDetector = YuNetFaceDetector(this)
        } else {
            Toast.makeText(this, "Gagal meload OpenCV!", Toast.LENGTH_LONG).show()
            return
        }

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, REQUEST_CODE_PERMISSIONS)
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            val cameraProvider: ProcessCameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(viewFinder.surfaceProvider)
            }

            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { imageProxy -> processFrame(imageProxy) }
                }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, imageAnalyzer
                )
            } catch (exc: Exception) {
                Log.e("CameraX", "Gagal bind use case", exc)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
    private fun processFrame(imageProxy: ImageProxy) {
        try {
            val image = imageProxy.image ?: return
            val tMs = SystemClock.elapsedRealtime()
            val rotation = imageProxy.imageInfo.rotationDegrees

            // 1. Pipeline ImageProcessor (CLAHE pada YUV, lalu konversi BGR)
            imageProcessor.loadFrame(image, rotation)
            val iRoi = imageProcessor.computeRoiMean(imageProcessor.gray, lastFaceRect)
            if (imageProcessor.updateClaheState(iRoi)) {
                imageProcessor.applyClahe()
            }
            imageProcessor.finishBgr()

            // 2. Deteksi Wajah YuNet
            val bgr = imageProcessor.bgr
            if (!isYuNetInitialized) {
                faceDetector.initialize(bgr.width(), bgr.height())
                isYuNetInitialized = true
            } else {
                faceDetector.setInputSize(bgr.width(), bgr.height())
            }

            val facesMat = faceDetector.detect(bgr)
            val face = imageProcessor.largestFace(facesMat)
            lastFaceRect = face?.box

            // 3. Ekstraksi Pose 3D dan ROI Mata
            var pose: HeadPose? = null
            var rEyeA: Double? = null
            var rEyeB: Double? = null

            if (face != null) {
                pose = imageProcessor.estimateHeadPose(face, bgr.width(), bgr.height())

                // Jika posisi kepala memenuhi syarat untuk membaca mata
                if (engine.eyesUsable(pose?.yaw)) {
                    val p = face.landmarks
                    // Jarak antar pupil mata (dInter)
                    val dInter = Math.hypot((p[2] - p[0]).toDouble(), (p[3] - p[1]).toDouble())

                    // Ukur Mata A (Kanan citra)
                    val measA = eyeAnalyzer.measure(imageProcessor.gray, p[0].toDouble(), p[1].toDouble(), dInter)
                    if (measA.valid) rEyeA = measA.ratio

                    // Ukur Mata B (Kiri citra)
                    val measB = eyeAnalyzer.measure(imageProcessor.gray, p[2].toDouble(), p[3].toDouble(), dInter)
                    if (measB.valid) rEyeB = measB.ratio
                }
            }

            // 4. Masukkan semua data ke Otak Mesin Drowsiness
            val result = engine.update(
                tMs = tMs,
                faceVisible = face != null,
                rawPitch = pose?.pitch,
                yaw = pose?.yaw,
                rEyeA = rEyeA,
                rEyeB = rEyeB
            )

            // 5. Perbarui Tampilan Antarmuka
            val statusText = when (result.phase) {
                DrowsinessEngine.Phase.WAITING_FACE -> "Menunggu Wajah..."
                DrowsinessEngine.Phase.CALIBRATING -> "Kalibrasi: ${(result.calibProgress * 100).toInt()}% (Lihat lurus)"
                DrowsinessEngine.Phase.RUNNING -> {
                    if (result.alarm) "⚠️ BAHAYA: MICROSLEEP! ⚠️" else "Aman (Terdeteksi)"
                }
            }

            val detailText = String.format(
                Locale.US,
                "Pitch Δ: %s\nStatus Mata: %s (R_hw: %s)",
                result.deltaPitch?.let { "%.1f".format(it) } ?: "-",
                result.eyeState.name,
                result.eyeScore?.let { "%.2f".format(it) } ?: "-"
            )

            runOnUiThread {
                tvStatus.text = "$statusText\n\n$detailText"
            }

            facesMat?.release()
        } catch (e: Exception) {
            Log.e("Skripsi", "Error pada frame", e)
        } finally {
            imageProxy.close()
        }
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS && allPermissionsGranted()) {
            startCamera()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        if (::imageProcessor.isInitialized) imageProcessor.release()
        if (::eyeAnalyzer.isInitialized) eyeAnalyzer.release()
    }

    companion object {
        private const val REQUEST_CODE_PERMISSIONS = 10
        private val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)
    }
}