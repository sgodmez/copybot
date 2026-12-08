package com.copybot.plugin.mtp.device;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

/**
 * An opened device (spec mtp-input §6.1). Its objects' ids are valid while it is open; it may be used from several
 * threads (the WPD implementation runs every call on its own thread).
 */
public interface MtpDevice extends AutoCloseable {

    MtpDeviceInfo info();

    /** Its storages ("Internal shared storage", an SD card), as folders; empty when locked or charging only. */
    List<MtpObject> storages() throws IOException;

    /** The objects in a storage or a folder, in no particular order. */
    List<MtpObject> children(MtpObject parent) throws IOException;

    /**
     * Reads a file; the stream must be closed.
     *
     * @throws java.nio.file.NoSuchFileException the file is not on the device anymore (not a failure of the device)
     */
    InputStream open(MtpObject file) throws IOException;

    /**
     * Whether this opening must be closed and the device opened again before the next transfer: a stream of a large
     * file was closed before its end, without reading the rest (see the WPD implementation). False by default.
     */
    default boolean needsReopen() {
        return false;
    }

    /** Deletes a file; nothing when it does not exist anymore. */
    void delete(MtpObject file) throws IOException;

    /** The object of this persistent id in this opening, empty when it does not exist anymore. */
    Optional<MtpObject> findByPersistentId(String persistentId) throws IOException;

    /** Closes the device; never throws. */
    @Override
    void close();
}
