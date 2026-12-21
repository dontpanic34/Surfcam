package com.surfcam.app.data.engine

import android.content.Context

/**
 * Réglages de l'essai « vrai ×5 + nouveau caméraman » (16/12/2026), vérifiés et corrigés d'un toucher depuis l'écran de tournage :
 * l'utilisateur n'a plus à parcourir les Réglages avant chaque session.
 *
 * Réglages attendus : vrai ×5, détecteur de la V3 (« Ancien (3.0) », pour ne changer que le cadrage et le pilote par rapport
 * aux sessions de référence), recentrage sur les surfeurs, balayage coupé. Le placement latéral n'en fait pas partie : il se
 * coupe exprès pour comparer avec le pilote du 16/12 (pastille séparée).
 */
object TrialSetup {

    data class Item(val label: String, val ok: Boolean)

    private fun gimbal(context: Context) = context.getSharedPreferences("gimbal", Context.MODE_PRIVATE)

    fun check(context: Context, o: SessionOptions): List<Item> {
        val g = gimbal(context)
        return listOf(
            Item("vrai ×5", o.trueFive),
            Item("détecteur Ancien (3.0)", o.detector == DetectorMode.LEGACY),
            Item("recentrage", g.getBoolean("recentrage", true)),
            Item("balayage coupé", !g.getBoolean("balayage", false)),
        )
    }

    fun apply(context: Context, options: SessionOptions): SessionOptions {
        gimbal(context).edit().putBoolean("recentrage", true).putBoolean("balayage", false).apply()
        return options.copy(trueFive = true, detector = DetectorMode.LEGACY)
    }

    fun cameramanOn(context: Context) = gimbal(context).getBoolean("codexPlacement", true)

    fun setCameraman(context: Context, on: Boolean) = gimbal(context).edit().putBoolean("codexPlacement", on).apply()

    /** Une fois, à l'installation de cette version : tout est déjà réglé pour l'essai. */
    fun applyOnce(context: Context) {
        val p = context.getSharedPreferences("options", Context.MODE_PRIVATE)
        if (p.getBoolean("essaiCameramanV1", false)) return
        val store = OptionsStore(context)
        store.save(apply(context, store.load()))
        setCameraman(context, true)
        p.edit().putBoolean("essaiCameramanV1", true).apply()
    }
}
