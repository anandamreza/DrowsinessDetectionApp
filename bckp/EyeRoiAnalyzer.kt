package com.example.drowsinessdetectionapp

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc

/** Alasan sebuah pengukuran mata tidak dipakai. Dihitung per frame untuk dilaporkan di Bab 4. */
enum class EyeReason { OK, TOO_SMALL, OUT_OF_FRAME, LOW_VARIANCE, NO_BLOB }

/** ratio = R_hw = h/w kontur biner terbesar (NaN bila tidak valid). */
class EyeMeasurement(val ratio: Double, val reason: EyeReason) {
    val valid: Boolean get() = reason == EyeReason.OK
}

/**
 * Segmentasi Eye ROI (Bab 3.2.7):
 *  1. ROI dipotong di sekitar pusat mata YuNet dengan ukuran = k * d_inter (jarak antar-pupil),
 *     lalu di-resample ke patch kanonik 64x32. Jadi semua konstanta piksel di bawah (kernel morfologi,
 *     luas minimum blob, margin) bermakna sama di semua jarak wajah.
 *  2. Blur 3x3, lalu cek varians. Varians rendah = histogram tidak bimodal, Otsu tidak bermakna
 *     -> FALLBACK: pengukuran ditandai LOW_VARIANCE (tidak dipakai) dan engine menahan state terakhir.
 *  3. Otsu (INV: bagian gelap = foreground), opening 3x3, kontur terluar.
 *  4. Pilih blob terbesar yang melingkupi pusat ROI (menyingkirkan alis/rambut/bayangan di tepi),
 *     R_hw = tinggi / lebar bounding box-nya.
 *
 * Input `gray` = bidang Y tegak (sudah ber-CLAHE bila aktif), landmark dalam koordinat yang sama.
 * Tidak thread-safe: satu instance dipakai satu thread analisis.
 */
class EyeRoiAnalyzer {

    companion object {
        // Antropometri kasar: lebar celah mata ~0,5 * IPD, tinggi terbuka ~0,17 * IPD; ditambah margin.
        const val ROI_W_PER_DINTER = 0.56
        const val ROI_H_PER_DINTER = 0.28
        const val CANON_W = 64
        const val CANON_H = 32

        const val MIN_ROI_W_PX = 24          // ROI lebih kecil dari ini terlalu kasar untuk di-Otsu
        const val MIN_VISIBLE_FRAC = 0.8     // ROI yang terpotong tepi frame > 20% ditolak
        const val MIN_STD = 8.0              // ambang varians (simpangan baku) patch; TUNING dari log
        const val MIN_BLOB_AREA_FRAC = 0.02  // luas bbox minimum blob terhadap patch (garis bulu mata tetap lolos)
        const val CENTER_MARGIN_PX = 5       // toleransi kesalahan pusat mata YuNet (dalam piksel patch)

        /** Kotak ROI pada koordinat citra (untuk gambar debug). */
        fun roiRect(cx: Double, cy: Double, dInter: Double): Rect {
            val w = (ROI_W_PER_DINTER * dInter).toInt()
            val h = (ROI_H_PER_DINTER * dInter).toInt()
            return Rect((cx - w / 2.0).toInt(), (cy - h / 2.0).toInt(), w, h)
        }
    }

    /** Bila di-set, pengukuran berikutnya menyimpan <path>_patch.png dan <path>_bin.png lalu direset. */
    var debugPath: String? = null

    private val patch = Mat()
    private val blur = Mat()
    private val bin = Mat()
    private val binOpen = Mat()
    private val hierarchy = Mat()
    private val meanM = MatOfDouble()
    private val stdM = MatOfDouble()
    private val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
    private val canon = Size(CANON_W.toDouble(), CANON_H.toDouble())
    private val blurK = Size(3.0, 3.0)

    private fun bad(reason: EyeReason) = EyeMeasurement(Double.NaN, reason)

    fun measure(gray: Mat, cx: Double, cy: Double, dInter: Double): EyeMeasurement {
        val rw = ROI_W_PER_DINTER * dInter
        val rh = ROI_H_PER_DINTER * dInter
        if (rw < MIN_ROI_W_PX) return bad(EyeReason.TOO_SMALL)

        // --- Potong ROI (dengan pengecekan tepi frame) ---
        val x0 = Math.round(cx - rw / 2.0).toInt()
        val y0 = Math.round(cy - rh / 2.0).toInt()
        val x1 = Math.round(cx + rw / 2.0).toInt()
        val y1 = Math.round(cy + rh / 2.0).toInt()
        val cx0 = maxOf(0, x0)
        val cy0 = maxOf(0, y0)
        val cx1 = minOf(gray.cols(), x1)
        val cy1 = minOf(gray.rows(), y1)
        if (cx1 <= cx0 || cy1 <= cy0) return bad(EyeReason.OUT_OF_FRAME)
        val full = (x1 - x0).toDouble() * (y1 - y0)
        val seen = (cx1 - cx0).toDouble() * (cy1 - cy0)
        if (seen < MIN_VISIBLE_FRAC * full) return bad(EyeReason.OUT_OF_FRAME)

        // --- Normalisasi ukuran: patch kanonik 64x32 ---
        val crop = gray.submat(cy0, cy1, cx0, cx1)
        val interp = if (crop.cols() > CANON_W) Imgproc.INTER_AREA else Imgproc.INTER_LINEAR
        Imgproc.resize(crop, patch, canon, 0.0, 0.0, interp)
        crop.release()
        Imgproc.GaussianBlur(patch, blur, blurK, 0.0)

        // --- Fallback varians rendah ---
        Core.meanStdDev(blur, meanM, stdM)
        val std = stdM.toArray()[0]
        if (std < MIN_STD) {
            dump(withBin = false)
            return bad(EyeReason.LOW_VARIANCE)
        }

        // --- Otsu (INV) + opening + kontur ---
        Imgproc.threshold(blur, bin, 0.0, 255.0, Imgproc.THRESH_BINARY_INV or Imgproc.THRESH_OTSU)
        Imgproc.morphologyEx(bin, binOpen, Imgproc.MORPH_OPEN, kernel)

        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(binOpen, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

        val minBoxArea = MIN_BLOB_AREA_FRAC * CANON_W * CANON_H
        val mx = CANON_W / 2.0
        val my = CANON_H / 2.0
        var bestArea = 0.0
        var bw = 0
        var bh = 0
        for (c in contours) {
            val r = Imgproc.boundingRect(c)
            // Luas bbox (bukan contourArea): garis bulu mata setebal 1-2 px punya contourArea ~ 0.
            val boxArea = r.width.toDouble() * r.height
            val coversCenter =
                mx >= r.x - CENTER_MARGIN_PX && mx <= r.x + r.width + CENTER_MARGIN_PX &&
                    my >= r.y - CENTER_MARGIN_PX && my <= r.y + r.height + CENTER_MARGIN_PX
            if (coversCenter && boxArea >= minBoxArea && boxArea > bestArea) {
                bestArea = boxArea
                bw = r.width
                bh = r.height
            }
            c.release()
        }
        dump(withBin = true)

        if (bw == 0) return bad(EyeReason.NO_BLOB)
        return EyeMeasurement(bh.toDouble() / bw.toDouble(), EyeReason.OK)
    }

    private fun dump(withBin: Boolean) {
        val path = debugPath ?: return
        Imgcodecs.imwrite("${path}_patch.png", patch)
        if (withBin) Imgcodecs.imwrite("${path}_bin.png", binOpen)
        debugPath = null
    }

    fun release() {
        patch.release(); blur.release(); bin.release(); binOpen.release(); hierarchy.release()
        meanM.release(); stdM.release(); kernel.release()
    }
}
