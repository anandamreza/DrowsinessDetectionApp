package com.example.drowsinessdetectionapp

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pembungkus MediaPipe Face Landmarker (mode LIVE_STREAM) yang dioptimalkan untuk ponsel kelas bawah:
 *  - delegate GPU dulu, otomatis jatuh ke CPU bila GPU gagal dibuat atau error saat berjalan;
 *  - satu wajah, tanpa blendshape (tidak dipakai, menghemat waktu);
 *  - maksimal SATU frame sedang diproses (flag [busy]); frame baru saat sibuk langsung dibuang, sehingga antrean
 *    tidak menumpuk dan latensi tidak membengkak ketika ponsel panas/throttling;
 *  - [busy] dilepas begitu hasil keluar, SEBELUM listener bekerja, sehingga kamera bisa menyiapkan frame berikutnya
 *    selagi hasil diproses. Karena itu pemanggil wajib memakai minimal DUA bitmap bergantian (lihat MainActivity),
 *    dan bitmap milik hasil ini diberikan ke listener sebagai [Listener.onFace] frame;
 *  - pada mode video/live, MediaPipe melacak wajah antar frame sehingga detektor wajah tidak perlu dijalankan
 *    setiap frame.
 *
 * Callback [Listener.onFace] dipanggil di thread internal MediaPipe, berurutan (satu per frame).
 */
class FaceLandmarkerHelper(
    private val context: Context,
    private val listener: Listener,
    private val preferGpu: Boolean = true
) {

    interface Listener {
        /**
         * @param landmarks [x0,y0,z0, x1,y1,z1, ...] ter-normalisasi (478 titik) atau null bila tidak ada wajah.
         * @param imgW,imgH ukuran bitmap yang diproses (setelah rotasi).
         * @param tMs timestamp frame (ms, uptime) yang diberikan saat [detectAsync].
         * @param inferenceMs waktu dari pengiriman frame sampai hasil keluar.
         * @param frame bitmap yang diproses untuk hasil ini (jangan diubah; berlaku sampai callback berikutnya).
         * @param blend blendshape [eyeBlinkLeft, eyeBlinkRight, eyeLookDownLeft, eyeLookDownRight] (0..1) bila
         *              [ENABLE_BLENDSHAPES]; null bila mati atau tidak ada wajah. Hanya dicatat, tidak dipakai deteksi.
         */
        fun onFace(
            landmarks: FloatArray?, imgW: Int, imgH: Int, tMs: Long, inferenceMs: Long, frame: Bitmap?,
            blend: FloatArray?
        )
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "FaceLandmarker"
        const val MODEL_ASSET = "face_landmarker.task"
        private const val STUCK_MS = 1500L

        /**
         * Keluaran blendshape MediaPipe. Dinyalakan sejak 23 November untuk MENCATAT sinyal pembeda melirik vs
         * memejam (eyeBlink, eyeLookDown) di log; belum dipakai keputusan. Bila laju turun nyata (bandingkan kolom
         * inferMs dengan rekaman sebelumnya, sekitar 55 ms), ubah ke false lalu build ulang.
         */
        const val ENABLE_BLENDSHAPES = true

        /** Urutan kolom blendshape di log (nama kategori MediaPipe). */
        val BLEND_NAMES = listOf("eyeBlinkLeft", "eyeBlinkRight", "eyeLookDownLeft", "eyeLookDownRight")
    }

    @Volatile private var landmarker: FaceLandmarker? = null
    @Volatile var usingGpu = false
        private set
    /** true bila landmarker berjalan dengan keluaran blendshape (bisa false bila model/perangkat menolaknya). */
    @Volatile var blendshapesOn = false
        private set

    private val busy = AtomicBoolean(false)
    @Volatile private var busySinceMs = 0L
    @Volatile private var lastTs = 0L
    @Volatile private var curW = 0
    @Volatile private var curH = 0
    @Volatile private var curBitmap: Bitmap? = null

    /** Panggil di thread latar (memuat model memakan waktu). */
    fun setup() {
        landmarker?.close()
        landmarker = null
        if (preferGpu && tryCreateAny(Delegate.GPU)) {
            usingGpu = true
        } else if (tryCreateAny(Delegate.CPU)) {
            usingGpu = false
        } else {
            Log.e(TAG, "Face Landmarker gagal dimuat")
            listener.onError("Gagal memuat Face Landmarker. Pastikan $MODEL_ASSET ada di app/src/main/assets.")
            return
        }
        Log.i(TAG, "Face Landmarker siap, delegate=${if (usingGpu) "GPU" else "CPU"}, blendshape=$blendshapesOn")
    }

    /** Coba dengan blendshape dulu (bila diaktifkan); bila gagal, ulangi tanpa blendshape agar aplikasi tetap jalan. */
    private fun tryCreateAny(delegate: Delegate): Boolean {
        if (ENABLE_BLENDSHAPES && tryCreate(delegate, true)) { blendshapesOn = true; return true }
        blendshapesOn = false
        return tryCreate(delegate, false)
    }

    private fun tryCreate(delegate: Delegate, blend: Boolean): Boolean = try {
        val base = BaseOptions.builder()
            .setModelAssetPath(MODEL_ASSET)
            .setDelegate(delegate)
            .build()
        val options = FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumFaces(1)
            .setMinFaceDetectionConfidence(0.5f)
            .setMinFacePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .setOutputFaceBlendshapes(blend)
            .setResultListener(this::onResult)
            .setErrorListener(this::onRuntimeError)
            .build()
        landmarker = FaceLandmarker.createFromOptions(context, options)
        true
    } catch (e: Throwable) {
        Log.w(TAG, "Gagal membuat Face Landmarker dengan $delegate (blendshape=$blend)", e)
        false
    }

    /** true bila frame sebelumnya masih diproses (frame baru sebaiknya dibuang). */
    fun isBusy(): Boolean {
        if (!busy.get()) return false
        if (SystemClock.uptimeMillis() - busySinceMs > STUCK_MS) { // pengaman: hasil tidak pernah datang
            busy.set(false)
            return false
        }
        return true
    }

    /**
     * Kirim satu frame. Bitmap TIDAK boleh diubah sampai callback hasilnya SELESAI; karena [busy] dilepas di awal
     * callback, pemanggil harus bergantian memakai minimal dua bitmap.
     * @return false bila frame tidak dikirim.
     */
    fun detectAsync(bitmap: Bitmap): Boolean {
        val lm = landmarker ?: return false
        if (!busy.compareAndSet(false, true)) return false
        var ts = SystemClock.uptimeMillis()
        if (ts <= lastTs) ts = lastTs + 1 // MediaPipe mensyaratkan timestamp naik ketat
        lastTs = ts
        busySinceMs = ts
        curW = bitmap.width
        curH = bitmap.height
        curBitmap = bitmap
        return try {
            val mp: MPImage = BitmapImageBuilder(bitmap).build()
            lm.detectAsync(mp, ts)
            true
        } catch (e: Throwable) {
            busy.set(false)
            Log.e(TAG, "detectAsync gagal", e)
            false
        }
    }

    private fun onResult(result: FaceLandmarkerResult, input: MPImage) {
        val ts = result.timestampMs()
        val infer = SystemClock.uptimeMillis() - ts
        val faces = result.faceLandmarks()
        val arr: FloatArray? = if (faces.isNullOrEmpty()) null else {
            val pts = faces[0]
            FloatArray(pts.size * 3).also { a ->
                for (i in pts.indices) {
                    a[3 * i] = pts[i].x()
                    a[3 * i + 1] = pts[i].y()
                    a[3 * i + 2] = pts[i].z()
                }
            }
        }
        val blend: FloatArray? = if (!blendshapesOn || arr == null) null else
            result.faceBlendshapes().orElse(null)?.firstOrNull()?.let { cats ->
                val out = FloatArray(BLEND_NAMES.size) { Float.NaN }
                for (c in cats) {
                    val k = BLEND_NAMES.indexOf(c.categoryName())
                    if (k >= 0) out[k] = c.score()
                }
                out
            }
        // Ambil data milik frame ini dulu, lalu lepas busy: kamera boleh mengirim frame berikutnya (ke bitmap lain)
        // selagi listener bekerja. Hasil MediaPipe LIVE_STREAM keluar berurutan di satu thread, jadi bitmap ini baru
        // dipakai ulang setelah callback ini selesai.
        val w = curW
        val h = curH
        val bmp = curBitmap
        busy.set(false)
        listener.onFace(arr, w, h, ts, infer, bmp, blend)
    }

    private fun onRuntimeError(e: RuntimeException) {
        busy.set(false)
        Log.e(TAG, "Error MediaPipe", e)
        if (usingGpu) { // jatuh ke CPU
            Thread { landmarker?.close(); landmarker = null; if (tryCreateAny(Delegate.CPU)) usingGpu = false }.start()
            listener.onError("GPU bermasalah, beralih ke CPU")
        } else {
            listener.onError(e.message ?: "error MediaPipe")
        }
    }

    fun close() {
        landmarker?.close()
        landmarker = null
    }
}
