package com.surfcam.app.data.engine

import android.content.Context

/** Préréglage et comparaison des trois pilotes avant de filmer. */
object TrialSetup {

    private fun gimbal(context: Context) = context.getSharedPreferences("gimbal", Context.MODE_PRIVATE)

    fun active(context: Context, o: SessionOptions): Boolean {
        val g = gimbal(context)
        return o.autoPeak && g.getBoolean("recentrage", true) && !g.getBoolean("balayage", false)
    }

    fun next(context: Context, o: SessionOptions): SessionOptions {
        if (active(context, o)) {
            setCameraman(context, true)
            return o.copy(autoPeak = false)
        }
        if (cameramanOn(context)) {
            setCameraman(context, false)
            return o.copy(autoPeak = false)
        }
        // Un changement de pilote ne doit pas modifier l'enregistrement de la session.
        enableGroup(context)
        return o.copy(autoPeak = true)
    }

    fun ready(context: Context, o: SessionOptions): Boolean {
        val g = gimbal(context)
        return o.trueFive && !o.wideWitness && !o.tryDual && o.subject == Subject.EVERYONE &&
            g.getBoolean("recentrage", true) && !g.getBoolean("balayage", false)
    }

    private fun enableGroup(context: Context) {
        gimbal(context).edit().putBoolean("recentrage", true).putBoolean("balayage", false).apply()
    }

    fun apply(context: Context, options: SessionOptions): SessionOptions {
        enableGroup(context)
        return options.forAutoClips()
    }

    fun cameramanOn(context: Context) = gimbal(context).getBoolean("codexPlacement", true)

    fun setCameraman(context: Context, on: Boolean) = gimbal(context).edit().putBoolean("codexPlacement", on).apply()

    /** Une fois, à l'installation de cette version : tout est déjà réglé pour l'essai. */
    fun applyOnce(context: Context) {
        val p = context.getSharedPreferences("options", Context.MODE_PRIVATE)
        if (p.getBoolean("essaiCameramanV1", false)) return
        val store = OptionsStore(context)
        store.save(apply(context, store.load()).copy(detector = DetectorMode.AUTO))
        setCameraman(context, true)
        p.edit().putBoolean("essaiCameramanV1", true).putBoolean("sessionEntiereV1", true).apply()
    }
}
