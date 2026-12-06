package com.copybot.engine.cleanup;

import com.copybot.exception.CopybotException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PendingDeletionsTest {

    private static final Instant T = Instant.parse("2026-11-01T10:00:00Z");

    @TempDir
    Path dir;

    @Test
    void roundTripsTabSeparatedLines() throws Exception {
        PendingEntry e = new PendingEntry(LocalDate.of(2026, 11, 2), T, 42, "/photos/été 2026/a b.jpg");
        PendingDeletions list = new PendingDeletions();
        list.add(e);
        assertTrue(list.isDirty());
        Path file = dir.resolve("x.pending.tsv");
        list.save(file);
        assertFalse(list.isDirty());
        assertEquals("2026-11-02\t2026-11-01T10:00:00Z\t42\t/photos/été 2026/a b.jpg\n",
                Files.readString(file, StandardCharsets.UTF_8));
        PendingDeletions back = PendingDeletions.load(file);
        assertEquals(List.of(e), back.entries());
        assertFalse(back.isDirty());
    }

    @Test
    void missingFileIsEmpty() {
        assertTrue(PendingDeletions.load(dir.resolve("none.pending.tsv")).entries().isEmpty());
    }

    @Test
    void invalidLineFailsWithLineNumber() throws Exception {
        Path file = dir.resolve("x.pending.tsv");
        Files.writeString(file, "2026-11-02\t2026-11-01T10:00:00Z\t42\t/a\nnot a line\n");
        CopybotException e = assertThrows(CopybotException.class, () -> PendingDeletions.load(file));
        assertTrue(e.getMessage().contains("2"), e.getMessage());
        assertTrue(e.getMessage().contains("x.pending.tsv"), e.getMessage());
    }

    @Test
    void emptyListDeletesFile() {
        Path file = dir.resolve("x.pending.tsv");
        PendingDeletions list = new PendingDeletions();
        PendingEntry e = new PendingEntry(LocalDate.of(2026, 11, 2), T, 1, "/a");
        list.add(e);
        list.save(file);
        assertTrue(Files.exists(file));
        list.remove(e);
        list.save(file);
        assertFalse(Files.exists(file));
    }

    @Test
    void addKeepsFirstCopyDay() {
        PendingDeletions list = new PendingDeletions();
        PendingEntry first = new PendingEntry(LocalDate.of(2026, 11, 2), T, 1, "/a");
        list.add(first);
        list.add(new PendingEntry(LocalDate.of(2026, 11, 20), T, 1, "/a"));
        assertEquals(List.of(first), list.entries());
    }

    @Test
    void forPipelineNamesSibling() {
        assertEquals(dir.resolve("sd.pending.tsv"), PendingDeletions.forPipeline(dir.resolve("sd.json")));
    }

    @Test
    void differentFileAtSameLocationDoesNotMatch() {
        PendingEntry e = new PendingEntry(LocalDate.of(2026, 11, 2), T, 42, "/a");
        assertTrue(e.matches(T, 42, "/a"));
        assertFalse(e.matches(T, 43, "/a"));
        assertFalse(e.matches(T.plusSeconds(7200), 42, "/a"));
        assertFalse(e.matches(T, 42, "/b"));
    }

    @Test
    void oneHourShiftMatches() {
        PendingEntry e = new PendingEntry(LocalDate.of(2026, 11, 2), T, 42, "/a");
        assertTrue(e.matches(T.plusSeconds(3600), 42, "/a"));
        assertTrue(e.matches(T.minusSeconds(3600), 42, "/a"));
        assertFalse(e.matches(T.plusSeconds(3601), 42, "/a"));
    }
}
