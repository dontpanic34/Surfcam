Tu vas m'aider à perfectionner SurfCam, une application Android que je développe avec une autre IA (Claude). Lis toute la description avant de répondre. Je ne te demande pas de réécrire l'appli : je veux des pistes concrètes (modèles, algorithmes, méthodes) à explorer, classées par intérêt, que l'on pourra vérifier sur notre banc d'essai. Réponds en français.

# 1. Le but

SurfCam filme automatiquement les surfeurs depuis la plage, sans caméraman. Le téléphone est posé sur un gimbal motorisé : l'appli repère les surfeurs, détecte quand l'un d'eux part sur une vague, tourne le gimbal pour le suivre et enregistre un clip par vague (avec quelques secondes avant le départ). Après la session, on trie les vagues, on dit qui surfe et on partage les clips.

**Le pire échec est une vague ratée** : un départ pas filmé, ou filmé sans le take-off. Une fausse alerte (clip inutile) est bien moins grave, car on la rejette en un geste.

# 2. Le matériel

- **Google Pixel 10 Pro** (Tensor G5) avec deux objectifs utilisés :
  - le **téléobjectif ×5 optique** filme (environ 9° de champ horizontal) ;
  - l'**objectif principal** (×1, environ 70° de champ).
- **Gimbal DJI Osmo Mobile 4**, piloté en Bluetooth par un protocole DJI rétro-conçu. On commande le cap (rotation horizontale) par ordres « tourne de X° en Y s » ; le roulis n'est pas commandable. Le cap réel est mesuré par le gyroscope du téléphone.
- Tout tourne **sur le téléphone, hors ligne**, sur la plage : sessions de 1 à 3 h, avec des contraintes de chaleur et de batterie. Pas de cloud pendant la session.

# 3. Comment l'appli fonctionne aujourd'hui

Le code est en Kotlin, sur le dépôt GitHub `dontpanic34/Surfcam`, branche `work/surfcam-v2-reprise-2026-11-10`. La branche `main` est la V1 de référence : ne pas y toucher. La note de passation `docs/HANDOFF-SurfCam-V2.md` détaille l'historique.

Deux modules :
- **`:core`** est le « cerveau », en Kotlin pur, sans Android. Il tourne à l'identique sur le téléphone, dans le simulateur et dans le banc de rejeu. Toute amélioration de la logique doit y vivre et y être testée.
- **`:app`** gère la caméra (Camera2), la détection, l'encodage vidéo, le gimbal et l'interface.

## 3.1 Chaîne de traitement, image par image

1. **Caméra (Camera2)** : le téléobjectif filme en HEVC 1080p 30 i/s à environ 50 Mb/s. Un tampon circulaire garde les dernières secondes encodées, pour pouvoir commencer un clip **5 s avant** le départ détecté.
2. **Image d'analyse** : 1280×720, prise toutes les **500 ms** (environ 2 analyses par seconde).
3. **Détection de personnes** : **YOLOv8n COCO** (classe « personne »), au format ONNX, entrée 1280×736, ONNX Runtime. Au démarrage, l'appli chronomètre le processeur seul, XNNPACK et NNAPI, et garde le plus rapide. Une inférence prend environ **300 ms**. Les surfeurs font souvent 20 à 75 px de haut, parfois moins.
4. **Repère fixe** : chaque détection devient un azimut et une élévation absolus, en degrés, à partir du cap gyroscope horodaté à l'instant de l'image et du champ de l'objectif. Le suivi ne dépend donc ni du zoom ni des mouvements du gimbal.
5. **Pisteur** (`core/tracking/Tracker.kt`) : filtre de Kalman à vitesse constante sur chaque axe, en degrés. Les détections sont associées aux pistes par l'algorithme hongrois, avec une porte de Mahalanobis et un contrôle de cohérence de taille.
6. **Détecteur de vagues** (`core/ride/RideDetector.kt`, version « R7 ») : un vote glissant sur chaque piste, qui regarde :
   - la vitesse en longueurs de corps par seconde (départ au-dessus de 1,5, arrêt sous 0,7 pendant 1,5 s) ;
   - la forme de la boîte (un surfeur allongé qui rame est plus large que haut) ;
   - la part du mouvement qui est horizontale ;
   - la posture : un surfeur debout est plus grand qu'assis. On compare sa hauteur à la hauteur « assis » estimée sur la piste. R7 rejette une piste dont la hauteur maximale reste sous 2,3 fois la hauteur assis ;
   - le vote : il faut 2 images favorables en 2 s, étalées sur au moins 0,3 s.

   Une **piste candidate** (mouvement en cours, pas encore confirmé) sert à orienter le gimbal avant la confirmation.
7. **Pilote** (`core/director/Director.kt`, `GimbalPlanner.kt`, `PeakEstimator.kt`) :
   - attente au **pic**, la zone où partent les vagues ;
   - un candidat près du bord du champ fait tourner le gimbal vers lui ;
   - une vague confirmée est suivie, avec anticipation de la vitesse et compensation de la latence de l'analyse (300 à 400 ms) ;
   - après la vague, il attend 1 s puis revient au pic.

   Le pic est désigné au départ (ou tracé à l'écran). Il se recale ensuite sur les départs observés : médiane pondérée, demi-vie de 15 min, 3 départs concordants au minimum. Il bouge donc lentement quand la marée change vite.
8. **Clips** (`core/clip/ClipPlanner.kt`) : 5 s avant le départ, la vague, une marge après. Les clips jugés faux sont rangés à part (« Vagues rejetées »), jamais supprimés automatiquement.
9. **Enregistrements complets** : on peut aussi garder le film complet de la session (morceaux de 2 min). Le « témoin large » enregistre en plus l'objectif principal en continu, pour compter après coup les vagues ratées.

## 3.2 Le changement en cours : la double caméra, future base de l'appli

Le principe : **un plan large qui travaille, un plan serré qui filme**.
- L'**objectif principal** reçoit un flux YUV haute définition (jusqu'à 4K de large). On en analyse la zone centrale correspondant au **zoom de surveillance** que l'utilisateur règle avant de partir, entre ×2 et ×5 (par exemple ×3,5, pour voir tout le pic), mise à 1280×720 pour YOLO. Toute la détection et le suivi se font dans ce plan large.
- Le **téléobjectif ×5** filme en permanence. Le pilote calcule le cadrage pour le champ du téléobjectif (`filmHfovDeg`) et pointe le gimbal sur le surfeur repéré dans le plan large. Il n'y a **aucun changement d'objectif dans le film**.
- Les replis prévus, dans l'ordre :
  1. si le téléphone refuse les deux objectifs ensemble, **zoom dynamique** sur une seule caméra : surveillance au zoom choisi, puis passage au ×5 au départ d'un surfeur, avec une saute d'image d'environ ¼ s couverte par les 5 s d'avance ;
  2. sinon, **téléobjectif seul** (le fonctionnement actuel).
- **Pas encore essayé à l'eau.** On ne sait pas encore si le Pixel tient deux flux sur deux objectifs pendant des heures (chaleur, combinaisons de flux acceptées par Camera2).

## 3.3 Après la session

- Calendrier des sessions.
- Revue d'une session : le film complet, une frise des vagues et la liste des clips. On peut :
  - ajuster le début et la fin d'une vague en direct ;
  - ajouter une vague ratée (« + Vague ici ») ;
  - garder ou rejeter un clip ;
  - dire qui surfe (prénoms et couleurs) ;
  - générer le film de chaque surfeur ;
  - partager des fichiers nommés « Dorian vague 2 12h36 07-12.mp4 ».
- **« Copier le bilan »** exporte le tri (heure, gardée / rejetée / ajoutée, surfeur). C'est notre **vérité terrain** pour régler la détection.

# 4. Le banc d'essai et les données

- **Journal de capteurs** : un fichier texte par session, une ligne par image analysée :

  ```
  F;t_us;cap;tangage;largeur;hauteur;champ_h;zoom;n;x1,y1,x2,y2,score|…
  ```

  Il contient aussi des lignes d'événements, `E;t;type;détail` (ordres au gimbal, changements de zoom…).
- **Rejeu** (`core/src/test/.../ReplayJournalTest.kt`) : fait repasser un journal dans le même cerveau que sur le téléphone et sort la liste des vagues détectées. On la compare au bilan trié à la main.
- **Simulateur** (`core/sim/Simulator.kt`) : surfeurs synthétiques, pour vérifier qu'aucun réglage ne casse le comportement général.
- **Données disponibles aujourd'hui (petites !)** :
  - **session du 07/12** : 40 min, 16 vraies vagues confirmées par le tri parmi 79 clips. L'ancienne version avait gardé 63 fausses alertes. Avec R7 au rejeu : **14 vraies vagues sur 16, 3 fausses alertes**. Les 2 ratées sont :
    - un surfeur que YOLO n'a jamais détecté (aucune piste dans le journal) ;
    - une vague qu'on ne rattrape qu'au prix de 17 fausses alertes.
  - **session du 12/11** : aucune vraie vague perdue au rejeu.
  - quelques heures de vidéo, des clips rejetés, et bientôt des enregistrements du témoin large.
  - les autres sessions ont été effacées. Les prochaines seront toutes exportées et triées.
- **Échec de cadrage observé** : le take-off d'un surfeur est raté parce que la caméra regardait ailleurs (elle restait 4 s sur la vague précédente, ramené à 1 s depuis). C'est ce que la double caméra doit régler.

# 5. Contraintes à respecter dans tes propositions

- Tout sur l'appareil, hors ligne, en temps réel. La latence actuelle est d'environ 0,3 s par analyse, à 2 analyses par seconde. Il faut tenir 3 h sans surchauffe.
- Toute logique doit pouvoir tourner dans `:core` en Kotlin pur, pour être rejouée sur le banc. Un modèle d'apprentissage reste possible côté `:app`, ou côté `:core` s'il est simple (par exemple un arbre de décision sur des caractéristiques de piste).
- Très peu de données étiquetées (une centaine d'événements). Propose des méthodes qui tiennent compte de cette rareté : auto-étiquetage avec le témoin large, apprentissage actif via l'écran de tri, données publiques…
- Une vague ratée coûte beaucoup plus cher qu'une fausse alerte.

# 6. Ce que j'attends de toi

Propose des pistes sur ces sujets :

1. **Détecter les petits surfeurs lointains dans le plan large** : choix du modèle (YOLO11n/s, RT-DETR, NanoDet, autre), résolution, découpage en tuiles (SAHI), affinage sur des images de surf (jeux de données existants ? comment étiqueter nos propres clips ?), classes utiles (debout sur la planche / rame / assis / planche seule), quantification int8 et accélération sur le Tensor G5 (LiteRT, NNAPI, GPU), latence visée.
2. **Reconnaître un départ plus tôt et plus sûrement** :
   - caractéristiques de piste et petit classifieur appris sur nos étiquettes (gradient boosting, petit réseau temporel) ;
   - estimation de pose (debout ou assis) ;
   - détection de l'écume ou de la face de la vague ;
   - flux optique ;
   - prédiction du départ avant qu'il ait lieu (surfeur qui rame vers la plage pendant qu'une houle arrive).
3. **Exploiter le plan large** : surveiller tout le pic, suivre le pic qui se déplace avec la marée, choisir qui filmer quand plusieurs surfeurs partent.
4. **Pilotage du gimbal et cadrage** : compensation des latences (analyse et Bluetooth), commande prédictive, mouvements fluides et agréables à regarder, ne jamais perdre le take-off.
5. **Reconnaître qui surfe** pour nommer les vagues automatiquement : apparence, combinaison, planche, ré-identification.
6. **Méthode d'évaluation** : quelles métriques, comment construire un jeu de test à partir de nos sessions, quoi ajouter au journal pour mieux diagnostiquer.
7. **Risques de la double caméra sur le Pixel** et alternatives si elle ne tient pas.

**Format de réponse :**
- un **tableau** des pistes, avec pour chacune :
  - le gain attendu sur les vagues ratées ;
  - l'effort ;
  - le risque ;
  - la faisabilité sur le téléphone ;
  - comment la valider sur notre banc de rejeu ;
  - les données nécessaires ;
- les **3 pistes à faire en premier**, avec des étapes concrètes (noms de modèles, bibliothèques, paramètres de départ) ;
- les **questions** auxquelles tu as besoin que je réponde, et les fichiers ou données que je dois te fournir.

Si une de mes hypothèses te semble fausse, dis-le franchement.
