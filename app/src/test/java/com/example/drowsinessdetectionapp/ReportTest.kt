package com.example.drowsinessdetectionapp

import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * Pemicu laporan dari Android Studio (klik kanan -> Run). Keluaran tampil di panel Run.
 *  - simulasi(): tabel T0/E1/E2/E3 (sama dengan hasil_simulasi.txt).
 *  - putarUlangRekaman(): memutar ulang SEMUA rekaman HP di app/src/test/resources/rekaman/ melalui semua mode.
 *    Salin lm_*.csv dari Android/data/<package>/files/ ke folder itu. Label opsional per rekaman:
 *    labels_<nama tanpa awalan lm_>.txt, mis. lm_stang_tengah_X_123.csv -> labels_stang_tengah_X_123.txt
 */
class ReportTest {

    @Test
    fun simulasi() {
        main()
    }

    @Test
    fun putarUlangRekaman() {
        val dir = File("src/test/resources/rekaman")
        val files = dir.listFiles { f -> f.name.startsWith("lm_") && f.name.endsWith(".csv") }?.sortedBy { it.name }
        Assume.assumeTrue("Belum ada rekaman di ${dir.absolutePath}", !files.isNullOrEmpty())
        for (f in files!!) {
            println("\n##### ${f.name}")
            val label = File(dir, "labels_" + f.name.removePrefix("lm_").removeSuffix(".csv") + ".txt")
            ReplayMain.main(if (label.exists()) arrayOf(f.path, label.path) else arrayOf(f.path))
        }
    }
}
