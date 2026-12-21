package com.surfcam.app.data.camera

/** Le Pixel expose le même téléobjectif avec le capteur entier (4) et son centre (6).
 * Le choix dépend des dimensions, jamais des identifiants propres à un téléphone. */
internal fun <T> selectTelephoto(
    cameras: List<T>, trueFive: Boolean, focal: (T) -> Float, width: (T) -> Float,
): T? {
    val valid = cameras.filter { focal(it) > 0f && width(it) > 0f }
    val candidates = if (!trueFive) valid else valid.filter { camera ->
        valid.none { other ->
            kotlin.math.abs(focal(other) - focal(camera)) < 0.05f && width(other) > width(camera) * 1.2f
        }
    }
    return candidates.maxByOrNull { focal(it) / width(it) }
}
