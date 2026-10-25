package com.example.drowsinessdetectionapp

import android.content.Context
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.objdetect.FaceDetectorYN
import java.io.File
import java.io.FileOutputStream

class YuNetFaceDetector(private val context: Context) {

    private var faceDetector: FaceDetectorYN? = null
    private val modelName = "face_detection_yunet_2023mar.onnx"

    // 1. Fungsi untuk inisialisasi awal YuNet
    fun initialize(width: Int, height: Int) {
        val modelFile = getModelFile(context, modelName)

        // Parameter: Model, Config (kosong), InputSize, ScoreThreshold, NMSThreshold, TopK
        faceDetector = FaceDetectorYN.create(
            modelFile.absolutePath,
            "",
            Size(width.toDouble(), height.toDouble()),
            0.6f, // Score Threshold: Makin tinggi makin ketat (coba 0.5 atau 0.6)
            0.3f, // NMS Threshold
            5000  // Top K
        )
    }

    // 2. Fungsi untuk update ukuran frame jika orientasi layar berubah
    fun setInputSize(width: Int, height: Int) {
        faceDetector?.inputSize = Size(width.toDouble(), height.toDouble())
    }

    // 3. Fungsi eksekusi deteksi! Menerima Mat BGR, mengembalikan Mat berisi data Wajah + Landmark
    fun detect(frame: Mat): Mat {
        val faces = Mat()
        faceDetector?.detect(frame, faces)
        return faces
    }

    // Helper: Copy file .onnx dari folder assets ke internal storage agar bisa dibaca OpenCV C++
    private fun getModelFile(context: Context, assetName: String): File {
        val file = File(context.filesDir, assetName)
        if (!file.exists()) {
            context.assets.open(assetName).use { inputStream ->
                FileOutputStream(file).use { outputStream ->
                    val buffer = ByteArray(4 * 1024)
                    var read: Int
                    while (inputStream.read(buffer).also { read = it } != -1) {
                        outputStream.write(buffer, 0, read)
                    }
                    outputStream.flush()
                }
            }
        }
        return file
    }
}