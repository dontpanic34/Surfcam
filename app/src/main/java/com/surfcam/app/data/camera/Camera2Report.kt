package com.surfcam.app.data.camera

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.util.Size
import android.view.Surface
import java.io.File
import java.util.concurrent.Executor

/**
 * Rapport Camera2 (instrumentation) : ce que le téléphone déclare pour la caméra logique et chacun de ses objectifs physiques,
 * puis ce qu'il répond quand on lui demande si une combinaison de flux est acceptée. Ce n'est qu'une interrogation : aucune
 * de ces combinaisons n'est ouverte, la session en cours n'est pas touchée. Trois réponses possibles, à ne pas confondre :
 * « acceptée », « refusée », ou « interrogation impossible » (le téléphone ne sait pas répondre, ou l'appel a échoué).
 */
object Camera2Report {

    fun write(
        file: File,
        manager: CameraManager,
        device: CameraDevice,
        telePhysicalId: String?,
        widePhysicalId: String?,
        wideAnalysisSize: Size?,
        current: String,
        executor: Executor,
    ) {
        val sb = StringBuilder()
        sb.append("# SurfCam rapport Camera2 v1\n")
        sb.append("# ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" · Android ").append(Build.VERSION.RELEASE)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("session en cours : ").append(current).append('\n')
        val logical = device.id
        val logicalChars = manager.getCameraCharacteristics(logical)
        describe(sb, "caméra logique $logical", logicalChars)
        for (pid in logicalChars.physicalCameraIds.sorted()) {
            val role = when (pid) {
                telePhysicalId -> " (téléobjectif utilisé)"
                widePhysicalId -> " (objectif principal utilisé)"
                else -> ""
            }
            val c = runCatching { manager.getCameraCharacteristics(pid) }.getOrNull()
            if (c == null) sb.append("\n== objectif physique $pid$role : caractéristiques illisibles\n") else describe(sb, "objectif physique $pid$role", c)
        }
        sb.append("\n== Combinaisons de flux (interrogation seulement, sans cas d'usage de flux ; les flux vers l'encodeur et l'écran sont simulés par des surfaces PRIVATE de même taille)\n")
        if (telePhysicalId == null) {
            sb.append("téléobjectif physique inconnu : combinaisons non interrogées\n")
        } else {
            val wideYuv = wideAnalysisSize ?: Size(3840, 2160)
            val combos = listOf(
                "A télé film 1080p + écran + analyse télé 1280×720" to listOf(Out.priv(telePhysicalId, 1920, 1080), Out.priv(telePhysicalId, 1920, 1080), Out.yuv(telePhysicalId, 1280, 720)),
                "B télé film 1080p + écran + analyse principal YUV 1920×1080" to listOf(Out.priv(telePhysicalId, 1920, 1080), Out.priv(telePhysicalId, 1920, 1080), Out.yuv(widePhysicalId, 1920, 1080)),
                "C télé film 1080p + écran + analyse principal YUV ${wideYuv.width}×${wideYuv.height}" to listOf(Out.priv(telePhysicalId, 1920, 1080), Out.priv(telePhysicalId, 1920, 1080), Out.yuv(widePhysicalId, wideYuv.width, wideYuv.height)),
                "E C + témoin principal 1080p" to listOf(Out.priv(telePhysicalId, 1920, 1080), Out.priv(telePhysicalId, 1920, 1080), Out.yuv(widePhysicalId, wideYuv.width, wideYuv.height), Out.priv(widePhysicalId, 1920, 1080)),
                "E4K C + témoin principal 4K" to listOf(Out.priv(telePhysicalId, 1920, 1080), Out.priv(telePhysicalId, 1920, 1080), Out.yuv(widePhysicalId, wideYuv.width, wideYuv.height), Out.priv(widePhysicalId, 3840, 2160)),
                "T télé film 1080p + écran + analyse télé 1280×720 + témoin principal 1080p (configuration actuelle au ×5)" to listOf(Out.priv(telePhysicalId, 1920, 1080), Out.priv(telePhysicalId, 1920, 1080), Out.yuv(telePhysicalId, 1280, 720), Out.priv(widePhysicalId, 1920, 1080)),
            )
            for ((name, outs) in combos) sb.append(name).append(" : ").append(query(device, outs, executor, widePhysicalId)).append('\n')
            sb.append("(D = C à 4 analyses/s et F = E en HDR ne se testent pas par interrogation : cadence et HDR seront mesurés en vrai.)\n")
        }
        file.writeText(sb.toString())
    }

    private class Out(val physicalId: String?, val width: Int, val height: Int, val yuv: Boolean) {
        companion object {
            fun priv(id: String?, w: Int, h: Int) = Out(id, w, h, false)
            fun yuv(id: String?, w: Int, h: Int) = Out(id, w, h, true)
        }
    }

    private fun query(device: CameraDevice, outs: List<Out>, executor: Executor, widePhysicalId: String?): String {
        if (outs.any { it.physicalId == null } && widePhysicalId == null) return "interrogation impossible : objectif principal séparé introuvable"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "interrogation impossible : Android trop ancien"
        val readers = mutableListOf<ImageReader>()
        val textures = mutableListOf<SurfaceTexture>()
        val surfaces = mutableListOf<Surface>()
        return try {
            val configs = outs.map { o ->
                val surface = if (o.yuv) {
                    ImageReader.newInstance(o.width, o.height, ImageFormat.YUV_420_888, 2).also { readers += it }.surface
                } else {
                    val st = SurfaceTexture(false).also { it.setDefaultBufferSize(o.width, o.height); textures += it }
                    Surface(st).also { surfaces += it }
                }
                OutputConfiguration(surface).also { cfg -> o.physicalId?.let { cfg.setPhysicalCameraId(it) } }
            }
            val session = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, configs, executor, object : android.hardware.camera2.CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: android.hardware.camera2.CameraCaptureSession) = Unit
                override fun onConfigureFailed(session: android.hardware.camera2.CameraCaptureSession) = Unit
            })
            if (device.isSessionConfigurationSupported(session)) "acceptée" else "refusée"
        } catch (e: UnsupportedOperationException) {
            "interrogation impossible : le téléphone ne sait pas répondre (${e.message})"
        } catch (e: Throwable) {
            "interrogation impossible : ${e.javaClass.simpleName} ${e.message ?: ""}".trim()
        } finally {
            surfaces.forEach { runCatching { it.release() } }
            textures.forEach { runCatching { it.release() } }
            readers.forEach { runCatching { it.close() } }
        }
    }

    private fun describe(sb: StringBuilder, title: String, c: CameraCharacteristics) {
        sb.append("\n== ").append(title).append('\n')
        fun line(k: String, v: Any?) { sb.append(k).append(" : ").append(v ?: "—").append('\n') }
        line("orientation", when (c.get(CameraCharacteristics.LENS_FACING)) { CameraCharacteristics.LENS_FACING_BACK -> "arrière"; CameraCharacteristics.LENS_FACING_FRONT -> "avant"; else -> "autre" })
        line("niveau matériel", c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))
        line("focales (mm)", c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString())
        line("taille du capteur (mm)", c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE))
        line("matrice de pixels", c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE))
        line("zone active", c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE))
        val ts = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        line("source des horodatages (SENSOR_INFO_TIMESTAMP_SOURCE)", when (ts) {
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME (même horloge que le gyroscope)"
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN (horloge non garantie comparable au gyroscope)"
            else -> ts?.toString()
        })
        line("capacités", c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.joinToString { capName(it) })
        line("calibration intrinsèque (fx, fy, cx, cy, s)", c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.joinToString())
        line("distorsion", c.get(CameraCharacteristics.LENS_DISTORTION)?.joinToString())
        line("position de l'objectif (m)", c.get(CameraCharacteristics.LENS_POSE_TRANSLATION)?.joinToString())
        line("rotation de l'objectif (quaternion)", c.get(CameraCharacteristics.LENS_POSE_ROTATION)?.joinToString())
        line("plage de zoom", c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE))
        line("plage ISO", c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE))
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        line("tailles YUV", map?.getOutputSizes(ImageFormat.YUV_420_888)?.joinToString { "${it.width}×${it.height}" })
        line("tailles PRIVATE", map?.getOutputSizes(ImageFormat.PRIVATE)?.joinToString { "${it.width}×${it.height}" })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val max = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
            line("tailles YUV en pleine résolution", max?.getOutputSizes(ImageFormat.YUV_420_888)?.joinToString { "${it.width}×${it.height}" })
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            line("cas d'usage de flux", c.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES)?.joinToString())
        }
    }

    private fun capName(v: Int): String = when (v) {
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR -> "ULTRA_HIGH_RESOLUTION_SENSOR"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT -> "DYNAMIC_RANGE_TEN_BIT"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE -> "STREAM_USE_CASE"
        else -> v.toString()
    }
}
