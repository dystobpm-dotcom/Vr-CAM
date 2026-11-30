# Cam360 Test — Huawei CV60 sur Android

Appli de test (v0) pour piloter la caméra Huawei CV60 ("HA CAM", USB 12D1:109B) en USB-C depuis un téléphone Android.

**C'est expérimental.** Le protocole vient du pilote libre `hacam-lib-rs`. Rien n'a été testé sur la vraie caméra :
l'appli journalise tout ce qu'elle envoie et reçoit pour qu'on puisse corriger.

## Obtenir l'APK sans Android Studio
1. Crée un dépôt GitHub (compte gratuit) et envoie-y tout ce dossier (y compris `.github/`).
2. Onglet **Actions** : le workflow « Build APK » se lance tout seul (ou « Run workflow »).
3. Quand il est vert, va dans **Releases** : télécharge `app-debug.apk` depuis le téléphone et installe-le
   (autorise « sources inconnues » si Android le demande).

## Utilisation
1. Branche la caméra, ouvre l'appli, accepte la permission USB.
2. **Connexion** : doit afficher « Connexion établie » et les infos de la caméra.
3. **Live ▶** : affiche l'aperçu si le format est reconnu. La première trame brute est sauvée dans
   `Téléchargements/Cam360/` (utile pour identifier le format).
4. **Photo** : enregistre le résultat dans `Téléchargements/Cam360/`.

Envoie-moi le journal de l'appli (texte sélectionnable) et les fichiers `.bin` produits.
