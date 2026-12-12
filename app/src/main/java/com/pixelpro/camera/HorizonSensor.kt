package com.pixelpro.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Mesure l'inclinaison (roll) du téléphone autour de l'axe optique, à partir du capteur de gravité.
 *
 * Convention : angle positif = téléphone penché dans le sens anti-horaire (vu par l'utilisateur
 * face à l'écran). L'image paraît alors tournée dans le sens horaire du même angle ;
 * pour la redresser il faut la tourner de -angle (sens horaire positif, comme Canvas/Matrix).
 */
class HorizonSensor(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gravitySensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    /** Échantillon horodaté, base SystemClock.elapsedRealtimeNanos (même base que les frames caméra). */
    data class Sample(val timestampNs: Long, val rollDeg: Float)

    @Volatile
    var rollDeg: Float = 0f
        private set

    /** Roll résiduel (-45..45) une fois retirés les multiples de 90° gérés par l'orientation. */
    @Volatile
    var residualDeg: Float = 0f
        private set

    @Volatile
    var valid: Boolean = false
        private set

    private val log = ArrayList<Sample>(4096)
    @Volatile
    private var logging = false

    fun start() {
        gravitySensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    @Synchronized
    fun startLogging() {
        log.clear()
        logging = true
    }

    @Synchronized
    fun stopLogging(): List<Sample> {
        logging = false
        return ArrayList(log)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val gx = event.values[0]
        val gy = event.values[1]
        val gz = event.values[2]
        val g = sqrt(gx * gx + gy * gy + gz * gz)
        if (g < 1f) return

        // Si le téléphone vise le ciel ou le sol, le roll est indéfini : on suspend la correction.
        valid = abs(gz) / g < 0.92f

        val raw = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
        // Lissage circulaire léger
        val prev = rollDeg
        var delta = raw - prev
        while (delta > 180f) delta -= 360f
        while (delta < -180f) delta += 360f
        val smoothed = if (!firstSample) prev + delta * 0.35f else raw
        firstSample = false
        rollDeg = normalize(smoothed)
        residualDeg = residual(rollDeg)

        if (logging && valid) {
            synchronized(this) {
                log.add(Sample(event.timestamp, residualDeg))
            }
        }
    }

    private var firstSample = true

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        fun normalize(a: Float): Float {
            var v = a
            while (v > 180f) v -= 360f
            while (v <= -180f) v += 360f
            return v
        }

        fun residual(a: Float): Float {
            val n = normalize(a)
            return n - (n / 90f).roundToInt() * 90f
        }
    }
}
