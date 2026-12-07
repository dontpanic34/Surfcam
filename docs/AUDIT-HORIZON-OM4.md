# SurfCam — Mise à niveau automatique de l'horizon (DJI OM 4) : analyse

Date : 07/12/2026. **Aucun code modifié.** Ce document s'appuie sur la lecture du code de la branche V2 et sur les rapports des essais du 11/11 et des séances du 12/11 et du 07/12.

**Recherche externe bloquée.** La lecture des dépôts om-research et dji-gimbal-ble, et de la documentation DJI, a été refusée par l'environnement de cette session. Je n'ai donc **aucun octet de commande nouveau** à proposer, et je n'en invente pas.

Chaque affirmation porte l'une de ces étiquettes :
- **mesuré** : lu dans un rapport du téléphone ;
- **code** : constaté dans le code ;
- **hypothèse** : à vérifier.

## 1. Ce que disent réellement les essais

### Le seul essai de roulis réel date du 11/11 à 22:51 (mesuré)

Les lignes « niveau » du rapport du 12/11 à 08:29 sont **une recopie** de cet essai. Le code garde le dernier compte rendu de mise à niveau (`lastLeveling`) et le réécrit au début de la session suivante, sans son heure d'origine.

| Ordre (mode relatif 0x04, cmd 04/14) | Roulis mesuré | Tangage mesuré |
|---|---|---|
| −6° dans le **champ 2** (deux fois) | +0,00 à −0,08° | ≈ 0° |
| −6° dans le **champ 3** | ≈ 0° | **+6,0°** |

Conclusions :
- **Le champ 3 commande le tangage**, avec un gain de 1 et un signe inversé.
- **Le champ 2 ne produit aucun roulis.**

Cette conclusion reste valable malgré le défaut de repère décrit plus bas. Une rotation autour de l'axe de l'écran décale l'angle calculé d'autant, quel que soit le repère choisi. Un vrai roulis aurait donc été vu.

### Défaut de mesure dans l'essai du 11/11 (code et mesuré)

- L'essai a été lancé depuis l'écran d'accueil (`HomeScreen.openCamera`). Le roulis y est calculé dans l'orientation de l'écran d'accueil, en portrait, alors que le téléphone est en paysage sur le gimbal.
- D'où le « départ +38° », qui n'est pas l'inclinaison de l'image.
- Il faudra mesurer dans le repère de la **caméra en paysage**, à 90° ou 270°, et non dans celui de l'écran affiché.

### En séance, l'horizon mesuré est petit mais visible au ×5 (mesuré)

- Le 12/11, le capteur indiquait **−1,0 à −1,1°**.
- Le 07/12, il indiquait **−0,2 à +0,6°** à la fin des clips.
- Au téléobjectif, le champ ne fait qu'environ 9,5°. 1° d'inclinaison fait monter l'horizon d'environ **33 pixels** d'un bord à l'autre de l'image en 1080p : cela se voit.
- L'objectif de ±0,3° est donc le bon.
- Je n'ai pas pu comparer avec l'horizon réel de l'image : le 12/11 était dans la brume, sans ligne d'horizon nette.

## 2. D'où vient l'horizon penché

C'est le point où je complète ChatGPT : **le trépied incliné n'est pas la cause.**

- Le gimbal stabilise son axe de roulis par rapport à la gravité, grâce à sa propre centrale inertielle. C'est exactement ce que l'utilisateur constate : quand il tourne le téléphone à la main, le gimbal revient.
- Un trépied qui penche de quelques degrés est donc compensé par le firmware.
- L'inclinaison qui reste est la somme de trois décalages *fixes*, qu'on mesure une fois par installation :
  1. **l'angle du téléphone sur l'aimant MagSafe** : un anneau magnétique laisse le téléphone tourner librement, donc l'angle change à chaque pose (hypothèse forte, compatible avec les mesures) ;
  2. **la référence horizontale du gimbal**, que DJI permet de corriger dans Mimo (« réglage horizontal ») ;
  3. un éventuel petit défaut d'alignement entre le capteur photo et le boîtier du téléphone, de l'ordre du dixième de degré (hypothèse).

**Conséquence : aucun ordre de mouvement relatif ne peut tenir.**
- Même si on trouvait un ordre qui fait tourner le roulis, le firmware ramènerait le téléphone à sa référence dès la fin de l'ordre. C'est la même logique que la rotation à la main.
- La seule correction moteur qui persiste est celle qui **déplace la référence** du firmware, c'est-à-dire l'équivalent du réglage horizontal de Mimo.
- Je rejoins donc ChatGPT sur la piste principale, avec un argument de plus : c'est la *seule* piste qui tient pendant deux heures.

## 3. Objections et compléments à l'audit

- **D'accord : ne pas réactiver `ROLL_COMMAND_WORKS`.** Le champ 2 est mesuré sans effet, et le champ 3 fait basculer la caméra.
- **Le mode vitesse (04/0C) et le mode absolu 0x05 ne sont pas la solution.** Même s'ils faisaient bouger le roulis, le mouvement ne tiendrait pas (voir section 2). Je ne les testerais qu'en dernier recours, si Mimo ne propose aucun réglage horizontal sur ce firmware.
- **La boucle de `HorizonLeveler` est réutilisable**, à trois conditions :
  - mesurer dans le repère de la caméra (voir section 1) ;
  - adopter la sémantique d'un **décalage de référence** et non d'un mouvement : on tient compte du décalage déjà appliqué et on borne le total ;
  - **oublier le sens et le gain appris** avec l'ancien ordre (`rollSign`, `rollGain`, `rollSlot`).
- **Instrumentation à corriger le moment venu.** La recopie de `lastLeveling` dans la session suivante doit porter l'heure d'origine. Sinon, un rapport fait croire qu'une mise à niveau a eu lieu au début de la séance.
- **Complément pratique, à proposer sans l'imposer.** La pince magnétique livrée avec l'OM 4 serre les bords du téléphone : l'angle du téléphone ne change plus d'une pose à l'autre, et la correction moteur n'a plus que la référence du gimbal à rattraper.

## 4. Test minimal avant tout développement

### Test A — Mimo seul (5 minutes, à terre, sans SurfCam)

1. Mettre à jour Mimo et le firmware de l'OM 4, puis noter les deux versions.
2. Dans Mimo, réglages du gimbal, chercher « Réglage horizontal » (Horizontal Gimbal Adjustment). Si ce réglage n'existe pas, s'arrêter là et me le dire.
3. Le régler de quelques crans dans un sens. Le téléphone doit tourner **autour de l'axe de l'objectif**, et non de haut en bas.
4. Vérifier que le réglage **tient** après :
   - un pivotement du gimbal de 45° à gauche puis à droite ;
   - un recentrage (triple appui sur M) ;
   - l'extinction puis le rallumage du gimbal.

Le résultat décide de la suite : si c'est oui, on capture la commande (test B) ; si c'est non, voir la section 6.

### Test B — Capture Bluetooth de Mimo (15 minutes, sans ordinateur)

1. Sur le Pixel : Paramètres → Système → Options pour les développeurs → « Journal HCI Bluetooth » → **Activé** (ou « Complet » si proposé). Couper puis rallumer le Bluetooth.
2. Fermer SurfCam. Connecter l'OM 4 à Mimo, sur le trépied, téléphone bien fixé.
3. Noter l'heure, puis faire dans le réglage horizontal :
   - 3 crans dans un sens ;
   - 5 secondes de pause ;
   - 3 crans dans l'autre sens ;
   - retour au milieu, puis « réinitialiser » s'il existe.

   Noter l'heure de chaque étape et la valeur affichée par Mimo.
4. Options pour les développeurs → « Créer un rapport de bug » → **Rapport complet**. Partager le fichier zip sur Drive.
5. Remettre le journal HCI sur **Désactivé**.

Je chercherai dans le zip le journal Bluetooth (`btsnoop_hci.log`) et j'en extrairai les écritures vers la caractéristique FFF5 du gimbal. J'identifierai :
- l'ensemble de commandes, la commande et les données ;
- les unités, le signe et les bornes ;
- s'il s'agit d'une valeur absolue ou relative ;
- les réponses, et s'il existe une lecture de la valeur courante.

Puis je comparerai les captures entre elles. Un accusé de réception Bluetooth ne prouvera rien : seule la mesure du roulis fera foi.

## 5. Implémentation, une fois la commande connue (rien n'est développé)

1. Ajouter dans `DjiPackets` la commande capturée, octet pour octet. Un test vérifie que l'appli reproduit exactement les octets de la capture.
2. Faire un **test minimal dans SurfCam** avant la boucle : un seul décalage de ±1° vers le gimbal, puis vérifier trois choses :
   - le roulis change d'environ ±1° ;
   - le tangage et le lacet ne bougent pas ;
   - le décalage tient après un pivotement et un recentrage.
3. Réécrire la mise à niveau :
   - suspendre le suivi pendant le réglage ;
   - mesurer une médiane du roulis gimbal immobile, dans le repère de la caméra ;
   - envoyer une correction bornée et attendre la stabilisation ;
   - remesurer, au plus 5 essais ;
   - **contrôle de tenue** : 3 s sans ordre, puis un pivotement de ±20° aller-retour, puis une nouvelle mesure.

   Cible ±0,3°, tolérance ±0,5°. En cas d'échec, un motif explicite : capteur absent, commande ignorée, butée, déconnexion, ou réglage qui ne tient pas.
4. **Pendant la séance** : on se contente de surveiller.
   - Une retouche seulement si l'écart dépasse 0,5° pendant plus de 10 s.
   - Gimbal immobile au pic, aucun clip en cours.
   - Au plus une retouche par minute.
   - Chaque ordre est journalisé, avec le roulis avant et après.
5. **Dans l'interface**, trois états seulement : « Mise à niveau en cours », « Horizon de niveau » et « Mise à niveau impossible : motif ». Plus un bouton « Refaire la mise à niveau ». Aucun curseur, aucune correction numérique de l'image.
6. **File Bluetooth.** L'ordre de niveau doit être protégé comme un arrêt : il ne doit pas être remplacé par un ordre de suivi. Les protections existantes restent en place.

## 6. Si Mimo n'a pas de réglage horizontal sur ce firmware

Alors la commande moteur persistante n'existe probablement pas pour l'OM 4 (hypothèse). Il resterait :
- la pince livrée avec l'OM 4, qui fixe l'angle du téléphone sur son support ;
- l'étalonnage automatique du gimbal dans Mimo ;
- en dernier recours, un essai du roulis en mode vitesse ou en mode absolu, en sachant qu'il ne tiendra probablement pas.

Aucune correction numérique de l'image ne sera développée, comme demandé.
