# HANDOFF — SurfCam V2 (état au 14 novembre 2026)

Pour une nouvelle session Claude. Lis ce fichier en entier, puis `SPEC_SURFCAM_V2.md` (fait foi ; ses sections « Décision du
11/11 », « Zoom », « Zone du pic » et « Pistes gardées en tête » remplacent les parties plus anciennes), puis
`docs/AUDIT-pour-ChatGPT.md`. Ne pars pas de zéro.

**Consignes de travail de l'utilisateur** : réponds en français, simplement, il n'est pas développeur ; dis toujours ce qui a été
vérifié et sur quoi (simulateur, rejeu d'une vraie session, téléphone, ou rien) ; pas de suppression de vidéo, pas de
`reset --hard` / `clean` / `push --force` ; ne touche pas à `main` (V1 de référence). Il surveille son quota : une tâche précise par
session, ne relis pas de gros fichiers inutilement.

## 1. Projet et dépôt

- App Android de caméraman de surf automatique, sans balise : Pixel 10 Pro (téléobjectif ×5 optique) sur gimbal DJI Osmo Mobile 4,
  trépied sur la plage à 50-150 m du pic. Pire échec : une vague manquée. Un clip en trop est acceptable.
- GitHub `dontpanic34/Surfcam`. Branche V2 : **`work/surfcam-v2-reprise-2026-11-10`** (la compilation GitHub Actions
  `build-surfcam2.yml` part à chaque push dessus et produit l'artefact `SurfCam-V2-debug`). Branche miroir de travail :
  `claude/ecstatic-bell-5amr0w` (toujours pousser sur les deux). `main` = V1, ne pas toucher. Branche `banc-2026-11-05` : banc
  d'évaluation de la session du 05/11 (35 vraies vagues étiquetées, `banc/harness`, `banc/jvmtest`).
- Dernier commit au moment de l'écriture : `f80e1e0`. Rien n'a encore tourné à l'eau avec ces dernières versions.

## 2. Comment construire et tester ici (sans téléphone)

- Outils Android installés dans `/opt/android-sdk` (si l'environnement est neuf : télécharger les « command-line tools » de
  `dl.google.com`, accepter les licences, `local.properties` avec `sdk.dir`). Le réseau de la session doit autoriser
  `dl.google.com`, `maven.google.com`, `drive.google.com`, `drive.usercontent.google.com` (environnement « surfcam »).
- APK : `./gradlew --no-daemon :app:assembleDebug :app:testDebugUnitTest` → `app/build/outputs/apk/debug/app-debug.apk`
  (~60 Mo). Envoyer à l'utilisateur avec SendUserFile (nom clair, ex. `SurfCam-xxx.apk`).
- Tests du cerveau seuls, quand le plugin Android est inaccessible : projet Gradle temporaire qui pointe sur `core/` (voir
  `settings.gradle.kts` : `include(":core")` avec `projectDir`) puis `gradlew -p <dossier> :core:test`.
- **Rejeu d'une vraie session** : `core/src/test/kotlin/com/surfcam/core/ReplayJournalTest.kt`. Variables : `SURFCAM_JOURNAL`
  (journal de capteurs exporté), `SURFCAM_CLOCK=t_us=hh:mm:ss.s` (heure réelle), `SURFCAM_HFOV` (corrige le champ enregistré),
  `SURFCAM_VOTES="3:500,2:300"` (compare des réglages). C'est un outil de diagnostic, sans assertions de performance.
- Prototype hors téléphone (Python, OpenCV, numpy, scipy) : `outils/prototype-vague/` (voir son LISEZMOI).
- Lire le Drive de l'utilisateur : `https://drive.google.com/embeddedfolderview?id=<id_dossier>#list` pour lister, et
  `https://drive.usercontent.google.com/download?id=<id>&export=download&confirm=t` pour télécharger. Dossiers connus :
  sessions V2 `1N0ECG20CHULLyZlkyiR0hDbqqzzaIwgx` (11/11 essai, 12/11 session), `1DzVuDEImGaTb7xAhazf85BLRWm2_yq_i` (06/11,
  rushs V1), `15B4a0wAL5zwlmEonvmxlNxiof4tIlxH5` (04-05/11, film complet du 05/11 de 53 min).

## 3. Architecture

- `core/` (Kotlin pur, testable sur ordinateur) : `SurfBrain` → `Tracker` (Kalman, association hongroise, repère fixe en degrés
  grâce au cap gyroscope horodaté), `RideDetector` (votes de départ puis décision en fin de course), `ClipPlanner` (5 s avant,
  3 s après), `Director` + `GimbalPlanner` (ordres de rotation relatifs), `PeakEstimator`, `Simulator` (sessions simulées),
  `FrameJournal` (journal de capteurs rejouable).
- `app/` : `Camera2Source` (caméra), `RecordingEngine` (orchestration de la session), `AnalysisPipeline` (détecteur YOLOv8n ONNX
  1280×736, `OnnxPersonDetector`, XNNPACK retenu au premier lancement après chronométrage), `OsmoMobileLink` / `GimbalFollower`
  (Bluetooth DJI), `Exporter` (export par jour), `MyWaves` (prénoms de surfeurs, vignettes), écrans Compose.
- Réglages de la session (`SessionOptions`) : plein film de session, stockage (téléphone / carte SD), écran noir après 1 min,
  flash clignotant, HDR 10 bits (à l'essai), témoin large (à l'essai, activé par défaut). La prise de vue n'est PAS un réglage.

## 4. Décisions de l'utilisateur (à respecter)

- **Aucun zoom numérique dans ce qui est enregistré.** Tournage toujours au téléobjectif ×5 optique, 1080p, 30 i/s, ouvert
  directement ; s'il ne s'ouvre pas, la session refuse de démarrer. L'aperçu avant lancement va de ×1 à ×5 pour viser (rien n'est
  enregistré). Le pilote ne change jamais de zoom.
- **Le manchon est abandonné** (illisible dans l'eau, couleur qui vire au rouge-rosé). L'appli filme tout le monde ; l'utilisateur
  dit après coup qui est qui : « Trier les vagues » et le lecteur, avec des prénoms ajoutés à la volée (Dorian, Juliette…).
- **Zone du pic** tracée au doigt à l'aperçu (bouton « Définir le pic ») ; la caméra attend au centre et ne cherche que dedans.
- **Horizon** : l'Osmo Mobile 4 n'accepte aucun ordre de roulis (voir §6). Le gimbal tient l'horizon seul ; la pente restante
  vient du téléphone posé de travers sur la pince magnétique Encased (la languette de l'accessoire doit entrer dans l'ouverture
  de l'anneau en C de la tête du gimbal). Plus aucun ordre de roulis n'est envoyé.
- Export : un seul bouton « Exporter une journée » (liste des jours, tout part dans le dossier Drive choisi). Suppression par
  jour possible depuis cette fenêtre (téléphone seulement, jamais le Drive, deux appuis pour confirmer).
- Qualité : HDR 10 bits remis comme option à l'essai parce que l'utilisateur trouve l'image moins bonne que Google Caméra.

## 5. Ce qui a été corrigé (chronologie utile)

1. Repli « moi » → « tout le monde » dans `SurfBrain` ; verrou de zoom complet ; cap absent = dernier cap connu ; libellé trompeur
   d'export retiré.
2. Refonte de l'appli : options retirées (4K, 60 i/s, recadrage, dézoom de recherche, apprentissage des seuils, section
   « rapport de test » des réglages), nouvel habillage (palette, accueil en listes, viseur en bandeaux), nouvelle icône.
3. Horizon : tentatives successives (surveillance continue, deux variantes de l'ordre) → mesuré impossible → coupé.
4. Export par jour (jour = date du nom de fichier), journaux, vignettes, notes vocales, liste des surfeurs.
5. **Gros défaut trouvé dans le journal du 12/11** : le champ de vision transmis au cerveau était celui de l'objectif principal
   (70,7°) au lieu du téléobjectif (≈ 18°) → gimbal 4-5 fois trop rapide (médiane 14°/s vs 3°/s en V1) et surfeurs qui semblaient
   filer (217 pistes pour 2-3 personnes). Corrigé dans `Camera2Source` (focale de l'objectif réellement ouvert).
   ⚠ Le vrai champ n'a PAS encore été confirmé sur le téléphone (voir §7).
6. Vitesse du gimbal calée sur la V1 (6°/s en vague, 15°/s retour au pic).
7. Détection : règles R2 (trajet minimal 2 corps), R3 (2 votes étalés sur 0,3 s au lieu de 3/0,5), **R4 : courses en parallèle**
   (une course sans vitesse de départ depuis 1,5 s cède la place à un autre départ qui a réuni ses votes).
8. Pilote : cible projetée jusqu'à l'heure de décision (300-400 ms après l'image), limitée à 0,6 s.
9. Bluetooth : écriture refusée par Android remise en attente (une seule place, la plus récente remplace, l'arrêt prioritaire).
10. Témoin large (voir §6) avec replis et signalement ; segments de film horodatés ; compilation GitHub lance les tests avant l'APK.
11. Choix du surfeur : prénoms, couleur par prénom, classement des vagues sans nom par ressemblance de couleurs (signature
    d'histogramme de la silhouette sans eau/écume/néoprène).
12. **07/12 — R5 « vu debout »** : une vague n'est déclenchée et gardée que si le surfeur est vu au moins 1,8 fois plus haut
    qu'un surfeur assis (référence : 40e centile des hauteurs des personnes vues sur 90 s, ou la taille de la piste juste avant
    son départ si elle est plus petite). Course close (rejet) si personne n'est vu debout 3 s après le départ. Pilote : ne tourne
    plus vers un simple « départ possible » sauf s'il approche du bord (60 % du demi-champ) ; pendant une vague, cible cachée
    depuis 0,4 s (tube, écume) → la caméra attend où elle l'a vue au lieu de continuer sur sa lancée.
13. **07/12 — R6 puis R7** : R6 = au moins 3 images « debout » pour garder. R7 = au moins une image à ×2,3 la taille assise.
    Vérité terrain : l'utilisateur a trié les 40 min du 07/12 dans la revue (« Copier le bilan ») : 14 gardées, 2 ajoutées,
    63 rejetées. Rejoué (outil `cmp_bilan.py`, horloge partie 01 = 12:20:12.8) : R4 15/16 vraies et 89 fausses ; R6 14/16 et 7 ;
    R7 14/16 et 3. Ratées : n° 30 (othman, 3,9 s juste après la 29, aucune piste ne bouge dans le journal) et n° 58 (othman,
    piste jamais vue « debout » au vote ; rattrapée avec uprightFactor 1,6 + 2 images mais 17 fausses). 12/11 : aucune vraie
    perdue (la plus juste à ×2,48). Le rejeu réutilise les mouvements de caméra de l'ancienne version.

## 6. Ce qui a été étudié et appris

- **Caméra** : `tele=false` le 06/11 → toute la session V1 était en zoom numérique (image molle). V2 : objectif physique 6,
  focale 17,9 mm confirmée sur le téléphone le 11/11 et le 12/11.
- **Comparaison Google Caméra** (11/11, mêmes conditions, à la main) : Google = HDR 10 bits, 20 Mb/s ; SurfCam = 8 bits, 50 Mb/s ;
  grain 0,48 vs 1,02 (zones unies, pas parfaitement équitable). Réglages bruit/netteté « haute qualité » déjà au maximum ;
  stabilisation électronique coupée exprès (elle fausse le suivi). Reste à comparer avec le HDR activé.
- **Roulis du gimbal** (rapport 11/11 22h51) : ordre de rotation relative à trois champs ; le champ 1 tourne gauche/droite, le
  champ 2 ne fait rien, le champ 3 incline de haut en bas (6° ordonné = 6° mesuré en tangage). Aucun roulis possible par
  Bluetooth. Piste restante si l'image reste penchée : redresser l'image par logiciel (recadrage), à décider avec l'utilisateur.
- **Modèle de détection** : YOLOv8n généraliste, XNNPACK 273 ms/image (CPU 347 ms, NNAPI 1 629 ms — NNAPI est en fin de vie ;
  LiteRT GPU non essayé). Surfeurs de 20 à 60 px de haut au ×5, confiance souvent < 0,5.
- **Session du 12/11** (36 min, 2-3 surfeurs, ~20 vagues estimées par l'utilisateur) : 3 vagues gardées. Rejeu avec le bon champ :
  11 départs (3 votes) → 21 (2 votes) → 25 (R4). Vérifié à l'image : au moins 8 vraies vagues manquées au départ ; les vagues
  parties hors du champ du ×5 sont invisibles (zone du pic 44° vs 18° de champ). Batterie 49 %/h.
- **Prototype « point sombre collé à l'écume »** (`outils/prototype-vague/`, film complet du 05/11 + 35 vraies vagues du banc) :
  22-23/35 trouvées mais 1,3 à 3,7 fausses alertes/min ; avec confirmation IA ≈ 70 alertes en 53 min dont 2-3/12 vérifiées
  étaient de vraies vagues. La V1 couvrait 25/35 ce jour-là. Le banc ne recense que les vagues que la V1 avait déclenchées : le
  vrai taux de vagues manquées de la V1 est inconnu (probablement moins bon qu'annoncé). Compensation du mouvement de caméra par
  le cap du rapport : impossible (trop grossier). Nécessite le gyroscope à pleine cadence (journal de capteurs V2).
- **Concurrents** (recherche web) : Reeve (iPhone, trépied, gimbals DJI, sans balise, filme tout le monde et trie par surfeur
  après coup), Surflens (iPhone), Tidal Labs (iPhone + Apple Watch), Flowstate / Surf Eye / SurfAI (surf parks), SurfBuddy (tri
  par l'image des vidéos déposées ; matériel de terrain avec brassards GPS). Aucune appli Android équivalente trouvée.
  Une montre ne peut pas servir de balise en direct à 100 m (Bluetooth trop court) ; utilisable après coup pour horodater.
- **Session du 07/12** (12h20, 40 min, plusieurs surfeurs, note de l'utilisateur 3/10) : 106 vagues gardées, 77 clips, 1 197 ordres
  au gimbal. Vérifié sur les 70 vignettes : une douzaine de vrais surfs ; le reste = surfeurs assis au pic que la houle fait monter
  et descendre (« vitesse » apparente), et 3 fois une bouée rouge. Debout ≈ 0,35-0,55° de haut, assis ≈ 0,15-0,20°. Rejeu avec R5 :
  31 départs, 30 gardés, tous les vrais surfs des vignettes présents, aucune bouée ; temps passé à suivre 185 s au lieu de 652 s.
  Le clip « Vague 5 » (tentative de take-off qui finit dans l'écume, personne debout) ne déclenche plus.
- **Champ réel mesuré sur les images** (déplacement des surfeurs quand le gimbal tourne, `tools/fovmeasure.py` du bloc-notes) :
  07/12 ≈ 9,5° pour 9,0° enregistré par l'appli → cohérent. 12/11 ≈ 11° : le rejeu du 12/11 fait avec 18,1° était faux ; refait
  avec 9,0° et R5 : 25 départs, 14 gardés.
- **Audit ChatGPT** (14/11, sur le commit `3b65ec8`) : voir §8 ; points déjà traités §5, le reste en §7.

## 7. Ce qu'il reste à faire (par ordre)

**A. Essai de 2 minutes chez l'utilisateur** (jamais fait avec le dernier APK `SurfCam-audit-gpt.apk`, commit `f80e1e0`) :
gimbal allumé, paysage, témoin large + plein film activés, enregistrer 2 min, tourner le gimbal à la main devant un objet
immobile (30 s), puis « Exporter une journée ». Lire dans le rapport : lignes « objectif », « témoin » (les deux objectifs
tournent-ils ensemble ?), « segment », « niveau », « détecteur ». **Vérifier que l'objet immobile reste immobile dans le repère
fixe quand le gimbal tourne** (valide focale, signe et calage temporel). Si le Pixel refuse deux objectifs à la fois, le
guetteur large sur l'objectif principal tombe : prévoir une autre solution (ex. téléobjectif seul avec zone plus grande).

**B. Session à l'eau**, puis export et « Trier les vagues ». Avec le témoin large + le journal, compter TOUTES les vagues parties
(y compris hors champ) et celles effectivement filmées ; séparer « vague repérée » de « vague bien filmée ».

**C. Mesures à faire sur cette session** : temps passé à 6°/s (saturation) et sorties de cadre avant de figer la limite ; vrai
champ de vision du téléobjectif ; retard réel entre image et ordre ; batterie avec/sans témoin ; fausses alertes par heure et
secondes de cadrage perdues à cause d'elles ; qualité de l'image avec HDR activé vs Google Caméra.

**D. Guetteur sur la vue large** (idée de l'utilisateur) — ne pilotera pas le gimbal avant d'avoir fait ses preuves :
1. Ajouter un flux d'ANALYSE sur l'objectif principal (le témoin actuel est un film encodé, pas une image analysable) et vérifier
   la compatibilité caméra.
2. Découper la zone du pic en pleine résolution (pas réduire toute l'image) ; repérage grossier puis examen des régions à
   résolution native, avec balayage périodique du reste.
3. Méthode : persistance d'un petit objet sur plusieurs images, trajectoire/accélération, relation avec le déferlement ; l'écume
   n'est PAS obligatoire (face encore verte) ; soustraction de fond classique mal adaptée à une mer qui bouge ; gyroscope avec
   calibration propre à l'objectif principal et horodatages précis.
4. Mesurer : vraies vagues détectées, délai, fausses sollicitations/heure, secondes de cadrage perdues.
5. Noter que la caméra large tourne avec le gimbal : avec 70,7° de champ et 44° de zone, marge ≈ 13° de chaque côté.
6. Un seul téléobjectif ne filmera jamais deux surfeurs simultanés dans des directions opposées ; garder une trace via le témoin.

**E. Pilotage/gimbal** : réparer ou retirer `moving` (code mort, ne sert qu'aux ordres en vitesse de la V1 ; le mettre à vrai ferait
couper les longs retours par le chien de garde) ; dater décision / tentative d'envoi / résultat dans le journal ; vérifier la
limite 6°/s (un déplacement transversal de 6 m/s à 50 m = 6,9°/s) ; plusieurs candidats avec un arbitre qui préfère la cible déjà
suivie.

**F. Détection** : `netBodies`, `standingShare`, `medianSpeed` sont calculés mais la décision repose sur durée et trajet cumulé (le
tremblement des détections peut gonfler le trajet) → progression filtrée et cohérence sur plusieurs fenêtres ; garder les vagues
douteuses comme « incertaines » plutôt que fausses ; test indispensable : fausse course longue puis vrai départ à côté ; ajouter
des cas vérifiés automatiques (scène immobile pendant rotation, départ court, fausse course concurrente, perte temporaire).

**G. Modèle** : (1) garder YOLOv8n/XNNPACK comme référence ; (2) tester LiteRT GPU sur le même modèle (comparer aussi les
détections, pas seulement la vitesse) ; (3) annoter surf et cas difficiles à partir des exports (vignettes + prénoms) ; (4) affiner
un petit détecteur (séparer « repérer/suivre des personnes, y compris rameurs » et « reconnaître l'action de surf ») ; (5) comparer
d'autres modèles. Séparer sessions d'entraînement et de validation.

**H. Tri par surfeur** : cible = rangée « Choisis ton surfeur » avec un appui par surfeur (comme SurfBuddy), silhouettes
détourées. Aujourd'hui : prénoms + classement par ressemblance de couleurs (non validé sur de vraies vignettes). À construire avec
les vignettes et prénoms de la première session exportée (dossiers Silhouettes et fichier `SurfCam-surfeurs-<jour>.txt`) ; vignette
possiblement prise dans la vidéo 1080p plutôt que dans l'image d'analyse (1,5 fois plus grande).

**I. Ménage restant** : montage, recadrage après coup dans le lecteur, favoris, analyse hors ligne, code du manchon (inutilisé) ;
code mort de l'ancien suivi ; champ `learning` encore utilisé par le lecteur/rejets ; doublons de fichiers sur le Drive après
export (le Drive duplique les fichiers lors d'exports répétés, l'appli croit qu'ils sont déjà copiés : à comprendre).

**J. Endurance / stockage** : batterie 49 %/h sans batterie externe, plein film ≈ 22 Go/h, témoin ≈ 3,6 Go/h ; carte SD via hub USB :
le code d'envoi (SdMover) existe, jamais audité de bout en bout ; repli téléphone à vérifier ; mesurer 1 h 30 réelle.

**K. Qualité d'image** : si l'image reste moins bonne que Google Caméra malgré le HDR, envisager la 4K ; filtre ND pour le plein soleil
(poses de 1/600 à 1/4000 s donnent un rendu saccadé).

**L. Autres idées en attente** : Wear OS / montre pour horodater ses vagues après coup ; retour de la détection par manchon seulement
si un repère fiable existe ; rotation logicielle de l'image si l'horizon reste penché.

## 8. Audit externe (ChatGPT) — points à ne pas oublier

Vrais et traités : champ de vision faux ; courses en parallèle ; projection de la cible à l'heure de décision ; replis du témoin
(exception synchrone, HDR + second encodeur, activation à la première image) ; horodatage des segments ; tests en CI. Conteste par
Claude : `moving` (code mort) ; garder le témoin activé par défaut (replis ajoutés). Priorités qu'il a données : géométrie et
horodatage → fiabilité caméra/Bluetooth → plusieurs candidats → témoin validé → guetteur → modèle. Ne pas piloter le gimbal par le
prototype « point sombre + écume » avant qu'il ait prouvé qu'il choisit les bonnes cibles ; les alertes non annotées sont « non
classées », pas « fausses » ; séparer sessions d'entraînement et de test.

## 9. Pièges connus

- Tout rejeu de la session du 12/11 est en boucle ouverte (la caméra a réellement bougé avec l'ancien défaut) ; ne pas en tirer de
  conclusions sur le gimbal.
- Le banc du 05/11 n'étiquette que les déclenchements de la V1.
- `SurfCam 2` ancien nom, maintenant « SurfCam ». Le dernier APK à jour est toujours celui du dernier commit de la branche V2.
- Les journaux de capteurs de la V2 sont exportés avec « Exporter une journée » (dossier Journaux) : ce sont eux qui permettent le
  rejeu ; ne jamais les supprimer avant d'avoir vérifié l'export.
- Le réseau de la session bloque les hôtes non listés ; en cas de refus, `update_environment` pour ajouter l'hôte exact.
