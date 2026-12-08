package com.copybot.plugin.mtp.actions;

import com.copybot.plugin.mtp.FakeDevices;
import com.copybot.plugin.mtp.device.MtpDevice;
import com.copybot.plugin.mtp.device.MtpObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.*;

/** The life of a step's device (spec mtp-input §6.2): reuse, closing when idle, reopening, failures. */
public class MtpSessionTest {

    private static final Duration IDLE = Duration.ofMillis(50);

    private ScheduledExecutorService timer;
    private FakeDevices devices;
    private FakeDevices.Device phone;
    private FakeDevices.Node photo;
    private MtpSession session;

    @BeforeEach
    public void setUp() {
        timer = Executors.newSingleThreadScheduledExecutor();
        devices = new FakeDevices();
        phone = devices.add("Xiaomi", "MI 9", "6153B161");
        FakeDevices.Node camera = phone.storage("Storage").folder("Camera");
        photo = camera.file("IMG_1.jpg", 10, Instant.EPOCH);
        camera.file("IMG_2.jpg", 20, Instant.EPOCH);
        session = new MtpSession(devices, "", (key, args) -> key, IDLE, timer);
    }

    @AfterEach
    public void tearDown() {
        session.close();
        timer.shutdownNow();
    }

    /** The files of Camera as the session lists them, with the generation of the listing. */
    private List<MtpObject> listCamera() throws IOException {
        MtpDevice device = session.device();
        MtpObject storage = device.storages().getFirst();
        MtpObject camera = device.children(storage).getFirst();
        return device.children(camera).stream().sorted(java.util.Comparator.comparing(MtpObject::name)).toList();
    }

    private byte[] read(MtpObject file, int generation) throws IOException {
        try (InputStream in = session.open(file, generation)) {
            return in.readAllBytes();
        }
    }

    private static void sleep(Duration duration) throws InterruptedException {
        Thread.sleep(duration.toMillis());
    }

    @Test
    public void reusesOneDeviceForListingAndReads() throws IOException {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        for (int i = 0; i < 3; i++) {
            read(files.getFirst(), generation);
        }
        assertEquals(1, devices.opens.get());
    }

    @Test
    public void closesAfterIdleAndReopensByPersistentId() throws Exception {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        sleep(IDLE.multipliedBy(4));
        assertEquals(1, phone.closes.get(), "closed when idle");
        assertArrayEquals(photo.content(), read(files.getFirst(), generation));
        assertEquals(2, devices.opens.get());
        assertNotEquals(generation, session.generation());
    }

    @Test
    public void doesNotCloseWhileAStreamIsOpen() throws Exception {
        List<MtpObject> files = listCamera();
        InputStream in = session.open(files.getFirst(), session.generation());
        sleep(IDLE.multipliedBy(4));
        assertEquals(0, phone.closes.get(), "a stream is open");
        in.close();
        sleep(IDLE.multipliedBy(4));
        assertEquals(1, phone.closes.get(), "idle once the stream is closed");
    }

    @Test
    public void failedReadInvalidatesSessionAndNextOpenReopens() throws IOException {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        phone.readFailure = new IOException("unplugged");
        assertThrows(IOException.class, () -> read(files.getFirst(), generation));
        assertEquals(1, phone.closes.get(), "the failed opening is closed");
        phone.readFailure = null;
        assertArrayEquals(photo.content(), read(files.getFirst(), generation));
        assertEquals(2, devices.opens.get());
    }

    @Test
    public void openOfVanishedObjectInNewGenerationFails() throws IOException {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        session.close();
        MtpObject vanished = new MtpObject(files.getFirst().id(), "no-such-puid", "IMG_1.jpg", false, false, 10, null);
        assertThrows(IOException.class, () -> read(vanished, generation));
    }

    @Test
    public void deleteOfVanishedObjectDoesNothing() throws IOException {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        session.close();
        MtpObject vanished = new MtpObject(files.getFirst().id(), "no-such-puid", "IMG_1.jpg", false, false, 10, null);
        session.delete(vanished, generation);
        assertEquals(List.of(), phone.deleted);
    }

    @Test
    public void deleteInNewGenerationFindsTheObject() throws IOException {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        session.close();
        session.delete(files.get(1), generation);
        assertEquals(List.of("Storage/Camera/IMG_2.jpg"), phone.deleted);
    }

    @Test
    public void secondReadWaitsForTheFirst() throws Exception {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        InputStream first = session.open(files.get(0), generation);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var second = executor.submit(() -> read(files.get(1), generation));
            sleep(Duration.ofMillis(100));
            assertFalse(second.isDone(), "waits while the first stream is open");
            first.close();
            assertEquals(20, second.get(2, java.util.concurrent.TimeUnit.SECONDS).length);
        }
    }

    @Test
    public void waitingReadIsInterruptible() throws Exception {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        try (InputStream first = session.open(files.get(0), generation)) {
            java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
            Thread waiting = Thread.ofVirtual().start(() -> {
                try {
                    read(files.get(1), generation);
                } catch (Throwable e) {
                    failure.set(e);
                }
            });
            sleep(Duration.ofMillis(100));
            waiting.interrupt();
            waiting.join(2000);
            assertInstanceOf(java.io.InterruptedIOException.class, failure.get());
        }
        assertArrayEquals(photo.content(), read(files.get(0), generation), "the gate is free again");
    }

    // review finding 1: a failure of one file does not close the device for the others

    @Test
    public void fileDeletedOnThePhoneDoesNotCloseTheDevice() throws IOException {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        try (MtpDevice device = devices.open(phone.info)) {
            device.delete(device.children(device.children(device.storages().getFirst()).getFirst()).stream()
                    .filter(o -> o.name().equals("IMG_1.jpg")).findFirst().orElseThrow());
        }
        assertThrows(java.nio.file.NoSuchFileException.class, () -> read(files.get(0), generation));
        assertEquals(0, phone.closes.get() - 1, "only the extra opening of the test was closed");
        assertEquals(20, read(files.get(1), generation).length, "the same opening still reads");
    }

    @Test
    public void refusedDeleteDoesNotCloseTheDevice() throws IOException {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        phone.deleteFailure = new IOException("Delete failed (0x80070005)");
        assertThrows(IOException.class, () -> session.delete(files.get(0), generation));
        assertEquals(0, phone.closes.get());
        assertEquals(1, devices.opens.get());
    }

    @Test
    public void deviceFailureDuringAListingClosesOnlyAtItsEnd() throws IOException {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        session.acquire(); // a listing runs
        phone.readFailure = new IOException("Read failed (0x802A0006)");
        assertThrows(IOException.class, () -> read(files.get(0), generation));
        assertEquals(0, phone.closes.get(), "the listing still uses the device");
        session.release();
        assertEquals(1, phone.closes.get(), "closed once the listing ends");
    }

    @Test
    public void failureOfAnOldOpeningDoesNotCloseTheNewOne() throws IOException {
        List<MtpObject> files = listCamera();
        MtpDevice old = session.device();
        session.close();
        session.device(); // opened again
        session.failed(old);
        assertEquals(1, phone.closes.get(), "only the first opening");
        assertEquals(20, read(files.get(1), session.generation() - 1).length);
    }

    // review finding 2: a delete is a transfer too

    @Test
    public void deleteWaitsForAnOpenStream() throws Exception {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        InputStream open = session.open(files.get(0), generation);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var delete = executor.submit(() -> {
                session.delete(files.get(1), generation);
                return null;
            });
            sleep(Duration.ofMillis(100));
            assertFalse(delete.isDone(), "waits while a stream is open");
            open.close();
            delete.get(2, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertEquals(List.of("Storage/Camera/IMG_2.jpg"), phone.deleted);
    }

    // review finding 3: a large file left unfinished is not drained, the device is opened again

    @Test
    public void openingLeftNeedingAReopenIsClosedAfterTheStream() throws IOException {
        List<MtpObject> files = listCamera();
        int generation = session.generation();
        phone.reopenAfterUnfinished = true;
        try (InputStream in = session.open(files.get(1), generation)) {
            assertEquals(4, in.readNBytes(4).length);
        }
        assertEquals(1, phone.closes.get(), "closed for a fresh opening");
        assertEquals(20, read(files.get(1), generation).length, "found again in the new opening");
        assertEquals(2, devices.opens.get());
    }

    @Test
    public void longListingIsNotClosedWhenIdle() throws Exception {
        session.acquire();
        sleep(IDLE.multipliedBy(4));
        assertEquals(0, phone.closes.get(), "a listing runs");
        session.release();
        sleep(IDLE.multipliedBy(4));
        assertEquals(1, phone.closes.get());
    }

    @Test
    public void afterAllClosesOnlyWhenIdle() throws IOException {
        List<MtpObject> files = listCamera();
        InputStream in = session.open(files.getFirst(), session.generation());
        session.closeIfIdle();
        assertEquals(0, phone.closes.get(), "a stream is open");
        in.close();
        session.closeIfIdle();
        assertEquals(1, phone.closes.get());
    }
}
