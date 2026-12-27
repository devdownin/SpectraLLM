# Module « Désherber » (Cleanup)

> Fait partie de la [suite Argos](https://devdownin.github.io/Argos/) (`AS-RAG`) : [Argos Portal](https://github.com/devdownin/Argos) · [Argos Explorer](https://github.com/devdownin/Kafkaexplorer) · [Argos Supervisor](https://github.com/devdownin/Kex-anHarness) · [Argos Architect](https://github.com/devdownin/myarchitect) · **Argos RAG**

La page **Désherber** (`/cleanup`) permet d’analyser des dossiers locaux du serveur et des bibliothèques **SharePoint Online** afin d’identifier les **copies exactes**, les **quasi-copies texte** et les **anciennes versions**, puis de préparer un plan de tri exportable (`CSV`, `XLSX`, `archive.xlsx`).

> 🌍 English version : **[cleaning.en.md](cleaning.en.md)**.

---

## Principes et garanties (V1)

- **100 % lecture seule** : le module ne supprime, ne déplace et ne modifie jamais aucun fichier source. Seules deux actions, toujours confirmées par l’utilisateur, mettent à jour la GED : appliquer une famille de versions et importer l’Excel complété. Toutes les autres décisions restent des propositions jusqu’à l’export et l’action manuelle de l’utilisateur ou de l’administrateur.
- **Désactivé par défaut** : activer explicitement `SPECTRA_CLEANING_ENABLED=true`.
- **Confidentialité stricte** :
  - Aucun texte brut de document n’est stocké en base de données, dans les journaux ni dans les exports (seules des empreintes SHA-256, QuickXorHash, empreintes de contenu Office et signatures MinHash sont conservées).
  - Aucun chemin de fichier ni contenu documentaire n’est journalisé au niveau `INFO` dans `fr.spectra.cleaning`.
  - Les secrets Microsoft Entra ID ne sont jamais stockés en clair dans la configuration : seuls les **noms de variables d’environnement** (`secret-env` / `certificate-env`) sont référencés.

---

## Activation et configuration

### 1. Dossiers locaux du serveur

1. Activer le module (`SPECTRA_CLEANING_ENABLED=true`).
2. Autoriser les racines locales via `SPECTRA_SOURCES_LOCAL_ROOTS` (même liste que pour les [sources synchronisées](data-sources.fr.md)). Les liens symboliques ne sont pas parcourus.
3. Déclarer les racines nommées dans `application.yml` (ou un fichier de surcharge) avec leur `display-path` poste utilisateur afin que les chemins exportés dans Excel soient directement exploitables :

```yaml
spectra:
  cleaning:
    enabled: true
    roots:
      - path: /app/sources/commun
        label: Partage Commun
        display-path: \\serveur-fichiers\commun
```

Si `display-path` est absent, un avertissement est journalisé au démarrage et affiché avant l’export, avec les dossiers concernés. Les emplacements sont alors les chemins complets du serveur : ils ne s’ouvrent pas depuis un poste.

### 2. SharePoint Online (Microsoft Graph, lecture seule)

L’accès à SharePoint Online utilise le flux **OAuth2 client-credentials** sur une application Entra ID limitée aux sites choisis (`Sites.Selected` en lecture seule ; ne jamais accorder `Sites.Read.All` ni `Files.Read.All`) :

```yaml
spectra:
  cleaning:
    sharepoint:
      enabled: true
      concurrency: 2   # appels Microsoft Graph simultanés (téléchargements pour le hachage, étiquettes de rétention)
      connections:
        - id: m365-prod
          label: SharePoint Direction
          tenant-id: "00000000-0000-0000-0000-000000000000"
          client-id: "11111111-1111-1111-1111-111111111111"
          secret-env: SPECTRA_SP_PROD_SECRET
          sites:
            - url: https://contoso.sharepoint.com/sites/Direction
              label: Direction
```

#### Authentification par certificat

À la place d’un secret client, `certificate-env` nomme la variable qui désigne un certificat et sa clé privée. Spectra signe alors une preuve d’identité à durée courte ; la clé ne quitte jamais le serveur.

```bash
openssl req -x509 -newkey rsa:2048 -nodes -days 365 -subj "/CN=spectra" \
  -keyout sharepoint.key -out sharepoint.crt
cat sharepoint.key sharepoint.crt > data/config/sharepoint.pem
```

1. Déposer `sharepoint.crt` (jamais la clé) dans l’application Entra ID, sous **Certificats et secrets**.
2. Donner à la variable le chemin du PEM vu du serveur, ou le PEM encodé en Base64. Avec Docker : `SPECTRA_SP_CERTIFICATE=/app/data/config/sharepoint.pem`.
3. Laisser le secret client vide : il est prioritaire s’il est renseigné.

La clé doit être RSA, au format PKCS#8 et sans mot de passe. Restreindre les droits du fichier à l’utilisateur du conteneur. **Tester la connexion** indique la cause si le certificat est expiré, incomplet ou illisible. Un fichier renouvelé est relu sans redémarrage.

### 3. Avec Docker Compose

L’overlay `docker-compose.cleaning.yml` active le module, monte le dossier à analyser en lecture seule et charge la configuration ci-dessus depuis un fichier de l’hôte :

```bash
mkdir -p data/config data/sources
cp deploy/docker/cleaning.example.yml data/config/cleaning.yml
```

1. Adapter `data/config/cleaning.yml` : racines nommées, puis connexion SharePoint (`enabled: true`). Le fichier doit être lisible par l’utilisateur du conteneur (`chmod 644`).
2. Dans `.env`, mettre `SPECTRA_CLEANING_ENABLED=true` et, pour SharePoint, le secret client Entra ID sous le nom indiqué par `secret-env` : `SPECTRA_SP_SECRET=…`. Pour un second locataire, ajouter sa variable à l’overlay.
3. Choisir un autre dossier ou un autre fichier avec `SPECTRA_SOURCES_HOST_DIR` et `SPECTRA_CLEANING_CONFIG_FILE`.
4. Démarrer avec `./scripts/start.sh --detach` (`scripts\start.bat --detach` sous Windows).

`start` et `stop` ajoutent l’overlay dès que le module est activé et que le fichier de configuration existe ; si le fichier manque, `start` le signale et démarre sans lui.

Après une modification du fichier, relancer `spectra-api` : `docker restart spectra-api`. Après une modification de `.env`, relancer `start`.

Sans les scripts :

```bash
docker compose --project-directory . -f deploy/docker/docker-compose.yml \
  -f deploy/docker/docker-compose.cleaning.yml up -d --build
```

---

## Parcours utilisateur (`/cleanup`)

L’interface suit un parcours guidé en 5 étapes :

1. **Choisir les dossiers** : sélectionner un ou plusieurs dossiers locaux autorisés et/ou bibliothèques SharePoint Online (jusqu’à 20 dossiers et 200 000 fichiers par défaut). Un bouton **Tester la connexion** vérifie l’accès Entra ID / Microsoft Graph avant de lancer l’analyse.
2. **Analyser** : suivre l’avancement en temps réel dans le **Centre de tâches** (SSE) et sur la page : nombre de fichiers trouvés pendant l’inventaire, volume comparé pendant le hachage, puis pourcentage pour la comparaison des textes, la recherche des anciennes versions et la préparation du plan. Les fichiers temporaires (`~$*`, `*.tmp`, `.DS_Store`, `Thumbs.db`), les raccourcis SharePoint (`remoteItem`) et les carnets OneNote sont ignorés et comptabilisés.
3. **Passer en revue** :
   - **Copies exactes** : détectées par empreinte binaire (`SHA-256` local, `QuickXorHash` SharePoint, comparaison croisée local ↔ SharePoint) ainsi que par empreinte de contenu Office (`SAME_OFFICE_CONTENT` pour DOCX/XLSX/PPTX dont seules les métadonnées diffèrent).
   - **Quasi-copies texte** : extraction texte bornée en taille et en temps, normalisation, indexation **MinHash LSH** (`seuil = 0,85` par défaut), distinction entre `SAME_TEXT` (même texte dans un autre format) et `DIFFERENT_VALUES` (formulaires/factures à montants ou dates divergents, protégés).
   - **Anciennes versions** : regroupement en familles (nomenclature de version, dates, références `supersedes`, similarité texte) et classement `VERSION_LATEST` / `VERSION_OLDER`.
   - **Éditions annuelles** : `Budget_2023` et `Budget_2024_final` sont regroupés si leurs textes sont proches. L’ordre reste « probable » : chaque famille se confirme individuellement, car l’année précédente peut devoir être conservée.
   - **Documents anciens** : dans « À vérifier », le motif **Non modifiés depuis longtemps** liste les documents sans modification depuis 2, 3, 5 ou 10 ans. Cochez-les, ou sélectionnez toute la liste, pour les ajouter à « À archiver ». La date est celle du fichier : une copie récente peut la fausser.
   - **Corrections et annulation** : définir des **dossiers préférés** de référence, décider par groupe (`KEEP_THIS`, `KEEP_ALL`, `IGNORE_GROUP`), appliquer des **actions en lot** (asynchrones au-delà de 1 000 groupes via SSE) et annuler atomiquement une correction ou un lot (bouton **Annuler**, jeton `undoToken`). L’annulation restaure aussi les décisions enregistrées ; les 20 dernières corrections de chaque analyse sont conservées en base et restent annulables après un redémarrage du serveur.
4. **Exporter** :
   - **CSV** (avec protection anti-formules Excel) et **XLSX** des groupes — incluant le **plan validé** (`scope=validated`, `plan-valide-AAAA-MM-JJ.*`) distinct du plan proposé (avec rappel que l’acteur reste indicatif sans authentification).
   - **`archive.xlsx`** (génération streaming `SXSSFWorkbook`) : liste de l’onglet **À archiver**, limitée à la recherche et aux filtres affichés (la feuille « À lire » le signale), avec l’emplacement exact de chaque document, des liens cliquables **« Ouvrir »** pour SharePoint et colonne **étiquette de rétention**.
5. **Signaler ce qui est archivé** : après avoir déplacé les fichiers avec vos outils, remplissez « Archivé le » (et « Nouvel emplacement » si besoin), puis **Importer l’Excel complété**. Un aperçu indique le sort de chaque ligne. Après confirmation, les documents connus de SpectraLLM passent en `ARCHIVED` : ils ne servent plus aux réponses ni aux nouveaux datasets. La date et le nouvel emplacement figurent dans le journal d’audit du document. Le rapprochement se fait par l’empreinte SHA-256 : ne modifiez pas cette colonne.

---

## Revue humaine avancée (P2)

- **Décisions conservées d’un scan à l’autre (`cleaning_decisions`)** : les décisions (`KEEP`, `REMOVE_PLANNED`, `IGNORE_GROUP`, `VERSION_OF`, `NOT_A_VERSION`) sont automatiquement reprises au scan suivant dès que le chemin réel et l’empreinte SHA-256 sont inchangés, même dans un autre groupe de dossiers. Si un fichier a été modifié depuis la décision précédente, il est marqué **« Modifié — à revoir »** (`NEEDS_REVIEW`). Le menu **Autres actions › Décisions enregistrées** permet de les chercher et de les supprimer.
- **Familles confirmées et nouvelles versions** : une famille confirmée est reprise automatiquement ; si une version plus récente apparaît, elle est **proposée en tête de famille** sans remplacer la version en vigueur tant que l’utilisateur n’a pas confirmé.
- **Comparaison de texte à la demande** : le bouton **Comparer le texte** extrait le texte à la volée, affiche les passages différents et ne stocke jamais le texte brut.
- **Aide facultative du modèle (LLM)** : désactivée par défaut (`SPECTRA_CLEANING_LLM_ASSIST_ENABLED=false`) et réservée aux cas ambigus (familles « possibles » ou à l’ordre inconnu, copies proches non résolues — jamais sur les familles à l’ordre établi). Les extraits sont traités comme données non fiables, chaque citation est vérifiée dans le texte source côté serveur (sinon la réponse est rejetée), et le résultat s’affiche **« Suggestion du modèle »** sans jamais confirmer automatiquement une famille. Le module reste 100 % utilisable sans LLM.

---

## Garde-fous métier

- **Dernier fichier protégé** : il est impossible de marquer tous les fichiers d’un même groupe comme candidats à la suppression.
- **Dossiers OneDrive / SharePoint synchronisés** : lorsqu’un dossier local synchronisé avec un site SharePoint analysé est détecté, le statut `REMOVE_CANDIDATE` est bloqué pour éviter toute suppression en cascade.
- **Étiquettes de rétention M365** : un fichier SharePoint portant une étiquette de rétention active ne peut pas être marqué `REMOVE_CANDIDATE`. Les étiquettes sont lues en parallèle avant la préparation du plan (au plus `concurrency` appels simultanés) ; une étiquette illisible bloque aussi la suppression, par prudence.
- **Mêmes garde-fous pour les corrections** : choisir une autre référence, réinitialiser à la règle, préférer un dossier (y compris en lot) ou reprendre une décision d’un scan précédent ne rouvre jamais une suppression bloquée (lien physique, dossier synchronisé, étiquette de rétention) : la copie reste **À vérifier** avec son motif.
- **Versions natives SharePoint** : pour les fichiers SharePoint membres d’une famille de versions, le module lit l’historique de versions (Microsoft Graph `/versions`, pagination suivie) et affiche le nombre de versions et le volume des **versions antérieures**. Ce volume est présenté à part dans la synthèse, l’export (`Versions SharePoint`, `Volume anciennes versions SharePoint (octets)`, `Alerte versions`) et l’onglet « À lire » d’`archive.xlsx` ; il n’est **pas** ajouté au volume récupérable, car il se gère dans l’historique SharePoint ou par la limite de versions de la bibliothèque. Au-delà de `SPECTRA_CLEANING_SP_VERSION_ALERT_THRESHOLD` versions (100 par défaut, `0` = désactivé), le fichier est signalé `TROP_DE_VERSIONS`. Aucune version n’est jamais supprimée.
- **Révocation d’accès en cours d’analyse** : un retour `403` Microsoft Graph en cours de scan bascule proprement le dossier concerné en erreur sans perdre les résultats déjà collectés (`PARTIAL`).

---

## Voir aussi

- [Architecture › Module « Désherber »](../ARCHITECTURE.md#8-module--désherber-)
- Variables `SPECTRA_CLEANING_*` et leurs défauts : section `spectra.cleaning` de [`application.yml`](../../backend/src/main/resources/application.yml)
