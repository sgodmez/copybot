package com.copybot.plugin.mtp.device;

import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A device plugged in, as the system lists it (spec mtp-input §4).
 *
 * @param id           the system's identifier of the device (a WPD device path), opaque
 * @param manufacturer its manufacturer ("Xiaomi"), null when unknown
 * @param model        its model ("MI 9"), null when unknown
 * @param friendlyName the name the user gave it, null or empty when none (empty on the phone of the tests)
 * @param serial       its serial number, null when unknown
 */
public record MtpDeviceInfo(String id, String manufacturer, String model, String friendlyName, String serial) {

    /** "manufacturer model" (the parts known), else the friendly name, else the id: "Xiaomi MI 9". */
    public String displayName() {
        String name = Stream.of(manufacturer, model).filter(MtpDeviceInfo::present).map(String::strip)
                .collect(Collectors.joining(" "));
        if (!name.isEmpty()) {
            return name;
        }
        return present(friendlyName) ? friendlyName.strip() : id;
    }

    /** Whether the query names this device: its display name, model, friendly name or serial, case-insensitive. */
    public boolean matches(String query) {
        String wanted = query.strip().toLowerCase(Locale.ROOT);
        return Stream.of(displayName(), model, friendlyName, serial).filter(MtpDeviceInfo::present)
                .anyMatch(value -> value.strip().toLowerCase(Locale.ROOT).equals(wanted));
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
