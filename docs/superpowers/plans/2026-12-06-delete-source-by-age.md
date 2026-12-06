# Ménage de la source après N jours — plan d'implémentation

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal :** bloc de pipeline `sourceCleanup` avec deux réglages :
- `copiedAfter` : supprime la source des fichiers copiés au bout de N jours, via une liste en attente `x.pending.tsv` ;
- `allAfter` : supprime tout fichier de plus de N jours déjà dépassé par le curseur de copie.

**Architecture :**
- **Configuration et contrôles** : modèle dans `engine/pipeline`. Règles pures (âge, correspondance, sélection) et stockage de la liste dans `engine/cleanup`.
- **Sortie** : la sortie principale ne supprime plus les éléments marqués « suppression différée ». Elle le signale sur le `WorkItem` (API plugin 1.3).
- **Passe de fin de run** : `MainExecutor` enregistre les signaux, puis lance une passe après les copies et avant `endActions()`. Cette passe supprime elle-même via un utilitaire partagé, extrait du `deleteSource` actuel.

**Tech Stack :** Java 25, JPMS, Maven 3.8.8, JUnit 5, Gson, snakeyaml-engine, JavaFX (UI).

**Spec :** `docs/superpowers/specs/2026-12-06-delete-source-by-age-design.md`. Lire la spec entière avant chaque tâche : les §5, §6 et §7 sont normatifs.

## Global Constraints

- **JDK et build :**
  - JDK 25 (`C:\Program Files\Eclipse Adoptium\jdk-25*`), Maven 3.8.8.
  - Aucune bibliothèque ajoutée.
  - Toujours `-am` avec `-pl`.
- **Format des fichiers :**
  - Fichiers Java en LF.
  - Bundles `.properties` en ASCII avec échappements `\u`. Une séquence `\u` tapée dans un outil arrive décodée : écrire le texte brut puis convertir avec un petit script Perl `sprintf("\\u%04x", ord)` placé dans `C:\Users\Steven\.claude\jobs\0169f9bf\tmp`.
  - Les fichiers CRLF existants restent CRLF : pas de `sed -i`.
- **Traductions :** chaque nouvelle clé existe en en, fr et it (`UiBundleTest`, `PluginBundleTest`, bundle moteur ASCII testé).
- **API plugin :** passe en **1.3** (propriété `copybot.plugin.api.version` du pom racine).
  - Ajouts seulement.
  - Régénérer l'empreinte : `mvn clean verify -pl copybot-engine -Dplugin.api.update=true`.
  - **Interdit** : changer un composant de record de l'API (`RunReport`, `RunCounts`, `WriteResult`…), car ce serait une rupture majeure.
- **Configuration (valeurs de la spec) :**
  - `days` : entier ≥ 1.
  - `copiedAfter.age` : `file` (défaut) ou `copy`. `allAfter` n'a pas d'`age`.
  - Âge en jours calendaires, fuseau système : assez vieux si `date < début du jour (aujourd'hui − days)`.
- **Fichier de liste :** `<nom du pipeline sans extension>.pending.tsv` à côté du pipeline, comme `x.state.json`. Une ligne par fichier, séparée par des tabulations :
  `AAAA-MM-JJ(copie)\tISO-Instant(modification)\ttaille\templacement`.
  - Écriture atomique (`com.copybot.utils.AtomicFiles`).
  - Fichier vide : supprimé.
- **Correspondance d'une ligne :** même emplacement, même taille, et date de modification égale ou décalée d'exactement ±1 h.
- **`Instant.EPOCH` vaut « sans date » :** jamais assez vieux avec `age = file`, et jamais touché par `allAfter`.
- **Aucune suppression :** en préparation, en aperçu (dry-run), en analyse différée, ni après un échec de listage.
- **Annulation :** ce qui est supprimé l'est, et la liste est quand même écrite pour rester exacte.
- **Commits :** un par tâche sur la branche `worktree-delete-by-age`. Ils seront écrasés en un seul commit à la fin, par le coordinateur.

## Review Focus

1. **Fichier remplacé au même emplacement** (carte reformatée, nouvel `IMG_0001.JPG` ; photo retouchée sur le téléphone) : la ligne ne correspond pas, aucune suppression, ligne retirée. Test : Task 3 `differentFileAtSameLocationDoesNotMatch`.
2. **Listage en échec** (téléphone débranché pendant le listage) : aucune ligne retirée, aucune suppression, aucun ménage. Test : Task 4 `listingFailureKeepsPendingAndDeletesNothing`.
3. **Fichier sans date** (`Instant.EPOCH` en MTP ou distant) : jamais supprimé par `allAfter`, ni avec `age = file`. Test : Task 3 `epochIsNeverOldEnough`, Task 5 `allAfterSkipsEpochDates`.
4. **Tri sur place** (sortie dont la racine fixe est dans le dossier d'entrée) avec `allAfter` : refus au chargement. Test : Task 1 `allAfterRefusedWhenOutputInsideInput`.
5. **Sortie secondaire avec `copiedAfter`** : la copie de branche n'est jamais marquée différée et ne remplit pas la liste. Seule la sortie principale compte. Test : Task 4 `secondaryOutputNeverAddsPendingLines`.

---

### Task 1 : configuration `sourceCleanup` et contrôles de chargement

**Files :**
- Create :
  - `copybot-engine/src/main/java/com/copybot/engine/pipeline/SourceCleanupConfig.java`
  - `.../pipeline/CleanupAge.java`
- Modify :
  - `.../pipeline/PipelineConfig.java`, avec un composant `SourceCleanupConfig sourceCleanup` **en dernier**. Ajouter un constructeur de compatibilité à 11 arguments, qui passe `null`, sur le modèle des constructeurs existants (l. 62-90).
  - `.../engine/PipelineReader.java` (enum `age`, `days`).
  - `.../pipeline/PipelineChecks.java`.
  - `.../pipeline/PipelineYaml.java` si les blocs y sont listés.
  - Bundle moteur en, fr et it, avec les messages d'erreur.
- Test : `copybot-engine/src/test/java/com/copybot/engine/pipeline/SourceCleanupConfigTest.java`

**Interfaces :**
- Produces :
  - `public record SourceCleanupConfig(CopiedAfter copiedAfter, AllAfter allAfter)` ;
  - `public record CopiedAfter(Integer days, CleanupAge age) { CleanupAge effectiveAge() /* FILE par défaut */ }` ;
  - `public record AllAfter(Integer days)` ;
  - `public enum CleanupAge { FILE, COPY }`, nommé en JSON et YAML `file` / `copy` comme les autres enums du pipeline ;
  - `PipelineChecks.sourceCleanupRefusal(PipelineConfig) : Optional<String>` ;
  - `PipelineChecks.sourceCleanupWarnings(PipelineConfig) : List<String>`.

**Refus (message lisible) :**
- `days` absent ou < 1 ;
- `age` inconnu ;
- `allAfter` avec `resume` absent ou `mode = none` ;
- `allAfter` quand la racine fixe d'une sortie (principale ou secondaire : la partie de `outPattern` avant la première `{`, normalisée) est dans une racine d'entrée `file.read`, ou la contient. Pour le distant, hôte + chemin égaux ou imbriqués. MTP n'est jamais refusé.

**Avertissements :**
- `sourceCleanup` avec dépliage d'archives (`archives` actif) : « les entrées d'archive ne sont pas concernées » ;
- `copiedAfter` quand la sortie principale a `verify` différent de `readBack` : réutiliser le texte de `write.warn.delete-without-read-back`.

- [ ] **Step 1 :** tests `readsJsonAndYaml`, `defaultsAgeToFile`, `refusesZeroDays`, `refusesUnknownAge`, `allAfterRefusedWithoutResume`, `allAfterRefusedWhenOutputInsideInput` (entrée `D:\in`, motif `D:\in\{Y}\{name}`), `allAfterAcceptedWhenOutputOutsideInput` (`D:\out\…`), `warnsWithArchives`, `copiedAfterAcceptedWithoutResume`.
- [ ] **Step 2 :** lancer `mvn -o -q test -pl copybot-engine -am -Dtest=SourceCleanupConfigTest -Dsurefire.failIfNoSpecifiedTests=false`. Attendu : échec de compilation ou des tests.
- [ ] **Step 3 :** implémenter. Brancher le refus et les avertissements là où `secondaryOutputsRefusal` est appelé, en lisant son appelant.
- [ ] **Step 4 :** relancer : vert. Puis `mvn -o -q verify -pl copybot-engine -am` : vert (`EmbeddedConfigSchemaTest`, tests YAML).
- [ ] **Step 5 :** commit `sourceCleanup: configuration and load checks`.

### Task 2 : API 1.3, la marque « suppression différée » respectée par les sorties

**Files :**
- Modify :
  - `copybot-engine/src/main/java/com/copybot/plugin/api/action/WorkItem.java`
  - `plugin/api/action/IOutAction.java` (javadoc du contrat)
  - `plugin/embedded/actions/FileWriteAction.java` (l. 126 avertissement, l. 364 `deleteSource`)
  - `GroupWriter.java`
  - `SafeFileWriter.java` (l. 207 force)
  - `copybot-plugin/copybot-plugin-remote/.../core/RemoteWrite.java` (l. 208, l. 489)
  - pom racine (`copybot.plugin.api.version` → `1.3`)
  - `copybot-engine/src/test/resources/plugin-api.txt` (régénéré)
- Test :
  - `copybot-engine/src/test/java/com/copybot/plugin/embedded/actions/FileWriteDeferredDeletionTest.java`
  - `copybot-plugin/copybot-plugin-remote/src/test/java/com/copybot/plugin/remote/core/RemoteWriteTest.java` (ajouts)

**Interfaces (Produces) :**
- `public void WorkItem.setSourceDeletionDeferred(boolean)` et `public boolean isSourceDeletionDeferred()`.
  - Posé par le moteur.
  - **Non** recopié par `withSourceKept()`, donc jamais vrai sur une copie de branche.
  - Recopié par `copyForDryRun()` uniquement si c'est nécessaire à l'enchaînement des étapes de traitement. Lire `copyForDryRun` et ses appelants dans `ItemRunner` ; un élément qui sort d'une étape de traitement doit garder la marque.
- `public void WorkItem.requestSourceDeletion()` et `public boolean isSourceDeletionRequested()`.
  - Appelé par une sortie au moment exact où elle aurait supprimé.
  - La marque doit être visible par le moteur sur l'objet qu'il tient. Si la sortie reçoit une copie, propager comme `setDeleted` l'est aujourd'hui (le vérifier dans `ItemRunner`).
- **Contrat** : un élément différé est **aussi** marqué `sourceKept` par le moteur (Task 4). Une sortie tierce qui ignore la nouvelle marque ne supprime donc rien. Une sortie qui la connaît teste `isSourceDeletionDeferred()` **avant** `isSourceKept()`.

**Comportement de `file.write` et `RemoteWrite` (même chose pour les deux) :**
- Dans `deleteSource(...)`, si `isSourceDeletionDeferred()`, appeler `requestSourceDeletion()` et sortir sans rien supprimer.
  - Ce test vient **avant** les gardes `!settings.deleteSource()` et `isSourceKept()`, car `copiedAfter` vaut permission.
  - Les conditions d'arrivée dans `deleteSource` restent celles d'aujourd'hui : écrit et vérifié, ou identique prouvé en `fullHash`.
- `GroupWriter.deleteSources` : même tout-ou-rien qu'aujourd'hui, en appelant `FileWriteAction.deleteSource` sur chaque membre. Chaque membre différé fait donc sa demande.
- L'avertissement « deleteSource ignored for a secondary output » ne part que si `isSourceKept() && !isSourceDeletionDeferred()`.
- `SafeFileWriter` force sur disque si `settings.deleteSource()` **ou** si l'élément écrit est différé. Passer l'information par le paramètre adéquat de `write(...)`, sans changer de signature publique de l'API.

- [ ] **Step 1 :** tests `FileWriteDeferredDeletionTest` :
  - `deferredWrittenItemRequestsAndKeepsSource` : source présente, `isSourceDeletionRequested()` vrai ;
  - `deferredWorksWithoutDeleteSourceSetting` : `deleteSource=false` + différé → demande ;
  - `deferredIdenticalPartialHashDoesNotRequest` : identique en `partialHash` → pas de demande ;
  - `deferredIdenticalFullHashRequests` ;
  - `deferredGroupRequestsForMainAndCopyCompanionsOnly` : compagnons READ jamais ;
  - `sourceKeptOnlyStillWarnsAndKeeps`.
  - Dans `RemoteWriteTest` : `deferredUploadRequestsAndKeepsSource`.
- [ ] **Step 2 :** lancer les tests : rouge.
- [ ] **Step 3 :** implémenter, passer l'API à 1.3, régénérer l'empreinte (commande ci-dessus). Vérifier dans `plugin-api.txt` que seules des lignes sont **ajoutées**.
- [ ] **Step 4 :** `mvn -o -q verify -pl copybot-engine,copybot-plugin/copybot-plugin-remote -am` : vert.
- [ ] **Step 5 :** commit `Plugin API 1.3: deferred source deletion mark`.

### Task 3 : liste en attente et règles pures

**Files :**
- Create, dans `copybot-engine/src/main/java/com/copybot/engine/cleanup/` :
  - `PendingDeletions.java`
  - `PendingEntry.java`
  - `CleanupRules.java`
- Tests :
  - `copybot-engine/src/test/java/com/copybot/engine/cleanup/PendingDeletionsTest.java`
  - `CleanupRulesTest.java`
- Le paquet n'est **pas** exporté, donc il reste hors de l'empreinte API.

**Interfaces (Produces) :**
- `public record PendingEntry(LocalDate copied, Instant modified, long size, String location)` ;
- `boolean matches(Instant modified, long size, String location)`, vrai si l'emplacement et la taille sont égaux et si les dates sont égales ou séparées d'exactement ±3600 s.
- `public final class PendingDeletions` :
  - `static Path forPipeline(Path pipeline)` donne `x.pending.tsv`, sur le modèle de `ResumeStateStore.forPipeline` ;
  - `static PendingDeletions load(Path file)` : un fichier absent donne une liste vide. Une ligne illisible fait lever `CopybotException` `cleanup.pending.invalid`, avec le numéro de ligne (jamais d'ignorance silencieuse, comme l'état) ;
  - `List<PendingEntry> entries()` ;
  - `void add(PendingEntry e)`, sans effet si une entrée de même emplacement existe déjà ;
  - `void remove(PendingEntry e)` ;
  - `boolean isDirty()` ;
  - `void save(Path file)` : atomique ; vide → fichier supprimé.
- `public final class CleanupRules` :
  - `static boolean isOldEnough(Instant date, int days, LocalDate today, ZoneId zone)` : faux pour `null` ou `Instant.EPOCH` ; vrai si `date < today.minusDays(days).atStartOfDay(zone)` ;
  - `static boolean isOldEnough(LocalDate copied, int days, LocalDate today)` : `copied < today − days`.
- **Emplacement d'un `WorkItem`** : `CleanupRules.location(WorkItem)`.
  - Le chemin absolu normalisé si `getLocalLocation()` existe.
  - Sinon `getSourceLocationDisplay()`. Vérifier dans `MtpRead` et `RemoteRead` que cette valeur est stable d'un run à l'autre et unique par fichier. Si ce n'est pas le cas, choisir l'identifiant stable que l'entrée expose et le documenter en javadoc.

- [ ] **Step 1 :** tests
  - `roundTripsTabSeparatedLines` (emplacement avec espaces et accents) ;
  - `missingFileIsEmpty` ;
  - `invalidLineFailsWithLineNumber` ;
  - `emptyListDeletesFile` ;
  - `addKeepsFirstCopyDay` ;
  - `differentFileAtSameLocationDoesNotMatch` (taille différente ; date décalée de 2 h) ;
  - `oneHourShiftMatches` ;
  - `epochIsNeverOldEnough` ;
  - `isOldEnoughUsesCalendarDays` : today = 2026-12-06, days = 30. Assez vieux : 2026-11-05T23:59 locale. Pas assez vieux : 2026-11-06T00:00 locale.
  - `copyDayOldEnough` : copié 2026-11-05, days 30, today 2026-12-06 → vrai ; copié 2026-11-06 → faux.
- [ ] **Step 2 :** rouge. **Step 3 :** implémenter. **Step 4 :** vert.
- [ ] **Step 5 :** commit `sourceCleanup: pending list and age rules`.

### Task 4 : moteur, `copiedAfter` (marque, liste, passe de fin de run)

**Files :**
- Create : `copybot-engine/src/main/java/com/copybot/engine/cleanup/SourceRemover.java`
  - Suppression commune, extraite de `FileWriteAction.deleteSource` (l. 364-391) : local → `Files.deleteIfExists` ; sinon `SourceDeleter` ; sinon gardé.
  - `FileWriteAction` peut l'appeler si les modules le permettent. Sinon, dupliquer les dix lignes et le dire dans le commit.
- Create : `.../engine/cleanup/CleanupPass.java`
- Modify :
  - `engine/MainExecutor.java` : `execute` l. 1471-1524 ; `runSinglePhase` l. 731-742 ; `finishRun` l. 641 ;
  - `engine/ItemRunner.java` : pose de la marque juste avant la sortie principale ;
  - `engine/pipeline/WorkItemExecution.java` (champs ci-dessous) ;
  - `engine/pipeline/PipelineState.java` (compteurs).
- Test : `copybot-engine/src/test/java/com/copybot/engine/SourceCleanupCopiedEndToEndTest.java`, sur le modèle de `ResumeEndToEndTest` ou `MainExecutorSecondaryOutputsTest` (vrais dossiers temporaires, pipeline `file.read` → `file.write`).

**Interfaces :**
- Consumes : Task 1 (`config.sourceCleanup()`), Task 2 (marques `WorkItem`), Task 3 (`PendingDeletions`, `PendingEntry`, `CleanupRules`).
- Produces :
  - `public enum CleanupPlanned { NONE, COPIED, ALL }` sur `WorkItemExecution` : `getCleanupPlanned()` / `setCleanupPlanned(...)` ;
  - `boolean isSourceDeletedByCleanup()` / `setSourceDeletedByCleanup()` ;
  - `PipelineState` : `getCleanupCounts()` → `record CleanupCounts(int copiedDeleted, int allDeleted, int failed)` dans `engine/cleanup` ;
  - `CleanupPass.run(...)`, utilisé par la Task 5.

**Comportement :**
- **Lecture de la liste.** Si `copiedAfter` est actif et le pipeline a un chemin, la liste est chargée au début de la préparation, ou de `runSinglePhase`. Une liste invalide fait échouer la préparation, comme `resume.state.invalid`.
- **Pose de la marque.** Juste avant l'étape de sortie **principale**, sur l'élément et sur chacun de ses compagnons : `setSourceDeletionDeferred(true)`, puis `withSourceKept` ou l'équivalent qui pose `sourceKept`, en respectant l'immutabilité existante. Lire `ItemRunner.run` et `runBranch`.
  - Pas pour une entrée d'archive : la repérer comme `ArchiveSources` le fait.
  - Pas en aperçu ni en dry-run.
- **Après la sortie.** Pour chaque élément ou compagnon avec `isSourceDeletionRequested()`, ajouter `PendingEntry(today, LAST_MODIFIED, size, location)`.
- **Passe de fin de run.** Elle tourne après `tasks.awaitCompletion()` et avant `endActions()`, uniquement si :
  - c'est un run de copie, ni préparation ni dry-run ;
  - aucun listage n'a échoué (`listingPipe.failed()`) ;
  - aucune annulation n'est déjà demandée.
  - Elle parcourt les éléments listés dans l'ordre des clés. Pour chaque ligne qui `matches` un élément listé :
    - si elle est assez vieille selon `age` (`FILE` : `modified` ; `COPY` : `copied`), appeler `SourceRemover`, retirer la ligne, poser `setSourceDeletedByCleanup()` et incrémenter `copiedDeleted` ;
    - en cas d'échec : la ligne reste, un avertissement de run `cleanup.delete.failed` (emplacement + cause), et `failed`++.
  - Une ligne dont l'emplacement est listé mais ne correspond pas est retirée sans suppression.
  - Une ligne dont l'emplacement n'est pas listé est retirée.
  - Une vieille photo copiée dans ce run même (`age = file`) est donc supprimée dans la même passe.
- **Annulation.** La passe vérifie l'interruption entre deux éléments.
- **Écriture de la liste.** Dans `finally`, si `isDirty()`, à côté de `saveCursor` : même sur annulation, jamais après un échec de listage. Un échec d'écriture fait passer le run en ERROR, comme `saveCursor`.
- **Compteurs.** Ils sont ajoutés à `RunReport.outputs` **avant** les actions de fin de run, uniquement si `sourceCleanup` est actif. Clés : `sourceCleanup.copiedDeleted`, `sourceCleanup.allDeleted`, `sourceCleanup.failed`. Chercher où `outputs` est initialisé dans `RunReports.of` / `finishRun`.
- **Plan.** En préparation, toute ligne assez vieille qui correspond à un élément listé met `CleanupPlanned.COPIED` sur cet élément.

- [ ] **Step 1 :** tests de bout en bout. Pour l'âge par date de fichier, poser les dates de modification avec `Files.setLastModifiedTime`. Pour l'âge par copie, écrire le `.pending.tsv` à la main avec un vieux jour.
  - `recentCopiedFileIsKeptAndListed` : source présente, une ligne dans `.pending.tsv`.
  - `oldFileCopiedTodayIsDeletedAtRunEnd` (`age=file`, mtime à J−40, `days` 30).
  - `pendingLineDeletedWhenOldEnoughByCopyDay` (`age=copy`, ligne écrite à J−31).
  - `pendingLineKeptWhenNotOldEnough`.
  - `vanishedSourceDropsLine`.
  - `listingFailureKeepsPendingAndDeletesNothing` : entrée qui échoue, par exemple un dossier supprimé entre deux runs, ou une action d'entrée de test qui lève.
  - `deleteFailureKeepsLineAndWarns` : fichier en lecture seule, ou verrouillé sous Windows en le gardant ouvert.
  - `groupCompanionsDeletedTogether`.
  - `secondaryOutputNeverAddsPendingLines`.
  - `dryRunDeletesNothingButPlansCopied` : `CleanupPlanned.COPIED` posé.
  - `cancelDuringPassWritesList`.
  - `countersPublishedInOutputs`.
- [ ] **Step 2 :** rouge. **Step 3 :** implémenter. **Step 4 :** vert, puis `mvn -o -q verify -pl copybot-engine -am` : vert.
- [ ] **Step 5 :** commit `sourceCleanup: copiedAfter in the engine`.

### Task 5 : moteur, `allAfter`

**Files :**
- Modify : `engine/cleanup/CleanupPass.java`, `engine/MainExecutor.java`, `engine/resume/ResumeResolver.java` (aucune signature publique changée).
- Test : `copybot-engine/src/test/java/com/copybot/engine/SourceCleanupAllEndToEndTest.java`

**Comportement :**
- **Limite.** C'est `resolver.nextCursor(orderedItems, point, source)`, calculé **une fois** avant la passe. `saveCursor` doit réutiliser la même valeur au lieu de la recalculer.
  - En exécution directe sans reprise, la limite n'existe pas, et la Task 1 refuse `allAfter`.
  - Sans valeur (`nextCursor` vide), la limite est le curseur lu dans l'état. Sans aucun curseur, pas de ménage.
- **Sélection.** Tout élément listé dont la clé (`ItemKey`) est ≤ limite et qui est assez vieux (`CleanupRules.isOldEnough(clé.date, days, …)`), **sauf** :
  - un élément en `ERROR` dans ce run ;
  - un élément sans clé ;
  - une date `EPOCH` ;
  - une entrée d'archive ;
  - un élément déjà supprimé (`WorkItem.isDeleted()`, ou supprimé par `copiedAfter` dans cette passe).
- Les compagnons, les éléments ignorés, filtrés ou sautés par la reprise sont inclus : c'est voulu (spec §6).
- **Suppression.** Via `SourceRemover`, avec `setSourceDeletedByCleanup()` et `allDeleted`++. Un échec donne un avertissement et `failed`++, sans faire échouer le run.
- **Une source cible d'une écriture de ce run** n'est jamais supprimée : comparer avec les cibles écrites (`writtenFiles`).
- **Ordre.** La passe `copiedAfter` d'abord, puis `allAfter`. Une ligne en attente dont la source vient d'être supprimée par `allAfter` est retirée.
- **Plan.** `CleanupPlanned.ALL` est posé en préparation en prévoyant la limite comme si tout le plan réussissait : le dernier élément sélectionné, ou le curseur actuel. Le résumé compte à part les éléments `ALL` qui ne seront pas copiés dans ce run.

- [ ] **Step 1 :** tests
  - `allAfterDeletesOldFilesBehindCursor` (2 runs : copie, puis vieillissement simulé par mtime) ;
  - `allAfterNeverPassesCopyCursor` (fichier vieux mais après le curseur, non sélectionné : gardé) ;
  - `allAfterSkipsErrors` ;
  - `allAfterDeletesIgnoredAndFiltered` ;
  - `allAfterSkipsEpochDates` ;
  - `allAfterAndCopiedAfterTogether` ;
  - `saveCursorUsesSameLimit`.
- [ ] **Step 2 :** rouge. **Step 3 :** implémenter. **Step 4 :** vert, puis `mvn -o -q verify -pl copybot-engine -am`.
- [ ] **Step 5 :** commit `sourceCleanup: allAfter`.

### Task 6 : plan, exécution et CLI (affichage)

**Files :**
- Modify :
  - `copybot-ui/src/main/java/com/copybot/ui/model/PlanViewModel.java` : `statusText` l. 1331, `Filter` l. 79, résumé ;
  - le résumé de fin de run de la CLI (`Copybot.java` ou la classe qui imprime le bilan) ;
  - `uiBundle*.properties` (en, fr, it) et le bundle moteur si la CLI y prend ses textes.
- Test : `copybot-ui/src/test/java/com/copybot/ui/model/PlanViewModelTest.java` (ajouts).

**Comportement :**
- **Suffixes de statut**, par exemple « À copier · source supprimée à la fin » :
  - « source supprimée à la fin (copiée il y a plus de N jours) » pour `COPIED` ;
  - « source supprimée à la fin (ménage, plus de N jours) » pour `ALL` ;
  - « source supprimée » après exécution, si `isSourceDeletedByCleanup()` ou `WorkItem.isDeleted()`. Ce dernier cas couvre aussi la suppression immédiate de `deleteSource`.
- **Filtre** `Filter.TO_DELETE` (« Sources à supprimer »).
- **Résumé du plan :**
  - « N sources seront supprimées » ;
  - « dont K jamais copiées », pour les éléments `ALL` non copiés dans ce run.
- **Bilan CLI et IHM :** les trois compteurs `CleanupCounts`, seulement si `sourceCleanup` est actif.

- [ ] **Step 1 :** tests `statusShowsCopiedCleanup`, `statusShowsAllCleanup`, `statusShowsDeletedAfterRun`, `filterToDeleteKeepsPlannedOnly`, `summaryCountsNeverCopied`.
- [ ] **Step 2 :** rouge. **Step 3 :** implémenter. **Step 4 :** `mvn -o -q verify -pl copybot-ui -am` : vert (`UiBundleTest` compris).
- [ ] **Step 5 :** commit `sourceCleanup: plan and summary`.

### Task 7 : éditeur et README

**Files :**
- Modify :
  - `copybot-ui/src/main/java/com/copybot/ui/model/PipelineDocument.java` : accès au bloc `sourceCleanup`, sur le modèle de `resumeMode()` / `resumeOption(...)` l. 463-525 ;
  - `copybot-ui/src/main/java/com/copybot/ui/EditorController.java` et son FXML : section « Ménage de la source », à côté de la reprise ;
  - `uiBundle*.properties` ;
  - `README.md`.
- Test :
  - `copybot-ui/src/test/java/com/copybot/ui/model/PipelineDocumentTest.java` (ajouts) ;
  - un test Fx dans le style de `EditorSecondaryOutputsFxTest` si la section a de la logique d'activation.

**Comportement :**
- **Case 1 :** « Supprimer les fichiers copiés après [N] jours, comptés depuis [la date du fichier | la copie] ». Cochée, elle décoche et grise `deleteSource` de la sortie principale, avec l'info-bulle « remplacé par le ménage différé ».
- **Case 2 :** « Supprimer tout fichier de plus de [N] jours déjà traité par la copie ».
  - Texte d'avertissement : « y compris les fichiers ignorés ou filtrés, jamais sauvegardés ».
  - Grisée, avec info-bulle, si la reprise est sur « aucune ».
- **Enregistrement :** un bloc vide est retiré du document, sans `"sourceCleanup": {}` résiduel. Ça vaut en JSON et en YAML, en gardant le format d'ouverture.
- **README :**
  - nouvelle section « Ménage de la source » : les deux réglages, la liste `x.pending.tsv`, la borne du curseur et ses sauts (spec §6, décision de Steven), les archives exclues, `EPOCH` ;
  - correction de la clé de reprise : date de **modification** + nom (l. 84 et suivantes) ;
  - mention de l'API 1.3.

- [ ] **Step 1 :** tests `readsAndWritesSourceCleanup`, `emptyCleanupBlockIsRemoved`, `copiedAfterDisablesDeleteSource`, `allAfterDisabledWithoutResume`.
- [ ] **Step 2 :** rouge. **Step 3 :** implémenter. **Step 4 :** `mvn -o -q clean verify` (tout le dépôt) : vert.
- [ ] **Step 5 :** commit `sourceCleanup: editor and README`.
