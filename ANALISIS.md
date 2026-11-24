# Alat analisis (Bab 6)

Folder `app/src/test/java/com/example/drowsinessdetectionapp/` berisi alat untuk memutar ulang rekaman dari HP di laptop, tanpa HP dan tanpa merekam ulang. Semua angka Bab 6 harus dapat dihasilkan ulang dari berkas log ditambah alat ini.

## Berkas dari HP

Salin dari `Android/data/com.example.drowsinessdetectionapp/files/` ke satu folder di laptop, misalnya `D:\Documents\Skripsi\Log Aplikasi`.

| Berkas | Isi | Wajib |
|---|---|---|
| `lm_<nama>.csv` | landmark per frame (45 titik sejak 23 Nov; 35 titik pada rekaman lama) dan baris `#EV` (tombol, kalibrasi) | ya |
| `labels_<nama>.txt` | label kejadian dari mode uji (`mulai,akhir,EYE/NOD/NEG[,PHONE/MIRROR]`) | untuk rekaman mode uji |
| `log_<nama>.csv` | nilai per frame, termasuk getaran (`gyroDps`) | untuk analisis getaran |

## Menjalankan `AnalysisMain`

1. Buka `AnalysisMain.kt` di Android Studio, klik segitiga hijau di samping `fun main`, lalu pilih Run. Run pertama gagal karena belum ada argumen.
2. Buka Run > Edit Configurations > AnalysisMain. Di Program arguments isi folder data dalam tanda kutip, misalnya `"D:\Documents\Skripsi\Log Aplikasi"`. Argumen kedua (opsional) adalah folder keluaran.
3. Jalankan lagi. Hasil ada di `<folder data>\analisis\`:
   - `ringkasan.txt`: tabel gabungan per varian (recall dengan interval Wilson 95%, kejadian negatif yang memicu alarm, alarm palsu per menit, galat tingkat frame), McNemar eksak terhadap M1, hasil per rekaman, dan ambang kalibrasi tiap sesi.
   - `kejadian.csv`: satu baris per kejadian per varian (terdeteksi, tunda, pemicu).
   - `rekaman.csv`: satu baris per rekaman per varian.

Cara cadangan lewat Gradle (terminal Android Studio):

```
set DATA_ANALISIS=D:\Documents\Skripsi\Log Aplikasi
gradlew.bat testDebugUnitTest --tests "*AnalysisRunTest"
```

Ambang gerbang guncangan varian A5 bawaannya 60 °/s. Untuk menggantinya, tambahkan `-Dguncangan=80` di VM options.

## Varian

| Kode | Isi |
|---|---|
| M1 | usulan: pose relatif + EAR terkompensasi (sama dengan aplikasi) |
| M2 | pose relatif + EAR 2D tanpa kompensasi |
| M3 | pembanding: offset Euler + EAR 2D (ambang statis) |
| M4 | pembanding: offset Euler + ambang dinamis |
| A1 | M1 tanpa histeresis gerbang mata sisi jauh |
| A2 | M1 tanpa gerbang mata sisi jauh |
| A3 | M1 tanpa gerbang galat penyelarasan |
| A4 | M1 tanpa kalibrasi mata tertutup (ambang cadangan) |
| A5 | M1 + gerbang guncangan: frame dengan RMS giroskop di atas ambang tidak ikut voting mata |
| T0 | pembanding: rumus ambang sebelum 25 Nov, ambang masuk = (1 + c)/2, dibatasi [0,55; 0,92]. Sejak 25 Nov M1 sudah memakai K1 = c + 0,4·(1 − c) |
| K2 | studi ambang (24 Nov): ambang masuk dibatasi maksimal 0,675 (setara c = 0,35); sesi dengan c > 0,35 ditandai "ulangi kalibrasi" |
| F_ambang_tetap_EAR_0.20 / 0.25 | pembanding tanpa kalibrasi personal: tertutup bila EAR terkompensasi absolut < 0,20 atau < 0,25 |

T0, K2, dan F mengganti ambang hasil kalibrasi saat deteksi mulai melalui refleksi di alat analisis. Aplikasi tidak memakainya.

## Definisi metrik (sama dengan aplikasi)

- Kejadian EYE/NOD terdeteksi bila alarm apa pun berbunyi dalam [mulai, akhir + 1,5 s]. Kejadian NEG "memicu alarm" dengan jendela yang sama.
- Alarm palsu: durasi alarm di luar jendela EYE/NOD, dengan setiap selang antarframe dibatasi 500 ms, dibagi durasi sejak deteksi berjalan.
- Galat tingkat frame (mata): positif = frame di dalam kejadian EYE setelah 600 ms pertama; negatif = frame di luar semua kejadian beserta toleransinya. FN% = FN/(TP+FN), FP% = FP/(FP+TN).
- Rekaman tanpa label: semua alarm dihitung alarm palsu, dipisah antara segmen bergerak (median giroskop ±0,5 s > 15 °/s) dan diam.
- Uji McNemar eksak dua sisi berpasangan per kejadian terhadap M1. Untuk kejadian negatif, "benar" berarti tidak memicu alarm.

## Bukti keterulangan

Pada 23 November 2026, delapan rekaman (6 berlabel, 2 berkendara; 14.341 frame) diputar ulang dengan M1. Hasilnya: status mata, alarm mata, dan alarm menunduk **sama persis dengan log HP pada setiap frame** (0 selisih). Uji unit `DrowsinessLogicTest` juga memeriksa bahwa rekaman yang ditulis `DiagnosticsLogger` dapat diputar ulang dengan fase yang identik.

## Uji unit

Jalankan semua uji di folder `test` (klik kanan > Run Tests). Per 23 November: 35 uji. `AnalysisRunTest` dilewati kecuali `DATA_ANALISIS` diisi.
