package com.surfcam.app.data.analysis

/** Une décision par session, sur le fil d'analyse. Les dates correspondent aux
 * images réellement traitées et incluent les images sautées pendant l'inférence. */
internal class AdaptiveCadence(
    /** Début de session ignoré : modèles, encodeurs et caméra démarrent ensemble, et le choix du modèle rapide est définitif. */
    private val warmupUs: Long = 0L,
) {
    private var firstUs: Long? = null
    private val intervals = ArrayDeque<Long>()
    private var lastUs: Long? = null
    var fast = false
        private set
    var medianMs = 0L
        private set

    fun selectFast(nowUs: Long, protected: Boolean, throttled: Boolean): Boolean {
        if (fast) return true
        val previous = lastUs
        lastUs = nowUs
        val first = firstUs?.takeIf { it <= nowUs } ?: nowUs.also { firstUs = it }
        if (previous == null || nowUs <= previous || throttled || nowUs - first < warmupUs) {
            intervals.clear()
            return false
        }
        intervals.addLast(nowUs - previous)
        if (intervals.size > 7) intervals.removeFirst()
        if (intervals.size == 7 && !protected && intervals.count { it > 666_667L } >= 5) {
            medianMs = intervals.sorted()[3] / 1000
            fast = true
        }
        return fast
    }
}
