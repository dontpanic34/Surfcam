package com.surfcam.app.data.gimbal

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.surfcam.app.domain.gimbal.GyroMath
import com.surfcam.core.heading.HeadingTimeline

/**
 * Rotation réelle du téléphone autour de la verticale, mesurée au gyroscope (horodatage monotone du capteur) : sert
 * uniquement à vérifier ce que le gimbal a réellement fait. Positif vers la droite (sens horaire vu d'en haut).
 * N'agit sur rien : instrument de mesure.
 */
class GyroYaw(context: Context) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravitySensor = manager.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val g = FloatArray(3)
    private var lastTs = 0L
    private var lastDiagTs = 0L

    /** Rotation cumulée depuis le démarrage, en degrés (positif vers la droite). */
    @Volatile
    var cumulativeDeg = 0f
        private set

    /** Vitesse de rotation instantanée en degrés par seconde (positif vers la droite). */
    @Volatile
    var rateDegPerSec = 0f
        private set

    val available: Boolean get() = gyro != null && gravitySensor != null

    /**
     * Historique du cap cumulé, horodaté à l'horloge du capteur (microsecondes, même base que elapsedRealtimeNanos) : permet de
     * connaître le cap à l'heure où une image a été prise, et non à l'heure où elle est traitée. Environ 40 s à 200 Hz.
     */
    val timeline = HeadingTimeline(8192)

    fun start() {
        if (!available) return
        lastTs = 0L
        timeline.clear()
        manager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
        manager.registerListener(this, gravitySensor, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        manager.unregisterListener(this)
    }

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER -> {
                // L'accéléromètre brut est lissé ; le capteur de gravité est déjà propre.
                val a = if (e.sensor.type == Sensor.TYPE_GRAVITY) 1f else 0.1f
                for (i in 0..2) g[i] += a * (e.values[i] - g[i])
            }
            Sensor.TYPE_GYROSCOPE -> {
                val ts = e.timestamp
                if (lastTs != 0L) {
                    val dt = (ts - lastTs) / 1e9f
                    if (dt in 0f..0.5f) {
                        val up = GyroMath.rateAboutUp(e.values[0], e.values[1], e.values[2], g[0], g[1], g[2])
                        // Anti-horaire vu d'en haut = vers la gauche : on inverse pour compter vers la droite.
                        val panRight = -Math.toDegrees(up.toDouble()).toFloat()
                        rateDegPerSec = panRight
                        cumulativeDeg += panRight * dt
                        timeline.add(ts / 1000L, cumulativeDeg.toDouble())
                        // Instrumentation : une ligne toutes les 20 ms environ (50 Hz) dans le journal de diagnostic.
                        if (ts - lastDiagTs >= DIAG_PERIOD_NS && com.surfcam.app.data.engine.Diag.on) {
                            lastDiagTs = ts
                            val d = com.surfcam.app.data.engine.Diag
                            d.line(
                                "G;${ts / 1000L};${d.f(cumulativeDeg, 3)};${d.f(panRight, 2)};${d.f(e.values[0], 4)};${d.f(e.values[1], 4)};${d.f(e.values[2], 4)};" +
                                    "${d.f(g[0], 3)};${d.f(g[1], 3)};${d.f(g[2], 3)}",
                            )
                        }
                    }
                }
                lastTs = ts
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private companion object {
        const val DIAG_PERIOD_NS = 19_000_000L
    }
}
