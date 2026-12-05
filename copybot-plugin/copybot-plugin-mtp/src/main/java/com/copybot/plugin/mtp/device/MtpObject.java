package com.copybot.plugin.mtp.device;

import java.time.Instant;

/**
 * An object of a device: a storage, a folder or a file.
 *
 * @param id           its identifier in the session that listed it (may change from one opening to the next)
 * @param persistentId its identifier kept from one opening to the next, null when the device gives none
 * @param name         its name (the original file name of a file)
 * @param folder       a storage or a folder, false for a file
 * @param hidden       the device marks it hidden
 * @param size         its size in bytes, -1 when unknown
 * @param lastModified its date of modification, null when unknown
 */
public record MtpObject(String id, String persistentId, String name, boolean folder, boolean hidden, long size,
                        Instant lastModified) {
}
