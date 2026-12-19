# Midori D-pad

Navigateur Android entièrement navigable au clavier physique / D-pad,
pensé pour les Keitai Android sans écran tactile (testé sur SHARP
A207SH, Android 10, 1 Go de RAM). Moteur GeckoView 128 (Firefox),
réglé léger pour 1 Go : un seul processus de contenu, caches bornés,
pas de préchargement, protection anti-traçage stricte intégrée.

Version actuelle : **2.2.1** (armv7 uniquement, voir `CHANGELOG.md`).

## Utilisation

- Flèches : élément actionnable le plus proche dans la direction
  (liens, boutons, cases, champs, listes, bandeaux cookies — Refuser
  proposé en premier, jamais d'acceptation automatique).
- Haut/bas en bout de sélection : défiler la page.
- OK : cliquer l'élément surligné. OK tenu sur un lien : ouvrir,
  nouvel onglet ou copier le lien.
- Touches 1 à 9 : basculer d'onglet (9 maximum, inactifs en veille).
  Les chiffres tapés dans un champ web restent de la saisie.
- Menu : adresse/recherche, favoris, historique, bloqueur de pub,
  zoom texte, mode bureau, diagnostic navigation.

Limite franche : les tuiles images des CAPTCHA Google vivent dans un
cadre cross-origin inaccessible au D-pad ; la case peut se cocher si
le site l'expose, aucun contournement.

## Build

```
python3 build-gecko.py armv7
```

Les bibliothèques GeckoView (AAR) et dépendances téléchargées ne sont
pas incluses dans ce dépôt : `build-gecko.py` les récupère (JDK 17,
Android SDK 34, kotlinc) ; adaptez les chemins en tête du script et
fournissez votre propre clé de signature, jamais incluse ici.

Produit `files/Midori-Dpad-<version>-armv7.apk`, signé avec la clé de
débogage des tests (installation par-dessus la version précédente,
réglages conservés). Ne pas ajouter de R8/tree-shaking, de filtrage
de locales ni de compression maximale : la 2.0.7 ainsi optimisée
plantait au démarrage sur l'appareil.

## Licences

Voir `LICENSE` et `NOTICE.md`. GeckoView sous MPL 2.0 ; squelette
d'origine Midori Android sous LGPL v3. « Midori » est le nom du
navigateur d'origine ; ce projet n'est pas un produit officiel
Midori/Astian.
