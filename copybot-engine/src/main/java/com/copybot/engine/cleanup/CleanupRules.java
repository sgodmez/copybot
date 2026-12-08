package com.copybot.engine.cleanup;

import com.copybot.plugin.api.action.WorkItem;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/** The pure rules of the source cleanup: the age in calendar days and the identity of a source. */
public final class CleanupRules {

    private CleanupRules() {
    }

    /**
     * Age of a file by its date: old enough when it is before the start of the day {@code days} days before today.
     *
     * @return false for null or {@link Instant#EPOCH} (no date)
     */
    public static boolean isOldEnough(Instant date, int days, LocalDate today, ZoneId zone) {
        if (date == null || Instant.EPOCH.equals(date)) {
            return false;
        }
        return date.isBefore(today.minusDays(days).atStartOfDay(zone).toInstant());
    }

    /** Age of a copy by its day: old enough when copied before {@code today - days}. */
    public static boolean isOldEnough(LocalDate copied, int days, LocalDate today) {
        return copied.isBefore(today.minusDays(days));
    }

    /**
     * The identifier of the source in the pending list: the normalized absolute path of a local file, otherwise
     * {@link WorkItem#getSourceLocationDisplay()}. For the remote items it is stable from a run to the next and
     * unique per file: the MTP action builds it as {@code mtp://<device name>/<folders>/<file>} and the remote
     * actions as {@code <protocol>://<host>/<path>}, both from the listed path, never from a session value. Limits:
     * two devices of the same name, or two remote accounts of one host, share the identifier space.
     */
    public static String location(WorkItem item) {
        Path local = item.getLocalLocation();
        if (local != null) {
            return local.toAbsolutePath().normalize().toString();
        }
        return item.getSourceLocationDisplay();
    }
}
