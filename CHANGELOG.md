# Changelog — Midori D-pad

## 2.2.1 — 19 décembre 2026

Optimisations RAM/CPU/batterie sûres, sans changement fonctionnel
(extension D-pad 3.3). Aucun R8/tree-shaking, aucun filtrage de
locales, aucune compression maximale : la configuration de build
éprouvée de la 2.2.0 est inchangée, seule la version bouge.

- Extension : scan des bandeaux cookies borné à un toutes les 1,5 s
  pendant la navigation (avant : à chaque flèche), texte des
  candidats lu sans `innerText` quand c'est possible, style calculé
  seulement pour les candidats qui correspondent.
- Extension : observateur de mutations débouncé à 1,5 s, coupé dès le
  bandeau trouvé et signalé, inactif page cachée, mutations propres
  (cadre de sélection, style cosmétique) ignorées.
- Extension : rectangles de `collect()` réutilisés par la navigation
  spatiale (plus de seconde passe ni de `Map` par flèche), scan borné
  aussi en éléments examinés (8000) en plus des 1500 retenus.
- Extension : cadre de sélection non réécrit si sa position n'a pas
  changé, un timer de repositionnement en moins par sélection,
  messages de focus dédupliqués (resignalés au retour au premier
  plan, pour les touches 1 à 9), reconnexion du port différée tant
  que la page est cachée au lieu d'un réveil périodique.
- App : barre de progression redessinée par paliers de 5 %,
  compteur de blocages sans resynchronisation complète par ressource,
  écritures de préférences dédupliquées (dernière URL, historique),
  fichier de configuration Gecko réécrit seulement s'il change,
  expression régulière des titres compilée une fois, appui long OK
  annulé en pause.

## 2.2.0 — 16 décembre 2026

- Onglets : touches 1 à 9 pour basculer (plafond 9), bouton
  « Onglets n/9 », liste numérotée, Suppr/C/0 ferme l'onglet surligné.
- Onglets inactifs en veille (session inactive, priorité basse,
  médias suspendus), session tuée faute de RAM recréée avec
  rechargement de l'URL.
- OK tenu sur un lien : ouvrir, ouvrir dans un nouvel onglet, copier.
- Les chiffres tapés dans un champ web restent de la saisie.
