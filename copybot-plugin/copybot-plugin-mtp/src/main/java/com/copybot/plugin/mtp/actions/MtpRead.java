package com.copybot.plugin.mtp.actions;

import com.copybot.plugin.api.action.AbstractActionWithConfig;
import com.copybot.plugin.api.action.IInAction;
import com.copybot.plugin.api.action.ListingSink;
import com.copybot.plugin.api.action.WorkItem;
import com.copybot.plugin.mtp.MtpText;
import com.copybot.plugin.mtp.device.MtpDevice;
import com.copybot.plugin.mtp.device.MtpDevices;
import com.copybot.plugin.mtp.device.MtpObject;
import com.copybot.plugin.mtp.wpd.WpdDevices;
import com.google.gson.JsonElement;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

/**
 * The input of a phone or a camera plugged in over USB, {@code mtp.read} (spec mtp-input §4, §5): lists a folder of
 * the device (its tree, unless not recursive), each file an item read from the device at each open, deleted from it
 * by the out step's deleteSource. Windows only.
 * <p>
 * The folder is found by names, case-insensitive, the storage's name first unless the device has one storage. Each
 * folder lists its files (names in order), then its sub-folders' trees, then is signalled done. Left out: a name
 * starting with a dot, an object the device marks hidden, a file of unknown size (logged), the files under minSize
 * and those the globs leave out.
 */
public class MtpRead extends AbstractActionWithConfig<MtpReadConfig> implements IInAction {

    private static final System.Logger LOGGER = System.getLogger(MtpRead.class.getName());
    private static final String CODE = "mtp.read";
    private static final Comparator<MtpObject> BY_NAME = Comparator.comparing(MtpObject::name);

    private final MtpDevices devices;
    private final boolean windows;

    private volatile MtpReadConfig config;
    private volatile String folder;
    private volatile MtpGlobs globs;
    private volatile MtpSession session;

    /** The devices WPD sees; on another system the configuration is refused (no native call is made). */
    public MtpRead() {
        this(new WpdDevices(), System.getProperty("os.name", "").startsWith("Windows"));
    }

    MtpRead(MtpDevices devices, boolean windows) {
        this.devices = devices;
        this.windows = windows;
    }

    @Override
    protected Class<MtpReadConfig> getConfigClass() {
        return MtpReadConfig.class;
    }

    /**
     * @throws IllegalArgumentException the folder is missing or holds "." or "..", a glob is not valid, minSize is
     *                                  negative, this system is not Windows
     */
    @Override
    public void loadConfig(JsonElement json) {
        super.loadConfig(json);
        MtpReadConfig loaded = getConfig();
        if (loaded == null || loaded.folder() == null || loaded.folder().isBlank()) {
            throw new IllegalArgumentException(message("read.error.no-folder", CODE));
        }
        if (loaded.minSize() != null && loaded.minSize() < 0) {
            throw new IllegalArgumentException(message("read.error.min-size", CODE));
        }
        String normalized = normalize(loaded.folder());
        if (normalized == null) {
            throw new IllegalArgumentException(message("read.error.invalid-folder", CODE, loaded.folder()));
        }
        try {
            globs = new MtpGlobs(loaded.include(), loaded.exclude());
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException(message("read.error.invalid-glob", CODE, e.getPattern()), e);
        }
        if (!windows) {
            throw new IllegalArgumentException(message("read.error.not-windows", CODE));
        }
        folder = normalized;
        config = loaded;
        session = new MtpSession(devices, loaded.device(), this::message);
    }

    /** The folder of the configuration, its names joined by '/'. */
    String folder() {
        return folder;
    }

    /** The names of a folder ('/' or '\' between them) joined by '/'; null when one is "." or "..". */
    static String normalize(String folder) {
        List<String> names = new ArrayList<>();
        for (String name : folder.strip().split("[/\\\\]")) {
            String stripped = name.strip();
            if (stripped.equals(".") || stripped.equals("..")) {
                return null;
            }
            if (!stripped.isEmpty()) {
                names.add(stripped);
            }
        }
        return names.isEmpty() ? null : String.join("/", names);
    }

    /** The device, also for the listing (a null item): "usb:mtp:" and the device query, "*" when absent. */
    @Override
    public Set<String> requiredResources(WorkItem item) {
        String device = config.device();
        return Set.of("usb:mtp:" + (device == null || device.isBlank() ? "*" : device.strip().toLowerCase(Locale.ROOT)));
    }

    @Override
    public boolean signalsFolders() {
        return true;
    }

    @Override
    public void listFiles(Consumer<WorkItem> workItemConsumer) {
        listFiles(new ListingSink() {
            @Override
            public void item(WorkItem item) {
                workItemConsumer.accept(item);
            }

            @Override
            public void folderDone(String folder) {
                // a plain consumer has no use for the end of a folder
            }
        });
    }

    /** @throws IllegalStateException no device, folder not found, or the device failed */
    @Override
    public void listFiles(ListingSink sink) {
        MtpSession current = session;
        String[] where = {folder};
        MtpDevice device;
        try {
            device = current.acquire();
        } catch (MtpFailure e) {
            throw new IllegalStateException(e.getMessage(), e);
        } catch (IOException e) {
            throw new IllegalStateException(message("list.error.io", CODE, where[0], detail(e)), e);
        }
        try {
            int generation = current.generation();
            String base = "mtp://" + device.info().displayName();
            where[0] = base + "/" + folder;
            List<MtpObject> path = resolve(device);
            String root = base + "/" + path.stream().map(MtpObject::name).collect(Collectors.joining("/"));
            sink.root(root);
            walk(device, new Listing(current, generation, sink), path.getLast(), root, "", where);
        } catch (MtpFailure e) {
            throw new IllegalStateException(e.getMessage(), e);
        } catch (IOException e) {
            current.failed(device);
            throw new IllegalStateException(message("list.error.io", CODE, where[0], detail(e)), e);
        } finally {
            current.release();
        }
    }

    /** Closes the device unless a stream is still open; it opens again for a later read (see {@link MtpSession}). */
    @Override
    public void afterAll() {
        MtpSession current = session;
        if (current != null) {
            current.closeIfIdle();
        }
    }

    /** What the items of a listing need: the session, the generation they are listed in, the sink. */
    private record Listing(MtpSession session, int generation, ListingSink sink) {
    }

    /** The storage and the folders down to the configured folder. */
    private List<MtpObject> resolve(MtpDevice device) throws IOException {
        List<MtpObject> storages = device.storages();
        if (storages.isEmpty()) {
            throw new MtpFailure(message("list.error.no-storage", CODE));
        }
        String[] names = folder.split("/");
        List<MtpObject> path = new ArrayList<>();
        int next = 0;
        MtpObject storage = named(storages, names[0]);
        if (storage != null) {
            next = 1;
        } else if (storages.size() == 1) {
            storage = storages.getFirst();
        } else {
            throw notFound(storages);
        }
        path.add(storage);
        for (int i = next; i < names.length; i++) {
            List<MtpObject> folders = device.children(path.getLast()).stream().filter(MtpObject::folder).toList();
            MtpObject found = named(folders, names[i]);
            if (found == null) {
                throw notFound(folders);
            }
            path.add(found);
        }
        return path;
    }

    private static MtpObject named(List<MtpObject> objects, String name) {
        return objects.stream().filter(o -> o.name().equalsIgnoreCase(name)).findFirst().orElse(null);
    }

    private MtpFailure notFound(List<MtpObject> available) {
        String names = available.stream().filter(o -> !o.hidden() && !o.name().startsWith("."))
                .map(MtpObject::name).sorted().collect(Collectors.joining(", "));
        return new MtpFailure(message("list.error.folder-not-found", CODE, folder, names.isEmpty() ? "-" : names));
    }

    /**
     * Lists a folder: its files, then its sub-folders' trees (names in order), then tells it done.
     *
     * @param relative the folder relative to the listed one, "" for it, else ending with '/'
     */
    private void walk(MtpDevice device, Listing listing, MtpObject dir, String display, String relative,
                      String[] where) throws IOException {
        where[0] = display;
        List<MtpObject> children = new ArrayList<>(device.children(dir));
        children.sort(BY_NAME);
        long minSize = config.minSize() == null ? 0 : config.minSize();
        List<MtpObject> folders = new ArrayList<>();
        for (MtpObject child : children) {
            if (child.name().startsWith(".") || child.hidden()) {
                continue;
            }
            if (child.folder()) {
                folders.add(child);
            } else if (child.size() < 0) {
                LOGGER.log(System.Logger.Level.WARNING, "{0}: {1}/{2} has no size, left out", CODE, display, child.name());
            } else if (child.size() >= minSize && globs.selected(relative + child.name())) {
                listing.sink().item(item(listing, display, child));
            }
        }
        if (config.recursive() == null || config.recursive()) {
            for (MtpObject sub : folders) {
                String subRelative = relative + sub.name();
                if (!globs.excludedFolder(subRelative)) {
                    walk(device, listing, sub, display + "/" + sub.name(), subRelative + "/", where);
                }
            }
        }
        listing.sink().folderDone(display);
    }

    private WorkItem item(Listing listing, String dir, MtpObject file) {
        String display = dir + "/" + file.name();
        Instant lastModified = file.lastModified() != null ? file.lastModified() : Instant.EPOCH;
        MtpSession current = listing.session();
        int generation = listing.generation();
        return WorkItem.remote(file.name(), dir, display, file.size(), lastModified,
                () -> open(current, file, generation, display),
                () -> current.delete(file, generation));
    }

    /** @throws UncheckedIOException the device failed to open the file */
    private InputStream open(MtpSession current, MtpObject file, int generation, String display) {
        try {
            return current.open(file, generation);
        } catch (IOException e) {
            throw new UncheckedIOException(message("read.error.open", display, detail(e)), e);
        }
    }

    private static String detail(Throwable e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    String message(String key, Object... args) {
        return MtpText.message(getPlugin(), key, args);
    }
}
