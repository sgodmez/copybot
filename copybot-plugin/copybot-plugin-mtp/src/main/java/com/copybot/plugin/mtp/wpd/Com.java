package com.copybot.plugin.mtp.wpd;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT_UNALIGNED;

/**
 * The little of COM the WPD calls need, through the JDK's foreign function access (spec mtp-input §6.1): GUIDs and
 * property keys in native memory, calls through an interface's table of methods, HRESULTs turned into
 * {@link IOException}s, UTF-16 strings. The functions of ole32 are looked up at their first use only (the plugin is
 * loaded, and these layouts tested, on every system).
 */
final class Com {

    /** S_FALSE: a success (e.g. the end of an enumeration). */
    static final int S_FALSE = 1;

    private static final Linker LINKER = Linker.nativeLinker();
    /** The handles of the methods called through a table, by descriptor (the target is their first argument). */
    private static final Map<FunctionDescriptor, MethodHandle> VIRTUAL = new ConcurrentHashMap<>();

    private Com() {
    }

    /** The functions of ole32, looked up when first used. */
    private static final class Ole32 {
        private static final SymbolLookup LIBRARY = SymbolLookup.libraryLookup("ole32", Arena.global());
        static final MethodHandle CO_INITIALIZE_EX = function("CoInitializeEx", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        static final MethodHandle CO_CREATE_INSTANCE = function("CoCreateInstance",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
        static final MethodHandle CO_TASK_MEM_FREE = function("CoTaskMemFree", FunctionDescriptor.ofVoid(ADDRESS));
        static final MethodHandle CO_TASK_MEM_ALLOC = function("CoTaskMemAlloc", FunctionDescriptor.of(ADDRESS, JAVA_LONG));
        static final MethodHandle PROP_VARIANT_CLEAR = function("PropVariantClear", FunctionDescriptor.of(JAVA_INT, ADDRESS));

        private static MethodHandle function(String name, FunctionDescriptor descriptor) {
            return LINKER.downcallHandle(LIBRARY.find(name).orElseThrow(), descriptor);
        }
    }

    /** A GUID ("0af10cec-2ecd-4b92-9581-34f6ae0637f3") in its native layout: 16 bytes, the first three parts little-endian. */
    static MemorySegment guid(Arena arena, String text) {
        String[] parts = text.split("-");
        MemorySegment guid = arena.allocate(16, 4);
        guid.set(JAVA_INT_UNALIGNED, 0, (int) Long.parseLong(parts[0], 16));
        guid.set(JAVA_SHORT_UNALIGNED, 4, (short) Integer.parseInt(parts[1], 16));
        guid.set(JAVA_SHORT_UNALIGNED, 6, (short) Integer.parseInt(parts[2], 16));
        String rest = parts[3] + parts[4];
        for (int i = 0; i < 8; i++) {
            guid.set(JAVA_BYTE, 8 + i, (byte) Integer.parseInt(rest.substring(2 * i, 2 * i + 2), 16));
        }
        return guid;
    }

    /** The text of a GUID in native memory, lower-case. */
    static String guidText(MemorySegment guid) {
        MemorySegment g = guid.reinterpret(16);
        StringBuilder text = new StringBuilder(String.format("%08x-%04x-%04x-", g.get(JAVA_INT_UNALIGNED, 0),
                g.get(JAVA_SHORT_UNALIGNED, 4), g.get(JAVA_SHORT_UNALIGNED, 6)));
        for (int i = 8; i < 16; i++) {
            if (i == 10) {
                text.append('-');
            }
            text.append(String.format("%02x", g.get(JAVA_BYTE, i)));
        }
        return text.toString();
    }

    /** A PROPERTYKEY: the GUID of its set, then its id; 20 bytes. */
    static MemorySegment propertyKey(Arena arena, String fmtid, int pid) {
        MemorySegment key = arena.allocate(20, 4);
        key.copyFrom(guid(arena, fmtid));
        key.set(JAVA_INT_UNALIGNED, 16, pid);
        return key;
    }

    /** A UTF-16 string ending with a 0, as Windows reads them. */
    static MemorySegment wide(Arena arena, String text) {
        byte[] bytes = (text + "\0").getBytes(StandardCharsets.UTF_16LE);
        MemorySegment wide = arena.allocate(bytes.length, 2);
        wide.copyFrom(MemorySegment.ofArray(bytes));
        return wide;
    }

    /** The UTF-16 string ending with a 0 at this address. */
    static String readWide(MemorySegment address) {
        MemorySegment text = address.reinterpret(Long.MAX_VALUE);
        long length = 0;
        while (text.get(JAVA_SHORT_UNALIGNED, 2 * length) != 0) {
            length++;
        }
        byte[] bytes = new byte[(int) (2 * length)];
        MemorySegment.copy(text, JAVA_BYTE, 0, bytes, 0, bytes.length);
        return new String(bytes, StandardCharsets.UTF_16LE);
    }

    /** A string that COM allocated for the caller: read, then freed. */
    static String takeWide(MemorySegment address) {
        try {
            return readWide(address);
        } finally {
            free(address);
        }
    }

    /** A copy of a string in memory COM frees (CoTaskMemAlloc), for a PROPVARIANT the callee or PropVariantClear frees. */
    static MemorySegment taskWide(String text) {
        byte[] bytes = (text + "\0").getBytes(StandardCharsets.UTF_16LE);
        try {
            MemorySegment memory = ((MemorySegment) Ole32.CO_TASK_MEM_ALLOC.invokeExact((long) bytes.length))
                    .reinterpret(bytes.length);
            memory.copyFrom(MemorySegment.ofArray(bytes));
            return memory;
        } catch (Throwable e) {
            throw rethrow(e);
        }
    }

    static void free(MemorySegment address) {
        try {
            Ole32.CO_TASK_MEM_FREE.invokeExact(address);
        } catch (Throwable e) {
            throw rethrow(e);
        }
    }

    /** Frees what a PROPVARIANT holds (a string, ...), and empties it. */
    static void clearPropVariant(MemorySegment propVariant) {
        try {
            int ignored = (int) Ole32.PROP_VARIANT_CLEAR.invokeExact(propVariant);
        } catch (Throwable e) {
            throw rethrow(e);
        }
    }

    /** Joins the calling thread to the multithreaded apartment; once per thread, before any other call. */
    static void initializeThread() throws IOException {
        try {
            int hr = (int) Ole32.CO_INITIALIZE_EX.invokeExact(MemorySegment.NULL, 0 /* COINIT_MULTITHREADED */);
            check(hr, "CoInitializeEx");
        } catch (IOException e) {
            throw e;
        } catch (Throwable e) {
            throw rethrow(e);
        }
    }

    /** A new object of a class (in process), as the interface asked; the caller releases it. */
    static MemorySegment create(String clsid, String iid) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ADDRESS);
            int hr = (int) Ole32.CO_CREATE_INSTANCE.invokeExact(guid(arena, clsid), MemorySegment.NULL,
                    1 /* CLSCTX_INPROC_SERVER */, guid(arena, iid), out);
            check(hr, "CoCreateInstance " + clsid);
            return out.get(ADDRESS, 0);
        } catch (IOException e) {
            throw e;
        } catch (Throwable e) {
            throw rethrow(e);
        }
    }

    /**
     * Calls the method at {@code index} of an interface's table, the object as first argument, and gives its
     * HRESULT.
     *
     * @param arguments the layouts of the arguments after the object; every method returns an HRESULT
     */
    static int call(MemorySegment object, int index, FunctionDescriptor arguments, Object... values) {
        MemorySegment table = object.reinterpret(ADDRESS.byteSize()).get(ADDRESS, 0)
                .reinterpret(ADDRESS.byteSize() * (index + 1));
        MemorySegment method = table.getAtIndex(ADDRESS, index);
        MethodHandle handle = VIRTUAL.computeIfAbsent(arguments, Com::virtualHandle);
        List<Object> all = new ArrayList<>(values.length + 2);
        all.add(method);
        all.add(object);
        all.addAll(List.of(values));
        try {
            return (int) handle.invokeWithArguments(all);
        } catch (Throwable e) {
            throw rethrow(e);
        }
    }

    /** The descriptor of a method's arguments after the object. */
    static FunctionDescriptor args(MemoryLayout... layouts) {
        return FunctionDescriptor.of(JAVA_INT, layouts);
    }

    private static MethodHandle virtualHandle(FunctionDescriptor arguments) {
        List<MemoryLayout> layouts = new ArrayList<>();
        layouts.add(ADDRESS);
        layouts.addAll(arguments.argumentLayouts());
        return LINKER.downcallHandle(FunctionDescriptor.of(JAVA_INT, layouts.toArray(MemoryLayout[]::new)));
    }

    /** IUnknown::Release of an interface pointer; nothing for NULL. */
    static void release(MemorySegment object) {
        if (object != null && !object.equals(MemorySegment.NULL)) {
            call(object, 2, args());
        }
    }

    /**
     * @throws IOException the HRESULT is a failure: the message names the call and the code, with a hint when the
     *                     code means a device gone or locked
     */
    static void check(int hr, String what) throws IOException {
        if (hr < 0) {
            throw new IOException(String.format("%s failed (0x%08X)%s", what, hr, hint(hr)));
        }
    }

    private static String hint(int hr) {
        return switch (hr) {
            case 0x80070005, 0x8007001F, 0x802A0006, 0x8007048F, 0x800700AA, 0x80070015 ->
                    ": device unplugged or locked?";
            default -> "";
        };
    }

    private static RuntimeException rethrow(Throwable e) {
        if (e instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (e instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(e);
    }
}
