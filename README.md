# Midori D-pad (nom provisoire)

Navigateur Android entièrement navigable au D-pad, pensé pour les Keitai
Android 10 à clavier physique sans écran tactile (testé sur SHARP A207SH,
1 Go de RAM, armeabi-v7a).

> **Projet personnel, non affilié à Midori ni à Astian.** « Midori » est le
> nom du navigateur d'origine dont le squelette a servi de point de départ ;
> le nom de ce projet est provisoire et pourra changer.

## Version actuelle : v2.0.8 (armv7)

La v2.0.8 est un **retour à la configuration de la v2.0.6** : la v2.0.7,
qui tentait une optimisation de taille de l'APK (73,1 → 70,7 Mio), plantait
au démarrage sur l'appareil. La v2.0.8 reprend donc le code et la
configuration connus bons de la 2.0.6, seul le numéro de version change
(versionCode 18). Aucune fonction n'a été retirée.

## Fonctionnalités

- Moteur GeckoView 128 (Mozilla), réglé léger pour 1 Go de RAM
- Haut/bas : défilement ; gauche/droite : saut de lien en lien avec cadre
  de surbrillance bien visible (cadre vert, depuis la v2.0.5) ; OK :
  ouvrir (flash de confirmation)
- Bloqueur de publicité et de traçage (protection stricte de Gecko +
  masquage cosmétique), compteur de blocages
- Favoris, historique, zoom texte, mode bureau, recherche DuckDuckGo
- Saisie d'adresse par dialogue (Menu > Adresse / recherche), page en
  pleine hauteur sans barre d'adresse permanente (depuis la v2.0.4)
- Durcissement (revue sécurité v2.0.6) : seuls http/https sont chargés,
  schémas externes en liste blanche et sur geste explicite uniquement,
  deep links bloqués, géolocalisation/caméra/micro refusés

## Compilation

Les bibliothèques GeckoView (AAR) et dépendances téléchargées ne sont pas
incluses dans ce dépôt. `build-gecko.py` les récupère et assemble l'APK
manuellement (JDK 17, Android SDK 34, kotlinc) ; adaptez les chemins en
tête du script et fournissez votre propre clé de signature de débogage,
jamais incluse ici. `build-apk.sh` correspond à l'ancienne variante
WebView, abandonnée.

## Licences et crédits

Voir `NOTICE.md`. En résumé : dérivé du squelette Midori Android (WebView),
sous GNU LGPL v3 (voir `LICENSE`) ; moteur GeckoView sous MPL 2.0 ;
dépendances AndroidX / Play Services / ExoPlayer selon leurs licences.
