# SurfCam Codex 4 corrigée · Détection automatique

## Corrections ajoutées à Codex 4 (versionCode 5)

- **Session entière** gardée par défaut, avec sa pastille sur l'écran de tournage. Le préréglage ×5 n'y touche plus.
  Sous 6 Go libres sur le téléphone, seule la session entière s'arrête : la place restante est pour les clips.
- **Pic auto cherche** : personne en vue depuis 30 s, un tour des places voisines (4 s par arrêt, 25° au plus, sans sortir de
  la zone tracée), puis retour et 1 min de repos. Une vague ou un départ possible l'interrompt. Réglable dans la carte du gimbal
  (`autoSearch` sur le banc).
- **Détecteur Auto** : les 20 premières secondes ne comptent plus pour choisir le modèle rapide. Le temps par image est affiché
  en attente et dans le résumé de fin.

Cette édition expérimentale reprend le commit `192b50e`. Son identifiant Android est
`com.surfcam.codex`. Les vidéos vont dans `Movies/CodexSurfCam` et les rapports dans
`Download/CodexSurfCam`. Les autorisations et réglages sont propres à cette installation.
Éviter le rangement global des vidéos depuis les anciennes éditions pendant la comparaison.

## Détection automatique

Vérifier **Détecteur · Auto** dans les réglages. Le mode Auto est sélectionné
à la première installation et à la mise à jour si le mode Ancien était actif.
Les autres choix manuels sont conservés. Le détecteur reste indépendant de
la pastille Pic auto, qui commande le placement de la nacelle.

Chaque nouvelle session commence avec YOLO26s. Si cinq des sept derniers
intervalles entre images analysées dépassent 667 ms environ, l'application
passe à YOLO11n dès qu'il n'y a plus de départ possible ni de clip ouvert.
Elle conserve alors YOLO11n jusqu'à la fin de la session. Une limitation
volontaire de la cadence suspend la mesure. L'aperçu a sa propre mesure.

Le nom du modèle actif apparaît en attente et dans le diagnostic. Le rapport
indique le changement et l'intervalle médian. Pour comparer à terre, laisser
tourner au moins dix minutes en gardant la même qualité et le même cadrage.
Les modes Précis seul et Rapide seul permettent de forcer chaque modèle.

## Filmer automatiquement

Sur une installation neuve, la caméra propose **✓ Essai ×5 prêt**, **Pic auto** et **Session entière : oui**.
La pastille orange **À régler** remet le vrai ×5, le recentrage sans balayage et Pic auto, sans changer la session entière,
le détecteur ni la qualité. Les clips rejetés restent récupérables séparément.

1. Connecter la nacelle, viser le groupe et lancer la session. Si une zone est tracée,
   son centre et ses limites servent de référence pour l'attente.
2. Le pilote confirme une position observée au moins trois fois sur au moins deux secondes,
   dans un rayon de 4 % du champ. Il tolère deux secondes entre observations.
   Il regroupe les places des douze dernières secondes, conserve une marge sur les côtés
   et garde le dernier cap jusqu'à 90 secondes sans confirmation.
3. En cas de départ, le suivi de vague a priorité. Le clip vise cinq secondes avant
   le départ et trois après la fin. Le pilote peut revenir au groupe pendant les
   cinq secondes de grâce où une reprise peut encore prolonger le clip.
4. Toucher la pastille verte **VRAI ×5** pour afficher ou masquer le cadre jaune.
   Il représente le centre qu'occuperait un recadrage ×10. L'analyse et le film
   gardent tout le ×5. Le dessin ne figure pas sur les vidéos. Un surfeur au-delà
   du ×5 ne peut pas être détecté par ce mode.

## Vérification du ×5

Codex 1 perdait le choix du téléobjectif et du détecteur en démarrant le service
d'enregistrement. Codex 2 transmet les réglages complets. Il conserve le choix
du ×5 même en cas de repli sur une qualité vidéo plus basse.

Sur le Pixel 10 Pro, cadrer deux repères fixes en bord d’image au ×5, puis
filmer dix secondes sans bouger le téléphone. Vérifier **pendant la prise**
la pastille **VRAI ×5 · 18°** et retrouver les deux repères dans le fichier.
Si le cadre se resserre, comparer dans le rapport le téléobjectif sélectionné
(4 attendu) et l'objectif indiqué par le téléphone. Pour un essai témoin,
désactiver « Vrai ×5 » et vérifier le champ de 9° (6), puis réactiver le ×5.

## Comparaison

Toucher **Pic auto** avant de démarrer pour passer à **Côtés** (placement
latéral), puis **Réf. 16/12** (pilote du 16 décembre), puis revenir à **Pic auto**.
Cette bascule ne change pas le mode de stockage. Les trois modes reprennent
le même détecteur de vagues. Le simulateur compare les deux pilotes Codex
sur les mêmes départs avec un champ proche de 18°, 1,5 analyse par seconde
et une latence de 600 ms. Lancer `./gradlew :core:test --tests '*AutoPeakTest'`.

## Banc privé

Avec `SURFCAM_JOURNAL` pointant sur un journal local, lancer
`./gradlew :core:test --tests '*ReplayJournalTest' --rerun-tasks` pour chaque
valeur de `SURFCAM_DIRCFG`, d'abord `sidePlacement=false` puis `sidePlacement=true` et enfin `autoPeak=true`.
Comparer les décisions de cadrage aux vidéos avant les départs, en surveillant aussi
les retours en sens inverse. Le rejeu conserve le champ filmé dans la session d'origine.
Les fichiers du banc restent hors du dépôt.
