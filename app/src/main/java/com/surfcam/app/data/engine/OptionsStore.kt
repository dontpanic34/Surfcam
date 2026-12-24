package com.surfcam.app.data.engine

import android.content.Context

/** Mémorise les choix de l'utilisateur (qualité, cadence, support, options) d'une session à l'autre. */
class OptionsStore(context: Context) {

    private val prefs = context.getSharedPreferences("options", Context.MODE_PRIVATE)

    fun load(): SessionOptions {
        val d = SessionOptions()
        // Phase de test : on garde toute la session (le rush complet sert au débogage), une seule fois.
        // Témoin large coupé une fois pour toutes : jamais validé sur le téléphone, et suspect dans les erreurs de démarrage.
        if (!prefs.getBoolean("witnessOffV1", false)) {
            prefs.edit().putBoolean("wideWitness", false).putBoolean("witnessOffV1", true).apply()
        }
        // Rallumé par défaut (décembre 2026, choix de l'utilisateur) : il sert à compter les vagues ratées. Si la caméra le
        // refuse, la session repart sans lui (voir RecordingEngine.onError).
        if (!prefs.getBoolean("witnessOnV2", false)) {
            prefs.edit().putBoolean("wideWitness", true).putBoolean("witnessOnV2", true).apply()
        }
        if (!prefs.getBoolean("testModeV1", false)) {
            prefs.edit().putBoolean("fullSession", true).putBoolean("testModeV1", true).apply()
        }
        // Version d'essai « vrai ×5 » (décembre 2026, demande de l'utilisateur) : une seule fois, vrai ×5 et YOLO26s ; les deux se
        // remettent comme avant dans les Réglages.
        if (!prefs.getBoolean("trueFiveV1", false)) {
            prefs.edit().putBoolean("trueFive", true).putString("detector", DetectorMode.PRECISE.name).putBoolean("trueFiveV1", true).apply()
        }
        // Remplacer l'ancien préréglage une seule fois sans écraser un choix rapide, précis ou duo.
        if (!prefs.getBoolean("codex4Auto", false)) {
            val edit = prefs.edit()
            if (prefs.getString("detector", null) == DetectorMode.LEGACY.name) {
                edit.putString("detector", DetectorMode.AUTO.name)
            }
            edit.putBoolean("codex4Auto", true).apply()
        }
        // Codex 4 coupait la session entière à l'installation : une vague manquée était perdue. Rallumée une fois ; elle se coupe
        // d'un toucher sur l'écran de tournage.
        if (!prefs.getBoolean("sessionEntiereV1", false) && prefs.getBoolean("essaiCameramanV1", false)) {
            prefs.edit().putBoolean("fullSession", true).putBoolean("sessionEntiereV1", true).apply()
        }
        return SessionOptions(
            fullSession = prefs.getBoolean("fullSession", d.fullSession),
            storage = prefs.getString("storage", d.storage) ?: d.storage,
            sleepScreen = prefs.getBoolean("sleepScreen", d.sleepScreen),
            doNotDisturb = prefs.getBoolean("doNotDisturb", d.doNotDisturb),
            lockExposure = prefs.getBoolean("lockExposure", d.lockExposure),
            hdr = prefs.getBoolean("hdr10", d.hdr),
            wideWitness = prefs.getBoolean("wideWitness", d.wideWitness),
            followGimbal = prefs.getBoolean("followGimbal", d.followGimbal),
            ledBlink = prefs.getBoolean("ledBlink", d.ledBlink),
            p720 = false, // 720p retiré pour l'instant (14/12/2026)
            uhd = prefs.getBoolean("uhd", d.uhd),
            tryDual = prefs.getBoolean("tryDual", d.tryDual),
            // Le manchon est abandonné : l'appli filme tout le monde, et l'on désigne ses vagues après la session.
            subject = Subject.EVERYONE,
            markerColor = null,
            detector = prefs.getString("detector", null)?.let { n -> DetectorMode.entries.firstOrNull { it.name == n } } ?: d.detector,
            trueFive = prefs.getBoolean("trueFive", d.trueFive),
            autoPeak = prefs.getBoolean("autoPeak", d.autoPeak),
        )
    }

    fun save(o: SessionOptions) {
        prefs.edit()
            .putBoolean("fullSession", o.fullSession)
            .putString("storage", o.storage)
            .putBoolean("sleepScreen", o.sleepScreen)
            .putBoolean("doNotDisturb", o.doNotDisturb)
            .putBoolean("lockExposure", o.lockExposure)
            .putBoolean("hdr10", o.hdr)
            .putBoolean("wideWitness", o.wideWitness)
            .putBoolean("followGimbal", o.followGimbal)
            .putBoolean("ledBlink", o.ledBlink)
            .putBoolean("p720", o.p720)
            .putBoolean("uhd", o.uhd)
            .putBoolean("tryDual", o.tryDual)
            .putString("subject", o.subject.name)
            .putString("markerColor", o.markerColor?.name)
            .putString("detector", o.detector.name)
            .putBoolean("trueFive", o.trueFive)
            .putBoolean("autoPeak", o.autoPeak)
            .apply()
    }
}
