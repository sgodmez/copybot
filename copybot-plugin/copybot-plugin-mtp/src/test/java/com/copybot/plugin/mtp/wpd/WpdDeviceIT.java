package com.copybot.plugin.mtp.wpd;

import com.copybot.plugin.api.action.ListingSink;
import com.copybot.plugin.api.action.WorkItem;
import com.copybot.plugin.api.action.WorkItemMetadata;
import com.copybot.plugin.mtp.actions.MtpRead;
import com.copybot.plugin.mtp.device.MtpDeviceInfo;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.copybot.plugin.mtp.wpd.Com.args;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.junit.jupiter.api.Assertions.*;

/**
 * mtp.read on a real device (spec mtp-input §7): run with {@code -Dcopybot.mtp.it=true}, one phone plugged in,
 * unlocked, in "File transfer"; the folder listed is {@code -Dcopybot.mtp.folder} (default DCIM/Camera, which must
 * hold files). The deletion test creates its own file in Download and deletes it.
 */
@EnabledIfSystemProperty(named = "copybot.mtp.it", matches = "true")
public class WpdDeviceIT {

    private static final String FOLDER = System.getProperty("copybot.mtp.folder", "DCIM/Camera");

    /** The actions of a test: their devices are closed after it (else they stay open until idle, 60 s). */
    private static final List<MtpRead> READS = new ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    public void closeDevices() {
        READS.forEach(MtpRead::afterAll);
        READS.clear();
    }

    private static List<WorkItem> list(String config) {
        MtpRead read = new MtpRead();
        READS.add(read);
        read.loadConfig(JsonParser.parseString(config));
        List<WorkItem> items = new ArrayList<>();
        try {
            read.listFiles(new ListingSink() {
                @Override
                public void item(WorkItem item) {
                    items.add(item);
                }

                @Override
                public void folderDone(String folder) {
                    // not needed here
                }
            });
        } finally {
            read.afterAll();
        }
        return items;
    }

    @Test
    public void listsRealFolder() {
        String config = "{\"folder\":\"" + FOLDER + "\"}";
        long cold = System.nanoTime();
        List<WorkItem> items = list(config);
        long coldMillis = (System.nanoTime() - cold) / 1_000_000;
        long warm = System.nanoTime();
        list(config);
        long warmMillis = (System.nanoTime() - warm) / 1_000_000;
        System.out.printf("mtp.read %s: %d items, first listing %d ms, second %d ms%n", FOLDER, items.size(),
                coldMillis, warmMillis);
        assertFalse(items.isEmpty(), "the folder holds files");
        for (WorkItem item : items) {
            assertFalse(item.getNameDisplay().startsWith("."), item.getNameDisplay());
            assertNotEquals(Instant.EPOCH, item.getMetadatas().getTime(WorkItemMetadata.LAST_MODIFIED).orElseThrow(),
                    item.getNameDisplay());
        }
        assertTrue(warmMillis < 3000, "listed in " + warmMillis + " ms");
    }

    @Test
    public void readsAFileWhole() throws IOException {
        WorkItem item = list("{\"folder\":\"" + FOLDER + "\"}").getFirst();
        long read = 0;
        try (InputStream in = item.openInputStream()) {
            byte[] buffer = new byte[100_000];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                read += n;
            }
        }
        assertEquals(item.getMetadatas().getSize().longValue(), read, item.getNameDisplay());
    }

    /** The analysis reads several files at once: the device serves one transfer at a time, the others wait. */
    @Test
    public void readsSeveralFilesAtOnce() throws Exception {
        List<WorkItem> items = list("{\"folder\":\"" + FOLDER + "\"}").subList(0, 4);
        List<java.util.concurrent.Future<Long>> reads = new ArrayList<>();
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (WorkItem item : items) {
                reads.add(executor.submit(() -> {
                    long read = 0;
                    try (InputStream in = item.openInputStream()) {
                        byte[] buffer = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buffer)) >= 0) {
                            read += n;
                        }
                    }
                    return read;
                }));
            }
            for (int i = 0; i < items.size(); i++) {
                assertEquals(items.get(i).getMetadatas().getSize().longValue(), reads.get(i).get(),
                        items.get(i).getNameDisplay());
            }
        }
    }

    /** A comparison reads the start of a file and closes it: the next read must still work. */
    @Test
    public void readsAfterAPartialRead() throws IOException {
        List<WorkItem> items = list("{\"folder\":\"" + FOLDER + "\"}").subList(0, 10);
        for (int round = 0; round < 3; round++) {
            for (WorkItem item : items) {
                try (InputStream in = item.openInputStream()) {
                    assertTrue(in.read(new byte[4096]) > 0, item.getNameDisplay());
                }
            }
        }
        long read = 0;
        try (InputStream in = items.getLast().openInputStream()) {
            byte[] buffer = new byte[100_000];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                read += n;
            }
        }
        assertEquals(items.getLast().getMetadatas().getSize().longValue(), read);
    }

    /**
     * file.write compares an existing target by the first and last 64 KB of the source, skipping the middle: the
     * skip must be fast and land at the right place, on several files in a row.
     */
    @Test
    public void skipsToTheEndOfFiles() throws IOException {
        List<WorkItem> items = list("{\"folder\":\"" + FOLDER + "\",\"minSize\":1000000}").subList(0, 8);
        int chunk = 64 * 1024;
        for (WorkItem item : items) {
            long size = item.getMetadatas().getSize();
            byte[] whole;
            try (InputStream in = item.openInputStream()) {
                whole = in.readAllBytes();
            }
            long start = System.nanoTime();
            byte[] tail;
            try (InputStream in = item.openInputStream()) {
                assertEquals(chunk, in.readNBytes(chunk).length);
                in.skipNBytes(size - 2L * chunk);
                tail = in.readNBytes(chunk);
            }
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertArrayEquals(java.util.Arrays.copyOfRange(whole, (int) (size - chunk), (int) size), tail,
                    item.getNameDisplay());
            assertTrue(millis < 2000, item.getNameDisplay() + " skipped in " + millis + " ms");
        }
    }

    @Test
    public void deletesAFileItCreated() throws IOException {
        String name = "copybot-mtp-it-" + System.currentTimeMillis() + ".txt";
        createInDownload(name, "Copybot MTP test".getBytes(StandardCharsets.UTF_8));
        String config = "{\"folder\":\"Download\",\"recursive\":false,\"include\":[\"" + name + "\"]}";
        List<WorkItem> items = list(config);
        assertEquals(List.of(name), items.stream().map(WorkItem::getNameDisplay).toList());
        items.getFirst().getSourceDeleter().orElseThrow().delete();
        assertEquals(List.of(), list(config));
    }

    /** Creates a file in the folder Download of the first storage, through an opening of its own. */
    private static void createInDownload(String name, byte[] data) throws IOException {
        MtpDeviceInfo info = new WpdDevices().list().getFirst();
        try (WpdThread thread = new WpdThread("mtp-it")) {
            thread.call(() -> {
                MemorySegment device = WpdDevice.openDevice(info.id());
                MemorySegment content = WpdDevice.out(device, Wpd.DEVICE_CONTENT, "Content");
                MemorySegment properties = WpdDevice.out(content, Wpd.CONTENT_PROPERTIES, "Properties");
                try (Arena arena = Arena.ofConfined()) {
                    String storage = childIds(arena, content, Wpd.DEVICE_OBJECT_ID).getFirst();
                    String download = null;
                    for (String id : childIds(arena, content, storage)) {
                        if ("Download".equalsIgnoreCase(name(arena, properties, id))) {
                            download = id;
                        }
                    }
                    assertNotNull(download, "a Download folder");
                    write(arena, content, download, name, data);
                } finally {
                    Com.release(properties);
                    Com.release(content);
                    Com.call(device, Wpd.DEVICE_CLOSE, args());
                    Com.release(device);
                }
                return null;
            });
        }
    }

    private static MemorySegment key(Arena arena, int pid) {
        return Com.propertyKey(arena, Wpd.OBJECT_PROPERTIES, pid);
    }

    private static List<String> childIds(Arena arena, MemorySegment content, String parent) throws IOException {
        MemorySegment out = arena.allocate(ADDRESS);
        Com.check(Com.call(content, Wpd.CONTENT_ENUM_OBJECTS, args(JAVA_INT, ADDRESS, ADDRESS, ADDRESS), 0,
                Com.wide(arena, parent), MemorySegment.NULL, out), "EnumObjects");
        MemorySegment enumeration = out.get(ADDRESS, 0);
        List<String> ids = new ArrayList<>();
        MemorySegment array = arena.allocate(ADDRESS, 100);
        MemorySegment fetched = arena.allocate(JAVA_INT);
        try {
            int hr;
            do {
                hr = Com.call(enumeration, Wpd.ENUM_NEXT, args(JAVA_INT, ADDRESS, ADDRESS), 100, array, fetched);
                Com.check(hr, "Next");
                for (int i = 0; i < fetched.get(JAVA_INT, 0); i++) {
                    ids.add(Com.takeWide(array.getAtIndex(ADDRESS, i)));
                }
            } while (hr != Com.S_FALSE && fetched.get(JAVA_INT, 0) > 0);
        } finally {
            Com.release(enumeration);
        }
        return ids;
    }

    private static String name(Arena arena, MemorySegment properties, String id) throws IOException {
        MemorySegment keys = Com.create(Wpd.CLSID_KEY_COLLECTION, Wpd.IID_KEY_COLLECTION);
        MemorySegment nameKey = key(arena, Wpd.OBJECT_NAME);
        try {
            Com.check(Com.call(keys, Wpd.COLLECTION_ADD, args(ADDRESS), nameKey), "Add");
            MemorySegment out = arena.allocate(ADDRESS);
            Com.check(Com.call(properties, Wpd.PROPERTIES_GET_VALUES, args(ADDRESS, ADDRESS, ADDRESS),
                    Com.wide(arena, id), keys, out), "GetValues");
            MemorySegment values = out.get(ADDRESS, 0);
            try {
                MemorySegment text = arena.allocate(ADDRESS);
                return Com.call(values, Wpd.VALUES_GET_STRING, args(ADDRESS, ADDRESS), nameKey, text) < 0
                        ? null : Com.takeWide(text.get(ADDRESS, 0));
            } finally {
                Com.release(values);
            }
        } finally {
            Com.release(keys);
        }
    }

    private static void write(Arena arena, MemorySegment content, String parent, String name, byte[] data)
            throws IOException {
        MemorySegment values = Com.create(Wpd.CLSID_VALUES, Wpd.IID_VALUES);
        try {
            setString(arena, values, Wpd.OBJECT_PARENT_ID, parent);
            setString(arena, values, Wpd.OBJECT_NAME, name);
            setString(arena, values, Wpd.OBJECT_ORIGINAL_FILE_NAME, name);
            Com.check(Com.call(values, Wpd.VALUES_SET_UNSIGNED_LARGE, args(ADDRESS, JAVA_LONG),
                    key(arena, Wpd.OBJECT_SIZE), (long) data.length), "SetSize");
            Com.check(Com.call(values, Wpd.VALUES_SET_GUID, args(ADDRESS, ADDRESS), key(arena, Wpd.OBJECT_CONTENT_TYPE),
                    Com.guid(arena, Wpd.CONTENT_TYPE_GENERIC_FILE)), "SetContentType");
            Com.check(Com.call(values, Wpd.VALUES_SET_GUID, args(ADDRESS, ADDRESS), key(arena, Wpd.OBJECT_FORMAT),
                    Com.guid(arena, Wpd.FORMAT_UNSPECIFIED)), "SetFormat");
            MemorySegment out = arena.allocate(ADDRESS);
            MemorySegment optimal = arena.allocate(JAVA_INT);
            Com.check(Com.call(content, Wpd.CONTENT_CREATE_WITH_DATA, args(ADDRESS, ADDRESS, ADDRESS, ADDRESS),
                    values, out, optimal, MemorySegment.NULL), "CreateObjectWithPropertiesAndData");
            MemorySegment stream = out.get(ADDRESS, 0);
            try {
                MemorySegment bytes = arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_BYTE, data);
                MemorySegment written = arena.allocate(JAVA_INT);
                Com.check(Com.call(stream, Wpd.STREAM_WRITE, args(ADDRESS, JAVA_INT, ADDRESS), bytes, data.length,
                        written), "Write");
                Com.check(Com.call(stream, Wpd.STREAM_COMMIT, args(JAVA_INT), 0), "Commit");
            } finally {
                Com.release(stream);
            }
        } finally {
            Com.release(values);
        }
    }

    private static void setString(Arena arena, MemorySegment values, int pid, String text) throws IOException {
        Com.check(Com.call(values, Wpd.VALUES_SET_STRING, args(ADDRESS, ADDRESS), key(arena, pid),
                Com.wide(arena, text)), "SetString");
    }
}
