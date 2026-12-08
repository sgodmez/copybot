package com.copybot.engine.cleanup;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

/**
 * A source file copied and waiting for its age (spec delete-source-by-age section 5).
 *
 * @param copied   the day of the first copy
 * @param modified the modification date of the source when it was copied, {@link Instant#EPOCH} when unknown
 * @param size     the size of the source in bytes
 * @param location the stable identifier of the source, see {@link CleanupRules#location}
 */
public record PendingEntry(LocalDate copied, Instant modified, long size, String location) {

    private static final Duration SHIFT = Duration.ofHours(1);

    /**
     * Whether a listed file is the one of this entry: same location and size, and a modification date equal or
     * shifted by exactly one hour (the daylight saving time shift of some file systems). Any other difference means
     * another file that took the place of the first one.
     */
    public boolean matches(Instant otherModified, long otherSize, String otherLocation) {
        if (size != otherSize || !location.equals(otherLocation)) {
            return false;
        }
        return sameDate(modified, otherModified);
    }

    /** Whether two modification dates are the same file's: equal, or shifted by exactly one hour. */
    static boolean sameDate(Instant modified, Instant otherModified) {
        Duration gap = Duration.between(modified, otherModified).abs();
        return gap.isZero() || gap.equals(SHIFT);
    }
}
