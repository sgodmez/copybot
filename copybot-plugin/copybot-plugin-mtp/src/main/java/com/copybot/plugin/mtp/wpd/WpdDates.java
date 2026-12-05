package com.copybot.plugin.mtp.wpd;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** The dates WPD gives (spec mtp-input §5.1). */
final class WpdDates {

    /** The OLE date of 1970-01-01. */
    private static final double OLE_EPOCH = 25569.0;
    /** The FILETIME of 1970-01-01, in 100 ns since 1601-01-01. */
    private static final long FILETIME_EPOCH = 116444736000000000L;

    private WpdDates() {
    }

    /**
     * An OLE date (VT_DATE: days since 1899-12-30) is a wall time without zone, the device's own: read in
     * {@code zone}, as Copybot reads a camera's clock.
     */
    static Instant fromOleDate(double oleDate, ZoneId zone) {
        long millis = Math.round((oleDate - OLE_EPOCH) * 86_400_000.0);
        LocalDateTime wall = LocalDateTime.ofEpochSecond(Math.floorDiv(millis, 1000),
                (int) Math.floorMod(millis, 1000) * 1_000_000, ZoneOffset.UTC);
        return wall.atZone(zone).toInstant();
    }

    /** A FILETIME (VT_FILETIME: 100 ns since 1601-01-01 UTC). */
    static Instant fromFileTime(long fileTime) {
        long since1970 = fileTime - FILETIME_EPOCH;
        return Instant.ofEpochSecond(Math.floorDiv(since1970, 10_000_000L), Math.floorMod(since1970, 10_000_000L) * 100);
    }
}
