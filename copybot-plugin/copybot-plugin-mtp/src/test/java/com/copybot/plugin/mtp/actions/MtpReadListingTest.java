package com.copybot.plugin.mtp.actions;

import com.copybot.plugin.api.action.ListingSink;
import com.copybot.plugin.api.action.WorkItem;
import com.copybot.plugin.api.action.WorkItemMetadata;
import com.copybot.plugin.mtp.FakeDevices;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The listing of mtp.read over a fake device (spec mtp-input §5.1). */
public class MtpReadListingTest {

    private static final String STORAGE = "Espace de stockage interne partagé";
    private static final String ROOT = "mtp://Xiaomi MI 9/" + STORAGE;
    private static final Instant DATE = Instant.parse("2026-09-13T15:27:29Z");

    private FakeDevices devices;
    private FakeDevices.Device phone;
    private FakeDevices.Node camera;
    private FakeDevices.Node img1;

    /** What a listing gave: the items, the folders done, the root. */
    private static final class Recorder implements ListingSink {
        final List<WorkItem> items = new ArrayList<>();
        final List<String> done = new ArrayList<>();
        final List<String> roots = new ArrayList<>();

        @Override
        public void root(String folder) {
            roots.add(folder);
        }

        @Override
        public void item(WorkItem item) {
            items.add(item);
        }

        @Override
        public void folderDone(String folder) {
            done.add(folder);
        }

        List<String> names() {
            return items.stream().map(WorkItem::getNameDisplay).toList();
        }
    }

    @BeforeEach
    public void phone() {
        devices = new FakeDevices();
        phone = devices.add("Xiaomi", "MI 9", "6153B161");
        FakeDevices.Node dcim = phone.storage(STORAGE).folder("DCIM");
        camera = dcim.folder("Camera");
        camera.file("IMG_2.jpg", 20, DATE);
        img1 = camera.file("IMG_1.jpg", 10, DATE);
        camera.file(".pending.jpg", 5, DATE);
        camera.file("VID.mp4", 30, DATE);
        dcim.folder(".thumbnails").file("t.jpg", 3, DATE);
        dcim.folder("Screenshots").file("s.png", 40, DATE);
    }

    private MtpRead read(String json) {
        MtpRead read = new MtpRead(devices, true);
        read.loadConfig(JsonParser.parseString(json));
        return read;
    }

    private Recorder list(String json) {
        Recorder recorder = new Recorder();
        read(json).listFiles(recorder);
        return recorder;
    }

    private String failure(String json) {
        return assertThrows(IllegalStateException.class, () -> list(json)).getMessage();
    }

    @Test
    public void listsFolderWithoutStorageName() {
        assertEquals(List.of("IMG_1.jpg", "IMG_2.jpg", "VID.mp4"), list("{\"folder\":\"DCIM/Camera\"}").names());
    }

    @Test
    public void folderResolutionIgnoresCaseAndAcceptsStorageName() {
        List<String> expected = List.of("IMG_1.jpg", "IMG_2.jpg", "VID.mp4");
        assertEquals(expected, list("{\"folder\":\"dcim/camera\"}").names());
        assertEquals(expected, list("{\"folder\":\"" + STORAGE + "/DCIM/Camera\"}").names());
    }

    @Test
    public void folderNotFoundListsAvailableNames() {
        String message = failure("{\"folder\":\"DCIM/Nope\"}");
        assertTrue(message.contains("list.error.folder-not-found"), message);
        assertTrue(message.contains("Camera") && message.contains("Screenshots"), message);
    }

    @Test
    public void noStorageFailsWithUnlockHint() {
        devices = new FakeDevices();
        devices.add("Xiaomi", "MI 9", "6153B161");
        assertTrue(failure("{\"folder\":\"DCIM\"}").contains("list.error.no-storage"));
    }

    @Test
    public void deviceResolutionEmptyQueryWithTwoDevicesFails() {
        devices.add("Google", "Pixel 8", "P8SERIAL");
        String message = failure("{\"folder\":\"DCIM\"}");
        assertTrue(message.contains("list.error.several-devices"), message);
        assertTrue(message.contains("Xiaomi MI 9 (6153B161)") && message.contains("Google Pixel 8 (P8SERIAL)"), message);
    }

    @Test
    public void deviceResolutionNoDeviceFails() {
        devices = new FakeDevices();
        assertTrue(failure("{\"folder\":\"DCIM\"}").contains("list.error.no-device"));
    }

    @Test
    public void deviceResolutionByModelSerialAndDisplayName() {
        devices.add("Google", "Pixel 8", "P8SERIAL");
        for (String query : List.of("mi 9", "6153b161", "Xiaomi MI 9")) {
            assertEquals(3, list("{\"device\":\"" + query + "\",\"folder\":\"DCIM/Camera\"}").items.size(), query);
        }
        String message = failure("{\"device\":\"Pixel\",\"folder\":\"DCIM/Camera\"}");
        assertTrue(message.contains("list.error.unknown-device"), message);
    }

    @Test
    public void recursiveSkipsHiddenAndSignalsFolders() {
        Recorder recorder = list("{\"folder\":\"DCIM\"}");
        assertEquals(List.of("IMG_1.jpg", "IMG_2.jpg", "VID.mp4", "s.png"), recorder.names());
        assertFalse(phone.listedFolders.contains(STORAGE + "/DCIM/.thumbnails"), phone.listedFolders.toString());
        assertEquals(List.of(ROOT + "/DCIM/Camera", ROOT + "/DCIM/Screenshots", ROOT + "/DCIM"), recorder.done);
        assertEquals(List.of(ROOT + "/DCIM"), recorder.roots);
    }

    @Test
    public void hiddenFlagIsSkipped() {
        camera.file("secret.jpg", 4, DATE).hidden();
        assertFalse(list("{\"folder\":\"DCIM/Camera\"}").names().contains("secret.jpg"));
    }

    @Test
    public void nonRecursiveListsFirstLevelOnly() {
        Recorder recorder = list("{\"folder\":\"DCIM\",\"recursive\":false}");
        assertEquals(List.of(), recorder.names());
        assertEquals(List.of(STORAGE + "/DCIM"), phone.listedFolders.subList(phone.listedFolders.size() - 1,
                phone.listedFolders.size()));
        assertEquals(List.of(ROOT + "/DCIM"), recorder.done);
    }

    @Test
    public void globsAndMinSizeFilter() {
        assertEquals(List.of("IMG_2.jpg"),
                list("{\"folder\":\"DCIM\",\"include\":[\"**/*.jpg\"],\"minSize\":15}").names());
    }

    @Test
    public void excludedFolderIsNotWalked() {
        Recorder recorder = list("{\"folder\":\"DCIM\",\"exclude\":[\"Screenshots/**\"]}");
        assertEquals(List.of("IMG_1.jpg", "IMG_2.jpg", "VID.mp4"), recorder.names());
        assertFalse(phone.listedFolders.contains(STORAGE + "/DCIM/Screenshots"));
    }

    @Test
    public void duplicateNamesAreBothListed() {
        camera.file("IMG_1.jpg", 11, DATE);
        assertEquals(List.of("IMG_1.jpg", "IMG_1.jpg", "IMG_2.jpg", "VID.mp4"),
                list("{\"folder\":\"DCIM/Camera\"}").names());
    }

    @Test
    public void unknownSizeIsSkipped() {
        camera.file("odd.jpg", 4, DATE).unknownSize();
        assertFalse(list("{\"folder\":\"DCIM/Camera\"}").names().contains("odd.jpg"));
    }

    @Test
    public void itemCarriesNameFolderDisplaySizeDate() {
        camera.file("nodate.jpg", 4, null);
        List<WorkItem> items = list("{\"folder\":\"DCIM/Camera\"}").items;
        WorkItem item = items.getFirst();
        assertEquals("IMG_1.jpg", item.getNameDisplay());
        assertEquals(ROOT + "/DCIM/Camera", item.getListedFolder());
        assertEquals(ROOT + "/DCIM/Camera/IMG_1.jpg", item.getSourceLocationDisplay());
        assertEquals(Long.valueOf(10), item.getMetadatas().getSize());
        assertEquals(DATE, item.getMetadatas().getTime(WorkItemMetadata.LAST_MODIFIED).orElseThrow());
        WorkItem noDate = items.stream().filter(i -> i.getNameDisplay().equals("nodate.jpg")).findFirst().orElseThrow();
        assertEquals(Instant.EPOCH, noDate.getMetadatas().getTime(WorkItemMetadata.LAST_MODIFIED).orElseThrow());
    }

    @Test
    public void contentAndDeleterUseTheDevice() throws IOException {
        WorkItem item = list("{\"folder\":\"DCIM/Camera\"}").items.getFirst();
        try (InputStream in = item.openInputStream()) {
            assertArrayEquals(img1.content(), in.readAllBytes());
        }
        item.getSourceDeleter().orElseThrow().delete();
        assertEquals(List.of(STORAGE + "/DCIM/Camera/IMG_1.jpg"), phone.deleted);
    }

    @Test
    public void resourceNamesDeviceQuery() {
        assertEquals(Set.of("usb:mtp:*"), read("{\"folder\":\"DCIM\"}").requiredResources(null));
        assertEquals(Set.of("usb:mtp:mi 9"), read("{\"device\":\" MI 9 \",\"folder\":\"DCIM\"}").requiredResources(null));
    }
}
