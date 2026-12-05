package com.copybot.plugin.mtp.actions;

import com.copybot.plugin.mtp.FakeDevices;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The configuration of mtp.read and its validation (spec mtp-input §4). */
public class MtpReadConfigTest {

    private static MtpRead load(boolean windows, String json) {
        MtpRead read = new MtpRead(new FakeDevices(), windows);
        read.loadConfig(JsonParser.parseString(json));
        return read;
    }

    @Test
    public void missingFolderIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> load(true, "{}"));
        assertThrows(IllegalArgumentException.class, () -> load(true, "{\"folder\":\"  \"}"));
    }

    @Test
    public void parentSegmentIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> load(true, "{\"folder\":\"DCIM/../x\"}"));
        assertThrows(IllegalArgumentException.class, () -> load(true, "{\"folder\":\"DCIM/./x\"}"));
    }

    @Test
    public void invalidGlobIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> load(true, "{\"folder\":\"DCIM\",\"include\":[\"[a\"]}"));
    }

    @Test
    public void negativeMinSizeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> load(true, "{\"folder\":\"DCIM\",\"minSize\":-1}"));
    }

    @Test
    public void notWindowsIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> load(false, "{\"folder\":\"DCIM\"}"));
        assertTrue(e.getMessage().contains("read.error.not-windows"), e.getMessage());
    }

    @Test
    public void validConfigLoads() {
        assertEquals("DCIM/Camera", load(true, "{\"folder\":\"/DCIM/Camera/\"}").folder());
        assertEquals("DCIM/Camera", load(true, "{\"folder\":\"DCIM\\\\Camera\"}").folder());
    }
}
