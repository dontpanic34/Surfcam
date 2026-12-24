# Modifications · SurfCam Codex 4 corrigée

Branche à reprendre : `claude/vigilant-lamport-63bnu7`. Elle contient tout Codex 4 (`b1560d7`) et les corrections ci-dessous
(`d30e5ff`). `versionCode` 5, même identifiant `com.surfcam.codex` : l'APK s'installe par-dessus Codex 4.

## Ce qui change par rapport à Codex 4

| Sujet | Avant | Maintenant | Fichiers |
|---|---|---|---|
| Session entière | coupée par défaut : une vague non détectée était perdue | enregistrée par défaut (environ 32 Go/h en 1080p), pastille pour la couper ; le préréglage ×5 n'y touche plus | `SessionOptions`, `OptionsStore`, `TrialSetup`, `RecordingScreen` |
| Téléphone presque plein | la session entière pouvait remplir jusqu'à 800 Mo libres, seuil où tout s'arrête, clips compris | sous 6 Go libres, elle s'arrête seule ; la place restante est pour les clips | `SessionRecorder` |
| Pic auto, personne en vue | retour au pic, aucune recherche | après 30 s, un tour des places voisines (4 s par arrêt, 25° au plus, dans la zone tracée), puis 1 min de repos ; une vague ou un départ possible l'interrompt | `PeakSearch`, `Director`, `WaitingGroup`, `GimbalCard` |
| Détecteur Auto | un démarrage lent pouvait imposer YOLO11n pour toute la session | les 20 premières secondes ne comptent pas | `AdaptiveCadence`, `AnalysisPipeline` |
| Vitesse du modèle | dans le rapport seulement | aussi à l'écran en attente et dans le résumé de fin | `RecordingScreen`, `RecordingEngine` |
| Pastilles de réglage | dans le bandeau du haut | sur leur propre ligne | `RecordingScreen` |

## Ce qui a été vérifié

Sur ordinateur seulement : compilation, 173 tests, et rejeu de deux vraies sessions.

| Rejeu | Pilote du 16/12 | Codex 4 | Corrigée |
|---|---|---|---|
| Vagues trouvées le 14/12 | 18/24 | 18/24 | 18/24 |
| Vagues trouvées le 15/12 | 15/18 | 15/18 | 15/18 |
| Rotation en attente le 14/12 | 7 982° | 4 381° | 4 918° |
| Rotation en attente le 15/12 | 14 316° | 9 283° | 10 861° |

Le rejeu montre les décisions, mais la caméra n'y bouge pas vraiment. Dans le simulateur, avec un champ de 18°, la recherche ne
baisse pas la part de départs cadrés ; quand le pic est mal visé de 14 à 20°, elle ajoute 2 à 5 points.

## Pas encore vérifié

- Rien n'a été essayé sur le téléphone ni avec la nacelle : pastilles, recherche, arrêt de la session entière sous 6 Go.
- La vitesse, la chauffe et la batterie de YOLO26s pendant une session.

## À savoir pour lire les anciens essais

- Avant Codex 2, le service d'enregistrement perdait « vrai ×5 » et le choix du détecteur. Tous les essais « vrai ×5 »
  antérieurs ont donc filmé en ×10 recadré (environ 9°) avec YOLOv8n.
- Sur les 136 images du 14/12 où aucun surfeur n'est détecté, 27 seulement ont été regardées à l'œil, et non toutes.
