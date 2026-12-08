package com.copybot.engine.cleanup;

import com.copybot.plugin.api.action.SourceDeleter;
import com.copybot.plugin.api.action.WorkItem;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Optional;

/**
 * The deletion of a source, shared by the out step's {@code deleteSource} and the source cleanup (spec
 * delete-source-by-age §6): a local file by {@link Files#deleteIfExists}, otherwise through its
 * {@link SourceDeleter} (MTP, a remote input, an archive entry); without either, the source is kept.
 */
public final class SourceRemover {

    private SourceRemover() {
    }

    /**
     * @return true when the source is no longer there (deleted now, or already gone); false when it cannot be deleted
     * (no local file, no deleter): kept, silently
     * @throws IOException the source cannot be deleted
     */
    public static boolean delete(WorkItem item) throws IOException {
        if (item.isLocal()) {
            Files.deleteIfExists(item.getLocalLocation());
            return true;
        }
        Optional<SourceDeleter> deleter = item.getSourceDeleter();
        if (deleter.isPresent()) {
            deleter.get().delete();
            return true;
        }
        return false;
    }

    /** Whether {@link #delete} can delete this source: a local file, or a source with a deleter. */
    public static boolean canDelete(WorkItem item) {
        return item.isLocal() && item.getLocalLocation() != null || item.getSourceDeleter().isPresent();
    }
}
