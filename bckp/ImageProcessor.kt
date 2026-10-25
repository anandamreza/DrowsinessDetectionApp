package com.example.drowsinessdetectionapp

import android.media.Image
import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.util.Locale

/** Satu wajah hasil YuNet. landmarks = [reX, reY, leX, leY, noseX, noseY, rmX, rmY, lmX, lmY] */
class FaceInfo(val box: Rect, val score: Float, val landmarks: FloatArray)

/**
 * Sudut Euler dalam derajat (dekomposisi ZYX dari matriks rotasi PnP, konvensi kamera OpenCV).
 * Pitch POSITIF = MENUNDUK (nilai 0 = wajah menghadap kamera). Sudah diverifikasi dengan simulasi proyeksi
 * model 3D di bawah, tetapi tetap konfirmasi di HP: menunduk => "Pitch Δ" di layar harus positif.
 */
class HeadPose(val pitch: Double, val yaw: Double, val roll: Double)

class ImageProcessor {

    companion object {
        // Ambang hysteresis CLAHE (Persamaan 3.3 proposal). Tentukan ulang dari log Ī_ROI nyata.
        const val CLAHE_ON_BELOW = 75.0
        const val CLAHE_OFF_ABOVE = 85.0

        // Jarak antar-mata minimum (px) agar PnP tidak dihitung dari landmark yang terlalu kecil/noisy.
        const val MIN_EYE_DIST_PX = 16.0
    }

    // ---------- Buffer yang dipakai ulang antar frame ----------
    private var nv21 = ByteArray(0)
    private val yuvMat = Mat()
    private val bgrRaw = Mat()
    private var srcH = 0
    private var rotation = 0

    /** Frame BGR tegak (sudah dirotasi sesuai rotationDegrees). Sudah ber-CLAHE bila applyClahe() dipanggil. */
    val bgr = Mat()

    /** Kanal Y tegak. Berisi hasil CLAHE bila applyClahe() dipanggil. */
    val gray = Mat()

    private val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
    private val enhancedY = Mat()

    var claheActive = false
        private set

    // ---------- Konstanta PnP ----------
    // Konvensi OpenCV: X ke kanan citra, Y ke bawah, Z menjauhi kamera, origin di ujung hidung.
    // Urutan sama dengan keluaran YuNet: mata "kanan" (kiri citra), mata "kiri", hidung, mulut kanan, mulut kiri.
    // x = +-31,5 berasal dari IPD 63 mm (Dodgson, 2004: rerata IPD dewasa ~63,4 mm).
    // Angka lain (y, z) = perkiraan; ganti dengan data yang bisa disitasi (lihat catatan di penjelasan).
    private val modelPoints = MatOfPoint3f(
        Point3(-31.5, -42.0, 35.0),
        Point3(31.5, -42.0, 35.0),
        Point3(0.0, 0.0, 0.0),
        Point3(-25.0, 35.0, 25.0),
        Point3(25.0, 35.0, 25.0)
    )
    private val imagePts = MatOfPoint2f()
    private val distCoeffs = MatOfDouble(0.0, 0.0, 0.0, 0.0)
    private val cameraMatrix = Mat(3, 3, CvType.CV_64FC1)
    private val rvec = Mat()
    private val tvec = Mat()
    private val rotMat = Mat()
    private val rArr = DoubleArray(9)
    private var camW = -1
    private var camH = -1

    // =====================================================================
    // 1. Pipeline frame. Urutan pemanggilan di MainActivity:
    //    loadFrame -> computeRoiMean -> updateClaheState -> (applyClahe) -> finishBgr
    //    CLAHE bekerja langsung di bidang Y sebelum SATU konversi YUV->BGR (persis Bab 3.2.6),
    //    jadi tidak ada lagi konversi BGR<->YCrCb + split/merge per frame.
    // =====================================================================

    /** YUV_420_888 -> NV21 (aman terhadap rowStride/pixelStride) + kanal Y tegak di `gray`. */
    fun loadFrame(image: Image, rotationDegrees: Int) {
        val w = image.width
        val h = image.height
        srcH = h
        rotation = rotationDegrees
        fillNv21(image, w, h)

        yuvMat.create(h * 3 / 2, w, CvType.CV_8UC1)
        yuvMat.put(0, 0, nv21)
        refreshGray()
    }

    /** Kanal Y langsung dari bidang luminansi (bukan dari BGR -> gray), lalu rotasi tegak. */
    private fun refreshGray() {
        val yRegion = yuvMat.rowRange(0, srcH)
        rotate(yRegion, gray, rotation)
        yRegion.release()
    }

    /** CLAHE pada bidang Y di dalam buffer NV21 (menimpa Y asli), lalu perbarui `gray`. */
    fun applyClahe() {
        val yRegion = yuvMat.rowRange(0, srcH)
        clahe.apply(yRegion, enhancedY)
        enhancedY.copyTo(yRegion) // tulis balik ke yuvMat (yRegion adalah view)
        yRegion.release()
        refreshGray()
    }

    /** Satu-satunya konversi warna per frame: NV21 (dengan Y yang mungkin sudah ber-CLAHE) -> BGR tegak. */
    fun finishBgr() {
        Imgproc.cvtColor(yuvMat, bgrRaw, Imgproc.COLOR_YUV2BGR_NV21)
        rotate(bgrRaw, bgr, rotation)
    }

    private fun rotate(src: Mat, dst: Mat, degrees: Int) {
        when (degrees) {
            90 -> Core.rotate(src, dst, Core.ROTATE_90_CLOCKWISE)
            180 -> Core.rotate(src, dst, Core.ROTATE_180)
            270 -> Core.rotate(src, dst, Core.ROTATE_90_COUNTERCLOCKWISE)
            else -> src.copyTo(dst)
        }
    }

    private fun fillNv21(image: Image, w: Int, h: Int) {
        val ySize = w * h
        val total = ySize * 3 / 2
        if (nv21.size != total) nv21 = ByteArray(total)

        // --- Plane Y ---
        val yPlane = image.planes[0]
        val yBuf = yPlane.buffer
        if (yPlane.rowStride == w) {
            yBuf.position(0)
            yBuf.get(nv21, 0, ySize)
        } else {
            for (row in 0 until h) {
                yBuf.position(row * yPlane.rowStride)
                yBuf.get(nv21, row * w, w)
            }
        }

        // --- Plane U/V -> VU interleaved (NV21) ---
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uvSize = ySize / 2

        if (vPlane.pixelStride == 2 && uPlane.pixelStride == 2 &&
            vPlane.rowStride == w && uPlane.rowStride == w
        ) {
            // Jalur cepat: buffer V sudah berformat VUVU...
            vBuf.position(0)
            val n = minOf(vBuf.remaining(), uvSize)
            vBuf.get(nv21, ySize, n)
            if (n < uvSize) {
                // Buffer V biasanya kurang 1 byte di akhir (U terakhir)
                nv21[total - 1] = uBuf.get(uBuf.limit() - 1)
            }
        } else {
            // Jalur umum: ikuti stride tiap plane
            var pos = ySize
            for (row in 0 until h / 2) {
                for (col in 0 until w / 2) {
                    nv21[pos++] = vBuf.get(row * vPlane.rowStride + col * vPlane.pixelStride)
                    nv21[pos++] = uBuf.get(row * uPlane.rowStride + col * uPlane.pixelStride)
                }
            }
        }
    }

    // =====================================================================
    // 2. Ī_ROI + hysteresis (dipakai SEBELUM CLAHE dan YuNet)
    // =====================================================================

    /** Rata-rata Y pada bbox wajah frame sebelumnya, atau center crop 50% bila belum ada. */
    fun computeRoiMean(grayMat: Mat, prevFaceBox: Rect?): Double {
        val w = grayMat.cols()
        val h = grayMat.rows()
        var rect: Rect? = prevFaceBox?.let { clamp(it, w, h) }
        if (rect == null || rect.width < 8 || rect.height < 8) {
            rect = Rect((w * 0.25).toInt(), (h * 0.25).toInt(), (w * 0.5).toInt(), (h * 0.5).toInt())
        }
        val sub = grayMat.submat(rect)
        val mean = Core.mean(sub).`val`[0]
        sub.release()
        return mean
    }

    private fun clamp(r: Rect, w: Int, h: Int): Rect? {
        val x1 = maxOf(0, r.x)
        val y1 = maxOf(0, r.y)
        val x2 = minOf(w, r.x + r.width)
        val y2 = minOf(h, r.y + r.height)
        return if (x2 > x1 && y2 > y1) Rect(x1, y1, x2 - x1, y2 - y1) else null
    }

    /** Persamaan 3.3: aktif < 75, bypass >= 85, di antaranya pertahankan status sebelumnya. */
    fun updateClaheState(iRoi: Double): Boolean {
        if (iRoi < CLAHE_ON_BELOW) claheActive = true
        else if (iRoi >= CLAHE_OFF_ABOVE) claheActive = false
        return claheActive
    }

    // =====================================================================
    // 3. Parsing keluaran YuNet
    // =====================================================================

    /** Pilih wajah dengan bbox terbesar (asumsi: pengemudi paling dekat kamera). */
    fun largestFace(faces: Mat): FaceInfo? {
        if (faces.empty() || faces.rows() == 0) return null
        val row = FloatArray(15)
        var best: FaceInfo? = null
        var bestArea = 0f
        for (i in 0 until faces.rows()) {
            faces.get(i, 0, row)
            val area = row[2] * row[3]
            if (area > bestArea) {
                bestArea = area
                best = FaceInfo(
                    Rect(row[0].toInt(), row[1].toInt(), row[2].toInt(), row[3].toInt()),
                    row[14],
                    row.copyOfRange(4, 14)
                )
            }
        }
        return best
    }

    // =====================================================================
    // 4. Estimasi pose kepala (SQPnP, model non-planar)
    //    Catatan hasil uji simulasi (5 titik, noise landmark 1-3 px):
    //     - SQPnP: tidak bias, sd pitch ~3,5-6 derajat per frame (EMA di engine meredamnya).
    //     - SOLVEPNP_ITERATIVE tanpa tebakan awal gagal pada 5 titik non-planar; EPnP lebih noisy.
    //     - solvePnPRefineLM setelah SQPnP tidak memberi perbaikan berarti, jadi tidak dipakai.
    //     - SOLVEPNP_IPPE gagal total (model ini bukan planar), jadi proposal perlu diubah ke SQPnP.
    // =====================================================================

    /** Mengembalikan null bila gagal, jangan diperlakukan sebagai "aman". */
    fun estimateHeadPose(face: FaceInfo, imgW: Int, imgH: Int): HeadPose? {
        val p = face.landmarks

        // Guard ukuran minimal (dari kode lama): landmark mata yang terlalu berdekatan = wajah terlalu kecil/noisy.
        val eyeDist = Math.hypot((p[2] - p[0]).toDouble(), (p[3] - p[1]).toDouble())
        if (eyeDist < MIN_EYE_DIST_PX) return null

        if (imgW != camW || imgH != camH) {
            camW = imgW
            camH = imgH
            // Fallback intrinsik: f = lebar frame. Idealnya kalibrasi atau metadata Camera2.
            val f = imgW.toDouble()
            cameraMatrix.put(0, 0, f, 0.0, imgW / 2.0, 0.0, f, imgH / 2.0, 0.0, 0.0, 1.0)
        }

        imagePts.fromArray(
            Point(p[0].toDouble(), p[1].toDouble()),
            Point(p[2].toDouble(), p[3].toDouble()),
            Point(p[4].toDouble(), p[5].toDouble()),
            Point(p[6].toDouble(), p[7].toDouble()),
            Point(p[8].toDouble(), p[9].toDouble())
        )

        val ok = try {
            Calib3d.solvePnP(
                modelPoints, imagePts, cameraMatrix, distCoeffs,
                rvec, tvec, false, Calib3d.SOLVEPNP_SQPNP
            )
        } catch (e: Exception) {
            false
        }
        if (!ok) return null
        if (tvec.get(2, 0)[0] <= 0.0) return null // wajah di belakang kamera = solusi tidak valid

        Calib3d.Rodrigues(rvec, rotMat)
        rotMat.get(0, 0, rArr) // row-major: r00 r01 r02 r10 r11 r12 r20 r21 r22

        val sy = Math.hypot(rArr[0], rArr[3])
        val pitch = Math.toDegrees(Math.atan2(rArr[7], rArr[8]))
        val yaw = Math.toDegrees(Math.atan2(-rArr[6], sy))
        val roll = Math.toDegrees(Math.atan2(rArr[3], rArr[0]))
        return HeadPose(pitch, yaw, roll)
    }

    // =====================================================================
    // 5. Debug: simpan 1 frame dengan bbox, landmark bernomor, sudut, dan (opsional) kotak ROI mata
    // =====================================================================
    fun saveDebugFrame(path: String, face: FaceInfo, pose: HeadPose?, extraRects: List<Rect> = emptyList()) {
        val dbg = bgr.clone()
        Imgproc.rectangle(dbg, face.box.tl(), face.box.br(), Scalar(0.0, 255.0, 0.0), 2)
        for (r in extraRects) {
            Imgproc.rectangle(dbg, r.tl(), r.br(), Scalar(255.0, 128.0, 0.0), 1)
        }
        for (i in 0 until 5) {
            val pt = Point(face.landmarks[2 * i].toDouble(), face.landmarks[2 * i + 1].toDouble())
            Imgproc.circle(dbg, pt, 4, Scalar(0.0, 0.0, 255.0), -1)
            Imgproc.putText(
                dbg, i.toString(), Point(pt.x + 6, pt.y - 6),
                Imgproc.FONT_HERSHEY_SIMPLEX, 0.6, Scalar(255.0, 255.0, 0.0), 2
            )
        }
        pose?.let {
            val txt = String.format(Locale.US, "P:%.1f Y:%.1f R:%.1f", it.pitch, it.yaw, it.roll)
            Imgproc.putText(
                dbg, txt, Point(10.0, 30.0),
                Imgproc.FONT_HERSHEY_SIMPLEX, 0.8, Scalar(0.0, 255.0, 255.0), 2
            )
        }
        Imgcodecs.imwrite(path, dbg)
        dbg.release()
    }

    fun release() {
        yuvMat.release(); bgrRaw.release(); bgr.release(); gray.release(); enhancedY.release()
        modelPoints.release(); imagePts.release(); distCoeffs.release()
        cameraMatrix.release(); rvec.release(); tvec.release(); rotMat.release()
    }
}