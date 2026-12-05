package com.copybot.plugin.mtp.device;

import java.io.IOException;
import java.util.List;

/** The devices plugged in, and the way to open one: WPD on Windows, a fake in the tests. */
public interface MtpDevices {

    /** The devices plugged in now, in the system's order. */
    List<MtpDeviceInfo> list() throws IOException;

    /** Opens a device listed by {@link #list()}. */
    MtpDevice open(MtpDeviceInfo info) throws IOException;
}
