package com.example.drowsinessdetectionapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.min

/**
 * Visualisasi proses (v5.1), dinyalakan dengan tombol "Visual". Default MATI supaya pengukuran FPS tidak terganggu.
 *
 * Yang digambar:
 *  - FRAME YANG BENAR-BENAR DILIHAT MEDIAPIPE (sudah melewati LightGate), bukan pratinjau kamera. Dengan begitu titik
 *    pasti tepat di wajah (tidak perlu konversi koordinat pratinjau yang dicerminkan/dipotong), dan efek gamma
 *    terlihat langsung saat gelap.
 *  - 478 titik MediaPipe (putih kecil), 25 titik kaku untuk pose (biru muda), 6 titik tiap mata + garis EAR (kuning).
 *  - Sumbu kepala dari ujung hidung: merah = sumbu x kepala, hijau = sumbu y (ke dagu), biru = arah hadap wajah.
 *  - Panel batang: skor mata vs ambang, fraksi tertutup di jendela 1,5 s vs 70%, Δ menunduk vs ambang + timer,
 *    dan kecerahan Ī_ROI / gamma.
 *
 * Utas: [submit] dipanggil dari thread hasil MediaPipe; [onDraw] di thread UI. Tiga bitmap bergantian supaya bitmap
 * yang sedang ditampilkan tidak pernah ditimpa.
 */
class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Semua yang dibutuhkan untuk menggambar satu frame (salinan, aman dibaca thread UI). */
    class Info(
        val landmarks: FloatArray?,      // 478×(x,y,z) ter-normalisasi terhadap bitmap, atau null
        val headAxes: DoubleArray?,      // kerangka kepala (row-major 3x3, kolom = sumbu), atau null
        val phase: DrowsinessEngine.Phase,
        val eyeScore: Double?,
        val eyeEnter: Double,
        val eyeExit: Double,
        val eyeEnabled: Boolean,
        val closedFraction: Double,
        val voteRatio: Double,
        val deltaPitch: Double?,
        val nodEnter: Double,
        val nodMs: Long,
        val nodNeedMs: Long,
        val iRoi: Double,
        val gamma: Double,
        val alarmEye: Boolean,
        val alarmNod: Boolean,
        val eyeNote: String? = null      // alasan mata tak terukur (dari engine), atau null
    )

    private val lock = Any()
    private val pool = arrayOfNulls<Bitmap>(3)
    private var frontIdx = -1
    private var info: Info? = null

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val allPts = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255); strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE
    }
    private val rigidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 229, 255); style = Paint.Style.FILL }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 214, 0); style = Paint.Style.STROKE }
    private val eyeDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 214, 0); style = Paint.Style.FILL }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val panelBg = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private val barBg = Paint().apply { color = Color.argb(90, 255, 255, 255) }
    private val barFill = Paint()
    private val markPaint = Paint().apply { color = Color.WHITE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = sp(11f) }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 255, 255, 255); textSize = sp(10f) }

    private var ptsBuf = FloatArray(0)
    private val eyePath = Path()
    private val rect = RectF()

    private val green = Color.rgb(67, 160, 71)
    private val red = Color.rgb(229, 57, 53)
    private val amber = Color.rgb(255, 179, 0)

    /**
     * Thread hasil MediaPipe. [src] = bitmap yang baru saja diproses MediaPipe; disalin, tidak disimpan
     * (bitmap itu dipakai ulang oleh kamera untuk frame berikutnya).
     */
    fun submit(src: Bitmap, i: Info) {
        val idx = (frontIdx + 1) % pool.size // tidak pernah sama dengan front, dan bukan front sebelumnya
        var b = pool[idx]
        if (b == null || b.width != src.width || b.height != src.height) {
            b = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            pool[idx] = b
        }
        Canvas(b!!).drawBitmap(src, 0f, 0f, null)
        synchronized(lock) {
            frontIdx = idx
            info = i
        }
        postInvalidate()
    }

    /** Lepas bitmap saat visualisasi dimatikan (hemat memori). Panggil dari thread UI. */
    fun clear() {
        synchronized(lock) {
            frontIdx = -1
            info = null
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val snap = synchronized(lock) {
            val b = if (frontIdx >= 0) pool[frontIdx] else null
            val i = info
            if (b == null || i == null) null else Pair(b, i)
        } ?: return
        val bmp = snap.first
        val i = snap.second
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()

        // Seluruh frame terlihat (fit-center), dicerminkan agar terasa seperti cermin/selfie.
        val s = min(width / bw, height / bh)
        val dx = (width - bw * s) / 2f
        val dy = (height - bh * s) / 2f
        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(s, s)
        canvas.scale(-1f, 1f, bw / 2f, 0f)
        canvas.drawBitmap(bmp, 0f, 0f, bmpPaint)
        i.landmarks?.let { drawFace(canvas, it, bw, bh, s, i.headAxes) }
        canvas.restore()

        drawPanel(canvas, i)
    }

    private fun drawFace(c: Canvas, lm: FloatArray, w: Float, h: Float, s: Float, axes: DoubleArray?) {
        val n = lm.size / 3
        if (ptsBuf.size != n * 2) ptsBuf = FloatArray(n * 2)
        for (k in 0 until n) {
            ptsBuf[2 * k] = lm[3 * k] * w
            ptsBuf[2 * k + 1] = lm[3 * k + 1] * h
        }
        // Ukuran dalam piksel layar dibagi skala, supaya tebal garis sama di semua resolusi
        allPts.strokeWidth = dp(2f) / s
        c.drawPoints(ptsBuf, allPts)

        val rr = dp(2.5f) / s
        for (idx in FaceIdx.RIGID) if (idx < n) c.drawCircle(ptsBuf[2 * idx], ptsBuf[2 * idx + 1], rr, rigidPaint)

        eyePaint.strokeWidth = dp(1.5f) / s
        drawEye(c, FaceIdx.RIGHT_EYE, n, dp(2f) / s)
        drawEye(c, FaceIdx.LEFT_EYE, n, dp(2f) / s)

        // Sumbu kepala: pangkal di ujung hidung, panjang 0,6 × jarak sudut luar mata
        if (axes != null && FaceIdx.NOSE_TIP < n && FaceIdx.OUTER_LEFT < n) {
            val nx = ptsBuf[2 * FaceIdx.NOSE_TIP]
            val ny = ptsBuf[2 * FaceIdx.NOSE_TIP + 1]
            val span = hypot(
                ptsBuf[2 * FaceIdx.OUTER_LEFT] - ptsBuf[2 * FaceIdx.OUTER_RIGHT],
                ptsBuf[2 * FaceIdx.OUTER_LEFT + 1] - ptsBuf[2 * FaceIdx.OUTER_RIGHT + 1]
            )
            val len = 0.6f * span
            axisPaint.strokeWidth = dp(3f) / s
            // Kolom k = (a[k], a[3+k], a[6+k]); proyeksi ke gambar = komponen x, y. Sumbu z dibalik = arah hadap.
            drawAxis(c, nx, ny, axes[0], axes[3], len, Color.rgb(244, 67, 54))
            drawAxis(c, nx, ny, axes[1], axes[4], len, Color.rgb(76, 175, 80))
            drawAxis(c, nx, ny, -axes[2], -axes[5], len, Color.rgb(33, 150, 243))
        }
    }

    /** Kontur mata p1..p6 + dua garis tinggi (p2–p6, p3–p5) dan garis lebar (p1–p4) = bagian rumus EAR. */
    private fun drawEye(c: Canvas, e: IntArray, n: Int, r: Float) {
        if (e.any { it >= n }) return
        fun px(k: Int) = ptsBuf[2 * e[k]]
        fun py(k: Int) = ptsBuf[2 * e[k] + 1]
        eyePath.reset()
        eyePath.moveTo(px(0), py(0))
        for (k in 1..5) eyePath.lineTo(px(k), py(k))
        eyePath.close()
        c.drawPath(eyePath, eyePaint)
        c.drawLine(px(1), py(1), px(5), py(5), eyePaint)
        c.drawLine(px(2), py(2), px(4), py(4), eyePaint)
        c.drawLine(px(0), py(0), px(3), py(3), eyePaint)
        for (k in 0..5) c.drawCircle(px(k), py(k), r, eyeDot)
    }

    private fun drawAxis(c: Canvas, x: Float, y: Float, vx: Double, vy: Double, len: Float, color: Int) {
        axisPaint.color = color
        c.drawLine(x, y, x + (vx * len).toFloat(), y + (vy * len).toFloat(), axisPaint)
    }

    // ===================== Panel batang (koordinat layar, tidak dicerminkan) =====================

    private fun drawPanel(c: Canvas, i: Info) {
        // Panel selebar layar di pita atas. Frame 3:4 di layar ponsel yang tinggi menyisakan pita hitam di atas dan
        // bawah, sehingga panel sebagian besar jatuh di pita itu dan tidak menutupi wajah.
        val pad = dp(8f)
        val x0 = dp(8f)
        val w = width - 2 * x0
        val y0 = dp(72f) // di bawah baris status (yang bisa 2 baris saat kalibrasi)
        val rowH = dp(26f)
        val legendH = sp(10f) * 3.6f
        val h = pad * 2 + rowH * 4 + legendH
        rect.set(x0, y0, x0 + w, y0 + h)
        c.drawRoundRect(rect, dp(8f), dp(8f), panelBg)

        val bx = x0 + pad
        val bw = w - 2 * pad
        var y = y0 + pad

        // 1) Skor mata (EAR terkompensasi / EAR terbuka); rentang 0..1,2; garis = ambang masuk & keluar
        val eyeLabel = when {
            !i.eyeEnabled -> "Skor mata: modul mata nonaktif"
            i.eyeScore == null -> "Skor mata: tak terukur (${i.eyeNote ?: "menunggu data"})"
            else -> String.format(Locale.US, "Skor mata %.2f  (tertutup bila < %.2f)", i.eyeScore, i.eyeEnter)
        }
        bar(c, bx, y, bw, eyeLabel, (i.eyeScore ?: 0.0) / 1.2,
            if ((i.eyeScore ?: 1.0) < i.eyeEnter) red else green, doubleArrayOf(i.eyeEnter / 1.2, i.eyeExit / 1.2))
        y += rowH

        // 2) Voting: fraksi frame tertutup di jendela 1,5 s; garis = 70%
        bar(c, bx, y, bw,
            String.format(Locale.US, "Tertutup dalam 1,5 s: %.0f%%  (alarm bila ≥ %.0f%%)", i.closedFraction * 100, i.voteRatio * 100),
            i.closedFraction, if (i.alarmEye) red else amber, doubleArrayOf(i.voteRatio))
        y += rowH

        // 3) Δ menunduk, rentang -10..40°; garis = ambang masuk
        val d = i.deltaPitch
        val nodLabel = if (d == null) "Δ menunduk: -" else String.format(
            Locale.US, "Δ menunduk %.1f°  (ambang %.0f°)  timer %.1f/%.1f s",
            d, i.nodEnter, i.nodMs / 1000.0, i.nodNeedMs / 1000.0
        )
        bar(c, bx, y, bw, nodLabel, ((d ?: -10.0) + 10.0) / 50.0,
            if (i.alarmNod) red else if (d != null && d > i.nodEnter) amber else green, doubleArrayOf((i.nodEnter + 10.0) / 50.0))
        y += rowH

        // 4) LightGate: kecerahan wajah 0..255; garis = 75 (nyala) dan 85 (mati)
        bar(c, bx, y, bw,
            String.format(Locale.US, "Cahaya Ī %.0f  gamma %.2f%s", i.iRoi, i.gamma, if (i.gamma < 0.98) " (dicerahkan)" else ""),
            i.iRoi / 255.0, if (i.gamma < 0.98) amber else green, doubleArrayOf(75.0 / 255.0, 85.0 / 255.0))
        y += rowH

        // Keterangan warna
        c.drawText("putih = 478 titik · biru muda = 25 titik kaku (pose)", bx, y + sp(10f), small)
        c.drawText("kuning = titik dan garis EAR (tinggi ÷ lebar mata)", bx, y + sp(10f) * 2.2f, small)
        c.drawText("sumbu kepala: merah x · hijau y (dagu) · biru arah hadap", bx, y + sp(10f) * 3.4f, small)
    }

    /** Satu baris: label di atas, batang 0..1 di bawah, garis penanda pada posisi [marks] (0..1). */
    private fun bar(c: Canvas, x: Float, y: Float, w: Float, label: String, frac: Double, color: Int, marks: DoubleArray) {
        c.drawText(label, x, y + sp(11f), text)
        val by = y + sp(11f) + dp(4f)
        val bh = dp(7f)
        rect.set(x, by, x + w, by + bh)
        c.drawRect(rect, barBg)
        barFill.color = color
        rect.set(x, by, x + w * frac.coerceIn(0.0, 1.0).toFloat(), by + bh)
        c.drawRect(rect, barFill)
        for (m in marks) {
            val mx = x + w * m.coerceIn(0.0, 1.0).toFloat()
            c.drawRect(mx - dp(1f), by - dp(2f), mx + dp(1f), by + bh + dp(2f), markPaint)
        }
    }
}
