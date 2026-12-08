package com.copybot.engine.cleanup;

import com.copybot.plugin.api.action.WorkItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

class CleanupRulesTest {

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 6);

    @Test
    void epochIsNeverOldEnough() {
        assertFalse(CleanupRules.isOldEnough(Instant.EPOCH, 1, TODAY, PARIS));
        assertFalse(CleanupRules.isOldEnough((Instant) null, 1, TODAY, PARIS));
    }

    @Test
    void isOldEnoughUsesCalendarDays() {
        Instant old = LocalDateTime.of(2026, 11, 5, 23, 59).atZone(PARIS).toInstant();
        Instant notYet = LocalDateTime.of(2026, 11, 6, 0, 0).atZone(PARIS).toInstant();
        assertTrue(CleanupRules.isOldEnough(old, 30, TODAY, PARIS));
        assertFalse(CleanupRules.isOldEnough(notYet, 30, TODAY, PARIS));
    }

    @Test
    void copyDayOldEnough() {
        assertTrue(CleanupRules.isOldEnough(LocalDate.of(2026, 11, 5), 30, TODAY));
        assertFalse(CleanupRules.isOldEnough(LocalDate.of(2026, 11, 6), 30, TODAY));
    }

    @Test
    void locationOfLocalFileIsNormalizedAbsolutePath(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("a.txt"), "x");
        WorkItem item = new WorkItem(dir.resolve("sub").resolve("..").resolve("a.txt"));
        assertEquals(file.toAbsolutePath().normalize().toString(), CleanupRules.location(item));
    }

    @Test
    void locationOfRemoteItemIsItsDisplay() {
        WorkItem item = WorkItem.remote("a.jpg", "mtp://Phone/DCIM", "mtp://Phone/DCIM/a.jpg", 1,
                Instant.EPOCH, null, null);
        assertEquals("mtp://Phone/DCIM/a.jpg", CleanupRules.location(item));
    }
}
