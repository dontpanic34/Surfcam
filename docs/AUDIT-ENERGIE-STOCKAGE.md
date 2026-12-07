# SurfCam V2 — Audit énergie et stockage sur carte SD

Date : 07/12/2026. Je n'ai fait que lire le code de la branche de travail et les rapports des séances du 05/11, du 12/11 et du 07/12.
**Aucun code n'a été modifié et rien n'a été testé sur le téléphone.**
Chaque chiffre porte une étiquette :
- **mesuré** : lu dans un rapport de séance ;
- **code** : constaté dans le code ;
- **hypothèse** : à vérifier.

Les objectifs de l'utilisateur, dans l'ordre :
1. ne rater aucune vague ;
2. filmer les take-offs en entier ;
3. tenir environ 2 h et finir à 15–20 % de batterie, soit environ 40 %/h, même en double caméra si possible ;
4. ne pas saturer la mémoire du téléphone : carte SD sur un hub USB-C PD, avec une batterie externe possible ;
5. pas de surchauffe.

La qualité vidéo et la détection ne sont jamais sacrifiées pour la batterie.

---

## 1. Énergie

### 1.1 Ce qu'on sait déjà (mesuré)

Les trois séances ont été filmées au téléobjectif seul, sans double caméra.

| Séance | Batterie | Durée | Consommation | Courant moyen | Chaleur |
|---|---|---|---|---|---|
| 05/11 | 84 → 49 % | 54 min | **39 %/h** | 1 960 mA | niveau 0 tout du long |
| 12/11 | 98 → 68 % | 37 min | **49 %/h** | 2 480 mA | niveau 0 |
| 07/12 | 82 → 51 % | 40 min | **46 %/h** | 2 290 mA | niveau 0 |

- L'objectif de 40 %/h correspond à environ **1 950 mA** de courant moyen (hypothèse : batterie d'environ 4 900 mAh).
- Le 05/11 était déjà dans la cible. Le 12/11 et le 07/12 la dépassaient de 300 à 500 mA.
- La double caméra n'a encore jamais été mesurée. Elle ajoutera du courant.
- Le témoin a-t-il tourné lors de ces séances ? Les rapports ne permettent pas de le savoir.
- **Chaleur : aucune alerte en 2 h 10 de séances cumulées, mais c'était en automne et en hiver.** L'été reste inconnu.
- Le jour où l'utilisateur est sorti de l'eau à 4 %, le rythme était d'environ 50 %/h, ce qui concorde avec le 07/12.

### 1.2 Ce qui tourne en permanence pendant une séance (code)

| Poste | État actuel | Coût estimé (**hypothèse**, à mesurer) |
|---|---|---|
| **Détection** | YOLOv8n en 1280×736 sur le **processeur** (XNNPACK). Il prend 273 ms par image (mesuré sur le téléphone), alors que l'intervalle demandé est de 250 ms. **Le processeur ne se repose donc jamais.** L'accélérateur NNAPI met 1 629 ms : il est écarté à juste titre. | **Le plus gros suspect** : 400 à 700 mA |
| Capteur télé et traitement d'image | 1080p30, réduction de bruit et netteté en qualité maximale | 400 à 600 mA. On n'y touche pas (qualité). |
| Encodeur HEVC | 1080p30 à 50 Mb/s | 150 à 250 mA. Le débit pèse peu sur l'énergie. |
| **Aperçu** | Flux de 1920×1080 envoyé à l'écran **même en veille**. La veille ne fait que mettre la luminosité à 0,01 et poser un voile noir par-dessus. La surface d'aperçu reste branchée et l'écran reste allumé (FLAG_KEEP_SCREEN_ON). | 100 à 250 mA |
| Témoin | Deuxième encodeur en 1080p à 8 Mb/s, sur l'objectif principal | 150 à 400 mA selon que l'objectif principal tourne déjà ou non |
| Double caméra | Deuxième capteur, plus un flux d'analyse qui peut monter à **4 032 px de large** (`MAX_WIDE_ANALYSIS_WIDTH`), à 30 images/s, même si seules 3 à 4 images/s sont analysées | Peut-être 300 à 600 mA de plus |
| Gyroscope, Bluetooth gimbal, journaux | — | Négligeable |
| **Hub USB et lecteur de carte, sans alimentation externe** | Alimentés par le téléphone (fonction pas encore utilisée en séance) | 100 à 250 mA. Coût caché du stockage externe. |

### 1.3 Ce qui manque

- **Aucune mesure poste par poste.** Les nouvelles lignes S du journal de diagnostic donnent toutes les 10 s le courant, la température, l'état thermique et la marge thermique. C'est suffisant pour comparer des configurations, pas pour isoler un poste au sein d'une même configuration.
- Aucun moyen de couper un poste pour le mesurer : il n'existe pas d'interrupteur « détection seule », « sans aperçu » ou « sans témoin ».
- Aucune échelle de dégradation progressive en cas de chaleur ou de batterie faible.
- Le détecteur n'existe qu'en version flottante, sur le processeur. Il n'y a ni version INT8, ni version GPU, ni version TPU.

### 1.4 Ce que je propose, du plus rentable au moins rentable

1. **Mesurer avant de toucher à quoi que ce soit.**
   - **Ce que j'ajoute à ChatGPT : les Pixel ont des capteurs de puissance par circuit** (ODPM). Une trace Perfetto prise depuis le PC par câble USB, sans rooter le téléphone, donne la puissance du processeur (gros, moyens et petits cœurs), du GPU, du TPU, de l'écran et de la mémoire.
   - Il suffit d'un seul essai à terre de 30 min, avec trois ou quatre configurations de 5 à 10 min chacune, pour savoir où partent les milliampères.
   - Sinon, à défaut, on fait des essais A/B de 10 min par configuration avec les lignes S, téléphone sur pied, écran en veille, batterie entre 80 et 50 %.
2. **Rendre la détection moins coûteuse, sans la ralentir.** C'est le levier le plus probable, et il va dans le sens de la priorité n° 1 : une détection plus rapide permet même de *monter* la cadence.
   - Option a : **le GPU**, via LiteRT avec un délégué GPU en fp16. Pas besoin d'accès bêta, c'est faisable tout de suite.
   - Option b : **le TPU Tensor**. Il faut l'accès bêta, que l'utilisateur doit demander.
   - Option c : **un modèle INT8 sur le processeur.** Il serait environ deux fois plus rapide, donc environ deux fois moins gourmand à cadence égale.
   - Chaque option change les boîtes détectées, donc les décisions de R7. **Validation obligatoire** : on rejoue les rushes du 12/11 et du 07/12 et on compare les détections au modèle actuel, avant toute séance réelle. Le critère est « aucune vague perdue sur le bilan des 17 vagues ».
3. **Arrêter l'aperçu quand l'écran est en veille.**
   - **Attention, piège dans le code actuel** : `setPreviewSurface(null)` **recrée la session caméra**. Cela fait un trou dans l'enregistrement et peut faire rater un take-off. C'est inacceptable.
   - La bonne méthode : garder la surface dans la session, mais la retirer des cibles de la requête répétée. On renvoie simplement un `setRepeatingRequest` sans elle. Pas de coupure, et on la remet au premier toucher.
   - Ensuite, on vérifie sur le téléphone que l'écran passe bien en rafraîchissement minimal.
4. **Double caméra : choisir le plus petit flux d'analyse grand-angle qui garde la résolution utile** après le recadrage central. Inutile de produire du 4 032 px à 30 images/s si on n'en lit que 3 à 4 par seconde, en recadrant au centre. On peut le calculer à partir du rapport Camera2 (tailles disponibles) et du champ mesuré.
5. **Témoin : c'est le premier poste à sacrifier** en cas de chaleur ou de batterie faible. L'utilisateur l'accepte, puisque c'est une image de contrôle, pas le film.
6. **Débit 25, 35 ou 50 Mb/s : je conteste son intérêt pour l'énergie.**
   - L'énergie de l'encodeur matériel dépend très peu du débit. Le gain serait de quelques pour cent au plus (hypothèse).
   - En revanche, c'est un **levier de stockage** : 50 Mb/s font 22,5 Go/h, 35 Mb/s font 15,8 Go/h.
   - L'écume et les embruns sont difficiles à compresser, donc baisser le débit se voit plus vite qu'ailleurs.
   - À traiter avec le stockage, par un essai A/B avec l'encodeur du téléphone. Une réencodage sur PC ne vaut pas preuve.
7. **Cadence dynamique : je la mets en dernier, et je la conteste en partie.**
   - Aujourd'hui, la cadence est limitée par l'inférence (environ 3,5 images/s analysées).
   - R7 a besoin de 2 votes en 2 s. Baisser la cadence quand « rien ne se passe » risque d'arriver trop tard au take-off. Or les surfeurs qui rament sont toujours visibles : il n'y a jamais vraiment « rien ».
   - Si on passe la détection sur GPU ou TPU, le problème disparaît de lui-même.
   - Règle si on la fait quand même : **jamais en dessous de la cadence actuelle** pendant qu'une personne est dans la zone du pic.
8. **Éviter les copies : gain faible.**
   - La conversion image → tenseur est déjà mesurée par les lignes I. On l'optimisera seulement si elle pèse plus de 10 % du temps d'inférence.
   - La copie vers la carte se fait à 3,3 Mo/s en moyenne, ce qui est marginal pour le processeur.
9. **Recharge par le hub USB-C PD et chaleur.**
   - Recharger tout en filmant chauffe. En été, c'est le vrai risque de chute de performance.
   - Ma proposition : une batterie externe à **puissance modérée** (10 à 15 W) qui compense à peu près la consommation, plutôt qu'une recharge rapide. Le téléphone consomme environ 9 W.
   - Activer « limiter la recharge à 80 % » si le Pixel le propose.
   - Les lignes S montreront un courant négatif pendant la recharge, ainsi que la température batterie.
   - Avec une batterie externe, l'objectif de 40 %/h devient une sécurité, pas une contrainte.
10. **Échelle de dégradation.** Elle se déclenche sur la marge thermique (`getThermalHeadroom`, déjà journalisée) et sur le pourcentage de batterie. L'ordre :
    1. mettre en pause les envois vers la carte ;
    2. couper l'aperçu ;
    3. baisser le débit du témoin, puis l'arrêter ;
    4. réduire la verbosité des journaux.

    **On ne touche jamais** à la détection, à la cadence, au film principal ni au tampon de 10 s.

---

## 2. Stockage sur carte SD (audit de `SdMover`)

Pour une séance de 2 h :
- film télé : 45 Go ;
- témoin : 7 Go ;
- clips : environ 4 à 5 Go pour 17 vagues ;
- **total : environ 55 Go par séance.**

Un téléphone de 256 Go sature en quelques séances si rien n'est jamais libéré.

### 2.1 Ce qui existe (code)

L'architecture est saine, et je suis d'accord avec ChatGPT : on écrit d'abord sur le téléphone, puis on envoie en arrière-plan vers la carte.

| Point demandé | État actuel |
|---|---|
| Détection et choix de la carte | `StorageTarget` liste les volumes `StorageManager` qui ont un nom MediaStore. Il fait un test d'écriture de 2 Mo, attend que le volume soit prêt et mesure la vitesse d'écriture. L'accueil affiche une vérification du stockage et le nombre de fichiers en attente. |
| Permission après redémarrage | **Rien à conserver** : on passe par MediaStore et non par SAF, donc aucune permission persistante n'est nécessaire. Le volume est mémorisé par son nom (identifiant de la carte), qui ne change pas d'un redémarrage à l'autre. **Je conteste ce point de la liste**, sous une réserve (voir 2.2 a). |
| Envoi des segments terminés pendant l'enregistrement | Oui. Chaque segment de 120 s (film et témoin) et chaque clip (vagues et rejets) est mis en file à la fermeture. Un fil unique copie un fichier à la fois. |
| Vérification avant de libérer le téléphone | Comparaison **de taille seulement**. De toute façon, le téléphone n'est jamais libéré (voir plus bas). |
| Repli sur la mémoire interne | Oui, et c'est bien fait : on filme toujours. Si la carte n'est pas prête, tout reste sur le téléphone et part plus tard. |
| Reprise des envois interrompus | Oui. La file est conservée dans les préférences et reprise au démarrage du moteur. Une copie partielle est effacée en cas d'erreur. |
| Lecture et partage depuis la carte | La bibliothèque liste tous les volumes, et la lecture et le partage passent par des adresses `content://`, donc cela fonctionne en principe. La revue de séance regroupe les segments par nom, donc elle suivra les fichiers déplacés. |
| Journaux et témoin | Le témoin est envoyé comme le film. Les journaux restent dans le dossier privé de l'appli et partent à l'export du jour. C'est très bien ainsi : ils sont petits et inutiles sur la carte. |
| Clips générés à la demande | `ClipCutter` existe déjà : il découpe un clip à partir des segments sans réencoder. Il sert à la revue de séance et à l'analyse après coup. |

### 2.2 Ce qui manque ou pose problème (code)

**a. Point bloquant possible, à vérifier en premier sur le téléphone.**
- Le Pixel n'a pas de lecteur SD : la carte passe par le hub, donc c'est un **volume USB**.
- Il faut vérifier qu'Android l'expose bien à MediaStore (`MediaStore.getExternalVolumeNames`).
- Selon les versions, les clés et lecteurs USB ne sont pas toujours visibles pour MediaStore, contrairement aux vraies cartes SD.
- Si ce n'est pas le cas, tout `SdMover` est inopérant. Il faudrait alors passer par SAF (choix du dossier une fois, puis `takePersistableUriPermission`), et la question de la permission après redémarrage redeviendrait réelle.
- **Je n'ai trouvé aucune trace d'un essai réel de carte dans les rapports.**

**b. Le téléphone n'est jamais libéré.**
- Le code garde volontairement la copie du téléphone (« la référence SurfCam interdit toute suppression automatique »).
- Résultat : **la carte sert de sauvegarde, mais ne résout pas la saturation.** Il faut quand même 55 Go libres sur le téléphone pour chaque séance.
- Le commentaire de `process()` dit « effacé du téléphone », ce qui contredit le code.

**c. Vérification par la taille seulement.** Un fichier corrompu de la même taille passerait.

**d. Carte pleine ou retirée : nouvel essai toutes les 15 s, à l'infini, sans prévenir.**
- Si la carte est pleine, chaque essai **réécrit tout l'espace libre restant** avant d'échouer, puis efface. C'est de l'énergie et de la chaleur gaspillées toute la séance.
- Si une autre carte est insérée, son nom de volume est différent : les fichiers attendent indéfiniment l'ancienne carte.

**e. Fichiers orphelins.**
- Si l'appli est tuée pendant une copie, un fichier « en cours » (IS_PENDING) reste sur la carte. Android le purge seul au bout d'environ 7 jours.
- Si l'appli est tuée entre la fin de la copie et la mise à jour de la file, le fichier est recopié en double, sous un nom du type « (1) ».

**f. Doublons dans la bibliothèque.** La clé d'affichage est « volume:identifiant » : la même vidéo apparaît une fois pour le téléphone et une fois pour la carte.

**g. Aucun frein pendant l'enregistrement.**
- Les copies partent à pleine vitesse, en pleine séance.
- L'enregistrement ne devrait pas en souffrir : la mémoire interne UFS absorbe largement 3 Mo/s plus la lecture. Mais il n'y a ni pause en cas de chaleur ni pause pendant une vague.

**h. Les clips découpés à la demande (`ClipCutter`) sont toujours écrits sur le téléphone** et ne sont pas envoyés vers la carte.

**i. Droits sur les fichiers.** Après une réinstallation, ou entre V1 (`com.surfcam.app`) et V2 (`com.surfcam.app2`), l'appli n'est plus propriétaire des fichiers de la carte. Renommer ou supprimer demandera alors une confirmation Android (`createWriteRequest`). Ce n'est pas bloquant, mais il faut le prévoir dans l'interface.

### 2.3 Ce que je propose

1. **Vérifier le point a sur le téléphone avant tout.** Il suffit de brancher le hub avec la carte et d'ouvrir l'écran « vérification du stockage », qui existe déjà. La carte doit apparaître, et le test d'écriture et la mesure de vitesse doivent passer. Le résultat décide entre MediaStore (rien à changer) et SAF (chantier).
2. **Passer de la copie au déplacement vérifié.** C'est **la seule mesure qui protège réellement la mémoire du téléphone**, mais elle **demande l'accord explicite de l'utilisateur**, car la règle actuelle interdit toute suppression automatique. Deux étapes :
   - **Étape 1, aucune suppression automatique** : un bouton « Libérer le téléphone : N Go déjà vérifiés sur la carte ». La règle actuelle est respectée.
   - **Étape 2, si l'utilisateur l'accepte après quelques séances** : suppression automatique de la copie du téléphone, seulement si **toutes** ces conditions sont réunies :
     - l'empreinte SHA-256 est identique entre le téléphone et la carte, après relecture du fichier *depuis la carte* ;
     - le fichier de la carte s'ouvre comme une vidéo valide (MediaExtractor) ;
     - la carte est toujours montée ;
     - on garde toujours sur le téléphone les X dernières minutes, par sécurité.
3. **Empreinte au lieu de la taille.**
   - On calcule l'empreinte de la source pendant la copie (sans relire), puis on relit la carte.
   - Coût : environ 8 s de lecture par segment de 750 Mo, soit quelques minutes par heure, sans gêner l'enregistrement.
4. **Carte pleine ou absente : diagnostic avant la copie.**
   - Avant de copier, on vérifie l'espace libre de la carte. S'il est insuffisant, on n'essaie pas.
   - On affiche une alerte à l'écran (« Carte pleine : vidéos gardées sur le téléphone ») et on la note dans le journal.
   - Les nouveaux essais s'espacent progressivement (15 s, 1 min, 5 min) au lieu de tourner à l'infini.
   - Si un autre volume amovible est présent, on propose de le prendre.
5. **Ménage au démarrage.**
   - Supprimer les fichiers « en cours » de SurfCam laissés sur la carte.
   - Avant de copier, vérifier si un fichier de même nom et de même taille existe déjà sur la carte. Si oui, on passe à la vérification au lieu de recopier.
6. **Bibliothèque : dédoublonner** par nom de fichier et taille, en préférant la copie du téléphone tant qu'elle existe (plus rapide à lire). Le problème disparaît de lui-même avec le déplacement.
7. **Freiner les copies.** On les met en pause pendant un clip en cours et quand la marge thermique est basse, pour les reprendre entre les vagues. On garde une seule copie à la fois, comme aujourd'hui.
8. **Batterie externe sur le hub.** Elle supprime le coût du lecteur de carte. Voir 1.4 point 9 pour la chaleur.
9. **Système de fichiers.** En FAT32, un fichier ne peut pas dépasser 4 Go. Les segments de 120 s font environ 750 Mo, donc c'est bon, mais **il ne faut jamais passer à un fichier unique par séance**. L'exFAT est préférable.

### 2.4 « Ne pas stocker deux fois les mêmes séquences » : je conteste en partie

- Les clips en direct représentent environ **10 %** du volume d'une séance (environ 4,5 Go sur 55 Go).
- En échange, ils forment un **filet de sécurité** : un fichier complet et indépendant par vague, même si un segment de séance est abîmé ou si la carte est arrachée.
- Les supprimer au profit de `ClipCutter` ferait gagner peu, pour un vrai risque, alors que la priorité absolue est de ne pas perdre une vague.
- Ma proposition :
  - **garder les clips en direct** ;
  - les rendre éventuellement « reconstructibles » plus tard, c'est-à-dire libérables une fois la séance vérifiée sur la carte, puisque `ClipCutter` sait les refaire ;
  - le vrai levier de stockage reste le déplacement vérifié (2.3 point 2), puis éventuellement le débit (1.4 point 6).

---

## 3. Ordre d'expériences proposé (une à la fois)

| # | Expérience | Où | Modifie le comportement ? |
|---|---|---|---|
| 1 | Carte visible ? Brancher le hub et la carte, écran « vérification du stockage » | Téléphone, à terre, 5 min | Non |
| 2 | Bilan énergie : séance avec l'APK d'instrumentation, puis lecture des lignes S. Si possible, trace Perfetto avec les circuits de puissance, à terre. | Téléphone | Non |
| 3 | Aperçu coupé en veille, **sans recréer la session** | Banc et téléphone | Oui, mais n'affecte ni la détection ni le film |
| 4 | Robustesse de `SdMover` : empreinte, carte pleine, alerte, ménage, dédoublonnage. Toujours **sans suppression**. | Banc et téléphone | Non pour la détection et le film |
| 5 | Détecteur sur GPU (ou INT8), validé par rejeu des rushes sur les 17 vagues | Banc puis téléphone | Oui. Validation obligatoire. |
| 6 | Flux d'analyse grand-angle réduit (double caméra) | Téléphone | Oui |
| 7 | Libération du téléphone : bouton manuel, puis automatique si l'utilisateur l'accepte | Téléphone | Supprime des fichiers : **décision de l'utilisateur** |
| 8 | Débit 35 contre 50 Mb/s, A/B sur des rushes réels | Téléphone | Qualité : **décision de l'utilisateur** |
| 9 | Échelle de dégradation thermique | Téléphone | Oui |

R7 reste gelé du début à la fin. Les chantiers déjà prévus (horodatage du bilan, pré-roll de 7 s, annotation « take-off ici ») restent devant ou s'intercalent selon la décision de l'utilisateur.
