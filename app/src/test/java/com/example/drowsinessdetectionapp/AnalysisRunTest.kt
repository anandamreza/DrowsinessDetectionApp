package com.example.drowsinessdetectionapp

import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Cara cadangan menjalankan [AnalysisMain] lewat Gradle (bila tombol Run di samping `fun main` tidak tersedia).
 * Dilewati otomatis kecuali variabel lingkungan DATA_ANALISIS diisi folder data. Contoh di Windows (terminal
 * Android Studio, folder proyek):
 *     set DATA_ANALISIS=D:\Documents\Skripsi\Log Aplikasi
 *     gradlew.bat testDebugUnitTest --tests "*AnalysisRunTest"
 * Hasil ditulis ke <folder data>\analisis\ (ringkasan.txt, kejadian.csv, rekaman.csv).
 */
class AnalysisRunTest {
    @Test
    fun runAnalysisWhenDataFolderGiven() {
        val dir = System.getenv("DATA_ANALISIS")
        assumeTrue("DATA_ANALISIS tidak diisi: analisis dilewati", !dir.isNullOrBlank())
        AnalysisMain.main(arrayOf(dir!!))
    }
}
