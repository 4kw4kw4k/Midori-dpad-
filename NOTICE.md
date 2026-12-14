# NOTICE — Midori D-pad

- **Midori D-pad** est un navigateur Android navigable au clavier (D-pad),
  pensé pour les Keitai Android sans écran tactile.
- Il est dérivé du squelette **Midori Android (version WebView)**,
  https://github.com/midori-browser/midori-android, sous licence
  **GNU LGPL v3** (voir `LICENSE`). Le code a été largement réécrit :
  navigation D-pad, favoris, historique, page d'accueil.
- Depuis la 2.0.0, le moteur de rendu est **GeckoView 128** (Mozilla,
  MPL 2.0), variantes arm64-v8a et armeabi-v7a, avec ses dépendances
  AndroidX / Google Play Services / ExoPlayer selon leurs licences
  respectives. Le bloqueur de pub repose sur la protection anti-traçage
  stricte de Gecko, complétée par un masquage cosmétique maison dans
  l'extension D-pad embarquée. (L'ancienne liste de domaines `AdBlock.kt`
  de l'ère WebView n'est plus compilée dans l'APK.)
- Recherche par défaut : DuckDuckGo.
- « Midori » est le nom du navigateur d'origine ; ce projet n'est pas un
  produit officiel Midori/Astian.
