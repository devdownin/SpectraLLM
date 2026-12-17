# Guide de vérification Microsoft 365 — Lot 3 : SharePoint Online (L3-1 & L3-8)

Ce document complète les tests automatisés sur serveur Microsoft Graph simulé (`CleaningLot3SharePointTest`, via `MockWebServer`) par la checklist de validation sur un tenant Microsoft 365 réel.

## 1. Vérifications préalables sur tenant M365 réel (L3-1)

1. **Permission Entra ID minimale** :
   - Enregistrer une application Entra ID avec uniquement `Sites.Selected` (Application permission, rôle **read** accordé site par site via Graph `/sites/{siteId}/permissions`).
   - Ne **jamais** accorder `Sites.Read.All` ni `Files.Read.All`.
   - Vérifier que `POST /api/ged/cleaning/sharepoint/test-connection` renvoie `OK` sur un site accordé, `SITE_NOT_GRANTED` sur un site non accordé, `SITE_NOT_FOUND` sur un site inexistant et `INVALID_CREDENTIALS` avec un secret invalide.
   - Vérifier que les appels lecture seule `/items/{id}/versions` et `/items/{id}/retentionLabel` réussissent avec `Sites.Selected` en lecture (si `retentionLabel` renvoie `403`, SpectraLLM marque `UNREADABLE` et refuse prudemment `REMOVE_CANDIDATE`).

2. **Parties XML modifiées par SharePoint (L3-5)** :
   - Déposer des fichiers `.docx`, `.xlsx`, `.pptx` de test sur le site, les retélécharger et vérifier que les différences se limitent bien aux parties exclues par `CleaningOfficeContentHash` :
     - `docProps/` (`core.xml`, `app.xml`, `custom.xml`)
     - `customXml/` (`itemProps*.xml`, `item*.xml`)
     - `_rels/` et `*.rels`
     - `[Content_Types].xml`

## 2. Garanties vérifiées par `CleaningLot3SharePointTest` (L3-2 à L3-8)

- **Zéro écriture Graph** : 100 % des requêtes émises vers Microsoft Graph sont des `GET` (vérifié par assertion sur l'historique `MockWebServer`).
- **Zéro secret exposé** : ni `cleaning_scans.config_json`, ni `summary_json`, ni `/api/ged/cleaning/capabilities`, ni les journaux INFO ne contiennent de secret.
- **Limitation `429 Retry-After`** : ralentit et réessaie sans faire échouer l'analyse.
- **Accès retiré en cours d'analyse (`403`)** : termine en `PARTIAL` tout en préservant les autres dossiers.
- **`quickXorHash` + SHA-256 en flux** : aucun `REMOVE_CANDIDATE` ne repose sur `quickXorHash` seul ; aucun fichier téléchargé ne reste sur le disque.
- **Dossier synchronisé OneDrive + bibliothèque SharePoint** : déclenche l'avertissement et bloque toute suggestion `REMOVE_CANDIDATE` entre eux.
- **Étiquette de rétention** : un fichier étiqueté n'est jamais proposé au retrait (`REVIEW` + signalé dans `archive.xlsx` avec lien hypertexte « Ouvrir »).
- **Dégradation gracieuse** : SharePoint désactivé ou indisponible n'empêche jamais l'analyse des dossiers locaux du serveur.
