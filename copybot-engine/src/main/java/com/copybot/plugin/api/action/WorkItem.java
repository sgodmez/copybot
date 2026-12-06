package com.copybot.plugin.api.action;

import com.copybot.engine.resources.DiskTraffic;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

public class WorkItem {

    // TODO : add history with timing ?
    private String sourceLocationDisplay;
    private String nameDisplay;
    private URL sourceLocationUrl;
    private Supplier<InputStream> inputStreamSupplier;
    private Path sourceLocationPath;
    private boolean isLocal;
    private boolean isDeleted = false;
    private String outPattern; // the item's own out pattern (spec own-out-pattern §1), null: the pipeline's
    /** The local copy the content is read from (or made from), null: the source itself. */
    private Path contentPath;
    /** The folder the item was listed in, as the listing tells it (the parent of a local file). */
    private String listedFolder;
    private SourceDeleter sourceDeleter; // deletes a source that is not a local file, null: none
    private List<Companion> companions = List.of();
    private boolean sourceKept = false; // a secondary output's copy: no out step deletes the source
    private boolean sourceDeletionDeferred = false; // the engine deletes the source later: the out step only requests it
    /** Shared by the copies of an item: a request made on a copy reaches the item the engine holds. */
    private AtomicBoolean sourceDeletionRequested = new AtomicBoolean();
    private final WorkItemMetadata metadatas = new WorkItemMetadata();


    private WorkItem() {
    }

    /**
     * A copy for a dry run (spec pattern-helper §4): same source, its own metadata tables (the values, immutable,
     * are shared), so that changing the copy never changes this item.
     */
    public WorkItem copyForDryRun() {
        WorkItem copy = new WorkItem();
        copy.sourceLocationDisplay = sourceLocationDisplay;
        copy.nameDisplay = nameDisplay;
        copy.sourceLocationUrl = sourceLocationUrl;
        copy.inputStreamSupplier = inputStreamSupplier;
        copy.sourceLocationPath = sourceLocationPath;
        copy.isLocal = isLocal;
        copy.isDeleted = isDeleted;
        copy.outPattern = outPattern;
        copy.contentPath = contentPath;
        copy.listedFolder = listedFolder;
        copy.sourceDeleter = sourceDeleter;
        copy.companions = companions;
        copy.sourceKept = sourceKept;
        copy.sourceDeletionDeferred = sourceDeletionDeferred;
        copy.sourceDeletionRequested = sourceDeletionRequested;
        copy.metadatas.raw().putAll(metadatas.raw());
        copy.metadatas.display().putAll(metadatas.display());
        return copy;
    }

    /**
     * A copy of this item (as {@link #copyForDryRun()}) whose content is {@code content}, of {@code size} bytes: for a
     * process step that rewrites the file. The name and source are kept; this item is unchanged.
     * <p>
     * The copy may be kept until the end of the plan (with every other item of it) and its content may be opened
     * several times (the write, its comparison with an existing target, its verification): {@code content} must be
     * cheap to keep and to open again, and must not hold large buffers (a whole file in memory, per item, ends in an
     * {@link OutOfMemoryError} on a big card). Regenerate the content at each open, e.g. from this item's content,
     * and report a failure to do so as an {@link IOException} of the returned stream.
     */
    public WorkItem withContent(Supplier<InputStream> content, long size) {
        WorkItem copy = copyForDryRun();
        copy.inputStreamSupplier = content;
        copy.metadatas.setSize(size);
        return copy;
    }

    /**
     * A copy of this item (as {@link #copyForDryRun()}) whose content is read from {@code file}, a local copy of the
     * same content: for a step that buffers the file on a faster disk. The source is kept (its name, its location,
     * the out step deleting it); the steps after it hold the disk of {@code file}, no longer the source's. The file
     * is the step's own: it deletes it in {@link IAction#afterItem}, once the item is finished.
     */
    public WorkItem withContentFile(Path file) {
        WorkItem copy = copyForDryRun();
        copy.inputStreamSupplier = null;
        copy.contentPath = file;
        return copy;
    }

    /**
     * The local file the content is read from, whose disk the steps hold: the content file
     * ({@link #withContentFile}), else the local source; null for an item read from a URL.
     */
    public Path getContentLocation() {
        return contentPath != null ? contentPath : sourceLocationPath;
    }

    /**
     * The local file holding exactly the content, byte for byte: the content file ({@link #withContentFile}), else
     * the local source. Empty when the content comes from a stream: an item read from a URL, a remote item, or
     * content rewritten by {@link #withContent} (then {@link #getContentLocation()} may still name the file it is
     * made from). For a step handing the file to a tool that reads a path.
     */
    public Optional<Path> getContentFile() {
        return inputStreamSupplier == null ? Optional.ofNullable(getContentLocation()) : Optional.empty();
    }

    public WorkItem(URL sourceLocationUrl, Supplier<InputStream> inputStreamSupplier) {
        this.sourceLocationUrl = sourceLocationUrl;
        this.inputStreamSupplier = inputStreamSupplier;
        this.sourceLocationDisplay = sourceLocationUrl.toString();
        isLocal = false;
    }

    /**
     * An item that is not a local file (e.g. an entry of an archive): its content comes from {@code content}, the
     * name and the key metadata (size, {@link WorkItemMetadata#LAST_MODIFIED}) are set as for a file.
     *
     * @param listedFolder  the folder it is listed in (see {@link #getListedFolder()})
     * @param sourceDisplay where it comes from, as {@link #getSourceLocationDisplay()} shows it
     * @param deleter       deletes the source once copied, null: the source cannot be deleted
     */
    public static WorkItem remote(String name, String listedFolder, String sourceDisplay, long size,
                                  Instant lastModified, Supplier<InputStream> content, SourceDeleter deleter) {
        WorkItem item = new WorkItem();
        item.nameDisplay = name;
        item.sourceLocationDisplay = sourceDisplay;
        item.listedFolder = listedFolder;
        item.inputStreamSupplier = content;
        item.sourceDeleter = deleter;
        item.isLocal = false;
        item.metadatas.display().put("name", name);
        item.metadatas.setSize(size);
        item.metadatas.setTime(WorkItemMetadata.LAST_MODIFIED, lastModified);
        return item;
    }

    public WorkItem(Path path) throws IOException {
        this.sourceLocationPath = path;
        this.sourceLocationDisplay = path.getParent().toString();
        this.listedFolder = sourceLocationDisplay;
        this.nameDisplay = path.getFileName().toString();
        isLocal = true; // TODO : => ajouter l'info si local/file ou pas en metadata ?
    }

    public String getSourceLocationDisplay() {
        return sourceLocationDisplay;
    }

    /** The folder the item was listed in: the parent of a local file, what the action gives for a remote item. */
    public String getListedFolder() {
        return listedFolder;
    }

    /** Deletes the source of an item that is not a local file; empty for a file or a source that cannot be deleted. */
    public Optional<SourceDeleter> getSourceDeleter() {
        return Optional.ofNullable(sourceDeleter);
    }

    /** The files grouped with this item at the listing; unmodifiable, empty by default. */
    public List<Companion> getCompanions() {
        return companions;
    }

    /** A copy of this item (as {@link #copyForDryRun()}) with these companions; this item is unchanged. */
    public WorkItem withCompanions(List<Companion> companions) {
        WorkItem copy = copyForDryRun();
        copy.companions = List.copyOf(companions);
        return copy;
    }

    /** A copy of this item (as {@link #copyForDryRun()}) without companions; this item is unchanged. */
    public WorkItem withoutCompanions() {
        WorkItem copy = copyForDryRun();
        copy.companions = List.of();
        return copy;
    }

    /**
     * Whether the source of this item must be kept: set on the copy a secondary output receives (spec
     * secondary-outputs §5). An out action never deletes the source of such an item (see {@link IOutAction}).
     */
    public boolean isSourceKept() {
        return sourceKept;
    }

    /** A copy of this item (as {@link #copyForDryRun()}) marked source kept; this item is unchanged. */
    public WorkItem withSourceKept() {
        WorkItem copy = copyForDryRun();
        copy.sourceKept = true;
        copy.sourceDeletionDeferred = false; // a branch copy never asks for a deletion
        return copy;
    }

    /**
     * Whether the engine deletes the source of this item later (plugin API 1.3, "delete the source after N days"):
     * set by the engine on an item that is also {@link #isSourceKept() source kept}, so that an out action which
     * ignores this mark deletes nothing. An out action that knows it tests it before {@link #isSourceKept()}, and
     * where it would have deleted the source (written and verified, or identical proven) calls
     * {@link #requestSourceDeletion()} instead. Never copied by {@link #withSourceKept()}.
     */
    public boolean isSourceDeletionDeferred() {
        return sourceDeletionDeferred;
    }

    public void setSourceDeletionDeferred(boolean deferred) {
        this.sourceDeletionDeferred = deferred;
    }

    /** Tells the engine the source may now be deleted (see {@link #isSourceDeletionDeferred()}); seen on every copy.
     * A no-op unless this item is deferred: a secondary output's copy shares the flag and must not request. */
    public void requestSourceDeletion() {
        if (sourceDeletionDeferred) {
            sourceDeletionRequested.set(true);
        }
    }

    /** Whether an out action requested the deletion of the source, on this item or on a copy of it. */
    public boolean isSourceDeletionRequested() {
        return sourceDeletionRequested.get();
    }

    public String getNameDisplay() {
        return nameDisplay;
    }

    public InputStream openInputStream() throws IOException {
        if (inputStreamSupplier != null) {
            return inputStreamSupplier.get();
        }
        // counted on its disk: the gauges of a plan show the real throughput of each disk
        Path content = getContentLocation();
        return DiskTraffic.global().countReads(Files.newInputStream(content), content);
    }


    public WorkItemMetadata getMetadatas() {
        return metadatas;
    }

    public boolean isLocal() {
        return isLocal;
    }

    /** The local file of the item, null for an item read from a URL. */
    public Path getLocalLocation() {
        return sourceLocationPath;
    }

    /** The own out pattern of the item, empty: the out step's default applies (spec own-out-pattern §1). */
    public Optional<String> getOutPattern() {
        return Optional.ofNullable(outPattern);
    }

    /** @param pattern the own out pattern; null or blank: none */
    public void setOutPattern(String pattern) {
        this.outPattern = pattern == null || pattern.isBlank() ? null : pattern;
    }

    public boolean isDeleted() {
        return isDeleted;
    }

    public void setDeleted(boolean deleted) {
        isDeleted = deleted;
    }
}
