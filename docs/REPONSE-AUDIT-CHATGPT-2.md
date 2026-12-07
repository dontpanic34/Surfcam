# Réponse de Claude aux 10 points de ChatGPT (07/12/2026, 2e échange)

Rien n'a été développé. Sources :
- le code au commit `e10a794` ;
- le journal de la session du 07/12 ;
- le rejeu R7 contre le bilan à 17 vagues.

La page du Tensor SDK n'a **pas pu être lue** depuis mon environnement (accès refusé) : mon avis sur le point 1 n'en tient pas compte.

## Point 1 — Accélération : GPU et TPU

**D'accord.** Le banc comparera quatre moteurs sur le **même** YOLOv8n et les **mêmes** 200 images :

| Moteur | Format |
|---|---|
| ONNX Runtime XNNPACK (référence actuelle, ≈ 273 ms) | FP32 |
| LiteRT processeur | INT8 |
| LiteRT GPU | FP16 |
| Tensor SDK, NPU/TPU compilé à l'avance | selon ce que le SDK accepte, probablement INT8 |

Mesures :
- parité des boîtes (IoU ≥ 0,5, écart de score) ;
- latence p50 et p95 ;
- part des opérations réellement exécutées sur l'accélérateur ;
- 30 min en continu, caméras et encodeur actifs, avec l'état thermique.

Réserves :
- l'accès au SDK et sa couverture des opérations de YOLO restent à vérifier sur le Pixel ;
- l'INT8 doit être étalonné sur nos images de mer avec de minuscules surfeurs ;
- une perte de rappel sur les petites boîtes est éliminatoire, même si le moteur est rapide.

## Point 2 — Bilan exact de R7 sur les 17 vagues

**Oui, la n° 11 fait partie des 14 clips propres.** Le total fait bien 17 :

| Catégorie | Vagues | Nombre |
|---|---|---|
| Clip propre, déclenché dans les temps | 1, 2, 3, 4, 5, 6, 7, 8, 10, 13, 14, 15, 17 | 13 |
| Clip propre, déclenché tard | 11 | 1 |
| Englobée dans le clip d'une autre vague | 16 (dans la piste de la 15) | 1 |
| Ratée | 9, 12 | 2 |
| **Total** | | **17** |

Plus 2 fausses alertes, hors de ce total.

**Une précision importante** : les débuts du bilan ne sont pas des instants de take-off.
- Pour une vague gardée, c'est le début du clip de la version qui tournait sur la plage, avance comprise, éventuellement ajusté à la main.
- Pour une vague ajoutée, c'est l'endroit où l'utilisateur a placé le début.
- « Dans les temps » et « tard » sont donc relatifs à ces repères. Exemple : la n° 7 est déclenchée par R7 6,6 s après le début de l'ancien clip.

**On ne peut pas encore mesurer « take-off cadré » sur cette session.** Il faut annoter le take-off (t0) : un appui « take-off ici » dans l'écran de revue suffirait.

## Point 3 — Fusion des deux caméras

**D'accord**, avec ces règles pour éviter les doublons et les votes en double :

- **Une seule observation par surfeur et par instant.** Les images du téléobjectif et du plan large n'ont pas le même horodatage : chacune met à jour le filtre de Kalman séparément, à sa propre heure, avec le bruit de mesure de son objectif. Le plan large est environ 2,4 fois plus bruité en degrés : au départ 0,03° de plancher pour le large, 0,01° pour le téléobjectif.
- **Doublons dans une même image** : impossibles par construction, car une image vient d'un seul objectif. Si les deux objectifs voient le même surfeur à peu près au même moment, le pisteur l'associe à la même piste (même azimut), pas à deux pistes.
- **Votes du détecteur de vagues : par tranche de temps, pas par observation.** Sinon une piste vue par les deux objectifs voterait deux fois plus vite. Règle proposée : au plus un vote par tranche de 250 ms, avec la meilleure source disponible.
- **Taille et posture (R7) : seulement sur le téléobjectif** quand il voit la piste. Les tailles du plan large (≈ 10 px) servent à la vitesse, pas à la posture.
- **Décalage d'axe entre objectifs** : à estimer en direct (médiane des écarts sur les paires associées), puis à journaliser.
- **Cadence dynamique** :
  - au calme, le plan large et le téléobjectif en alternance ;
  - un candidat dans le plan large : priorité au plan large autour de lui ;
  - suivi d'une vague : priorité au téléobjectif.

  Avec le processeur actuel (≈ 3 analyses/s au total), l'alternance donne environ 1,5 analyse/s à chaque objectif : c'est trop peu. **La fusion dépend du point 1.**
- **Zone surveillée dans le plan large verrouillée sur le pic** en azimut absolu. Aujourd'hui, la zone est centrée sur l'image et tourne avec le gimbal.

## Point 4 — Gimbal : acquisition rapide

**D'accord, et c'est plus urgent que prévu.** Le code vise aujourd'hui un candidat avec le style « vague » : **6°/s au maximum**, ordres d'au moins 0,5 s. Seul le retour au pic va à 15°/s. Un départ à 10° du cap met donc plus d'1,5 s à entrer dans le champ de 9,5°.

Proposition :
- **acquisition** : aller vite jusqu'à ce que le surfeur entre dans le cadre (à ±3° du centre), sans chercher à le centrer ;
- **puis suivi doux** : recentrage progressif, 6 à 8°/s.

Essai en échelon, trépied fixe :
- ordres de 2, 5, 10, 20 et 40° en 0,1, 0,2, 0,5 et 1 s ;
- mesures : retard entre l'envoi et le premier mouvement vu au gyroscope, vitesse atteinte, dépassement, temps de stabilisation.

Il faut un gyroscope journalisé à au moins 50 Hz : aujourd'hui, on n'a qu'un cap par image analysée.

## Point 5 — Tampon et avance

Constat dans le code :
- **le tampon fait déjà 10 s** ;
- le clip commence à **l'image clé** au plus tard 5 s avant le déclenchement ;
- les images clés sont toutes les 2 s, donc **l'avance réelle varie déjà entre 5 et 7 s**.

Proposition :
- passer l'avance demandée à **7 s**, soit 7 à 9 s réels ;
- le tampon de 10 s reste suffisant, à condition que le déclenchement arrive à moins d'environ 1 s du moment demandé ;
- journaliser l'avance réelle de chaque clip (elle est déjà calculée : `lastPreRollSec`).

Une image clé par seconde réduirait l'écart, au prix d'un peu de débit. À mesurer.

## Point 6 — Fusion des vagues 15 et 16 : d'où vient-elle ?

**D'accord : pas de coupure sur un simple changement de couleur.** Le journal du 07/12 désigne **le pisteur** :

| Heure | Ce que montre le journal |
|---|---|
| 12:55:00,7 | Départ de la piste n° 353 (Etienne), suivie vers la droite. Boîtes de 41 à 69 px jusqu'à 12:55:07,4 |
| 12:55:07,9 → 12:55:14,0 | 6 s sans détection d'Etienne : seulement de petites boîtes de 9 à 32 px (surfeurs assis) |
| 12:55:14,2 | Grand surfeur debout (58 px) au bord gauche de l'image : Dorian. Il part dans l'autre sens |
| → 12:55:19,2 | La même piste n° 353 continue avec Dorian ; le gimbal tourne de +3° à −14° |

La piste d'Etienne n'a pas été fermée :
- elle a pu rester ouverte jusqu'à 4 s sans aucune détection (`maxMissingUs`) ;
- une petite boîte de 32 px a pu y être associée, car le contrôle de taille tolère un rapport de 2,2 (69 → 32) ;
- au fil des secondes sans observation, la porte d'association s'est élargie jusqu'à accepter Dorian.

Le détecteur de vagues n'a donc jamais vu de fin de vague, et le planificateur de clips n'a fait que suivre.

**À confirmer en rejeu** avec un journal des associations par piste : à 12:55:14,2, quelle piste reçoit Dorian, et quel était l'écart de Mahalanobis ?

Correction proposée, à valider seule :
- **incohérence cinématique** : saut de position incompatible avec la vitesse estimée, inversion de sens, absence prolongée ;
- **et incohérence d'apparence** (couleurs) ;
- **les deux ensemble** pour séparer une piste ;
- borner la croissance de la porte après plus de 1,5 s sans observation.

**Décision de l'utilisateur (après relecture)** : deux vagues réunies dans un seul clip ne posent aucun problème, tant que tout est filmé et exploitable. **La coupure de piste sort de la feuille de route.** On ne la reprendra que si une fusion de pistes fait perdre une vague ou le cadre, par exemple si le gimbal suit le mauvais surfeur pendant qu'un autre part.

## Point 7 — Données d'entraînement

**D'accord** avec la comparaison :
1. COCO seul ;
2. COCO + TinyPerson ;
3. COCO + SurfCam ;
4. COCO + TinyPerson + SurfCam.

Toujours avec le même jeu de test, gelé, tiré d'une session jamais vue à l'entraînement.

**Auto-étiquetage du grand-angle** : YOLO n'a pas de notion de « zone ignorée ». On ne garde donc pour l'entraînement que des **tuiles entièrement couvertes par le champ du téléobjectif**, à la même heure. Le reste de l'image n'est ni positif ni négatif : il est exclu. Les exemples négatifs viennent de vraies scènes sans surfeur, vérifiées.

## Point 8 — Analyse après la session

**D'accord pour la remonter.** L'appli contient déjà un analyseur hors ligne (`OfflineAnalyzer`), qui repasse les films à environ 3 images/s avec le même modèle. Il reste à faire :
- une liste de « vagues peut-être ratées » dans l'écran de revue ;
- un mode plus lourd quand le téléphone est en charge (modèle plus gros, toutes les images autour des candidats) ;
- l'export des images et des boîtes pour le jeu d'entraînement.

C'est aussi la source de vérité terrain la moins chère.

## Point 9 — Compatibilité Camera2 et témoin 4K

**D'accord** sur les deux points :
- le test de compatibilité se fait indépendamment du GPU ;
- le témoin 4K devient une **option**, avec repli automatique en 1080p, pas une obligation.

## Point 10 — Règles

**D'accord, sans réserve.** R7 reste la référence gelée. Une expérience à la fois. Rien sur `main`. Aucune suppression. Une hypothèse est présentée comme une hypothèse.

## Première tâche isolée proposée avant la prochaine session

**Instrumentation, sans aucun changement de comportement.** C'est la seule tâche qui rend la prochaine session utile à toutes les autres :
- compatibilité Camera2 ;
- latence du gimbal ;
- fusion des vagues 15-16 ;
- boîtes faibles ;
- chaleur.

Elle ne touche ni à la détection, ni au pilotage, ni aux clips.

1. **Rapport Camera2**, écrit au lancement de chaque session dans le dossier de la session :
   - objectifs physiques, focales, tailles de capteur, tailles YUV et PRIVATE disponibles, résolution maximale ;
   - source des horodatages, calibration et distorsion, cas d'usage des flux ;
   - le résultat de `isSessionConfigurationSupported()` pour les combinaisons A à E (sans HDR) : simple interrogation, sans ouvrir ces configurations.
2. **Journal enrichi**, compatible avec les anciens journaux :
   - boîtes jusqu'à un score de 0,10. Le cerveau continue d'ignorer celles sous 0,25, pour que le rejeu reste identique ;
   - numéro de piste associé à chaque boîte ;
   - lignes `G` : cap gyroscope à 50 Hz ;
   - heure d'envoi de chaque ordre au gimbal ;
   - exposition et ISO de chaque image analysée ;
   - toutes les 10 s : état et marge thermiques, température et niveau de batterie ;
   - avance réelle de chaque clip.

**Validation** :
- **Banc** : rejeu des sessions du 07/12 et du 12/11 strictement identique (mêmes vagues, même catégorisation 13 + 1 + 1 + 2) ; tous les tests passent ; un ancien journal se relit sans erreur.
- **Téléphone** : la session se lance normalement, le rapport Camera2 est présent, le journal reste d'une taille raisonnable (estimation : moins de 30 Mo pour 3 h).

**Hors de cette tâche**, chacune fera l'objet d'une tâche séparée :
- avance de 7 s ;
- témoin 4K ;
- vitesse d'acquisition du gimbal ;
- fusion des deux caméras ;
- GPU/TPU.

**Protocole pour la session suivante**, sans code supplémentaire :
- 10 min en double caméra à ×3,5 ou plus ;
- puis la session au ×5 avec le témoin 1080p ;
- annoter les take-off dans l'écran de revue dès que l'appui « take-off ici » existera.
