package com.surfcam.app.data.engine

/**
 * Choix faits avant de démarrer une session. La prise de vue n'est pas un choix : toujours le téléobjectif optique ×5, en 1080p
 * à 30 images/s, sans zoom numérique (voir SPEC_SURFCAM_V2.md, « Zoom »).
 */
data class SessionOptions(
    /** Enregistrer toute la session, en fichiers de 2 minutes, en plus des clips de vagues (désactivé par défaut). */
    val fullSession: Boolean = false,
    /** Volume MediaStore où enregistrer : "external_primary" (téléphone) ou le nom d'une carte SD / clé USB branchée. */
    val storage: String = "external_primary",
    /** Écran noir après 1 minute sans toucher pendant une session (économie d'énergie) ; un toucher le réveille. */
    val sleepScreen: Boolean = true,
    /** Silence total (« Ne pas déranger ») pendant la session : pas d'appel ni de notification. */
    val doNotDisturb: Boolean = true,
    /** Fige l'exposition après convergence. Par défaut elle reste automatique pour suivre les nuages. */
    val lockExposure: Boolean = false,
    /** Le gimbal DJI enregistré fait pivoter le téléphone pour garder le surfeur au centre. */
    val followGimbal: Boolean = false,
    /**
     * Vidéo HDR 10 bits (HLG), comme l'appli Google Caméra : plus de nuances dans les hautes lumières, et le téléphone y
     * applique en général un meilleur traitement du bruit. À l'essai : si la caméra la refuse, la session repart sans.
     */
    val hdr: Boolean = false,
    /**
     * Témoin large : l'objectif principal filme tout le pic en même temps que le téléobjectif, en 1080p à débit réduit, pour
     * savoir après coup quelles vagues sont parties. À l'essai : si le téléphone refuse deux objectifs à la fois, la session
     * continue sans lui et le dit.
     */
    val wideWitness: Boolean = true,
    /** La LED du flash clignote brièvement toutes les 15 s pendant la session, pour voir de loin que ça filme. */
    val ledBlink: Boolean = true,
    /**
     * Double caméra permise pour cette session (non mémorisé) : le plan large de l'objectif principal détecte, le téléobjectif ×5
     * filme. Mis à faux quand le téléphone l'a refusée, pour repartir en zoom dynamique sur une seule caméra.
     */
    val allowDual: Boolean = true,
    /**
     * Essai (option) : double caméra. Le plan large de l'objectif principal repère les surfeurs, le téléobjectif ×5 filme. Si le
     * téléphone refuse les deux objectifs ou si le plan large ne repère personne pendant les premières minutes, la session
     * repasse toute seule au ×5 seul (le réglage normal), pour ne pas rater de vagues.
     */
    val tryDual: Boolean = false,
    /** Qui filmer : tout le monde, ou seulement moi (repéré par la couleur de mon manchon, en ×5 optique). */
    val subject: Subject = Subject.EVERYONE,
    /** Couleur du manchon que l'utilisateur porte pour être repéré parmi les surfeurs ; null = aucune. */
    val markerColor: com.surfcam.app.domain.detection.MarkerColor? = null,
    /**
     * Filmer en 720p (16 Mb/s) au lieu de 1080p (50 Mb/s) : environ trois fois moins de place, le temps de mettre au point la
     * détection. La détection ne change pas : elle travaille sur son propre flux d'analyse, de même taille dans les deux cas.
     */
    val p720: Boolean = false,
    /** Filmer en 4K (2160p, 30 i/s). Sans effet si [p720]. 720p et 1080p filment en 60 i/s quand le téléphone le permet. */
    val uhd: Boolean = false,
    /**
     * Modèle(s) de détection. Par défaut l'ancien (YOLOv8n) : au banc du 15/12/2026 (session du 14/12 rejouée, 24 vraies
     * vagues), « deux modèles » en retrouve 16 et « rapide seul » 17, contre 18 pour l'ancien. YOLO26s en trouverait 20, mais
     * seulement s'il tournait aussi vite que l'ancien. Les deux autres choix servent à mesurer leur vitesse sur le téléphone.
     */
    val detector: DetectorMode = DetectorMode.AUTO,
    /**
     * Vrai ×5 (à l'essai) : tout le capteur du téléobjectif (champ ≈ 18°) au lieu de son centre recadré (≈ 9°, un « ×10 »).
     * Les surfeurs restent plus longtemps dans l'image, mais y sont deux fois plus petits : à utiliser avec YOLO26s (banc du
     * 15/12/2026 à cette taille : YOLOv8n trouve 42 % des surfeurs, YOLO26s 71 %).
     */
    val trueFive: Boolean = true,
    /** Replacer le téléphone sur les positions d'attente confirmées après une vague. */
    val autoPeak: Boolean = true,
) : java.io.Serializable {
    val clipsOnly: Boolean get() = !fullSession && !wideWitness

    /** Préréglage de l'essai. Ne touche pas à [fullSession] : la session entière est le seul filet pour retrouver une vague manquée. */
    fun forAutoClips() = copy(
        autoPeak = true, trueFive = true, wideWitness = false,
        tryDual = false, subject = Subject.EVERYONE, markerColor = null,
    )

    /** Débit vidéo visé (Mb/s), comme dans Camera2Source. */
    private val megabits: Int get() = when { p720 -> 16; uhd -> 80; else -> 70 }

    /** Place approximative prise par une heure de session complète, en Go. */
    fun gigabytesPerHour(): Int = Math.round(megabits * 3600f / 8f / 1000f)

    /**
     * Cadence demandée : 60 i/s seulement en 1080p. Le 720p à 60 i/s fait échouer la caméra du Pixel 10 Pro (téléobjectif,
     * vu le 2026-12-11) : 720p et 4K restent à 30 i/s.
     */
    val targetFps: Int get() = if (!p720 && !uhd) 60 else 30

    val qualityLabel: String get() = if (p720) "720p" else if (uhd) "4K" else "1080p"

    /** Nom court de la pastille : HD (720p), FHD (1080p), 4K. */
    val qualityBadge: String get() = if (p720) "HD" else if (uhd) "4K" else "FHD"

    /** Qualité suivante au toucher de la pastille : 4K → HD → FHD → 4K. */
    // Le HD 720p est retiré pour l'instant (14/12/2026 : message d'erreur sur l'aperçu) : la pastille alterne FHD ↔ 4K.
    fun nextQuality(): SessionOptions = if (uhd) copy(p720 = false, uhd = false) else copy(p720 = false, uhd = true)
}

enum class Subject { EVERYONE, ME }

/**
 * Quels modèles cherchent les surfeurs. Banc du 15/12/2026 (80 images du 14/12, surfeurs au loin en « ×5 ») : YOLOv8n en trouve
 * 63 %, YOLO11n 78 %, YOLO26s 90 % ; YOLO26s demande environ 1,5 fois plus de calcul que YOLOv8n, YOLO11n un peu moins.
 */
enum class DetectorMode(val title: String, val detail: String, val watchAsset: String, val rideAsset: String) {
    AUTO(
        "Auto", "YOLO26s puis YOLO11n si la cadence descend durablement sous 1,5 image/s. Bascule entre deux vagues.",
        com.surfcam.app.data.analysis.OnnxPersonDetector.PRECISE_ASSET, com.surfcam.app.data.analysis.OnnxPersonDetector.FAST_ASSET,
    ),
    /** Le précis guette les départs (le clip garde de toute façon les 5 s d'avant), le rapide suit la vague. */
    DUO(
        "Deux modèles", "YOLO26s (précis) guette les départs, YOLO11n (rapide) suit la vague",
        com.surfcam.app.data.analysis.OnnxPersonDetector.PRECISE_ASSET, com.surfcam.app.data.analysis.OnnxPersonDetector.FAST_ASSET,
    ),
    FAST(
        "Rapide seul", "YOLO11n tout le temps",
        com.surfcam.app.data.analysis.OnnxPersonDetector.FAST_ASSET, com.surfcam.app.data.analysis.OnnxPersonDetector.FAST_ASSET,
    ),
    PRECISE(
        "Précis seul", "YOLO26s tout le temps (pour le vrai ×5, où les surfeurs sont plus petits)",
        com.surfcam.app.data.analysis.OnnxPersonDetector.PRECISE_ASSET, com.surfcam.app.data.analysis.OnnxPersonDetector.PRECISE_ASSET,
    ),
    LEGACY(
        "Ancien (3.0)", "YOLOv8n, le modèle d'avant",
        com.surfcam.app.data.analysis.OnnxPersonDetector.LEGACY_ASSET, com.surfcam.app.data.analysis.OnnxPersonDetector.LEGACY_ASSET,
    ),
    ;

    /** Mode suivant au toucher, dans l'ordre de la liste, en boucle. */
    fun next(): DetectorMode = entries[(ordinal + 1) % entries.size]
}
