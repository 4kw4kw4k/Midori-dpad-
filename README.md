# Midori D-pad (nom provisoire)

Navigateur Android entièrement navigable au D-pad, pensé pour les Keitai
Android 10 à clavier physique sans écran tactile (testé sur SHARP A207SH,
1 Go de RAM, armeabi-v7a).

> **Projet personnel, non affilié à Midori ni à Astian.** « Midori » est le
> nom du navigateur d'origine dont le squelette a servi de point de départ ;
> le nom de ce projet est provisoire et pourra changer.

## Fonctionnalités (v2.0.6)

- Moteur GeckoView 128 (Mozilla), réglé léger pour 1 Go de RAM
- Haut/bas : défilement ; gauche/droite : saut de lien en lien avec cadre
  de surbrillance bien visible ; OK : ouvrir (flash de confirmation)
- Bloqueur de publicité et de traçage (protection stricte de Gecko +
  masquage cosmétique), compteur de blocages
- Favoris, historique, zoom texte, mode bureau, recherche DuckDuckGo
- Saisie d'adresse par dialogue (Menu > Adresse / recherche), page en
  pleine hauteur sans barre d'adresse permanente
- Durcissement : seuls http/https sont chargés, schémas externes sur geste
  explicite uniquement, géolocalisation/caméra/micro refusés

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
