# Midori D-pad (nom provisoire)

Navigateur Android entièrement navigable au D-pad, pensé pour les Keitai
Android 10 à clavier physique sans écran tactile (testé sur SHARP A207SH,
1 Go de RAM, armeabi-v7a).

> **Projet personnel, non affilié à Midori ni à Astian.** « Midori » est le
> nom du navigateur d'origine dont le squelette a servi de point de départ ;
> le nom de ce projet est provisoire et pourra changer.

## Version actuelle : v2.2.0 (armv7)

Depuis la v2.0.8 : surbrillance des liens corrigée (permission
`geckoViewAddons` manquante, extension réinstallée à chaque démarrage),
navigation spatiale généralisée aux 4 flèches (liens, boutons, cases,
champs, tuiles cliquables), bandeaux cookies affichés et sélectionnables
avec Refuser surligné d'abord, jamais d'acceptation automatique, et
onglets : touches 1 à 9 pour basculer (plafond 9), bouton Onglets,
onglets inactifs en veille, OK tenu sur un lien pour l'ouvrir dans un
nouvel onglet. Les tuiles images des CAPTCHA Google restent
inaccessibles au D-pad (iframe cross-origin fermée).

## Fonctionnalités

- Moteur GeckoView 128 (Mozilla), réglé léger pour 1 Go de RAM
- Navigation spatiale : cadre vert bien visible, OK clique
- Bloqueur de publicité et de traçage, compteur de blocages
- Favoris, historique, zoom texte, mode bureau, DuckDuckGo
- Saisie d'adresse par dialogue (Menu > Adresse / recherche)
- Durcissement : seuls http/https chargés, schémas externes en liste
  blanche sur geste explicite, géolocalisation/caméra/micro refusés

## Compilation

Les bibliothèques GeckoView (AAR) et dépendances téléchargées ne sont pas
incluses dans ce dépôt. `build-gecko.py` les récupère et assemble l'APK
manuellement (JDK 17, Android SDK 34, kotlinc) ; adaptez les chemins en
tête du script et fournissez votre propre clé de signature, jamais
incluse ici.

## Licences et crédits

Voir `NOTICE.md`. Dérivé du squelette Midori Android (WebView), sous GNU
LGPL v3 (voir `LICENSE`) ; moteur GeckoView sous MPL 2.0.
