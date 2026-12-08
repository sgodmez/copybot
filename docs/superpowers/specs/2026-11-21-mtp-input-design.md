# Entrée MTP (téléphone branché en USB) — design

Date : 2026-11-21. Statut : validé dans la conversation avec Steven (approche choisie), détails = mes choix signalés « (choix) ».

## 1. Intention

Sauvegarder les images d'un téléphone branché en USB directement avec Copybot, comme Steven le fait pour sa carte
SD vers le NAS, sans copie manuelle préalable dans un dossier. Un téléphone Android (et la plupart des appareils
photo récents) se présente sous Windows en **MTP** : pas de lettre de lecteur, donc `file.read` ne peut pas le lire.

Succès : un pipeline dont l'entrée est « DCIM/Camera du téléphone » liste, analyse, classe et copie les photos et
vidéos du téléphone, et peut supprimer la source après vérification (`deleteSource` de la sortie), exactement comme
depuis une carte SD.

Fonction voisine, **hors de cette spec** (spec séparée ensuite) : choisir plus finement ce que `deleteSource`
supprime (ex. seulement les fichiers de plus de N jours).

## 2. Buts, non-buts, anti-buts

Buts :
- Nouvelle action d'entrée `mtp.read`, dans un **nouveau plugin `mtp`** autonome (module
  `com.copybot.plugin.mtp`, code `mtp`, version 1.0.0), **sans dépendance au plugin `remote`** (demande de Steven).
- Mêmes possibilités que `file.read` : sous-dossiers, globs include/exclude, taille minimale, fichiers cachés
  ignorés, signal « dossier terminé » (regroupements en mode continu), suppression de la source par la sortie.
- Date de modification réelle des fichiers (l'Explorateur ne la montre pas, WPD la donne).
- Windows uniquement (API WPD), via l'accès natif du JDK (FFM), **sans bibliothèque ajoutée**.

Non-buts :
- Écrire sur l'appareil (pas de `mtp.write`).
- Démarrer un run automatiquement quand le téléphone est branché.
- Linux / macOS : sous Linux le téléphone est déjà monté comme un dossier (gvfs, `/run/user/<uid>/gvfs/mtp:…`),
  `file.read` suffit ; le plugin le dit dans son erreur et sa description. Pas de libmtp.
- Bouton « Parcourir » dans l'éditeur pour choisir l'appareil ou le dossier (suite possible).
- Filtrage par système d'exploitation dans le catalogue des plugins (suite possible ; la description dit
  « Windows uniquement »).

Anti-buts (échec même si « ça marche ») :
- Supprimer un fichier du téléphone qui n'a pas été écrit et vérifié (la règle existante de `deleteSource` doit
  rester la seule porte de suppression).
- Un listage qui prend des dizaines de secondes sur un dossier de quelques centaines de photos.
- Un plantage de la JVM (accès natif mal libéré) au lieu d'une erreur lisible quand on débranche le téléphone.

## 3. Approches considérées

- **A. Plugin `mtp` qui réutilise le cœur du plugin `remote`** (`RemoteRead` + une implémentation `RemoteFs`).
  Évite ~100 lignes de parcours/globs, mais impose d'installer `remote` (et ses bibliothèques SFTP) pour lire un
  téléphone. Écartée par Steven : `file.read` du cœur fait déjà nativement globs, dossiers terminés, regroupements ;
  `remote` n'apportait que le parcours générique.
- **B. `mtp.read` dans le plugin `remote`.** Mélange du code Windows-only dans un plugin multiplateforme (même
  mélange que Steven m'a fait défaire pour ffmpeg/exec). Écartée.
- **C. Plugin autonome avec JNA (COM).** Les interfaces WPD ne sont pas IDispatch : JNA n'épargne pas les appels de
  vtable à la main et ajoute ~3 Mo. Écartée.
- **D. Piloter l'Explorateur (Shell.Application) via PowerShell.** Lent, fragile, pas de date de modification.
  Écartée.
- **Retenue : plugin `mtp` autonome, WPD appelé en FFM (JDK 25), parcours et globs repris de `file.read`.**

Un essai jetable (2026-11-21, `WpdSpike.java`, hors dépôt) a validé l'approche sur le téléphone de Steven
(Xiaomi MI 9, Android/MIUI) :
- `IPortableDeviceManager` liste l'appareil ; son nom convivial est **vide**, sa description est le générique
  « Périphérique USB MTP ». L'objet `DEVICE` donne fabricant `Xiaomi`, modèle `MI 9`, numéro de série stable.
- Un seul stockage, `Espace de stockage interne partagé` (id `s10001`) ; navigation par nom jusqu'à `DCIM/Camera`.
- `EnumObjects` : 489 enfants en 94 ms. Lecture des propriétés **objet par objet : ~23 ms par fichier** (11 s pour
  489) → il faut une lecture groupée (§6.3).
- `WPD_OBJECT_DATE_MODIFIED` en `VT_DATE`, **heure locale murale** (17:27:29 pour `IMG_20260913_172726.jpg`) ;
  `DATE_CREATED` et `DATE_AUTHORED` absents (`VT_ERROR`). `WPD_OBJECT_CAN_DELETE` = vrai.
- Lecture du contenu (`IPortableDeviceResources.GetStream` + `IStream.Read`, tampon optimal 256 Ko) : ~30 Mo/s.
- Ids de vtable et GUID relevés dans `PortableDeviceApi.h` / `PortableDeviceTypes.h` / `PortableDevice.h` du SDK
  10.0.26100 (attention : dans ces en-têtes le `class DECLSPEC_UUID(...)` d'un CLSID suit sa ligne
  `EXTERN_C const CLSID`, il ne la précède pas). Valeurs utiles :
  - CLSID PortableDeviceManager `0af10cec-2ecd-4b92-9581-34f6ae0637f3`, PortableDeviceFTM
    `f7c0039a-4762-488a-b4b3-760ef9a1ba9b`, PortableDeviceValues `0c15d503-d017-47ce-9016-7b3f978721cc`,
    PortableDeviceKeyCollection `de2d022d-2480-43be-97f0-d1fa2cf98f4f`, PortableDevicePropVariantCollection
    `08a99e2f-6d6d-4b80-af5a-baf2bcbe4cb9`.
  - IID IPortableDeviceManager `a1567595-…`, IPortableDevice `625e2df8-…`, IPortableDeviceContent `6a96ed84-…`,
    IEnumPortableDeviceObjectIDs `10ece955-…`, IPortableDeviceProperties `7f6d695c-…`, IPortableDeviceResources
    `fd8878ac-…`, IPortableDevicePropertiesBulk `482b05c0-…`, IPortableDevicePropertiesBulkCallback `9deacb80-…`,
    IPortableDeviceValues `6848f6f2-…`, IPortableDeviceKeyCollection `dada2357-…`,
    IPortableDevicePropVariantCollection `89b2e422-…` (GUID complets dans les en-têtes).

## 4. Configuration de `mtp.read`

Record `MtpReadConfig` (formulaire généré par l'éditeur, comme les autres actions) :

| champ | type | défaut | sens |
|---|---|---|---|
| `device` | String | vide | L'appareil : comparé sans casse à « fabricant modèle » (`Xiaomi MI 9`), au modèle, au nom convivial ou au numéro de série. Vide : le seul appareil branché (aucun → erreur « aucun appareil » ; plusieurs → erreur qui liste leurs noms et numéros de série). |
| `folder` | String, requis | — | Chemin dans l'appareil, noms séparés par `/`, tel que l'Explorateur les montre. Le premier nom est celui d'un stockage (`Espace de stockage interne partagé/DCIM/Camera`) ; **(choix)** s'il ne correspond à aucun stockage et que l'appareil n'en a qu'un, le chemin est pris sous ce stockage (`DCIM/Camera` suffit). Comparaison des noms sans casse. |
| `recursive` | Boolean | true | Tous les niveaux, ou le premier seulement. |
| `include` / `exclude` | List<String> | vide | Globs relatifs au dossier, sans casse, mêmes règles que `file.read` (exclude gagne ; un dossier exclu par `x/**` n'est pas parcouru). |
| `minSize` | Long | vide | Taille minimale en octets. |

Erreurs de configuration (`loadConfig`, `IllegalArgumentException`, messages traduits en/fr/it) : dossier manquant
ou contenant `..`, glob invalide, `minSize` négatif, **système autre que Windows** (message : « l'entrée MTP n'existe
que sous Windows ; sous Linux le téléphone est monté comme un dossier (gvfs) : utilisez Dossier local »).
L'absence d'appareil n'est pas une erreur de configuration (le pipeline peut être édité téléphone débranché) : elle
fait échouer le **listage**.

## 5. Comportement

### 5.1 Listage
- Ouvre l'appareil (une session, §6.2), trouve le stockage puis le dossier par nom ; dossier introuvable → échec du
  listage avec le chemin et les noms disponibles au niveau où ça a échoué.
- Parcours en profondeur, enfants triés par nom (comme `file.read`), dossiers = `WPD_CONTENT_TYPE_FOLDER` ou
  `WPD_CONTENT_TYPE_FUNCTIONAL_OBJECT` ; un fichier = tout autre type.
- Nom d'un fichier : `WPD_OBJECT_ORIGINAL_FILE_NAME`, sinon `WPD_OBJECT_NAME`.
- Ignorés : noms commençant par `.` (comme `file.read`, ce qui écarte `DCIM/.thumbnails`, `.deleteRecord`, …),
  objets `WPD_OBJECT_ISHIDDEN` = vrai, fichiers sous `minSize`, globs.
- `signalsFolders()` = true ; `folderDone` à la fin de chaque dossier, comme `file.read`.
- Chaque fichier → `WorkItem.remote(name, listedFolder, display, size, lastModified, content, deleter)` :
  - `display` : `mtp://<appareil>/<stockage>/<chemin>/<nom>` où `<appareil>` = « fabricant modèle ».
  - `listedFolder` : `mtp://<appareil>/<stockage>/<chemin du dossier>`.
  - `size` : `WPD_OBJECT_SIZE` ; absente → l'objet est ignoré avec un avertissement dans le journal **(choix)** :
    une taille fausse fausserait la comparaison avec la destination et donc `deleteSource`.
  - `lastModified` : `WPD_OBJECT_DATE_MODIFIED`, sinon `DATE_CREATED`, sinon `Instant.EPOCH`. Un `VT_DATE` est une
    date OLE **locale murale** : convertie avec le fuseau du système (même convention que l'horloge d'un appareil
    photo dans Copybot). Un `VT_FILETIME` éventuel est UTC.
- Ressource demandée (`requiredResources`, listage et items) : `usb:mtp:<champ device en minuscules, ou * s'il
  est vide>` **(choix)** : le moteur la demande avant l'ouverture de l'appareil, le numéro de série n'est pas encore
  connu. Capacité par défaut du moteur pour un nom inconnu : 1, ce qui convient (l'appareil est de toute façon
  sérialisé, §6.2).

### 5.2 Lecture du contenu
- `content` ouvre un flux sur l'objet (`GetStream`, `STGM_READ`) lu par blocs de la taille optimale annoncée.
  Chaque ouverture relit l'appareil (la copie, la comparaison, la vérification peuvent rouvrir).
- Échec (appareil débranché, verrouillé) → `UncheckedIOException` / `IOException` du flux avec un message lisible
  (« Impossible de lire mtp://… (appareil débranché ?) »), l'item échoue, le run continue avec les autres.

### 5.3 Suppression de la source
- `deleter` : `IPortableDeviceContent.Delete(PORTABLE_DEVICE_DELETE_NO_RECURSION, [objectId])`. Appelé par la
  sortie uniquement dans les cas existants (écrit et vérifié, ou déjà identique à destination).
- Objet introuvable au moment de supprimer → rien (comme `RemoteFs.delete`). `WPD_OBJECT_CAN_DELETE` = faux →
  erreur lisible de suppression (la sortie la traite comme aujourd'hui).

## 6. Construction

### 6.1 Découpage (choix)
- `MtpPlugin` (déclare `mtp.read`), `MtpRead` (action, config, parcours, globs, items), `MtpReadConfig`.
- Une interface Java pure `MtpDevice` (lister les stockages, enfants d'un objet avec leurs propriétés, ouvrir un
  flux, supprimer, fermer) **séparée** de son implémentation WPD `WpdDevice` (FFM). `MtpRead` ne connaît que
  l'interface : les tests unitaires utilisent un faux appareil en mémoire.
- Une petite couche COM FFM (`com.copybot.plugin.mtp.wpd`) : GUID/PROPERTYKEY, appel de vtable, HRESULT → exception
  avec le code hexadécimal, chaînes UTF-16, `CoTaskMemFree`, `PropVariantClear`, `Release` systématique
  (try/finally), arènes confinées par appel quand c'est possible.
- Globs : reprise de la logique de `FileReadAction` (`PathMatcher` « glob: » sans casse, `**/` optionnel en tête,
  exclusion de dossier entier) — copiée, pas exportée par le moteur (pas de changement de l'API plugins).

### 6.2 Session et threads (choix, après relecture)
- Le moteur traite les items sur des **threads virtuels** (`newVirtualThreadPerTaskExecutor`) : COM ne peut pas y
  être initialisé de façon fiable (un thread virtuel change de thread porteur). **Tous les appels WPD d'un appareil
  passent par un thread plateforme dédié** (exécuteur mono-thread, démon, nommé `mtp-<appareil>`), initialisé une
  fois en `CoInitializeEx(NULL, COINIT_MULTITHREADED)`. Les appelants soumettent une tâche et attendent son
  résultat (attente interruptible ; une interruption annule l'attente, la tâche WPD en cours se termine). Cela
  sérialise aussi naturellement l'accès à l'appareil (MTP ne sert qu'une transaction à la fois).
- Lecture d'un flux : l'appareil est lu par blocs de la taille optimale annoncée (256 Ko), une tâche du thread par
  bloc ; les petites lectures et les sauts sont servis depuis le bloc.
- **Corrigé à l'implémentation (mesures sur le MI 9, 2026-12-05)** : les flux ne peuvent PAS s'entrelacer. Un
  deuxième flux ouvert pendant un autre échoue (0x800700AA, 0x802A0002) : la session laisse un seul transfert à la
  fois (lectures et suppressions attendent leur tour). Un flux fermé avant sa fin bloque parfois le transfert
  suivant 30 s (0x802A0006, même avec `IPortableDeviceDataStream::Cancel`) : le reste est lu s'il fait au plus 8 Mo,
  sinon l'appareil est rouvert avant le transfert suivant. Une erreur propre à un fichier (supprimé du téléphone,
  suppression refusée) ne ferme pas l'appareil ; une panne le ferme une fois le listage et le flux en cours finis.
- Une session (appareil ouvert) par étape, ouverte au premier besoin (listage), **réutilisée** par les lectures et
  suppressions qui suivent. `afterAll` survient à la fin de chaque phase (fin du listage en mode plan) : il ne ferme
  que si aucun flux n'est ouvert ; en plus, la session se ferme seule après **60 s sans activité** et aucun flux
  ouvert, et le thread dédié s'arrête avec elle. Une demande ultérieure rouvre.
- Les ids d'objets WPD peuvent changer entre deux ouvertures : chaque item garde aussi
  `WPD_OBJECT_PERSISTENT_UNIQUE_ID`, et une session rouverte retrouve l'objet par
  `GetObjectIDsFromPersistentUniqueIDs`.
- Le rappel de la lecture groupée (§6.3) arrive sur un thread RPC de COM : il ne fait que remplir une structure Java
  et signaler la fin (verrou/latch), le thread dédié attend.

### 6.3 Performance du listage
- Cible : 500 fichiers listés avec leurs propriétés en **moins de 3 s** sur le téléphone de test.
- Demander seulement les clés utiles (nom, nom d'origine, type, taille, date de modification, date de création,
  caché, id persistant).
- Si la lecture objet par objet reste lente (mesurée ~23 ms/objet avec 10 clés), utiliser
  `IPortableDevicePropertiesBulk.QueueGetValuesByObjectList` (rappel `IPortableDevicePropertiesBulkCallback`
  implémenté par un upcall FFM), avec repli objet par objet si l'appareil ne fournit pas l'interface bulk.
- **Mesures (implémentation, 2026-12-05, Xiaomi MI 9)** : lecture objet par objet avec 8 clés retenue. À chaud,
  493 fichiers listés par `mtp.read` en 110-190 ms. À froid (premier listage après branchement, mesuré au spike) :
  4,9 s pour 509 fichiers (~10 ms/fichier, temps de l'appareil). La lecture groupée n'est pas implémentée : son
  intérêt ne se mesure qu'à froid, ce qui demande de débrancher le téléphone (reporté, à mesurer en recette).

### 6.4 Fichiers du plugin
`copybot-plugin/copybot-plugin-mtp` sur le modèle de `notify-webhook` : `pom.xml` (version 1.0.0, `plugin.code`
`mtp`, assembly), `catalog.json` (description en/fr/it mentionnant « Windows uniquement »), `module-info.java`
(`requires com.copybot.engine`, ouvre le paquet de config à Gson et le bundle), bundles `pluginBundle{,_fr,_it}`
(échappements `\u`), `PluginBundleTest`. Ajout du module dans `copybot-plugin/pom.xml` et dans ce que la release
empaquette (comme les autres plugins). Accès natif : déjà accordé par `LayerLoader` aux modules des plugins.

## 7. Tests

- Unitaires (faux `MtpDevice`) : résolution d'appareil (vide/un/plusieurs/aucun, par modèle, par série), résolution
  du dossier (avec/sans nom de stockage, casse, introuvable), parcours récursif ou non, tri, globs, cachés, `minSize`,
  `folderDone`, items (nom, dossier, display, taille, date), conversion `VT_DATE` locale → `Instant`, deleter appelé
  avec le bon objet, erreur non-Windows.
- Test d'intégration **sur appareil réel**, désactivé par défaut (`-Dcopybot.mtp.it=true`, éventuellement
  `-Dcopybot.mtp.folder=DCIM/Camera`) : liste le dossier, vérifie dates non nulles et temps de listage, lit un
  fichier entier, compare taille. Suppression testée seulement sur un fichier créé par le test (via
  `CreateObjectWithPropertiesAndData` dans `Download/`) puis supprimé.
- Recette manuelle avec Steven : pipeline téléphone → dossier local, classement par date, `deleteSource` sur un
  dossier de test.

## 8. Laissé au constructeur
- Le téléphone de test (Xiaomi MI 9) est branché pendant le développement : **mesurer d'abord** (lecture groupée vs
  objet par objet, clés réduites), puis ne construire que la voie retenue (§6.3), le repli objet par objet restant
  obligatoire si l'interface groupée est absente.
- Organisation fine des classes FFM.
- Libellés exacts des messages, dans l'esprit des autres plugins.
