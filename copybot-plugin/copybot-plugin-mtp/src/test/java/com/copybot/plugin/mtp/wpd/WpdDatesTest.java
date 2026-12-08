package com.copybot.plugin.mtp.wpd;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

/** The dates WPD gives (spec mtp-input §5.1): an OLE date is the device's wall time, a FILETIME is UTC. */
public class WpdDatesTest {

    @Test
    public void oleDateIsLocalWallTime() {
        // IMG_20260913_172726.jpg of the phone of the tests: modified 2026-09-13 17:27:29, Paris summer time
        assertEquals(Instant.parse("2026-09-13T15:27:29Z"),
                WpdDates.fromOleDate(46278.72741898148, ZoneId.of("Europe/Paris")));
        assertEquals(Instant.EPOCH, WpdDates.fromOleDate(25569.0, ZoneOffset.UTC));
    }

    @Test
    public void fileTime() {
        assertEquals(Instant.EPOCH, WpdDates.fromFileTime(116444736000000000L));
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"),
                WpdDates.fromFileTime(116444736000000000L + Instant.parse("2026-01-01T00:00:00Z").getEpochSecond() * 10_000_000L));
    }
}
