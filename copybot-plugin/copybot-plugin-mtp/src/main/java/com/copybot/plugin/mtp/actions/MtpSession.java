package com.copybot.plugin.mtp.actions;

import com.copybot.plugin.mtp.device.MtpDevice;
import com.copybot.plugin.mtp.device.MtpDeviceInfo;
import com.copybot.plugin.mtp.device.MtpDevices;
import com.copybot.plugin.mtp.device.MtpObject;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.file.NoSuchFileException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * The device of a step (spec mtp-input §6.2): found and opened at its first use, then kept for the reads and the
 * deletions that follow, one stream open at a time (the others wait); closed once idle (no listing running, no
 * stream open, nothing done for {@code idle}), at the end of a phase when idle ({@link #closeIfIdle()}), and after a
 * failure of the device. A later use opens it again: a new generation, whose objects are found again by their
 * persistent ids.
 */
class MtpSession {

    /** The localised texts of the action. */
    interface Messages {
        String get(String key, Object... args);
    }

    static final Duration DEFAULT_IDLE = Duration.ofSeconds(60);

    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "mtp-idle");
        thread.setDaemon(true);
        return thread;
    });

    private final MtpDevices devices;
    private final String deviceQuery;
    private final Messages messages;
    private final Duration idle;
    private final ScheduledExecutorService timer;

    /**
     * One transfer at a time: an MTP device serves one object at a time, a second stream opened while one is open
     * fails (0x800700AA, 0x802A0002 on the phone of the tests). The next read waits until the open stream is closed.
     */
    private final Semaphore transfer = new Semaphore(1, true);

    private MtpDevice device;
    /** The open device failed or must be opened again: closed as soon as nobody uses it. */
    private boolean broken;
    private int generation;
    /** The listings running and the streams open: the device is not idle while any. */
    private int users;
    private long lastUse;

    MtpSession(MtpDevices devices, String deviceQuery, Messages messages) {
        this(devices, deviceQuery, messages, DEFAULT_IDLE, TIMER);
    }

    MtpSession(MtpDevices devices, String deviceQuery, Messages messages, Duration idle,
               ScheduledExecutorService timer) {
        this.devices = devices;
        this.deviceQuery = deviceQuery;
        this.messages = messages;
        this.idle = idle;
        this.timer = timer;
    }

    /**
     * The device, found and opened when it is not open.
     *
     * @throws MtpFailure no device, several without a query, none matching the query
     */
    synchronized MtpDevice device() throws IOException {
        closeIfBroken();
        if (device == null) {
            device = devices.open(find(devices.list()));
            generation++;
        }
        touch();
        return device;
    }

    /** The generation of the open device: its objects' ids are valid in it only. */
    synchronized int generation() {
        return generation;
    }

    /** The device for a listing: not closed when idle until {@link #release()}. */
    synchronized MtpDevice acquire() throws IOException {
        MtpDevice acquired = device();
        users++;
        return acquired;
    }

    synchronized void release() {
        users--;
        closeIfBroken();
        touch();
    }

    /**
     * The device failed (a listing, a read): closed as soon as nobody uses it (the listing running, the stream
     * open), so that the next use opens it again; nothing when that opening is already closed and replaced.
     */
    synchronized void failed(MtpDevice failing) {
        if (failing != null && device == failing) {
            broken = true;
            closeIfBroken();
        }
    }

    private void closeIfBroken() {
        if (broken && users == 0) {
            closeDevice();
        }
    }

    /** Closes the device unless a listing runs or a stream is open (the end of a phase). */
    synchronized void closeIfIdle() {
        if (users == 0) {
            closeDevice();
        }
    }

    synchronized void close() {
        closeDevice();
    }

    /**
     * Reads a file listed in {@code listedIn} (a generation), once no other transfer runs.
     *
     * @throws java.nio.file.NoSuchFileException the file is not on the device anymore (the device stays open)
     * @throws IOException                       the device failed (it is then closed once unused)
     */
    InputStream open(MtpObject listed, int listedIn) throws IOException {
        acquireTransfer();
        MtpDevice current = null;
        MtpObject file;
        InputStream in;
        synchronized (this) {
            try {
                current = device();
                file = current(current, listed, listedIn)
                        .orElseThrow(() -> new NoSuchFileException(listed.name()));
                in = current.open(file);
            } catch (NoSuchFileException e) {
                transfer.release();
                throw e;
            } catch (IOException | RuntimeException e) {
                transfer.release();
                failed(current);
                throw e;
            }
            users++;
        }
        MtpDevice opening = current;
        return new FilterInputStream(in) {
            private boolean closed;

            @Override
            public int read() throws IOException {
                try {
                    return super.read();
                } catch (IOException e) {
                    failed(opening);
                    throw e;
                }
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                try {
                    return in.read(b, off, len);
                } catch (IOException e) {
                    failed(opening);
                    throw e;
                }
            }

            @Override
            public void close() throws IOException {
                if (closed) {
                    return;
                }
                closed = true;
                try {
                    super.close();
                } finally {
                    transfer.release();
                    if (opening.needsReopen()) {
                        failed(opening);
                    }
                    release();
                }
            }
        };
    }

    /**
     * Deletes a file listed in {@code listedIn}, once no other transfer runs (a deletion is a request the device
     * cannot serve during a transfer); nothing when it is not on the device anymore. A refused deletion (a
     * read-only file) leaves the device open.
     */
    void delete(MtpObject listed, int listedIn) throws IOException {
        acquireTransfer();
        try {
            synchronized (this) {
                MtpDevice current = device();
                Optional<MtpObject> file = current(current, listed, listedIn);
                if (file.isPresent()) {
                    current.delete(file.get());
                }
            }
        } finally {
            transfer.release();
        }
    }

    /** Waits for the transfer, outside the lock: the stream holding it closes through the lock. */
    private void acquireTransfer() throws InterruptedIOException {
        try {
            transfer.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while waiting for the device");
        }
    }

    /** The listed object in the open generation: itself when listed in it, else found by its persistent id. */
    private Optional<MtpObject> current(MtpDevice current, MtpObject listed, int listedIn) throws IOException {
        if (listedIn == generation) {
            return Optional.of(listed);
        }
        return listed.persistentId() == null ? Optional.empty() : current.findByPersistentId(listed.persistentId());
    }

    private void closeDevice() {
        broken = false;
        if (device != null) {
            device.close();
            device = null;
        }
    }

    /** Notes a use, and checks once idle has passed whether the device can be closed. */
    private void touch() {
        lastUse = System.nanoTime();
        timer.schedule(this::closeIfExpired, idle.toNanos(), TimeUnit.NANOSECONDS);
    }

    private synchronized void closeIfExpired() {
        if (users == 0 && device != null && System.nanoTime() - lastUse >= idle.toNanos()) {
            closeDevice();
        }
    }

    private MtpDeviceInfo find(List<MtpDeviceInfo> plugged) throws MtpFailure {
        if (deviceQuery == null || deviceQuery.isBlank()) {
            if (plugged.isEmpty()) {
                throw new MtpFailure(messages.get("list.error.no-device"));
            }
            if (plugged.size() > 1) {
                throw new MtpFailure(messages.get("list.error.several-devices", names(plugged)));
            }
            return plugged.getFirst();
        }
        return plugged.stream().filter(info -> info.matches(deviceQuery)).findFirst()
                .orElseThrow(() -> new MtpFailure(messages.get("list.error.unknown-device", deviceQuery.strip(),
                        plugged.isEmpty() ? "-" : names(plugged))));
    }

    /** "Xiaomi MI 9 (6153B161), Google Pixel 8 (P8SERIAL)". */
    private static String names(List<MtpDeviceInfo> plugged) {
        return plugged.stream()
                .map(info -> info.serial() == null || info.serial().isBlank()
                        ? info.displayName() : info.displayName() + " (" + info.serial() + ")")
                .collect(Collectors.joining(", "));
    }
}
