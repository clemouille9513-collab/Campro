# PixelPro Caméra

Appli caméra pour Pixel 8 Pro : rendu photo détaillé et coloré, horizon lock photo et vidéo.

## Obtenir l'APK
1. Crée un dépôt GitHub (privé ou public) et envoie-y tout ce dossier.
2. Onglet **Actions** > **Build APK** > attends la fin (environ 5 min).
3. Télécharge l'artefact **PixelPro-Camera-APK**, décompresse, installe `app-debug.apk`
   (autorise l'installation depuis des sources inconnues).

Ou, sur un PC avec Android Studio : ouvre le dossier, puis Build > Build APK(s).

## Fonctions
- Photo : JPEG qualité 100, ISP en mode haute qualité (netteté, bruit, tonemap, aberrations).
- HDR : extension HDR matérielle de CameraX si dispo. 50MP : résolution max du capteur (sans HDR).
- Styles : Éclatant, Naturel, Détail max, Original. Tone mapping local, ombres/hautes lumières, vibrance, netteté fine.
- Horizon lock photo : redressement + recadrage au même ratio, aperçu en direct.
- Horizon lock vidéo : l'inclinaison est enregistrée pendant la prise, puis chaque image est redressée
  (Media3 Transformer, HEVC). Compte un traitement après l'arrêt. Si ça échoue, la vidéo originale est gardée.
- Zoom : 0.5x, 1x, 2x, 5x. Sorties : Pictures/PixelPro et Movies/PixelPro.

## Réglage
Si l'horizon vidéo semble en retard ou en avance, change `HorizonVideoProcessor.syncOffsetMs`.
