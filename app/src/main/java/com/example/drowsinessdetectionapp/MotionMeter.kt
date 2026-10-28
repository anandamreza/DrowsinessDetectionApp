package com.example.drowsinessdetectionapp

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread

/**
 * Membaca giroskop dan akselerometer ponsel (±200 Hz, tanpa izin tambahan) ke [MotionStats], di thread sendiri supaya
 * thread UI tidak terbebani. Saat ini hanya untuk DICATAT di log (kolom gyroDps, accMs2) dan ditampilkan di rincian;
 * belum dipakai untuk keputusan alarm. Ponsel tanpa giroskop: kolom gyroDps kosong.
 */
class MotionMeter(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val acc: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var thread: HandlerThread? = null
    val stats = MotionStats()
    val hasGyro: Boolean get() = gyro != null

    fun start() {
        if (thread != null) return
        val t = HandlerThread("sensor").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        gyro?.let { sm.registerListener(this, it, SAMPLING_US, h) }
        acc?.let { sm.registerListener(this, it, SAMPLING_US, h) }
    }

    fun stop() {
        sm.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        when (e.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> stats.addGyro(v[0].toDouble(), v[1].toDouble(), v[2].toDouble())
            Sensor.TYPE_ACCELEROMETER -> stats.addAccel(v[0].toDouble(), v[1].toDouble(), v[2].toDouble())
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    companion object {
        /** 5000 µs = 200 Hz; di atas ini Android 12+ butuh izin HIGH_SAMPLING_RATE_SENSORS. */
        private const val SAMPLING_US = 5000
    }
}
