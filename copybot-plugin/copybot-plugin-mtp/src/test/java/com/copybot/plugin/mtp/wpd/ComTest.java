package com.copybot.plugin.mtp.wpd;

import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static org.junit.jupiter.api.Assertions.*;

/** The native layouts of the COM helpers. */
public class ComTest {

    @Test
    public void guidLayout() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment guid = Com.guid(arena, "0af10cec-2ecd-4b92-9581-34f6ae0637f3");
            byte[] expected = {(byte) 0xec, 0x0c, (byte) 0xf1, 0x0a, (byte) 0xcd, 0x2e, (byte) 0x92, 0x4b,
                    (byte) 0x95, (byte) 0x81, 0x34, (byte) 0xf6, (byte) 0xae, 0x06, 0x37, (byte) 0xf3};
            assertArrayEquals(expected, guid.toArray(ValueLayout.JAVA_BYTE));
        }
    }

    @Test
    public void guidTextRoundTrip() {
        try (Arena arena = Arena.ofConfined()) {
            String text = "27e2e392-a111-48e0-ab0c-e17705a05f85";
            assertEquals(text, Com.guidText(Com.guid(arena, text)));
        }
    }

    @Test
    public void propertyKeyLayout() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment key = Com.propertyKey(arena, "EF6B490D-5CD8-437A-AFFC-DA8B60EE4A3C", 19);
            assertEquals(20, key.byteSize());
            assertEquals(19, key.get(ValueLayout.JAVA_INT_UNALIGNED, 16));
            assertEquals(0xEF6B490D, key.get(ValueLayout.JAVA_INT_UNALIGNED, 0));
        }
    }

    @Test
    public void wideStringRoundTrip() {
        try (Arena arena = Arena.ofConfined()) {
            String text = "Espace de stockage interne partagé";
            assertEquals(text, Com.readWide(Com.wide(arena, text)));
        }
    }

    @Test
    public void failedHresultIsAnIOExceptionWithItsCode() {
        java.io.IOException e = assertThrows(java.io.IOException.class, () -> Com.check(0x80070005, "Open"));
        assertTrue(e.getMessage().contains("0x80070005"), e.getMessage());
        assertDoesNotThrow(() -> Com.check(1, "Next")); // S_FALSE is a success
    }
}
