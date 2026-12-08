package com.copybot.plugin.mtp;

import com.copybot.plugin.mtp.device.MtpDevice;
import com.copybot.plugin.mtp.device.MtpDeviceInfo;
import com.copybot.plugin.mtp.device.MtpDevices;
import com.copybot.plugin.mtp.device.MtpObject;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Devices in memory: a tree of storages, folders and files per device. Each opening numbers the objects anew (as WPD
 * may), and counts what is done (openings, closings, listed folders, deletions); failures can be injected.
 */
public final class FakeDevices implements MtpDevices {

    private final List<Device> devices = new ArrayList<>();
    public final AtomicInteger opens = new AtomicInteger();
    public volatile IOException listFailure;

    public Device add(String manufacturer, String model, String serial) {
        Device device = new Device(new MtpDeviceInfo("dev" + devices.size(), manufacturer, model, "", serial));
        devices.add(device);
        return device;
    }

    @Override
    public List<MtpDeviceInfo> list() throws IOException {
        if (listFailure != null) {
            throw listFailure;
        }
        return devices.stream().map(d -> d.info).toList();
    }

    @Override
    public MtpDevice open(MtpDeviceInfo info) {
        opens.incrementAndGet();
        Device device = devices.stream().filter(d -> d.info.equals(info)).findFirst().orElseThrow();
        return device.new Session(opens.get());
    }

    /** A node of a device's tree. */
    public static final class Node {
        final String name;
        final boolean folder;
        final String persistentId;
        final List<Node> children = new ArrayList<>();
        Node parent;
        boolean hidden;
        byte[] content = new byte[0];
        Long size;
        Instant lastModified;

        Node(String name, boolean folder, String persistentId) {
            this.name = name;
            this.folder = folder;
            this.persistentId = persistentId;
        }

        public Node folder(String name) {
            return add(new Node(name, true, null));
        }

        public Node file(String name, int size, Instant lastModified) {
            Node file = add(new Node(name, false, null));
            file.content = new byte[size];
            for (int i = 0; i < size; i++) {
                file.content[i] = (byte) (name.hashCode() + i);
            }
            file.lastModified = lastModified;
            return file;
        }

        public Node hidden() {
            hidden = true;
            return this;
        }

        public Node unknownSize() {
            size = -1L;
            return this;
        }

        public byte[] content() {
            return content.clone();
        }

        private Node add(Node child) {
            Node created = new Node(child.name, child.folder, "puid-" + System.identityHashCode(child));
            created.content = child.content;
            created.parent = this;
            children.add(created);
            return created;
        }

        long size() {
            return size != null ? size : content.length;
        }
    }

    /** A device: its tree, and what was done to it. */
    public final class Device {
        public final MtpDeviceInfo info;
        private final Node root = new Node("", true, null);
        public final List<String> listedFolders = new ArrayList<>();
        public final List<String> deleted = new ArrayList<>();
        public final AtomicInteger closes = new AtomicInteger();
        /** The streams open now: a second one at once fails, as on a real device. */
        public final AtomicInteger openStreams = new AtomicInteger();
        public volatile IOException readFailure;
        public volatile IOException deleteFailure;
        /** A stream closed before its end leaves the opening needing a reopen (a large file not drained). */
        public volatile boolean reopenAfterUnfinished;

        Device(MtpDeviceInfo info) {
            this.info = info;
        }

        public Node storage(String name) {
            return root.folder(name);
        }

        /** An opening: the nodes numbered for it. */
        final class Session implements MtpDevice {
            private final int generation;
            private final Map<String, Node> byId = new HashMap<>();
            private final Map<Node, String> ids = new HashMap<>();
            private volatile boolean closed;
            private volatile boolean needsReopen;

            @Override
            public boolean needsReopen() {
                return needsReopen;
            }

            Session(int generation) {
                this.generation = generation;
            }

            private MtpObject object(Node node) {
                String id = ids.computeIfAbsent(node, n -> "g" + generation + "-" + ids.size());
                byId.put(id, node);
                Long size = node.folder ? 0 : node.size();
                return new MtpObject(id, node.persistentId, node.name, node.folder, node.hidden, size,
                        node.lastModified);
            }

            private Node node(MtpObject object) throws IOException {
                if (closed) {
                    throw new IOException("closed");
                }
                Node node = byId.get(object.id());
                if (node == null || node.parent == null || !node.parent.children.contains(node)) {
                    throw new java.nio.file.NoSuchFileException(object.name());
                }
                return node;
            }

            @Override
            public MtpDeviceInfo info() {
                return info;
            }

            @Override
            public List<MtpObject> storages() throws IOException {
                if (closed) {
                    throw new IOException("closed");
                }
                return root.children.stream().map(this::object).toList();
            }

            @Override
            public List<MtpObject> children(MtpObject parent) throws IOException {
                if (listFailure != null) {
                    throw listFailure;
                }
                Node node = node(parent);
                listedFolders.add(path(node));
                // reversed: the action must sort
                List<MtpObject> children = new ArrayList<>(node.children.stream().map(this::object).toList());
                java.util.Collections.reverse(children);
                return children;
            }

            @Override
            public InputStream open(MtpObject file) throws IOException {
                Node node = node(file);
                // as a real device: one transfer at a time
                if (openStreams.getAndIncrement() > 0) {
                    openStreams.decrementAndGet();
                    throw new IOException("busy (0x800700AA)");
                }
                return new FilterInputStream(new ByteArrayInputStream(node.content)) {
                    private boolean closed;

                    @Override
                    public void close() throws IOException {
                        if (!closed) {
                            closed = true;
                            if (reopenAfterUnfinished && in.available() > 0) {
                                needsReopen = true;
                            }
                            openStreams.decrementAndGet();
                        }
                        super.close();
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        if (readFailure != null) {
                            throw readFailure;
                        }
                        return super.read(b, off, len);
                    }

                    @Override
                    public int read() throws IOException {
                        if (readFailure != null) {
                            throw readFailure;
                        }
                        return super.read();
                    }
                };
            }

            @Override
            public void delete(MtpObject file) throws IOException {
                if (closed) {
                    throw new IOException("closed");
                }
                if (openStreams.get() > 0) {
                    throw new IOException("busy (0x800700AA)"); // as a transfer: one at a time
                }
                if (deleteFailure != null) {
                    throw deleteFailure;
                }
                Node node = byId.get(file.id());
                if (node == null || !node.parent.children.remove(node)) {
                    return;
                }
                deleted.add(path(node));
            }

            @Override
            public Optional<MtpObject> findByPersistentId(String persistentId) throws IOException {
                if (closed) {
                    throw new IOException("closed");
                }
                return find(root, persistentId).map(this::object);
            }

            private Optional<Node> find(Node node, String persistentId) {
                for (Node child : node.children) {
                    if (persistentId.equals(child.persistentId)) {
                        return Optional.of(child);
                    }
                    Optional<Node> found = find(child, persistentId);
                    if (found.isPresent()) {
                        return found;
                    }
                }
                return Optional.empty();
            }

            @Override
            public void close() {
                if (!closed) {
                    closed = true;
                    closes.incrementAndGet();
                }
            }
        }
    }

    /** "storage/folder/name". */
    static String path(Node node) {
        List<String> names = new ArrayList<>();
        for (Node n = node; n != null && n.parent != null; n = n.parent) {
            names.addFirst(n.name);
        }
        return String.join("/", names);
    }
}
