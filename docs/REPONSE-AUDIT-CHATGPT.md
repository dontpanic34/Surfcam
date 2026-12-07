# Réponse de Claude à l'audit R&D de ChatGPT (07/12/2026)

Je n'ai rien développé pour cette réponse. Mes sources :
- le code au commit `31ef996` (branche `work/surfcam-v2-reprise-2026-11-10`) ;
- les journaux des sessions du 07/12 et du 12/11, téléchargés du Drive plus tôt. Ce sont les deux seules sessions encore rejouables, les autres ont été effacées ;
- le bilan du 07/12 à 17 vagues ;
- l'avis d'Opus reçu le même jour.

Je n'ai pas réexploré le Drive. Rien n'a été testé sur le téléphone.

## 1. Vérifications faites avant de répondre

| Point de l'audit | Vérifié sur | Résultat |
|---|---|---|
| Champ du téléobjectif | Journaux 07/12 et 12/11 : glissement d'un surfeur immobile quand le gimbal tourne | **≈ 9,5°** (135 px/° sur 651 mesures le 07/12, ≈ 11° le 12/11). ChatGPT a raison ; Opus se trompait avec ses 18°. |
| Origine des heures du bilan | Rejeu R7 contre les 17 vagues, avec deux origines | Origine 12:20:12.8 → 15/17 associées ; origine 12:20:00 → 7/17. **12:20:12.8 est la bonne.** L'heure affichée dans « Copier le bilan » est 12,8 s trop tôt : c'est un bug d'affichage, les décalages en ms sont justes. |
| Vagues 30 et 58 | Comparaison des deux bilans | L'ancienne n° 30 est la **n° 9** (ajoutée), l'ancienne n° 58 est la **n° 12**. La vraiment nouvelle est la **n° 11** (Dorian 12h46). La n° 16 est désormais attribuée à Dorian (c'était Etienne). |
| Cadence d'analyse | Écart entre images dans le journal du 07/12 | **0,3 à 0,4 s (≈ 2,7 à 3 Hz)**, pas 2 Hz : l'appli demande 250 ms pendant un suivi et 500 ms au calme, et l'inférence (≈ 300 ms) plafonne. **Erreur de mon prompt**, reprise par les deux audits. Conséquence : on ne gagnera plus de cadence sur le processeur ; il faut le GPU ou une entrée plus petite. |
| Seuil de confiance | `Tracker.kt` et répartition des scores du journal | Le pisteur a **déjà deux niveaux** : il associe dès 0,25 et n'ouvre une piste qu'à partir de 0,30. Le journal ne garde que les boîtes ≥ 0,25. L'extension « ByteTrack » proposée revient à journaliser et associer jusqu'à ≈ 0,10. |
| Gyroscope | Types de lignes du journal | Un seul cap par image analysée (lignes `F`), **aucune ligne gyroscope à pleine cadence**. |
| Témoin large | `RecordingEngine.kt` | **1080p à 8 Mb/s**, pas 4K. Un recadrage équivalent au ×5 n'y ferait qu'environ 250 px de large : un clip de secours serait inutilisable en l'état. |
| Retour au pic | `Director.kt` | Conditionnel : un candidat visible passe avant le retour au pic (attente de 1 s après une vague, puis retour). |
| Zone de surveillance du plan large | Code double caméra (commit `2770422`) | Recadrage **fixé au centre de l'image** : il tourne avec le gimbal. La remarque de ChatGPT est juste. |

## 2. R7 sur les 17 vagues (rejeu, session du 07/12)

- **14 vagues** ont leur propre clip.
- **N° 11** : retrouvée environ 5 s après le début annoté. Avec 5 s d'avance, le take-off est à la limite.
- **N° 16** : pas de clip propre. La piste de la n° 15 (Etienne) dure 16,4 s et englobe la vague de Dorian : identité fusionnée, take-off de Dorian probablement hors cadre.
- **2 ratées** : n° 9 (aucune piste en mouvement, partie 3,9 s après la n° 8) et n° 12.
  - **La n° 12 avait été filmée par l'ancienne version sur la plage** : R7 la perd au rejeu (posture jugée insuffisante). C'est un argument direct pour que le ratio de taille ×2,3 ne soit plus un veto.
- **2 fausses alertes.**
- En association stricte un-à-un : **14/17 vagues avec clip propre**, plus une vague retrouvée en retard et une englobée dans le clip voisin.
- La vérité terrain reste incomplète : un départ hors du champ du ×5 n'a pas pu être annoté.

## 3. Propositions avec lesquelles je suis d'accord

1. **Le plan large manque de pixels** (§3.2). Le calcul des 17 px natifs pour 50 px au téléobjectif est juste, et Opus arrive au même rapport (≈ 2,4). La double caméra où le plan large détecte seul n'est donc pas une architecture finale.
2. **Surveillance, anticipation et confirmation séparées** (§6.1). C'est le cœur du problème du take-off : le gimbal doit pouvoir viser un départ probable sans attendre R7. **R7 doit trier les clips, pas décider du cadrage.**
3. **Ratio de hauteur en caractéristique, pas en veto** (§6.1). Le rejeu le confirme avec la vague n° 12.
4. **Extension des boîtes faibles dans le pisteur actuel**, sans remplacer Kalman et l'algorithme hongrois (§6.3). Simple, en Kotlin pur, réversible ; voir la correction du point 1 sur les seuils existants.
5. **Recadrage du plan large verrouillé sur le pic en azimut absolu** (§7), et suivi de la couverture réelle.
6. **Mesurer la latence et la réponse du gimbal avant de complexifier** (§8.1) : essai en échelon, horodatage envoi → mouvement vu au gyroscope.
7. **Les trois niveaux de validation** (§11.1) : rejeu logique, rejeu vidéo, boucle fermée. La boucle fermée manque aujourd'hui, et c'est elle qui mesurera « take-off cadré ».
8. **Association un-à-un et matrice des pertes** (§11.1–11.2). Mon script de comparaison laissait une même détection compter pour deux vagues ; je l'ai vu sur les n° 15-16.
9. **Fausses alertes comptées en secondes de téléobjectif volées** : c'est le vrai coût d'une fausse alerte pour la vague suivante (n° 8 → n° 9).
10. **Séparer les jeux de test par session**, intervalles de confiance, R7 gelé comme référence.
11. **Pose par points clés écartée sous 40 px**, pas de gros modèles vidéo, pas de VLM (§15).
12. **Journal enrichi** (§11.3) : boîtes faibles, source caméra, recadrage, temps d'inférence, ordres et mouvements du gimbal, chaleur et batterie, motif de rejet.

## 4. Propositions discutables ou inadaptées

1. **Double caméra en priorité n° 1** : je la mettrais après l'accélération de l'inférence. Sans GPU, on ne peut pas analyser les deux caméras ; et le plan large seul détecte moins bien les surfeurs assis que le téléobjectif. Je suis l'ordre d'Opus : **GPU → fusion des deux caméras**.
2. **Profil « acquisition urgente » à 10–15°/s** (§8.2) : trop lent. Un départ à 15° du cap demande plus d'une seconde, soit le temps du take-off. DJI annonce jusqu'à 120°/s pour l'OM4 ; je proposerais **un saut à 30–60°/s mesuré en échelon, puis un suivi doux** (6–10°/s).
3. **Corpus publics Roboflow** : surtout des plans rapprochés, peu utiles pour des surfeurs de 10 à 30 px. Je préfère **nos propres images auto-étiquetées**, plus TinyPerson en pré-entraînement (proposition d'Opus).
4. **Prudence sur le transfert de boîtes du téléobjectif vers le plan large** : la prudence est justifiée, mais c'est la source la moins chère d'étiquettes à la vraie petite taille. Je la ferais tôt, après avoir estimé le décalage d'axe entre les deux objectifs.
5. **Tuiles SAHI en direct** : trop cher. **Une bande de mer à résolution native** (proposition d'Opus) joue le même rôle pour beaucoup moins de calcul. SAHI reste utile hors ligne.
6. **Flux optique Lucas-Kanade à 10–15 Hz** : intéressant, mais le processeur est déjà saturé. À faire après le GPU.
7. **Classifieur de 12–20 caractéristiques maintenant** : trop tôt avec 17 vagues sur une session. Il faut au moins cinq sessions triées, avec le témoin.
8. **Cadrage à 40/60 % (marge devant le surfeur)** : secondaire. Avec 9,5° de champ, centrer reste plus sûr tant que la latence n'est pas maîtrisée.
9. **Second téléphone en guetteur** : bonne solution de repli, mais elle change le matériel. À garder si la double caméra ne tient pas la chaleur.

## 5. Erreurs techniques ou imprécisions

Il y en a peu ; l'audit est rigoureux.

- **Cadence de 2 Hz** : elle est en réalité de 2,7 à 3 Hz, déjà limitée par l'inférence. L'erreur vient de mon prompt.
- **Le pisteur n'a pas de double seuil** : c'est sous-entendu par l'audit, mais faux, il en a déjà un (0,25 et 0,30).
- **« Principal 3840 px »** : le code demande jusqu'à 4032 px. Sans effet sur le raisonnement.
- **Vitesse d'acquisition** : voir le point 4.2.
- **Origine des heures et correspondance des vagues** : questions désormais tranchées (point 1).

## 6. Pistes que personne n'a encore explorées

1. **Avance de clip à 7 s au lieu de 5** (idée de l'utilisateur). La n° 11 est déclenchée environ 5 s après le début annoté : 2 s de plus couvrent les déclenchements tardifs, pour un coût quasi nul en mémoire. Le changement le plus simple et le plus directement utile pour le take-off.
2. **Couper une piste quand l'identité change** (n° 15-16) : comparer l'apparence en direct (histogrammes de couleurs, déjà calculés pour la reconnaissance des surfeurs) et ouvrir un nouveau clip.
3. **Enchaîner les vagues** : en fin de vague, si un candidat est en mouvement près du pic, aller vers lui au lieu d'attendre 1 s puis de revenir au pic (n° 8 → n° 9 en 3,9 s).
4. **Témoin large en 4K** : condition pour qu'un clip de secours soit utilisable. Recadrage ×5 équivalent : ≈ 500 px au lieu de ≈ 250. L'utilisateur accepte ce clip de secours, moins net.
5. **Nouvelle analyse après la session**, téléphone en charge, avec un modèle plus lourd sur le film du téléobjectif et le témoin. L'écran de revue proposerait une liste de « vagues peut-être ratées ». C'est à la fois un filet de sécurité et un moyen de construire la vérité terrain. Opus le propose ; un analyseur hors ligne existe déjà dans l'appli.
6. **Exposition** : contre-jour et silhouettes sombres minuscules. Personne n'a regardé l'exposition automatique ni la compensation d'exposition sur la mer. À journaliser d'abord (exposition, ISO).
7. **Chaleur au soleil** : mesurer avec et sans pare-soleil blanc. La batterie (49 %/h mesurés) impose de toute façon une batterie externe pour 3 h.
8. **Entraînement sur la RTX 4080 Super de l'utilisateur** : l'appli reste personnelle, donc la licence AGPL des modèles YOLO ne pose pas de problème. YOLO11n ou YOLO26n avec tête P2 sont envisageables.

## 7. Ordre proposé des expérimentations

Une expérience isolée à la fois, comparée à R7 gelé, avec quatre mesures :
- vagues (n/N, un-à-un) ;
- take-off cadré ;
- fausses alertes ;
- secondes de téléobjectif volées.

| Étape | Expérience | Où se vérifie-t-elle | Critère |
|---|---|---|---|
| 0 | R7 sur 17 vagues | Banc | **Fait** : 14/17 avec clip propre, 2 ratées, 1 englobée, 2 fausses alertes |
| 1 | Avant la prochaine session : journal enrichi (boîtes jusqu'à 0,10, capacités Camera2 des deux objectifs, exposition, chaleur et batterie), témoin en 4K, avance de clip à 7 s, heure du bilan corrigée | Banc (rejeu identique) puis téléphone | Rejeu R7 inchangé ; session complète sans arrêt |
| 2 | Session terrain : 2 min par combinaison de flux (tableau de ChatGPT, tests A à C), puis session au ×5 avec témoin. Tri exhaustif sur le témoin | Téléphone, à l'eau | Profil Camera2 connu ; vérité terrain complète |
| 3 | Essai en échelon du gimbal (2 à 40°, 0,1 à 1 s) | Téléphone, sur le trépied | Retard, vitesse réelle, dépassement |
| 4 | Inférence LiteRT sur GPU, même YOLOv8n | Téléphone | Mêmes boîtes, < 100 ms, 30 min sans surchauffe |
| 5 | Anticipation séparée de la confirmation + saut rapide + enchaînement des vagues | Banc en boucle fermée, puis à l'eau | Take-off cadré en hausse, aucune vague perdue |
| 6 | Fusion téléobjectif + plan large dans un seul pisteur, fenêtre de surveillance verrouillée sur le pic | Rejeu d'un journal double caméra | Départs hors champ vus ; rien de perdu par rapport à R7 |
| 7 | Boîtes faibles (association jusqu'à 0,10), coupure de piste au changement d'identité | Banc sur les journaux de l'étape 1 | Moins de fragmentation, n° 16 séparée |
| 8 | Détecteur surf entraîné sur la 4080 (étiquettes du téléobjectif transférées au plan large, TinyPerson, YOLO11n/26n P2) | PC, puis rejeu vidéo | Rappel par taille de boîte ; vagues retrouvées |
| 9 | Clip de secours tiré du témoin 4K | Banc vidéo | Take-off sauvés par session |
| 10 | Classifieur appris (régression logistique, puis gradient boosting), une fois ≥ 5 sessions triées | Banc, une session de côté | Rappel ≥ R7 à fausses alertes égales |
| 11 | Reconnaissance des surfeurs après session | Après session | Pureté des groupes |

**Ma conviction** : le gain le plus rapide sur le take-off ne viendra pas d'un nouveau modèle. Il viendra de trois changements : décider de viser sans attendre la confirmation, tourner vite, et ne pas laisser R7 opposer un veto. Le modèle spécialisé et la fusion des deux caméras viennent ensuite, pour les surfeurs que YOLO ne voit pas du tout (n° 9).
