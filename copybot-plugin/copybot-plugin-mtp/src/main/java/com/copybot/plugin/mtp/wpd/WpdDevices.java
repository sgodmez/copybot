package com.copybot.plugin.mtp.wpd;

import com.copybot.plugin.mtp.device.MtpDevice;
import com.copybot.plugin.mtp.device.MtpDeviceInfo;
import com.copybot.plugin.mtp.device.MtpDevices;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

import static com.copybot.plugin.mtp.wpd.Com.args;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** The devices WPD sees (Windows), each described by its DEVICE object. */
public final class WpdDevices implements MtpDevices {

    private static final System.Logger LOGGER = System.getLogger(WpdDevices.class.getName());

    @Override
    public List<MtpDeviceInfo> list() throws IOException {
        try (WpdThread thread = new WpdThread("mtp-list")) {
            return thread.call(WpdDevices::listOnThread);
        }
    }

    @Override
    public MtpDevice open(MtpDeviceInfo info) throws IOException {
        return WpdDevice.open(info);
    }

    private static List<MtpDeviceInfo> listOnThread() throws IOException {
        MemorySegment manager = Com.create(Wpd.CLSID_DEVICE_MANAGER, Wpd.IID_DEVICE_MANAGER);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment count = arena.allocate(JAVA_INT);
            Com.check(Com.call(manager, Wpd.MANAGER_GET_DEVICES, args(ADDRESS, ADDRESS), MemorySegment.NULL, count),
                    "GetDevices");
            int size = count.get(JAVA_INT, 0);
            if (size == 0) {
                return List.of();
            }
            MemorySegment ids = arena.allocate(ADDRESS, size);
            Com.check(Com.call(manager, Wpd.MANAGER_GET_DEVICES, args(ADDRESS, ADDRESS), ids, count), "GetDevices");
            List<MtpDeviceInfo> devices = new ArrayList<>();
            for (int i = 0; i < count.get(JAVA_INT, 0); i++) {
                String id = Com.takeWide(ids.getAtIndex(ADDRESS, i));
                try {
                    devices.add(WpdDevice.describe(id));
                } catch (IOException e) {
                    // busy or locked: named as the device manager names it
                    LOGGER.log(System.Logger.Level.DEBUG, "cannot read the DEVICE object of {0}: {1}", id, e.getMessage());
                    devices.add(new MtpDeviceInfo(id, managerString(manager, Wpd.MANAGER_GET_MANUFACTURER, id),
                            managerString(manager, Wpd.MANAGER_GET_DESCRIPTION, id),
                            managerString(manager, Wpd.MANAGER_GET_FRIENDLY_NAME, id), null));
                }
            }
            return devices;
        } finally {
            Com.release(manager);
        }
    }

    /** A string of the device manager about a device (its friendly name, description, manufacturer); null if none. */
    private static String managerString(MemorySegment manager, int index, String id) {
        try (Arena arena = Arena.ofConfined()) {
            int chars = 256;
            MemorySegment buffer = arena.allocate(2L * chars, 2);
            MemorySegment length = arena.allocate(JAVA_INT);
            length.set(JAVA_INT, 0, chars);
            if (Com.call(manager, index, args(ADDRESS, ADDRESS, ADDRESS), Com.wide(arena, id), buffer, length) < 0) {
                return null;
            }
            String text = Com.readWide(buffer);
            return text.isBlank() ? null : text;
        }
    }
}
