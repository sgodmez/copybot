package com.copybot.engine.cleanup;

import com.copybot.exception.CopybotException;
import com.copybot.utils.AtomicFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * The sources copied and waiting for their age, kept next to the pipeline in {@code x.pending.tsv}: one line per
 * file, {@code copyDay<TAB>modified<TAB>size<TAB>location}, the location last.
 */
public final class PendingDeletions {

    private static final String SUFFIX = ".pending.tsv";

    private final List<PendingEntry> entries = new ArrayList<>();
    private boolean dirty;

    /** {@code dir/sd-to-nas.json} -> {@code dir/sd-to-nas.pending.tsv}. */
    public static Path forPipeline(Path pipeline) {
        String fileName = pipeline.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        String baseName = dot > 0 ? fileName.substring(0, dot) : fileName;
        return pipeline.resolveSibling(baseName + SUFFIX);
    }

    /**
     * @return the list of the file, empty when it does not exist
     * @throws CopybotException cleanup.pending.invalid, with the line number: an unreadable line is never skipped,
     *                          the list would forget a file to delete
     */
    public static PendingDeletions load(Path file) {
        PendingDeletions list = new PendingDeletions();
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return list;
        } catch (IOException e) { // includes a content that is not UTF-8
            throw CopybotException.ofResource(e, "cleanup.pending.invalid", file.toAbsolutePath(), 0);
        }
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).isEmpty()) {
                continue;
            }
            try {
                String[] parts = lines.get(i).split("\t", 4);
                if (parts.length != 4 || parts[3].isEmpty()) {
                    throw new IllegalArgumentException("4 fields expected");
                }
                list.entries.add(new PendingEntry(LocalDate.parse(parts[0]), Instant.parse(parts[1]),
                        Long.parseLong(parts[2]), parts[3]));
            } catch (IllegalArgumentException | DateTimeParseException e) {
                throw CopybotException.ofResource(e, "cleanup.pending.invalid", file.toAbsolutePath(), i + 1);
            }
        }
        return list;
    }

    public List<PendingEntry> entries() {
        return List.copyOf(entries);
    }

    /** Adds the entry unless one of the same location exists: the first copy day stays. */
    public void add(PendingEntry entry) {
        if (entries.stream().noneMatch(e -> e.location().equals(entry.location()))) {
            entries.add(entry);
            dirty = true;
        }
    }

    public void remove(PendingEntry entry) {
        if (entries.remove(entry)) {
            dirty = true;
        }
    }

    public boolean isDirty() {
        return dirty;
    }

    /**
     * Writes the list atomically ({@link AtomicFiles}); an empty list deletes the file.
     *
     * @throws CopybotException cleanup.pending.write-error, the file left as it was
     */
    public void save(Path file) {
        try {
            if (entries.isEmpty()) {
                Files.deleteIfExists(file);
            } else {
                StringBuilder text = new StringBuilder();
                for (PendingEntry e : entries) {
                    text.append(e.copied()).append('\t').append(e.modified()).append('\t').append(e.size())
                            .append('\t').append(e.location()).append('\n');
                }
                AtomicFiles.write(file, text.toString());
            }
            dirty = false;
        } catch (IOException e) {
            throw CopybotException.ofResource(e, "cleanup.pending.write-error", file.toAbsolutePath());
        }
    }
}
