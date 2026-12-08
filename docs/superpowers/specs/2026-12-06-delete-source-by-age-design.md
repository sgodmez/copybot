# Ménage de la source après N jours — design

Date : 2026-12-06. Statut : discuté avec Steven (deux réglages, ménage borné par le curseur de copie, simplicité,
pas de revérification de la destination) ; les détails marqués « (choix) » sont les miens.

## 1. Intention

Aujourd'hui `deleteSource` supprime chaque source dès qu'elle est écrite et vérifiée. Steven veut pouvoir garder les
fichiers récents sur la source et ne supprimer qu'au bout de N jours (galerie du téléphone, marge de sécurité, carte
ou dossier de dépôt qu'on veut garder petit), avec éventuellement **un an** de photos gardées.

Deux réglages indépendants, chacun facultatif, combinables :

- **Copiés après N jours** (`copiedAfter`) : ne supprime que ce que Copybot a réellement copié et vérifié, plus tard.
  C'est `deleteSource` différé.
- **Ménage après N jours** (`allAfter`) : supprime tout ce qui est plus vieux que N jours sur la source, copié ou
  non (ignoré, filtré, arrivé en retard), **mais jamais au-delà du curseur de copie** (ce que la copie n'a pas encore
  atteint reste).

Exigences de Steven : simple ; **pas** de revérification de la destination au moment de supprimer (la vérification
de la copie suffit) ; les réglages peuvent changer d'un run à l'autre sans risque.

Succès : pipeline téléphone → NAS avec « copiés après 30 jours » : chaque run copie les nouvelles photos, ne
supprime rien de récent, et supprime sans relire le téléphone les photos copiées qui franchissent les 30 jours. Avec en
plus « ménage après 365 jours », tout ce qui a plus d'un an et que la copie a dépassé part aussi.

## 2. Buts, non-buts, anti-buts

Buts :
- Les deux réglages ci-dessus, au niveau du pipeline, utilisables seuls ou ensemble, avec ou sans `deleteSource`.
- Aucune relecture ni analyse de fichier pour décider d'une suppression différée : listage + état seulement.
- Toutes les entrées qui savent supprimer (dossier local, MTP, SFTP/FTP/S3 en entrée) et toutes les sorties.
- Visible dans le plan (ce qui sera supprimé, et pourquoi) et dans le compte rendu.

Non-buts :
- Revérifier la copie à destination avant la suppression différée.
- Rattraper l'arriéré de `copiedAfter` : seuls les fichiers copiés après l'activation sont dans la liste (le ménage
  `allAfter` couvre ce besoin si on le veut).
- Rétention côté destination.
- Entrées d'archive (§7).
- Autres critères (taille, place libre, « garder les K derniers »).

Anti-buts :
- `copiedAfter` qui supprime un fichier jamais copié avec succès par la sortie principale.
- `allAfter` qui supprime au-delà du curseur de copie, ou un fichier en erreur dans ce run. En deçà du curseur, tout
  fichier assez vieux peut partir, même jamais vu par la copie : c'est voulu.
- Une suppression pendant un aperçu (plan, dry-run) ou après une annulation demandée.
- Un changement de réglage qui provoque une suppression inattendue.

## 3. Approches considérées

- **Second curseur (« curseur de suppression ») seul**, avec une liste d'exceptions (ignorés, filtrés).
  - Un fichier arrivé sur la source avec une date plus vieille que le curseur de copie n'est jamais copié, car la
    reprise le saute. Il serait pourtant supprimé.
  - Désactiver puis réactiver l'option laisse des exceptions non notées.
  - Écarté pour « copiés ». Son idée reste dans le ménage, avec un résultat volontairement indistinct.
- **Comparer la source à la copie au moment de supprimer.** Impossible quand le pipeline transforme le fichier
  (`WriteDate`, ffmpeg, exec). Il faudrait relire la source, en MTP compris. Écarté.
- **Retenue :** une liste des copiés en attente pour `copiedAfter`, et un ménage sans état borné par le curseur de copie
  pour `allAfter`.

## 4. Configuration

Bloc de pipeline (JSON et YAML) :

```json
"sourceCleanup": {
  "copiedAfter": { "days": 30, "age": "file" },
  "allAfter":    { "days": 365 }
}
```

- `days` : entier ≥ 1.
- `copiedAfter.age` :
  - `file` (défaut) : date de modification du fichier, celle de la clé de reprise ; sur un téléphone ou un appareil
    photo c'est en pratique la prise de vue ;
  - `copy` : le jour où Copybot l'a copié.
- `allAfter` : âge toujours par la date de modification du fichier.
- `copiedAfter` :
  - n'exige aucun curseur et marche avec `resume.mode = none` ;
  - avec `deleteSource: true` sur la sortie principale, le délai s'applique ;
  - sans `deleteSource`, il le remplace (choix : `copiedAfter` vaut permission ; l'éditeur décoche et grise
    `deleteSource` pour éviter l'ambiguïté).
- `allAfter.untilResumePoint` (évolution du 2026-12-06, §6) : `true` par défaut avec reprise ; sans reprise,
  `allAfter` est accepté sans borne et `untilResumePoint: true` est refusé.
- Jours calendaires dans le fuseau du système (choix). Un fichier est assez vieux si sa date est strictement avant le
  début du jour `aujourd'hui − days`.

## 5. « Copiés après N jours » : la liste en attente

**Fichier** (choix) : `x.pending.tsv` à côté du pipeline et de `x.state.json`. Il est séparé pour que l'état reste
petit et lisible. Une ligne par fichier source :

```
<jour de copie AAAA-MM-JJ>\t<date de modification ISO>\t<emplacement source complet>
```

- L'emplacement complet (chemin, URI MTP ou distante, celui de `getSourceLocationDisplay` ou équivalent stable) évite
  les homonymes, que la clé de reprise date + nom ne distingue pas.
- Un an de photos fait environ 10 000 lignes et quelques centaines de Ko. Le fichier est lu une fois par run et écrit
  de façon atomique à la fin, comme l'état.

**Ajout pendant la copie :**
- Le moteur marque les éléments du run « suppression différée ». C'est une nouvelle marque de `WorkItem` dans l'API
  plugin 1.3 (ajout, mineure). Sa forme est au choix du constructeur.
- Une sortie qui connaît la marque, au moment exact où elle aurait supprimé la source, ne supprime pas : elle le
  signale (par exemple `workItem.deferSourceDeletion()`). Ce moment, c'est après une écriture vérifiée, ou sur un
  identique prouvé en `fullHash`, avec les mêmes conditions que `deleteSource` aujourd'hui.
- Le moteur ajoute alors la ligne, et une par compagnon COPY quand le groupe est accepté en entier (tout-ou-rien de
  `GroupWriter`).
- Une sortie tierce qui ne connaît pas la marque reçoit l'élément marqué « source gardée » (`isSourceKept`, contrat
  existant) : rien n'est supprimé ni ajouté. C'est sûr par défaut.
- Implémenté dans `file.write` et dans les sorties distantes (`RemoteWrite`).
- Seule la sortie principale compte. Les sorties secondaires ont déjà `isSourceKept`.
- **Déjà assez vieux à la copie** (`age = file`, vieille photo copiée aujourd'hui) : marqué et noté comme les autres,
  puis supprimé par la passe de fin de run du même run (choix, après relecture). Une seule voie, qui ne dépend ni du
  `deleteSource` propre à la sortie ni d'une sortie tierce.
- **Copie sur disque avant de supprimer** : une sortie qui voit la marque force les données sur disque avant de
  signaler, comme `SafeFileWriter` le fait aujourd'hui pour `deleteSource`. L'avertissement existant
  `write.warn.delete-without-read-back` s'applique aussi à `copiedAfter` quand `verify` n'est pas `readBack`.

**Passe de suppression**, à chaque run de copie après les copies (§6) :
- Une ligne correspond à un fichier listé si l'**emplacement**, la **date de modification** et la **taille** sont
  égales. La taille est notée sur la ligne en quatrième colonne. Une date décalée d'exactement une heure est acceptée
  à cause du changement d'heure, car les dates MTP sont lues en heure locale.
  - Sinon, c'est un autre fichier au même endroit (compteur d'appareil remis à zéro, photo retouchée) : la ligne est
    retirée **sans supprimer**.
- Pour chaque ligne assez vieille qui correspond, la source est supprimée (§6) et la ligne retirée.
- Une date de fichier à l'époque zéro (`Instant.EPOCH`, ce que MTP et le distant donnent aux fichiers sans date)
  compte comme « sans date ». Avec `age = file`, le fichier n'est jamais assez vieux et reste gardé. Avec
  `age = copy`, seule la date de copie compte.
- Une ligne dont l'emplacement n'est plus listé est retirée (fichier supprimé à la main, etc.). C'est fait seulement si
  le listage de ce run s'est terminé sans erreur et sous les mêmes entrées (choix). Si un listage échoue, on ne retire
  rien.
- **Échec de suppression** : la ligne reste, un avertissement est émis, et on réessaie au run suivant.
- Un élément listé qui est **aussi** recopié dans ce run (`--all`) garde sa ligne d'origine. Une nouvelle ligne n'est
  ajoutée que s'il n'y en a pas déjà une (choix : le jour de première copie compte).

**Désactivation** : le fichier reste et n'est plus lu. Réactivé, il est traité de nouveau. Ce qu'il contient a été
copié avec succès, donc rien d'inattendu.

## 6. « Ménage après N jours » et suppression commune

**Ménage**, à chaque run de copie après les copies :
- La limite est le curseur de copie **après** ce run, c'est-à-dire la valeur que `saveCursor` écrira. Elle est
  calculée avant la passe, puisque la passe tourne avant l'écriture du curseur.
- **Décision de Steven (2026-12-06)** : la limite est le curseur de copie **tel quel**, sans repère à part.
  - Il peut sauter : en reprise `destination` ou `stateThenDestination` vers le dernier dossier déjà présent sur le
    NAS (point automatique de la sonde), ou avec un `--from-date` / `--from-file` plus tardif.
  - Les fichiers ainsi dépassés sans être vus par la copie sont supprimés s'ils sont assez vieux : c'est voulu, car
    `allAfter` fait le ménage même de ce qui n'a pas été copié.
  - La borne sert seulement à ne pas toucher à ce que la copie n'a pas encore atteint dans l'ordre des dates. Par
    exemple, une carte jamais importée n'est pas vidée.
  - Le README et l'éditeur le disent.
- **Évolution (Steven, 2026-12-06, après livraison)** : la borne devient une option,
  `allAfter.untilResumePoint` (booléen), « seulement jusqu'au point de reprise ».
  - Défaut : `true` quand le pipeline a une reprise (comportement d'origine, pipelines existants inchangés).
  - `false` : pas de borne, tout élément listé assez vieux est supprimé, où qu'il soit par rapport au curseur.
  - Sans reprise (`resume` absent ou `mode = none`), `allAfter` est **accepté**, sans borne. `untilResumePoint: true`
    y est refusé au chargement (message lisible). Absent, il vaut `false`.
  - Tous les autres garde-fous restent : passe après les copies du run, ERROR (jumeaux compris), sans date ou
    `EPOCH`, entrées d'archive, cibles écrites dans le run, motifs propres et sorties écrivant dans une entrée,
    jamais en aperçu, après un échec de listage ou une annulation.
  - Plan : la prévision `ALL` suit la même règle (sans borne, tout élément assez vieux). L'éditeur montre l'option
    (cochée par défaut avec reprise, décochée et grisée sans reprise) et un avertissement quand elle est décochée :
    « y compris les fichiers que la copie n'a pas encore atteints ».
- Sont supprimés tous les éléments listés dont la clé est ≤ cette limite (si la borne est active) et dont la date est
  assez vieille, sauf :
  - les éléments en ERROR dans ce run ;
  - ceux sans clé, ou datés à l'époque zéro (`Instant.EPOCH`) ;
  - les entrées d'archive.
- **Sortie qui écrit dans une entrée** (tri sur place, cible sous le dossier source) : `allAfter` supprimerait les
  copies triées au run suivant. Il est refusé au chargement quand la racine fixe d'une sortie, c'est-à-dire la partie
  du motif avant la première `{`, est dans une racine d'entrée ou la contient. La comparaison se fait chemins locaux
  normalisés, et hôte + chemin pour le distant. MTP en entrée ne peut pas recevoir d'écriture : pas de refus.
- Les éléments ignorés, filtrés, sautés par la reprise ou compagnons READ/IGNORE sont supprimés aussi : c'est voulu.
- Aucun état : ce qui est supprimé n'est plus listé ensuite.

**Suppression commune aux deux réglages :**
- Le moteur supprime lui-même, sans passer par la sortie :
  - un élément local par `Files.deleteIfExists` ;
  - sinon par son `SourceDeleter` (MTP, entrée distante) ;
  - sans les deux, il est gardé silencieusement, comme aujourd'hui.
- La logique est extraite du `deleteSource` existant pour être partagée.
- Une source déjà disparue n'est pas une erreur.
- Une source qui est aussi la cible d'une écriture **de ce run** (même fichier) n'est jamais supprimée. Pour les
  éléments non écrits, c'est le refus au chargement ci-dessus qui protège.
- **Où** : dans `MainExecutor.execute`, après les copies et avant `endActions()`. En exécution directe
  (`runSinglePhase` : flux ou run sans reprise), à la fin de la phase, au même endroit relatif. Après un échec de
  listage, il n'y a ni ménage, ni retrait de lignes, ni curseur écrit.
- Le thread reste interruptible. Une annulation arrête la passe : ce qui est supprimé l'est, et les lignes de liste
  correspondantes sont retirées à l'écriture finale (choix : le fichier de liste est écrit même sur annulation pour
  rester exact).
- Aucune suppression ne se produit en préparation, en aperçu ou en analyse différée.
- La passe suit l'ordre des clés, en séquentiel (choix, simple ; MTP sérialise de toute façon).

## 7. Cas particuliers

- **Archives dépliées** : leurs entrées sont exclues des deux réglages.
  - Une archive n'est supprimée que si toutes ses entrées sont libérées dans le même run, sans état entre runs.
  - Les entrées ne reçoivent pas la marque différée et ne sont pas mises dans la liste. Elles gardent le comportement
    d'aujourd'hui : avec `deleteSource: true` sur la sortie, l'archive est supprimée quand toutes ses entrées sont
    libérées dans le run. Sans `deleteSource`, elles sont gardées.
  - Avertissement au chargement si un pipeline combine dépliage et `sourceCleanup`.
- **Changement de réglages**, tous sans risque :
  - changer `days` ou `age` relit simplement la liste autrement ;
  - activer `allAfter` supprime au run suivant tout ce qui est assez vieux et déjà passé par le curseur de copie : le
    plan l'affiche avant ;
  - désactiver l'un ou l'autre arrête les suppressions correspondantes.
- **Points manuels** (`--all`, `--from-date`, `--from-file`) : un point plus tardif que le curseur fait avancer le
  curseur de copie au-delà de fichiers non sélectionnés. Le curseur prend le maximum entre l'ancien et le dernier
  succès continu parmi les éléments sélectionnés (`ResumeResolver.nextCursor`). Ça déplace aussi la limite du ménage,
  ce qui est accepté (§6).
- **Sorties secondaires** : non concernées.
- **Clé de reprise** : c'est la date de **modification** + le nom, pas la prise de vue. Le README est à corriger au
  passage.

## 8. Plan, compte rendu, éditeur

- **Plan** (préparation et aperçu) : la liste est connue. La limite du ménage est **prévue** en supposant que tout le
  plan réussit, car la limite réelle dépend des statuts finaux. Les lignes concernées portent un statut secondaire :
  - « source supprimée à la fin (copiée il y a plus de N jours) » ;
  - « source supprimée à la fin (ménage, plus de N jours) ».
  - Un filtre « Sources à supprimer » et un compteur apparaissent dans le résumé, ainsi qu'un compteur dédié pour le
    ménage des fichiers **non copiés** (« N fichiers jamais copiés seront supprimés »).
  - Les éléments copiés pendant ce même run qui seront supprimés tout de suite (§5) sont déjà indiqués par
    `deleteSource`.
- **Exécution** : la ligne affiche « source supprimée ». `WorkItem.isDeleted()` existe et sera montré, y compris pour
  la suppression immédiate.
- **Compte rendu** (`RunReport`, actions de fin de run) :
  - compteurs « sources supprimées (copiés) », « sources supprimées (ménage) » et « échecs de suppression » ;
  - `ItemOutcome` inchangé.
- **Éditeur** : une section « Ménage de la source » au niveau du pipeline, avec deux cases et leurs champs :
  - « Supprimer les fichiers copiés après [N] jours, comptés depuis [la date du fichier | la copie] » ;
  - « Supprimer tout fichier de plus de [N] jours », avec un texte d'avertissement :
    « y compris les fichiers ignorés ou filtrés, jamais sauvegardés ».
  - Sous-case « Seulement jusqu'au point de reprise » (évolution §6) : cochée par défaut avec reprise, décochée et
    grisée sans reprise ; décochée, avertissement « y compris les fichiers que la copie n'a pas encore atteints ».
    Libellés en/fr/it.
- **README** : nouvelle section, correction de la clé de reprise.

## 9. Laissé au constructeur

- La forme de la marque « suppression différée » et du signal de la sortie.
- L'identifiant stable de l'emplacement source par entrée.
- Les noms des clés de messages.
- La disposition de l'éditeur.

Tests attendus :
- `copiedAfter`, sur dossier local, en deux runs avec une horloge injectée :
  - ajout de la ligne, puis suppression au bon jour ;
  - base `copy` ;
  - groupe avec compagnons COPY ;
  - échec de suppression ;
  - ligne d'un fichier disparu ;
  - listage en erreur sans retrait de ligne ;
  - annulation ;
  - sortie tierce sans support.
- `allAfter` :
  - bornée par le curseur de copie ;
  - n'atteint pas les éléments en ERROR ;
  - atteint les ignorés et filtrés.
- `allAfter` sans reprise : accepté, sans borne ; `untilResumePoint: true` sans reprise refusé.
- Plan et aperçu sans aucune suppression.
- YAML.
- `ResumeStateStore` inchangé.
