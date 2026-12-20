# SurfCam Codex 1

Cette édition expérimentale reprend le commit `192b50e`. Son identifiant Android est
`com.surfcam.codex`. Les vidéos vont dans `Movies/CodexSurfCam` et les rapports dans
`Download/CodexSurfCam`. Les autorisations et réglages sont propres à cette installation.
Éviter le rangement global des vidéos depuis les anciennes éditions pendant la comparaison.

## Comparaison

Dans l'aperçu, sélectionner **Tout le monde** et vérifier le recentrage et le vrai ×5.
La pastille **Codex · côtés** active le placement latéral. La toucher avant de démarrer
pour revenir à **Référence · 16/12**. Garder les autres réglages identiques.

En attente, si un surfeur a été vu au centre depuis moins de 1,5 s et que deux
surfeurs sont visibles du même côté, dont un dans les 15 % extérieurs de l'image,
le pilote peut décaler le cadre après 3 s de confirmations. Il tolère des trous
de 1,5 s au maximum. Chaque correction est limitée à 20 % du champ. Un surfeur
récent sur le bord opposé bloque cette correction. Une vague, une candidature
au départ ou un clip actif interrompent la confirmation. Le rapport compte
les corrections Codex. Les règles de validation des vagues restent celles du 16/12.

## Banc privé

Avec `SURFCAM_JOURNAL` pointant sur un journal local, lancer
`./gradlew :core:test --tests '*ReplayJournalTest' --rerun-tasks` pour chaque
valeur de `SURFCAM_DIRCFG`, d'abord `sidePlacement=false` puis `sidePlacement=true`.
Comparer les décisions de cadrage aux vidéos avant les départs, en surveillant aussi
les retours en sens inverse. Le rejeu conserve le champ filmé dans la session d'origine.
Les fichiers du banc restent hors du dépôt.
