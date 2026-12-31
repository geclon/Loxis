package com.gw7.netbridge.health.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlin.math.pow

data class BarometerReading(
    val pressureHpa: Double,
    val relativeAltitudeM: Double,
    val elevationGainM: Double,
    val elevationLossM: Double,
    val timestampMs: Long,
)

/**
 * Pure barometric elevation calculator with EMA smoothing and hysteresis deadband
 * so indoor HVAC shifts and wrist motion do not invent elevation gain.
 */
class BarometerElevationCalculator(
    private val seaLevelHpa: Double = STANDARD_SEA_LEVEL_HPA,
    private val alpha: Double = DEFAULT_EMA_ALPHA,
    private val deadbandMeters: Double = DEFAULT_DEADBAND_METERS,
) {
    init {
        require(seaLevelHpa > 0.0 && seaLevelHpa.isFinite())
        require(alpha in 0.01..1.0)
        require(deadbandMeters >= 0.0 && deadbandMeters.isFinite())
    }

    private var smoothedAltitudeM: Double? = null
    private var baselineAltitudeM: Double? = null
    private var anchorAltitudeM: Double? = null
    private var totalGainM: Double = 0.0
    private var totalLossM: Double = 0.0

    fun update(pressureHpa: Double, timestampMs: Long): BarometerReading? {
        if (!pressureHpa.isFinite() || pressureHpa !in MIN_VALID_HPA..MAX_VALID_HPA) return null
        val rawAlt = altitudeMeters(pressureHpa, seaLevelHpa)
        val smoothed = smoothedAltitudeM?.let { prev -> prev + alpha * (rawAlt - prev) } ?: rawAlt
        smoothedAltitudeM = smoothed

        val baseline = baselineAltitudeM ?: smoothed.also {
            baselineAltitudeM = it
            anchorAltitudeM = it
        }
        val anchor = anchorAltitudeM ?: smoothed
        val delta = smoothed - anchor
        if (delta >= deadbandMeters) {
            totalGainM += delta
            anchorAltitudeM = smoothed
        } else if (delta <= -deadbandMeters) {
            totalLossM += -delta
            anchorAltitudeM = smoothed
        }

        return BarometerReading(
            pressureHpa = pressureHpa,
            relativeAltitudeM = smoothed - baseline,
            elevationGainM = totalGainM,
            elevationLossM = totalLossM,
            timestampMs = timestampMs,
        )
    }

    fun reset() {
        smoothedAltitudeM = null
        baselineAltitudeM = null
        anchorAltitudeM = null
        totalGainM = 0.0
        totalLossM = 0.0
    }

    companion object {
        const val STANDARD_SEA_LEVEL_HPA = 1013.25
        const val DEFAULT_EMA_ALPHA = 0.25
        const val DEFAULT_DEADBAND_METERS = 1.5
        private const val BAROMETRIC_EXPONENT = 0.19029495718363465
        private const val MIN_VALID_HPA = 300.0
        private const val MAX_VALID_HPA = 1100.0

        fun altitudeMeters(hPa: Double, seaLevelHpa: Double = STANDARD_SEA_LEVEL_HPA): Double =
            44330.0 * (1.0 - (hPa / seaLevelHpa).pow(BAROMETRIC_EXPONENT))
    }
}

/**
 * Isolated Sensor.TYPE_PRESSURE wrapper. Zero background wakelock; active only while collected.
 */
class BarometerSensor(
    context: Context,
    private val samplingPeriodUs: Int = SensorManager.SENSOR_DELAY_NORMAL,
) {
    private val app = context.applicationContext

    fun readings(
        seaLevelHpa: Double = BarometerElevationCalculator.STANDARD_SEA_LEVEL_HPA,
        alpha: Double = BarometerElevationCalculator.DEFAULT_EMA_ALPHA,
        deadbandMeters: Double = BarometerElevationCalculator.DEFAULT_DEADBAND_METERS,
    ): Flow<BarometerReading> = callbackFlow {
        val manager = app.getSystemService(SensorManager::class.java)
        val sensor = manager?.getDefaultSensor(Sensor.TYPE_PRESSURE)
        if (manager == null || sensor == null) {
            close()
            return@callbackFlow
        }
        val calculator = BarometerElevationCalculator(seaLevelHpa, alpha, deadbandMeters)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val hPa = event.values.firstOrNull()?.toDouble() ?: return
                val reading = calculator.update(hPa, System.currentTimeMillis()) ?: return
                trySend(reading)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val registered = manager.registerListener(listener, sensor, samplingPeriodUs)
        if (!registered) {
            close()
            return@callbackFlow
        }
        awaitClose { manager.unregisterListener(listener) }
    }

    companion object {
        fun isSupported(context: Context): Boolean =
            context.applicationContext.getSystemService(SensorManager::class.java)
                ?.getDefaultSensor(Sensor.TYPE_PRESSURE) != null
    }
}
