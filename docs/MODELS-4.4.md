# PocketAI 4.5 · Modèles locaux

La version de test utilise le paquet `com.pocketai.app.integration.v450`. Garde la 4.4.0 si elle contient des conversations ou des poids à conserver. Les espaces de stockage sont séparés.

## Utilisation

Dans **Modèles**, essaie Qwen 3.5 2B pour limiter la mémoire ou Qwen 3.5 4B et Gemma 4 E2B si la marge indiquée suffit. L’application utilise les poids GGUF texte. La sélection du GPU reste conditionnée par la validation native.

Les téléchargements du catalogue sont suivis automatiquement. Android planifie une vérification environ toutes les 24 heures, en charge, hors stockage faible et sur réseau non facturé au volume. Le système peut décaler ce travail. **Vérifier maintenant** utilise le réseau actuel. Désactive l’interrupteur pour suspendre les vérifications planifiées. Les imports personnels restent indépendants.

Chaque modèle garde son dépôt, son nom de fichier et sa quantification. PocketAI compare le SHA-256 LFS de Hugging Face à celui de la dernière installation. Une modification de la fiche du modèle ne provoque aucun nouveau téléchargement si le fichier reste identique. Un nouveau modèle ou un changement de famille nécessite un choix explicite. Les requêtes au catalogue ne transmettent ni questions ni conversations.

Si le serveur accepte les requêtes partielles, une nouvelle tentative reprend le transfert interrompu. PocketAI contrôle la taille, l’en-tête et le SHA-256 avant de publier le fichier. La confiance dans les métadonnées repose sur le dépôt de publication. Les révisions ultérieures ne sont pas automatiquement certifiées par les tests de cette version.

Une mise à jour conserve l’ancien fichier et ne remplace jamais le modèle en cours de génération. Décharge le modèle et sélectionne **version suivie**. Si la révision pose problème, recharge l’ancienne copie. Supprime les copies inutiles après validation pour récupérer de l’espace.

## Vérification

Le workflow Real GGUF CPU smoke télécharge chaque révision de référence, contrôle le SHA-256 et charge le moteur natif sur CPU Linux. Il utilise le message système de PocketAI et deux tours en français, à température zéro. Le test vérifie les résultats 4 puis 5. Il couvre un scénario de cohérence, sans établir un classement de qualité ni mesurer le débit ARM64. Pour les vérifications sur appareil, consulte le guide ADRENO-840-VALIDATION.md.
