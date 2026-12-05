package com.copybot.plugin.mtp.wpd;

import com.copybot.plugin.mtp.device.MtpDevice;
import com.copybot.plugin.mtp.device.MtpDeviceInfo;
import com.copybot.plugin.mtp.device.MtpObject;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static com.copybot.plugin.mtp.wpd.Com.args;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * A device opened through WPD (spec mtp-input §6): every call runs on the device's own {@link WpdThread}, where its
 * COM objects live; each object read with the few properties Copybot uses, one object at a time (measured fast
 * enough, spec §6.3).
 */
final class WpdDevice implements MtpDevice {

    /** The objects' property keys, in global memory (read from every thread, never freed). */
    private static final class Keys {
        private static final Arena ARENA = Arena.global();
        static final MemorySegment NAME = object(Wpd.OBJECT_NAME);
        static final MemorySegment PERSISTENT_ID = object(Wpd.OBJECT_PERSISTENT_UNIQUE_ID);
        static final MemorySegment CONTENT_TYPE = object(Wpd.OBJECT_CONTENT_TYPE);
        static final MemorySegment HIDDEN = object(Wpd.OBJECT_ISHIDDEN);
        static final MemorySegment SIZE = object(Wpd.OBJECT_SIZE);
        static final MemorySegment ORIGINAL_NAME = object(Wpd.OBJECT_ORIGINAL_FILE_NAME);
        static final MemorySegment DATE_CREATED = object(Wpd.OBJECT_DATE_CREATED);
        static final MemorySegment DATE_MODIFIED = object(Wpd.OBJECT_DATE_MODIFIED);
        static final MemorySegment MANUFACTURER = device(Wpd.DEVICE_MANUFACTURER);
        static final MemorySegment MODEL = device(Wpd.DEVICE_MODEL);
        static final MemorySegment SERIAL = device(Wpd.DEVICE_SERIAL_NUMBER);
        static final MemorySegment FRIENDLY_NAME = device(Wpd.DEVICE_FRIENDLY_NAME);
        static final MemorySegment RESOURCE_DEFAULT = Com.propertyKey(ARENA, Wpd.RESOURCE_PROPERTIES, Wpd.RESOURCE_DEFAULT);
        static final List<MemorySegment> OF_OBJECTS = List.of(NAME, ORIGINAL_NAME, PERSISTENT_ID, CONTENT_TYPE,
                HIDDEN, SIZE, DATE_MODIFIED, DATE_CREATED);
        static final List<MemorySegment> OF_DEVICE = List.of(MANUFACTURER, MODEL, SERIAL, FRIENDLY_NAME);

        private static MemorySegment object(int pid) {
            return Com.propertyKey(ARENA, Wpd.OBJECT_PROPERTIES, pid);
        }

        private static MemorySegment device(int pid) {
            return Com.propertyKey(ARENA, Wpd.DEVICE_PROPERTIES, pid);
        }
    }

    /** HRESULTs meaning the object does not exist (anymore). */
    private static final int ERROR_FILE_NOT_FOUND = 0x80070002;
    private static final int ERROR_NOT_FOUND = 0x80070490;
    /** The MTP response Invalid_ObjectHandle (0x2009), as WPD gives it. */
    private static final int MTP_INVALID_OBJECT_HANDLE = 0x80042009;
    /** The most a stream closed before its end reads to finish its transfer (see WpdInputStream#finish). */
    private static final long DRAIN_LIMIT = 8L * 1024 * 1024;

    private final MtpDeviceInfo info;
    private final WpdThread thread;
    // used on the thread only
    private MemorySegment device;
    private MemorySegment content;
    private MemorySegment properties;
    private MemorySegment resources;
    private MemorySegment objectKeys;
    private volatile boolean closed;
    /** A large transfer was left unfinished: the device must be opened again before the next one. */
    private volatile boolean needsReopen;

    private WpdDevice(MtpDeviceInfo info, WpdThread thread) {
        this.info = info;
        this.thread = thread;
    }

    /** Opens a device on a new thread of its own. */
    static WpdDevice open(MtpDeviceInfo info) throws IOException {
        WpdDevice opened = new WpdDevice(info, new WpdThread("mtp-" + info.displayName()));
        try {
            opened.thread.call(() -> {
                opened.device = openDevice(info.id());
                opened.content = out(opened.device, Wpd.DEVICE_CONTENT, "Content");
                opened.properties = out(opened.content, Wpd.CONTENT_PROPERTIES, "Properties");
                opened.objectKeys = keyCollection(Keys.OF_OBJECTS);
                return null;
            });
        } catch (IOException | RuntimeException e) {
            opened.close();
            throw e;
        }
        return opened;
    }

    /**
     * The manufacturer, model, serial number and friendly name of a device, read from its DEVICE object (the friendly
     * name of the device manager is empty on the phone of the tests). Runs on the calling thread, a WPD thread.
     */
    static MtpDeviceInfo describe(String id) throws IOException {
        MemorySegment device = openDevice(id);
        MemorySegment content = MemorySegment.NULL;
        MemorySegment properties = MemorySegment.NULL;
        MemorySegment keys = MemorySegment.NULL;
        MemorySegment values = MemorySegment.NULL;
        try {
            content = out(device, Wpd.DEVICE_CONTENT, "Content");
            properties = out(content, Wpd.CONTENT_PROPERTIES, "Properties");
            keys = keyCollection(Keys.OF_DEVICE);
            values = getValues(properties, Wpd.DEVICE_OBJECT_ID, keys);
            return new MtpDeviceInfo(id, string(values, Keys.MANUFACTURER), string(values, Keys.MODEL),
                    string(values, Keys.FRIENDLY_NAME), string(values, Keys.SERIAL));
        } finally {
            Com.release(values);
            Com.release(keys);
            Com.release(properties);
            Com.release(content);
            Com.call(device, Wpd.DEVICE_CLOSE, args());
            Com.release(device);
        }
    }

    static MemorySegment openDevice(String id) throws IOException {
        MemorySegment device = Com.create(Wpd.CLSID_DEVICE_FTM, Wpd.IID_DEVICE);
        MemorySegment client = Com.create(Wpd.CLSID_VALUES, Wpd.IID_VALUES);
        try (Arena arena = Arena.ofConfined()) {
            Com.check(Com.call(device, Wpd.DEVICE_OPEN, args(ADDRESS, ADDRESS), Com.wide(arena, id), client), "Open");
            return device;
        } catch (IOException | RuntimeException e) {
            Com.release(device);
            throw e;
        } finally {
            Com.release(client);
        }
    }

    /** The interface pointer a method gives through its only argument. */
    static MemorySegment out(MemorySegment object, int index, String what) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ADDRESS);
            Com.check(Com.call(object, index, args(ADDRESS), out), what);
            return out.get(ADDRESS, 0);
        }
    }

    private static MemorySegment keyCollection(List<MemorySegment> keys) throws IOException {
        MemorySegment collection = Com.create(Wpd.CLSID_KEY_COLLECTION, Wpd.IID_KEY_COLLECTION);
        try {
            for (MemorySegment key : keys) {
                Com.check(Com.call(collection, Wpd.COLLECTION_ADD, args(ADDRESS), key), "KeyCollection.Add");
            }
            return collection;
        } catch (IOException | RuntimeException e) {
            Com.release(collection);
            throw e;
        }
    }

    private static MemorySegment getValues(MemorySegment properties, String id, MemorySegment keys) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ADDRESS);
            Com.check(Com.call(properties, Wpd.PROPERTIES_GET_VALUES, args(ADDRESS, ADDRESS, ADDRESS),
                    Com.wide(arena, id), keys, out), "GetValues");
            return out.get(ADDRESS, 0);
        }
    }

    @Override
    public MtpDeviceInfo info() {
        return info;
    }

    @Override
    public List<MtpObject> storages() throws IOException {
        return thread.call(() -> objects(Wpd.DEVICE_OBJECT_ID));
    }

    @Override
    public List<MtpObject> children(MtpObject parent) throws IOException {
        return thread.call(() -> objects(parent.id()));
    }

    private List<MtpObject> objects(String parentId) throws IOException {
        List<MtpObject> objects = new ArrayList<>();
        for (String id : childIds(parentId)) {
            objects.add(object(id));
        }
        return objects;
    }

    private List<String> childIds(String parentId) throws IOException {
        List<String> ids = new ArrayList<>();
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ADDRESS);
            Com.check(Com.call(content, Wpd.CONTENT_ENUM_OBJECTS, args(JAVA_INT, ADDRESS, ADDRESS, ADDRESS),
                    0, Com.wide(arena, parentId), MemorySegment.NULL, out), "EnumObjects");
            MemorySegment enumeration = out.get(ADDRESS, 0);
            try {
                int batch = 100;
                MemorySegment array = arena.allocate(ADDRESS, batch);
                MemorySegment fetched = arena.allocate(JAVA_INT);
                while (true) {
                    int hr = Com.call(enumeration, Wpd.ENUM_NEXT, args(JAVA_INT, ADDRESS, ADDRESS), batch, array, fetched);
                    Com.check(hr, "EnumObjects.Next");
                    int count = fetched.get(JAVA_INT, 0);
                    for (int i = 0; i < count; i++) {
                        ids.add(Com.takeWide(array.getAtIndex(ADDRESS, i)));
                    }
                    if (hr == Com.S_FALSE || count == 0) {
                        return ids;
                    }
                }
            } finally {
                Com.release(enumeration);
            }
        }
    }

    private MtpObject object(String id) throws IOException {
        MemorySegment values = getValues(properties, id, objectKeys);
        try {
            String name = Objects.requireNonNullElse(string(values, Keys.ORIGINAL_NAME),
                    Objects.requireNonNullElse(string(values, Keys.NAME), id));
            String type = guid(values, Keys.CONTENT_TYPE);
            boolean folder = Wpd.CONTENT_TYPE_FOLDER.equals(type) || Wpd.CONTENT_TYPE_FUNCTIONAL_OBJECT.equals(type);
            Long size = folder ? Long.valueOf(0) : unsignedLarge(values, Keys.SIZE);
            Instant lastModified = date(values, Keys.DATE_MODIFIED);
            if (lastModified == null) {
                lastModified = date(values, Keys.DATE_CREATED);
            }
            return new MtpObject(id, string(values, Keys.PERSISTENT_ID), name, folder, bool(values, Keys.HIDDEN),
                    size == null ? -1 : size, lastModified);
        } finally {
            Com.release(values);
        }
    }

    private static String string(MemorySegment values, MemorySegment key) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ADDRESS);
            if (Com.call(values, Wpd.VALUES_GET_STRING, args(ADDRESS, ADDRESS), key, out) < 0) {
                return null;
            }
            return Com.takeWide(out.get(ADDRESS, 0));
        }
    }

    private static Long unsignedLarge(MemorySegment values, MemorySegment key) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(JAVA_LONG);
            if (Com.call(values, Wpd.VALUES_GET_UNSIGNED_LARGE, args(ADDRESS, ADDRESS), key, out) < 0) {
                return null;
            }
            return out.get(JAVA_LONG, 0);
        }
    }

    private static boolean bool(MemorySegment values, MemorySegment key) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(JAVA_INT);
            return Com.call(values, Wpd.VALUES_GET_BOOL, args(ADDRESS, ADDRESS), key, out) >= 0
                    && out.get(JAVA_INT, 0) != 0;
        }
    }

    private static String guid(MemorySegment values, MemorySegment key) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(16, 4);
            if (Com.call(values, Wpd.VALUES_GET_GUID, args(ADDRESS, ADDRESS), key, out) < 0) {
                return null;
            }
            return Com.guidText(out);
        }
    }

    /** A VT_DATE (the device's wall time, read in this system's zone) or a VT_FILETIME; null otherwise. */
    private static Instant date(MemorySegment values, MemorySegment key) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment propVariant = arena.allocate(Wpd.PROP_VARIANT_SIZE, 8);
            if (Com.call(values, Wpd.VALUES_GET_VALUE, args(ADDRESS, ADDRESS), key, propVariant) < 0) {
                return null;
            }
            try {
                return switch (propVariant.get(JAVA_SHORT, 0)) {
                    case Wpd.VT_DATE -> WpdDates.fromOleDate(propVariant.get(JAVA_DOUBLE, 8), ZoneId.systemDefault());
                    case Wpd.VT_FILETIME -> WpdDates.fromFileTime(propVariant.get(JAVA_LONG, 8));
                    default -> null;
                };
            } finally {
                Com.clearPropVariant(propVariant);
            }
        }
    }

    @Override
    public InputStream open(MtpObject file) throws IOException {
        return thread.call(() -> {
            if (resources == null) {
                resources = out(content, Wpd.CONTENT_TRANSFER, "Transfer");
            }
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment optimal = arena.allocate(JAVA_INT);
                MemorySegment out = arena.allocate(ADDRESS);
                int hr = Com.call(resources, Wpd.RESOURCES_GET_STREAM,
                        args(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS),
                        Com.wide(arena, file.id()), Keys.RESOURCE_DEFAULT, 0 /* STGM_READ */, optimal, out);
                if (isNotFound(hr)) {
                    throw new NoSuchFileException(file.name());
                }
                Com.check(hr, "GetStream " + file.name());
                return new WpdInputStream(out.get(ADDRESS, 0), Math.max(optimal.get(JAVA_INT, 0), 64 * 1024),
                        file.size());
            }
        });
    }

    /** The HRESULTs of an object that does not exist (anymore): a file, not the device. */
    private static boolean isNotFound(int hr) {
        return hr == ERROR_FILE_NOT_FOUND || hr == ERROR_NOT_FOUND || hr == MTP_INVALID_OBJECT_HANDLE;
    }

    @Override
    public boolean needsReopen() {
        return needsReopen;
    }

    /**
     * The content of an object, buffered: the device is read by optimal blocks (256 KB on the phone of the tests),
     * each a task of the device's thread, whatever the reader asks; small reads and skips (a metadata reader looking
     * for the atoms at the end of a video) are served from the block instead of costing a request each.
     */
    private final class WpdInputStream extends InputStream {
        private final MemorySegment stream;
        private final Arena arena = Arena.ofShared();
        private final MemorySegment buffer;
        private final MemorySegment count;
        private final byte[] block;
        private final long size;
        private int position;
        private int limit;
        /** The bytes read from the device. */
        private long read;
        private boolean closed;
        /** Read to its end: the transfer is over. */
        private boolean ended;

        WpdInputStream(MemorySegment stream, int bufferSize, long size) {
            this.stream = stream;
            this.size = size;
            buffer = arena.allocate(bufferSize);
            count = arena.allocate(JAVA_INT);
            block = new byte[bufferSize];
        }

        /** Reads the next block from the device; false at the end of the file. */
        private boolean fill() throws IOException {
            if (closed) {
                throw new IOException("stream closed");
            }
            if (ended) {
                return false;
            }
            int got = thread.call(() -> {
                Com.check(Com.call(stream, Wpd.STREAM_READ, args(ADDRESS, JAVA_INT, ADDRESS), buffer, block.length,
                        count), "Read");
                int n = count.get(JAVA_INT, 0);
                MemorySegment.copy(buffer, JAVA_BYTE, 0, block, 0, n);
                return n;
            });
            if (got == 0) {
                ended = true;
                return false;
            }
            read += got;
            position = 0;
            limit = got;
            return true;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = 0;
            while (skipped < n && (position < limit || fill())) {
                int step = (int) Math.min(n - skipped, limit - position);
                position += step;
                skipped += step;
            }
            return skipped;
        }

        @Override
        public int available() {
            return limit - position;
        }

        /**
         * Ends the transfer of a stream closed before its end (a comparison, the metadata read only the start of a
         * file): a transfer left unfinished, even cancelled (IPortableDeviceDataStream::Cancel), sometimes made the
         * next one wait 30 s and fail, the device "hung" (0x802A0006), on the phone of the tests (1 to 3 files a
         * run; none in 5 runs once read to the end). Up to {@value #DRAIN_LIMIT} bytes left, the rest is read (a
         * photo); beyond (a video), the stream is released and the device is opened again before the next transfer.
         */
        private void finish() throws IOException {
            if (size >= 0 && size - read > DRAIN_LIMIT) {
                needsReopen = true;
                return;
            }
            int got;
            do {
                Com.check(Com.call(stream, Wpd.STREAM_READ, args(ADDRESS, JAVA_INT, ADDRESS), buffer,
                        (int) buffer.byteSize(), count), "Read (end of transfer)");
                got = count.get(JAVA_INT, 0);
            } while (got > 0);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                if (closed) {
                    throw new IOException("stream closed");
                }
                return 0;
            }
            if (position == limit && !fill()) {
                return -1;
            }
            int n = Math.min(len, limit - position);
            System.arraycopy(block, position, b, off, n);
            position += n;
            return n;
        }

        @Override
        public int read() throws IOException {
            if (position == limit && !fill()) {
                return -1;
            }
            return block[position++] & 0xff;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                thread.call(() -> {
                    try {
                        if (!ended) {
                            finish();
                        }
                    } finally {
                        Com.release(stream);
                        arena.close(); // on the device's thread, after the last read of the buffer
                    }
                    return null;
                });
            } catch (IOException e) {
                // the device is closed: its thread is gone, and the stream with it (the buffer stays allocated)
            }
        }
    }

    @Override
    public void delete(MtpObject file) throws IOException {
        thread.call(() -> {
            MemorySegment ids = idCollection(file.id());
            try {
                int hr = Com.call(content, Wpd.CONTENT_DELETE, args(JAVA_INT, ADDRESS, ADDRESS),
                        0 /* PORTABLE_DEVICE_DELETE_NO_RECURSION */, ids, MemorySegment.NULL);
                if (!isNotFound(hr)) {
                    Com.check(hr, "Delete " + file.name());
                }
                return null;
            } finally {
                Com.release(ids);
            }
        });
    }

    @Override
    public Optional<MtpObject> findByPersistentId(String persistentId) throws IOException {
        return thread.call(() -> {
            MemorySegment persistentIds = idCollection(persistentId);
            MemorySegment found = MemorySegment.NULL;
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment out = arena.allocate(ADDRESS);
                Com.check(Com.call(content, Wpd.CONTENT_IDS_FROM_PERSISTENT_IDS, args(ADDRESS, ADDRESS),
                        persistentIds, out), "GetObjectIDsFromPersistentUniqueIDs");
                found = out.get(ADDRESS, 0);
                MemorySegment count = arena.allocate(JAVA_INT);
                Com.check(Com.call(found, Wpd.COLLECTION_GET_COUNT, args(ADDRESS), count), "GetCount");
                if (count.get(JAVA_INT, 0) == 0) {
                    return Optional.empty();
                }
                MemorySegment propVariant = arena.allocate(Wpd.PROP_VARIANT_SIZE, 8);
                Com.check(Com.call(found, Wpd.COLLECTION_GET_AT, args(JAVA_INT, ADDRESS), 0, propVariant), "GetAt");
                String id;
                try {
                    id = propVariant.get(JAVA_SHORT, 0) == Wpd.VT_LPWSTR
                            ? Com.readWide(propVariant.get(ADDRESS, 8)) : "";
                } finally {
                    Com.clearPropVariant(propVariant);
                }
                return id.isEmpty() ? Optional.empty() : Optional.of(object(id));
            } finally {
                Com.release(found);
                Com.release(persistentIds);
            }
        });
    }

    /** A collection of one string (VT_LPWSTR), as WPD takes object ids. */
    private static MemorySegment idCollection(String id) throws IOException {
        MemorySegment collection = Com.create(Wpd.CLSID_PROP_VARIANT_COLLECTION, Wpd.IID_PROP_VARIANT_COLLECTION);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment propVariant = arena.allocate(Wpd.PROP_VARIANT_SIZE, 8);
            propVariant.set(JAVA_SHORT, 0, Wpd.VT_LPWSTR);
            propVariant.set(ADDRESS, 8, Com.taskWide(id));
            try {
                Com.check(Com.call(collection, Wpd.COLLECTION_ADD, args(ADDRESS), propVariant), "PropVariantCollection.Add");
            } finally {
                Com.clearPropVariant(propVariant); // the collection keeps its own copy
            }
            return collection;
        } catch (IOException | RuntimeException e) {
            Com.release(collection);
            throw e;
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            thread.call(() -> {
                Com.release(objectKeys);
                Com.release(resources);
                Com.release(properties);
                Com.release(content);
                if (device != null) {
                    Com.call(device, Wpd.DEVICE_CLOSE, args());
                    Com.release(device);
                }
                objectKeys = resources = properties = content = device = null;
                return null;
            });
        } catch (IOException | RuntimeException e) {
            // nothing more can be done: the device is gone
        } finally {
            thread.close();
        }
    }
}
