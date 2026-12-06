package com.copybot.engine.cleanup;

import com.copybot.engine.Plan;
import com.copybot.engine.listing.ArchiveSources;
import com.copybot.engine.pipeline.ItemStatus;
import com.copybot.engine.pipeline.OwnPatternRoots;
import com.copybot.engine.pipeline.SourceCleanupConfig;
import com.copybot.engine.pipeline.WorkItemExecution;
import com.copybot.engine.resume.ItemKey;
import com.copybot.plugin.api.action.Companion;
import com.copybot.plugin.api.action.CompanionRole;
import com.copybot.plugin.api.action.WorkItem;
import com.copybot.plugin.api.action.WorkItemMetadata;
import com.copybot.resources.ResourcesEngine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The source cleanup of one run (spec delete-source-by-age §5, §6): the deferred mark put on the item the main output
 * gets, the pending list, and the deletion pass at the end of a copy run. One per listing phase (a preparation, or a
 * run without one); its "today" is fixed when it is created.
 * <p>
 * Threads: {@link #mark} and {@link #handed} are called by the item tasks; everything else by the phase thread, once
 * no item task runs any more ({@link #commit} only takes the items whose outcome is final).
 */
public final class CleanupPass {

    /** An item the main output got with the deferred mark: its request is read once its outcome is final. */
    private record Handed(WorkItemExecution exec, WorkItem marked) {
    }

    private final SourceCleanupConfig config;
    private final Path pendingFile;
    private LocalDate today;
    private final ZoneId zone;
    private final Queue<Handed> handed = new ConcurrentLinkedQueue<>();
    /** The pending list, null when "copiedAfter" is off or the pipeline has no file. */
    private PendingDeletions pending;
    private int copiedDeleted;
    private int allDeleted;
    private int failed;
    /** The own out patterns of the run that write inside an input, read at each plan and pass. */
    private Supplier<OwnPatternRoots> ownRoots = () -> OwnPatternRoots.NONE;
    /** The main output deletes the source of each file it copies at once (deleteSource, without copiedAfter). */
    private boolean outputDeletesAtOnce;
    /** "allAfter" only up to the copy cursor (allAfter.untilResumePoint, effective); false: every listed item. */
    private boolean untilResumePoint = true;

    CleanupPass(SourceCleanupConfig config, Path pendingFile, LocalDate today, ZoneId zone) {
        this.config = config;
        this.pendingFile = pendingFile;
        this.today = today;
        this.zone = zone;
    }

    /**
     * @param pendingFile the pending list of the pipeline ({@link PendingDeletions#forPipeline}), null without a
     *                    pipeline file: "copiedAfter" then does nothing
     * @return the pass of this run, its "today" the current day of the system zone; null when the pipeline has no
     * source cleanup
     */
    public static CleanupPass of(SourceCleanupConfig config, Path pendingFile) {
        if (SourceCleanupConfig.active(config) == null) {
            return null;
        }
        ZoneId zone = ZoneId.systemDefault();
        return new CleanupPass(config, pendingFile, LocalDate.now(zone), zone);
    }

    /**
     * What the pass must know of the pipeline besides its block.
     *
     * @param ownRoots            the own out patterns of the run writing inside an input (read at each plan and
     *                            pass: a plan may change them): their files and every source under their roots are
     *                            kept
     * @param outputDeletesSource the main output has {@code "deleteSource": true}: without "copiedAfter" it deletes the
     *                            source of each file it copies at once, never planned by "allAfter"
     * @return this pass
     */
    public CleanupPass guard(Supplier<OwnPatternRoots> ownRoots, boolean outputDeletesSource) {
        this.ownRoots = ownRoots;
        this.outputDeletesAtOnce = outputDeletesSource && config.copiedAfter() == null;
        return this;
    }

    /**
     * Whether the copy cursor bounds "allAfter": the effective {@code allAfter.untilResumePoint} for the pipeline's
     * resume (spec delete-source-by-age §6). True (the default): only the items the cursor has passed, nothing
     * without a cursor. False: every listed item old enough, wherever it is from the cursor (the limit is ignored).
     *
     * @return this pass
     */
    public CleanupPass untilResumePoint(boolean bounded) {
        this.untilResumePoint = bounded;
        return this;
    }

    /** Whether "allAfter" runs with this limit: on, and unbounded or with a cursor. */
    private boolean allRuns(Optional<ItemKey> limit) {
        return config.allAfter() != null && (!untilResumePoint || limit.isPresent());
    }

    /** The key the items of "allAfter" must not pass: the limit, empty without bound. */
    private Optional<ItemKey> bound(Optional<ItemKey> limit) {
        return untilResumePoint ? limit : Optional.empty();
    }

    /**
     * Reads the pending list when "copiedAfter" is on (off, the file is left as it is, unread).
     *
     * @return this pass
     * @throws com.copybot.exception.CopybotException cleanup.pending.invalid
     */
    public CleanupPass load() {
        if (config.copiedAfter() != null && pendingFile != null) {
            pending = PendingDeletions.load(pendingFile);
        }
        return this;
    }

    /**
     * The copy starts (execute of a plan, possibly prepared on an earlier day): "today" is the current day again, the
     * copy day of the lines it adds and the day the ages count from.
     */
    public void copyStarts() {
        today = LocalDate.now(zone);
    }

    // ---- during the copy ----

    /**
     * The item the main output of this execution gets: a copy of its item marked source kept, with its companions
     * source kept too, then deferred: an output that knows the mark requests the deletion where it would have deleted
     * the source, a third-party one keeps everything. Null when the item is not marked, the output then getting the
     * item as it is: "copiedAfter" off, an entry of an archive, a source that cannot be deleted, an item already
     * source kept or deferred, or an item that is no longer the listed source (a process step made a new file of it).
     */
    public WorkItem mark(WorkItemExecution exec) {
        WorkItem item = exec.getWorkItem();
        if (pending == null || item.isSourceKept() || item.isSourceDeletionDeferred() || ArchiveSources.isEntry(item)
                || !SourceRemover.canDelete(item)
                || !CleanupRules.location(item).equals(CleanupRules.location(exec.getListedItem()))) {
            return null;
        }
        WorkItem marked = item.withSourceKept();
        if (!item.getCompanions().isEmpty()) {
            // a third-party output that writes the companions keeps their sources too; GroupWriter defers the COPY ones
            marked = marked.withCompanions(item.getCompanions().stream()
                    .map(c -> new Companion(c.item().withSourceKept(), c.role(), c.link(), c.suffix()))
                    .toList());
        }
        marked.setSourceDeletionDeferred(true);
        return marked;
    }

    /** The main output of this execution is about to get {@code marked} ({@link #mark}). */
    public void handed(WorkItemExecution exec, WorkItem marked) {
        handed.add(new Handed(exec, marked));
    }

    /**
     * Adds to the pending list the sources whose deletion the main output requested, for the items whose outcome is
     * final and good: written, or skipped by the output (a request then means identical, proven). Each one at most
     * once; the items not final yet (a cancelled run) are dropped: their sources are kept. When several executions
     * share a source (a process step forked it), every one of them must be written: the request is shared by the
     * copies of an item, it cannot tell which fork made it.
     *
     * @param all  every execution of the run
     * @param warn a warning of the run
     */
    public void commit(Collection<WorkItemExecution> all, Consumer<String> warn) {
        if (pending == null) {
            handed.clear();
            return;
        }
        if (handed.isEmpty()) {
            return;
        }
        Map<String, List<WorkItemExecution>> bySource = new HashMap<>();
        for (WorkItemExecution exec : all) {
            bySource.computeIfAbsent(CleanupRules.location(exec.getListedItem()), k -> new ArrayList<>()).add(exec);
        }
        Map<String, PendingEntry> byLocation = byLocation();
        Handed next;
        while ((next = handed.poll()) != null) {
            WorkItemExecution exec = next.exec();
            if (!copied(bySource.getOrDefault(CleanupRules.location(exec.getListedItem()), List.of(exec)))) {
                continue;
            }
            if (next.marked().isSourceDeletionRequested()) {
                add(exec.getListedItem(), exec.getListedModified(), exec.getListedSize(), byLocation, warn);
            }
            for (Companion companion : next.marked().getCompanions()) {
                if (companion.role() == CompanionRole.COPY && companion.item().isSourceDeletionRequested()) {
                    add(companion.item(), modified(companion.item()), companion.item().getMetadatas().getSize(),
                            byLocation, warn);
                }
            }
        }
    }

    /** Whether the main output wrote the source (or found it identical) for every execution of it. */
    private static boolean copied(List<WorkItemExecution> execs) {
        for (WorkItemExecution exec : execs) {
            if (exec.hasFailedFork()) {
                return false;
            }
            boolean written = exec.getStatus() == ItemStatus.DONE
                    && exec.getEnding() == WorkItemExecution.Ending.WRITTEN;
            boolean skipped = exec.getStatus() == ItemStatus.SKIPPED
                    && exec.getEnding() == WorkItemExecution.Ending.SKIPPED;
            if (!written && !(skipped && execs.size() == 1)) {
                return false;
            }
        }
        return true;
    }

    private void add(WorkItem source, Instant modified, Long size, Map<String, PendingEntry> byLocation,
                     Consumer<String> warn) {
        if (size == null) {
            return; // its identity cannot be checked later: kept
        }
        String location = CleanupRules.location(source);
        if (location.indexOf('\n') >= 0 || location.indexOf('\r') >= 0) {
            // a line of the list cannot hold it: kept
            warn.accept(ResourcesEngine.getString("cleanup.location.unsupported", location));
            return;
        }
        Instant date = modified == null ? Instant.EPOCH : modified;
        PendingEntry existing = byLocation.get(location);
        if (existing != null && existing.matches(date, size, location)) {
            return; // copied again (--all): the first copy day stays
        }
        if (existing != null) {
            pending.remove(existing); // another file took its place: this one counts from today
        }
        PendingEntry entry = new PendingEntry(today, date, size, location);
        pending.add(entry);
        byLocation.put(location, entry);
    }

    // ---- the plan ----

    /**
     * The preparation (spec delete-source-by-age §8), deletes and writes nothing:
     * <ul>
     *   <li>each listed item with an old enough line of the pending list that matches it is planned
     *       {@link WorkItemExecution.CleanupPlanned#COPIED};</li>
     *   <li>then, with "allAfter", each other listed item that pass would delete were the cursor at {@code limit} is
     *       planned {@link WorkItemExecution.CleanupPlanned#ALL} (without {@link #untilResumePoint}: whatever the
     *       limit).</li>
     * </ul>
     *
     * @param limit the copy cursor forecast as if the whole plan succeeded; empty without any cursor
     */
    public void plan(Collection<WorkItemExecution> all, Optional<ItemKey> limit) {
        planCopied(all);
        planAll(all, limit);
    }

    /**
     * The resume point of a prepared plan was applied again (a manual point, an item ignored or brought back, the
     * destination checked again): the {@link WorkItemExecution.CleanupPlanned#ALL} marks are computed again for the
     * new forecast limit; the {@link WorkItemExecution.CleanupPlanned#COPIED} ones do not depend on it.
     */
    public void replanAll(Collection<WorkItemExecution> all, Optional<ItemKey> limit) {
        for (WorkItemExecution exec : all) {
            if (exec.getCleanupPlanned() == WorkItemExecution.CleanupPlanned.ALL) {
                exec.setCleanupPlanned(WorkItemExecution.CleanupPlanned.NONE);
            }
        }
        planAll(all, limit);
    }

    private void planAll(Collection<WorkItemExecution> all, Optional<ItemKey> limit) {
        if (!allRuns(limit)) {
            return;
        }
        OwnPatternRoots roots = ownRoots.get();
        Set<String> failed = failedLocations(all, roots);
        for (WorkItemExecution exec : all) {
            if (exec.isFork() || exec.getCleanupPlanned() != WorkItemExecution.CleanupPlanned.NONE
                    || !passed(exec, bound(limit), failed)
                    || outputDeletesAtOnce && Plan.Counts.isSelected(exec.getStatus())) {
                continue; // a file the output copies with deleteSource: deleted at once, by its output
            }
            WorkItem listed = exec.getListedItem();
            boolean planned = allDeletable(listed, key(exec).orElseThrow().date(), roots);
            for (Companion companion : listed.getCompanions()) {
                planned |= !failed.contains(CleanupRules.location(companion.item()))
                        && allDeletable(companion.item(), modified(companion.item()), roots);
            }
            if (planned) {
                exec.setCleanupPlanned(WorkItemExecution.CleanupPlanned.ALL);
            }
        }
    }

    /**
     * Whether "allAfter" can delete this source, dated so: old enough, not an archive entry, deletable, not under the
     * root of an own pattern written inside an input.
     */
    private boolean allDeletable(WorkItem source, Instant date, OwnPatternRoots roots) {
        return !ArchiveSources.isEntry(source) && allOldEnough(date) && SourceRemover.canDelete(source)
                && !roots.covers(CleanupRules.location(source));
    }

    private void planCopied(Collection<WorkItemExecution> all) {
        if (pending == null) {
            return;
        }
        Map<String, PendingEntry> byLocation = byLocation();
        Set<String> failed = failedLocations(all, ownRoots.get());
        for (WorkItemExecution exec : all) {
            WorkItem listed = exec.getListedItem();
            if (exec.isFork() || failed.contains(CleanupRules.location(listed))) {
                continue;
            }
            boolean planned = deletable(byLocation, listed, exec.getListedModified(), exec.getListedSize());
            for (Companion companion : listed.getCompanions()) {
                planned |= !failed.contains(CleanupRules.location(companion.item()))
                        && deletable(byLocation, companion.item(), modified(companion.item()),
                        companion.item().getMetadatas().getSize());
            }
            if (planned) {
                exec.setCleanupPlanned(WorkItemExecution.CleanupPlanned.COPIED);
            }
        }
    }

    private boolean deletable(Map<String, PendingEntry> byLocation, WorkItem source, Instant modified, Long size) {
        String location = CleanupRules.location(source);
        PendingEntry entry = byLocation.get(location);
        return entry != null && size != null && !ArchiveSources.isEntry(source)
                && entry.matches(modified == null ? Instant.EPOCH : modified, size, location) && oldEnough(entry);
    }

    // ---- the pass ----

    /**
     * The deletion pass, at the end of a copy run, after {@link #commit}: never in a preparation, a dry run, an
     * analysis, nor after a listing failure (the caller's checks). The listed items in the order of their keys, each
     * with its companions:
     * <ul>
     *   <li>a line of the list that matches the source and is old enough: the source is deleted and the line removed;
     *       a deletion that fails keeps the line, with a warning;</li>
     *   <li>a line whose source is listed but does not match (another file at the same place): removed, nothing
     *       deleted;</li>
     *   <li>a line whose source is not listed any more but whose folder is (its location before the last '/' or '\'
     *       is the one of a listed source): removed, once every listed item was seen; a line of a folder or device
     *       not listed in this run stays.</li>
     * </ul>
     * Never deleted, by either setting: a source in error in this run by any of its executions (or with a failed
     * fork, {@link #failedLocations}), its line kept; a source that is also the target of a write of this
     * run, an entry of an archive, a local file changed since its listing.
     * <p>
     * Then "allAfter" ({@link #runAll}), on the same listed items: every one the copy cursor has passed (any, without
     * {@link #untilResumePoint}) and old enough.
     *
     * @param all            every execution of the run
     * @param writtenTargets where this run wrote (main and secondary outputs)
     * @param limit          the copy cursor after this run: the value the run end writes (computed once by the
     *                       caller), else the one read from the state file; empty without any: no "allAfter";
     *                       ignored without {@link #untilResumePoint}
     * @param stopped        a cancel of the run: checked between two items
     * @param warn           a warning of the run
     * @throws InterruptedException the run is cancelled, or its thread interrupted: what is deleted stays deleted, the
     *                              lines of the deleted sources are removed, the caller still writes the list
     */
    public void run(Collection<WorkItemExecution> all, Collection<Path> writtenTargets, Optional<ItemKey> limit,
                    BooleanSupplier stopped, Consumer<String> warn) throws InterruptedException {
        List<WorkItemExecution> listed = listedInKeyOrder(all);
        WrittenTargets written = new WrittenTargets(writtenTargets);
        Set<String> deleted = new HashSet<>();
        OwnPatternRoots roots = ownRoots.get();
        Set<String> failed = failedLocations(all, roots);
        runCopied(listed, failed, written, deleted, stopped, warn);
        if (allRuns(limit)) {
            runAll(all, listed, bound(limit), failed, roots, written, deleted, stopped, warn);
        }
    }

    private void runCopied(List<WorkItemExecution> listed, Set<String> failed, WrittenTargets written,
                           Set<String> deleted, BooleanSupplier stopped, Consumer<String> warn)
            throws InterruptedException {
        if (pending == null) {
            return;
        }
        Map<String, PendingEntry> byLocation = byLocation();
        Set<String> seen = new HashSet<>();
        for (WorkItemExecution exec : listed) {
            checkStopped(stopped);
            WorkItem source = exec.getListedItem();
            if (visit(failed, source, exec.getListedModified(), exec.getListedSize(), byLocation, seen, written,
                    warn)) {
                exec.setSourceDeletedByCleanup();
                deleted.add(CleanupRules.location(source));
            }
            for (Companion companion : source.getCompanions()) {
                if (visit(failed, companion.item(), modified(companion.item()),
                        companion.item().getMetadatas().getSize(), byLocation, seen, written, warn)) {
                    deleted.add(CleanupRules.location(companion.item()));
                }
            }
        }
        Set<String> listedParents = new HashSet<>();
        seen.forEach(location -> listedParents.add(parent(location)));
        for (PendingEntry entry : pending.entries()) {
            if (!seen.contains(entry.location()) && listedParents.contains(parent(entry.location()))) {
                // no longer listed in a folder this run listed: deleted by hand. A line of a folder (or device) this
                // run did not list stays: the same inputs may list it again
                pending.remove(entry);
            }
        }
    }

    /**
     * "allAfter" (spec delete-source-by-age §6): each listed item whose key is at most {@code bound} (any key
     * without bound), with its
     * companions (ignored, filtered, skipped by the resume point: all of them), whose date is older than N days.
     * Never: an item in error in this run (or with a failed fork), an item with an own pattern written inside an
     * input, a source under the root of such a pattern (possibly its copy), an item without key, a source without date
     * ({@link Instant#EPOCH}), an entry of an archive, a source already deleted (by its output, or by "copiedAfter" in
     * this pass), the target of a write of this run, a local file changed since its listing. A deleted source loses
     * its line in the pending list.
     */
    private void runAll(Collection<WorkItemExecution> all, List<WorkItemExecution> listed, Optional<ItemKey> bound,
                        Set<String> failed, OwnPatternRoots roots, WrittenTargets written, Set<String> deleted,
                        BooleanSupplier stopped, Consumer<String> warn) throws InterruptedException {
        deleted.addAll(deletedByOutputs(all));
        for (WorkItemExecution exec : listed) {
            checkStopped(stopped);
            if (!passed(exec, bound, failed)) {
                continue;
            }
            WorkItem source = exec.getListedItem();
            if (!roots.covers(CleanupRules.location(source))
                    && deleteOld(source, key(exec).orElseThrow().date(), exec.getListedModified(),
                    exec.getListedSize(), written, deleted, warn)) {
                exec.setSourceDeletedByCleanup();
            }
            for (Companion companion : source.getCompanions()) {
                if (failed.contains(CleanupRules.location(companion.item()))
                        || roots.covers(CleanupRules.location(companion.item()))) {
                    continue;
                }
                Instant modified = modified(companion.item());
                deleteOld(companion.item(), modified, modified, companion.item().getMetadatas().getSize(), written,
                        deleted, warn);
            }
        }
    }

    /**
     * Whether the copy cursor at {@code bound} passed this listed item (without bound: any item with a key), its
     * source not in error in this run (by any execution of it: two inputs may list the same file). An item without
     * key has no date: never.
     */
    private static boolean passed(WorkItemExecution exec, Optional<ItemKey> bound, Set<String> failed) {
        if (failed.contains(CleanupRules.location(exec.getListedItem()))) {
            return false;
        }
        Optional<ItemKey> key = key(exec);
        return key.isPresent() && (bound.isEmpty() || key.get().compareTo(bound.get()) <= 0);
    }

    /**
     * {@link #keptLocations}, and the sources of the executions whose own pattern writes inside an input (treated as
     * in error by the cleanup), with their companions.
     */
    private static Set<String> failedLocations(Collection<WorkItemExecution> all, OwnPatternRoots roots) {
        Set<String> failed = keptLocations(all);
        for (WorkItemExecution exec : all) {
            if (roots.isInsideInput(exec.getWorkItem().getOutPattern().orElse(null))
                    || roots.isInsideInput(exec.getListedItem().getOutPattern().orElse(null))) {
                WorkItem listed = exec.getListedItem();
                failed.add(CleanupRules.location(listed));
                listed.getCompanions().forEach(c -> failed.add(CleanupRules.location(c.item())));
            }
        }
        return failed;
    }

    /**
     * The sources of the executions in error in this run, or with a failed fork, by location, with their companions:
     * never deleted, whichever execution of the same source is visited. The views use it to tell a planned deletion
     * from one an error cancelled (a twin or a fork in error keeps the source too).
     */
    public static Set<String> keptLocations(Collection<WorkItemExecution> all) {
        Set<String> failed = new HashSet<>();
        for (WorkItemExecution exec : all) {
            if (exec.getStatus() == ItemStatus.ERROR || exec.hasFailedFork()) {
                WorkItem listed = exec.getListedItem();
                failed.add(CleanupRules.location(listed));
                listed.getCompanions().forEach(c -> failed.add(CleanupRules.location(c.item())));
            }
        }
        return failed;
    }

    /**
     * The sources an output deleted in this run ({@code deleteSource}), by location. A step may have replaced the
     * item: its listed source is counted too (in doubt, kept).
     */
    private static Set<String> deletedByOutputs(Collection<WorkItemExecution> all) {
        Set<String> gone = new HashSet<>();
        for (WorkItemExecution exec : all) {
            WorkItem item = exec.getWorkItem();
            if (item.isDeleted()) {
                gone.add(CleanupRules.location(item));
                gone.add(CleanupRules.location(exec.getListedItem()));
            }
            for (Companion companion : item.getCompanions()) {
                if (companion.item().isDeleted()) {
                    gone.add(CleanupRules.location(companion.item()));
                }
            }
        }
        return gone;
    }

    /**
     * @param date     the date its age counts from (the key's for a listed item)
     * @param modified its modification date when listed, null when unknown
     * @return true when the source was deleted
     */
    private boolean deleteOld(WorkItem source, Instant date, Instant modified, Long size, WrittenTargets written,
                              Set<String> deleted, Consumer<String> warn) {
        String location = CleanupRules.location(source);
        // without a listed date (null or EPOCH) its age is unknown and a local file cannot be checked unchanged
        // before the deletion: never deleted
        if (deleted.contains(location) || ArchiveSources.isEntry(source) || !allOldEnough(date)
                || modified == null || Instant.EPOCH.equals(modified)) {
            return false;
        }
        try {
            if (source.isLocal()) {
                Path file = source.getLocalLocation();
                if (written.contains(file)) {
                    return false; // also the target of a write of this run: the only copy
                }
                BasicFileAttributes now;
                try {
                    now = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (NoSuchFileException e) {
                    deleted.add(location);
                    removeLine(location); // gone since its listing: nothing to delete
                    return false;
                }
                if (size != null && size != now.size()
                        || !PendingEntry.sameDate(modified, now.lastModifiedTime().toInstant())) {
                    return false; // changed since its listing: seen again next run
                }
            }
            if (!SourceRemover.delete(source)) {
                return false; // no local file, no deleter: kept silently
            }
            deleted.add(location);
            removeLine(location);
            allDeleted++;
            return true;
        } catch (IOException | RuntimeException e) {
            failed++;
            String cause = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
            warn.accept(ResourcesEngine.getString("cleanup.delete.failed", location, cause));
            return false;
        }
    }

    /** Removes the line of the pending list at this location, if any. */
    private void removeLine(String location) {
        if (pending == null) {
            return;
        }
        for (PendingEntry entry : pending.entries()) {
            if (entry.location().equals(location)) {
                pending.remove(entry);
            }
        }
    }

    private boolean allOldEnough(Instant date) {
        return CleanupRules.isOldEnough(date, config.allAfter().days(), today, zone);
    }

    private static void checkStopped(BooleanSupplier stopped) throws InterruptedException {
        if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("cleanup pass stopped");
        }
    }

    /** The key of a listed item: frozen by the resume ordering, else its listed source's. */
    private static Optional<ItemKey> key(WorkItemExecution exec) {
        return exec.getResumeKey().or(() -> ItemKey.of(exec.getListedItem()));
    }

    /** The location before its last '/' or '\' (its folder); the whole location without either. */
    static String parent(String location) {
        int cut = Math.max(location.lastIndexOf('/'), location.lastIndexOf('\\'));
        return cut < 0 ? location : location.substring(0, cut);
    }

    /** @return true when the source was deleted */
    private boolean visit(Set<String> inError, WorkItem source, Instant modified, Long size,
                          Map<String, PendingEntry> byLocation, Set<String> seen, WrittenTargets written,
                          Consumer<String> warn) {
        String location = CleanupRules.location(source);
        seen.add(location);
        PendingEntry entry = byLocation.get(location);
        if (entry == null) {
            return false;
        }
        if (size == null || !entry.matches(modified == null ? Instant.EPOCH : modified, size, location)) {
            pending.remove(entry); // another file at the same place: never deleted
            byLocation.remove(location);
            return false;
        }
        if (inError.contains(location) || ArchiveSources.isEntry(source) || !oldEnough(entry)) {
            return false; // in error in this run (by any of its executions): kept, with its line
        }
        try {
            if (source.isLocal()) {
                Path file = source.getLocalLocation();
                if (written.contains(file)) {
                    return false; // also the target of a write of this run: the only copy
                }
                BasicFileAttributes now;
                try {
                    now = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (NoSuchFileException e) {
                    pending.remove(entry); // gone since its listing: nothing to delete
                    byLocation.remove(location);
                    return false;
                }
                if (!entry.matches(now.lastModifiedTime().toInstant(), now.size(), location)) {
                    return false; // changed since its listing: seen again next run
                }
            }
            if (!SourceRemover.delete(source)) {
                return false; // no local file, no deleter: kept silently, with its line
            }
            pending.remove(entry);
            byLocation.remove(location);
            copiedDeleted++;
            return true;
        } catch (IOException | RuntimeException e) {
            failed++; // the line stays: tried again next run
            String cause = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
            warn.accept(ResourcesEngine.getString("cleanup.delete.failed", location, cause));
            return false;
        }
    }

    /** The listed items (not the forks), by their key; the ones without key last. */
    private static List<WorkItemExecution> listedInKeyOrder(Collection<WorkItemExecution> all) {
        List<Map.Entry<ItemKey, WorkItemExecution>> keyed = new ArrayList<>();
        List<WorkItemExecution> keyless = new ArrayList<>();
        for (WorkItemExecution exec : all) {
            if (exec.isFork()) {
                continue;
            }
            Optional<ItemKey> key = key(exec);
            if (key.isPresent()) {
                keyed.add(Map.entry(key.get(), exec));
            } else {
                keyless.add(exec);
            }
        }
        keyed.sort(Map.Entry.comparingByKey());
        List<WorkItemExecution> ordered = new ArrayList<>(keyed.stream().map(Map.Entry::getValue).toList());
        ordered.addAll(keyless);
        return ordered;
    }

    // ---- the end of the run ----

    public CleanupCounts counts() {
        return new CleanupCounts(copiedDeleted, allDeleted, failed);
    }

    /**
     * Writes the pending list when it changed.
     *
     * @throws com.copybot.exception.CopybotException cleanup.pending.write-error
     */
    public void save() {
        if (pending != null && pending.isDirty()) {
            pending.save(pendingFile);
        }
    }

    // ---- shared ----

    private boolean oldEnough(PendingEntry entry) {
        SourceCleanupConfig.CopiedAfter rule = config.copiedAfter();
        return switch (rule.effectiveAge()) {
            case FILE -> CleanupRules.isOldEnough(entry.modified(), rule.days(), today, zone);
            case COPY -> CleanupRules.isOldEnough(entry.copied(), rule.days(), today);
        };
    }

    private Map<String, PendingEntry> byLocation() {
        Map<String, PendingEntry> byLocation = new HashMap<>();
        for (PendingEntry entry : pending.entries()) {
            byLocation.putIfAbsent(entry.location(), entry);
        }
        return byLocation;
    }

    private static Instant modified(WorkItem item) {
        return item.getMetadatas().getTime(WorkItemMetadata.LAST_MODIFIED).orElse(null);
    }

    /** The targets written by this run, compared with a source as the same file (a case-insensitive disk too). */
    private static final class WrittenTargets {
        private final Map<String, List<Path>> byName = new HashMap<>();

        WrittenTargets(Collection<Path> targets) {
            for (Path target : targets) {
                if (target != null && target.getFileName() != null) {
                    byName.computeIfAbsent(key(target), k -> new ArrayList<>()).add(target);
                }
            }
        }

        boolean contains(Path source) {
            if (source.getFileName() == null) {
                return false;
            }
            for (Path target : byName.getOrDefault(key(source), List.of())) {
                try {
                    if (Files.isSameFile(source, target)) {
                        return true;
                    }
                } catch (NoSuchFileException e) {
                    // one of them is gone: not the same file
                } catch (IOException e) {
                    return true; // in doubt, kept
                }
            }
            return false;
        }

        private static String key(Path path) {
            return path.getFileName().toString().toLowerCase(Locale.ROOT);
        }
    }
}
