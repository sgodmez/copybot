import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

import static java.lang.foreign.ValueLayout.*;

/** Throwaway spike: WPD via FFM. */
public class WpdSpike {
    static final Linker L = Linker.nativeLinker();
    static final Arena A = Arena.ofAuto();
    static final SymbolLookup OLE = SymbolLookup.libraryLookup("ole32", A);

    static MethodHandle fn(SymbolLookup lib, String name, FunctionDescriptor d) {
        return L.downcallHandle(lib.find(name).orElseThrow(), d);
    }

    static final MethodHandle CoInit = fn(OLE, "CoInitializeEx", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
    static final MethodHandle CoCreate = fn(OLE, "CoCreateInstance", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
    static final MethodHandle CoFree = fn(OLE, "CoTaskMemFree", FunctionDescriptor.ofVoid(ADDRESS));
    static final MethodHandle PvClear = fn(OLE, "PropVariantClear", FunctionDescriptor.of(JAVA_INT, ADDRESS));

    static MemorySegment guid(String s) {
        String[] p = s.split("-");
        MemorySegment g = A.allocate(16);
        g.set(JAVA_INT_UNALIGNED, 0, (int) Long.parseLong(p[0], 16));
        g.set(JAVA_SHORT_UNALIGNED, 4, (short) Integer.parseInt(p[1], 16));
        g.set(JAVA_SHORT_UNALIGNED, 6, (short) Integer.parseInt(p[2], 16));
        String rest = p[3] + p[4];
        for (int i = 0; i < 8; i++) g.set(JAVA_BYTE, 8 + i, (byte) Integer.parseInt(rest.substring(2 * i, 2 * i + 2), 16));
        return g;
    }

    static MemorySegment pkey(String g, int pid) {
        MemorySegment k = A.allocate(20);
        k.copyFrom(guid(g));
        k.set(JAVA_INT_UNALIGNED, 16, pid);
        return k;
    }

    static final String OBJ = "EF6B490D-5CD8-437A-AFFC-DA8B60EE4A3C";
    static final String DEV = "26D4979A-E643-4626-9E2B-736DC0C92FDC";
    static final MemorySegment K_NAME = pkey(OBJ, 4), K_PUID = pkey(OBJ, 5), K_CTYPE = pkey(OBJ, 7), K_HIDDEN = pkey(OBJ, 9),
            K_SIZE = pkey(OBJ, 11), K_ORIG = pkey(OBJ, 12), K_DCREATED = pkey(OBJ, 18), K_DMOD = pkey(OBJ, 19), K_DAUTH = pkey(OBJ, 20),
            K_CANDEL = pkey(OBJ, 26), K_FORMAT = pkey(OBJ, 6),
            K_SERIAL = pkey(DEV, 9), K_MODEL = pkey(DEV, 8), K_MANUF = pkey(DEV, 7), K_FRIENDLY = pkey(DEV, 12),
            K_RES_DEFAULT = pkey("E81E79BE-34F0-41BF-B53F-F1A06AE87842", 0);
    static final String FOLDER = "27E2E392-A111-48E0-AB0C-E17705A05F85".toLowerCase();
    static final String FUNC = "99ED0160-17FF-4C44-9D98-1D7A6F941921".toLowerCase();

    static int call(MemorySegment obj, int idx, FunctionDescriptor d, Object... args) {
        MemorySegment vt = obj.reinterpret(8).get(ADDRESS, 0).reinterpret(8L * 64);
        MemorySegment f = vt.getAtIndex(ADDRESS, idx);
        List<MemoryLayout> ps = new ArrayList<>();
        ps.add(ADDRESS);
        ps.addAll(d.argumentLayouts());
        MethodHandle h = L.downcallHandle(f, FunctionDescriptor.of(JAVA_INT, ps.toArray(MemoryLayout[]::new)));
        Object[] all = new Object[args.length + 1];
        all[0] = obj;
        System.arraycopy(args, 0, all, 1, args.length);
        try {
            return (int) h.invokeWithArguments(all);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    static FunctionDescriptor fd(MemoryLayout... l) { return FunctionDescriptor.of(JAVA_INT, l); }

    static void ok(int hr, String what) {
        if (hr < 0) throw new IllegalStateException(what + " failed hr=0x" + Integer.toHexString(hr));
    }

    static MemorySegment create(String clsid, String iid) throws Throwable {
        MemorySegment out = A.allocate(ADDRESS);
        ok((int) CoCreate.invoke(guid(clsid), MemorySegment.NULL, 1, guid(iid), out), "CoCreate " + clsid);
        return out.get(ADDRESS, 0);
    }

    static MemorySegment wstr(String s) {
        byte[] b = (s + "\0").getBytes(StandardCharsets.UTF_16LE);
        MemorySegment m = A.allocate(b.length);
        m.copyFrom(MemorySegment.ofArray(b));
        return m;
    }

    static String readW(MemorySegment p) {
        MemorySegment m = p.reinterpret(Long.MAX_VALUE);
        int n = 0;
        while (m.get(JAVA_SHORT_UNALIGNED, 2L * n) != 0) n++;
        byte[] b = new byte[2 * n];
        MemorySegment.copy(m, JAVA_BYTE, 0, b, 0, b.length);
        return new String(b, StandardCharsets.UTF_16LE);
    }

    static String takeW(MemorySegment p) throws Throwable {
        String s = readW(p);
        CoFree.invoke(p);
        return s;
    }

    // IPortableDeviceValues helpers
    static String getStr(MemorySegment vals, MemorySegment key) throws Throwable {
        MemorySegment out = A.allocate(ADDRESS);
        int hr = call(vals, 8, fd(ADDRESS, ADDRESS), key, out);
        return hr < 0 ? null : takeW(out.get(ADDRESS, 0));
    }

    static Long getU64(MemorySegment vals, MemorySegment key) {
        MemorySegment out = A.allocate(JAVA_LONG);
        int hr = call(vals, 14, fd(ADDRESS, ADDRESS), key, out);
        return hr < 0 ? null : out.get(JAVA_LONG, 0);
    }

    static String getGuid(MemorySegment vals, MemorySegment key) {
        MemorySegment out = A.allocate(16);
        int hr = call(vals, 28, fd(ADDRESS, ADDRESS), key, out);
        if (hr < 0) return null;
        return String.format("%08x-%04x-%04x-%02x%02x-%02x%02x%02x%02x%02x%02x", out.get(JAVA_INT_UNALIGNED, 0), out.get(JAVA_SHORT_UNALIGNED, 4), out.get(JAVA_SHORT_UNALIGNED, 6),
                out.get(JAVA_BYTE, 8), out.get(JAVA_BYTE, 9), out.get(JAVA_BYTE, 10), out.get(JAVA_BYTE, 11), out.get(JAVA_BYTE, 12), out.get(JAVA_BYTE, 13), out.get(JAVA_BYTE, 14), out.get(JAVA_BYTE, 15));
    }

    static String getAny(MemorySegment vals, MemorySegment key) throws Throwable {
        MemorySegment pv = A.allocate(24);
        int hr = call(vals, 6, fd(ADDRESS, ADDRESS), key, pv);
        if (hr < 0) return "<none 0x" + Integer.toHexString(hr) + ">";
        int vt = pv.get(JAVA_SHORT, 0) & 0xffff;
        String r;
        switch (vt) {
            case 7 -> { // VT_DATE
                double d = pv.get(JAVA_DOUBLE, 8);
                long ms = Math.round((d - 25569.0) * 86400000.0);
                r = "VT_DATE " + LocalDateTime.ofEpochSecond(Math.floorDiv(ms, 1000), (int) Math.floorMod(ms, 1000) * 1_000_000, ZoneOffset.UTC) + " (raw " + d + ")";
            }
            case 64 -> {
                long ft = pv.get(JAVA_LONG, 8);
                r = "VT_FILETIME " + Instant.ofEpochMilli(ft / 10000 - 11644473600000L);
            }
            case 31 -> r = "VT_LPWSTR " + readW(pv.get(ADDRESS, 8));
            case 11 -> r = "VT_BOOL " + pv.get(JAVA_SHORT, 8);
            case 19, 3 -> r = "VT_I4/UI4 " + pv.get(JAVA_INT, 8);
            case 21 -> r = "VT_UI8 " + pv.get(JAVA_LONG, 8);
            default -> r = "vt=" + vt;
        }
        PvClear.invoke(pv);
        return r;
    }

    static MemorySegment content, props;

    static MemorySegment values(String objId, MemorySegment... keys) throws Throwable {
        MemorySegment kc = create("de2d022d-2480-43be-97f0-d1fa2cf98f4f", "dada2357-e0ad-492e-98db-dd61c53ba353");
        for (MemorySegment k : keys) ok(call(kc, 5, fd(ADDRESS), k), "kc.Add");
        MemorySegment out = A.allocate(ADDRESS);
        ok(call(props, 5, fd(ADDRESS, ADDRESS, ADDRESS), wstr(objId), kc, out), "GetValues " + objId);
        return out.get(ADDRESS, 0);
    }

    static List<String> children(String parent) throws Throwable {
        MemorySegment out = A.allocate(ADDRESS);
        ok(call(content, 3, fd(JAVA_INT, ADDRESS, ADDRESS, ADDRESS), 0, wstr(parent), MemorySegment.NULL, out), "EnumObjects");
        MemorySegment en = out.get(ADDRESS, 0);
        List<String> ids = new ArrayList<>();
        MemorySegment arr = A.allocate(ADDRESS, 100);
        MemorySegment fetched = A.allocate(JAVA_INT);
        while (true) {
            int hr = call(en, 3, fd(JAVA_INT, ADDRESS, ADDRESS), 100, arr, fetched);
            ok(hr, "Next");
            int n = fetched.get(JAVA_INT, 0);
            for (int i = 0; i < n; i++) ids.add(takeW(arr.getAtIndex(ADDRESS, i)));
            if (hr == 1 || n == 0) break;
        }
        call(en, 2, fd());
        return ids;
    }

    static String nameOf(String id) throws Throwable {
        MemorySegment v = values(id, K_NAME, K_ORIG);
        String o = getStr(v, K_ORIG);
        String n = getStr(v, K_NAME);
        call(v, 2, fd());
        return o != null ? o : n;
    }

    public static void main(String[] args) throws Throwable {
        ok((int) CoInit.invoke(MemorySegment.NULL, 0), "CoInit");
        MemorySegment mgr = create("0af10cec-2ecd-4b92-9581-34f6ae0637f3", "a1567595-4c2f-4574-a6fa-ecef917b9a40");
        MemorySegment cnt = A.allocate(JAVA_INT);
        ok(call(mgr, 3, fd(ADDRESS, ADDRESS), MemorySegment.NULL, cnt), "GetDevices count");
        int n = cnt.get(JAVA_INT, 0);
        System.out.println("devices: " + n);
        MemorySegment ids = A.allocate(ADDRESS, Math.max(n, 1));
        ok(call(mgr, 3, fd(ADDRESS, ADDRESS), ids, cnt), "GetDevices");
        String devId = null;
        for (int i = 0; i < n; i++) {
            String id = takeW(ids.getAtIndex(ADDRESS, i));
            MemorySegment len = A.allocate(JAVA_INT);
            len.set(JAVA_INT, 0, 256);
            MemorySegment buf = A.allocate(512);
            call(mgr, 5, fd(ADDRESS, ADDRESS, ADDRESS), wstr(id), buf, len);
            String friendly = readW(buf);
            len.set(JAVA_INT, 0, 256);
            call(mgr, 6, fd(ADDRESS, ADDRESS, ADDRESS), wstr(id), buf, len);
            String desc = readW(buf);
            len.set(JAVA_INT, 0, 256);
            call(mgr, 7, fd(ADDRESS, ADDRESS, ADDRESS), wstr(id), buf, len);
            String manuf = readW(buf);
            System.out.println(" - id=" + id + "\n   friendly=" + friendly + " desc=" + desc + " manuf=" + manuf);
            devId = id;
        }
        MemorySegment dev = create("f7c0039a-4762-488a-b4b3-760ef9a1ba9b".equals("") ? "" : "f7c0039a-4762-488a-b4b3-760ef9a1ba9b", "625e2df8-6392-4cf0-9ad1-3cfa5f17775c");
        MemorySegment client = create("0c15d503-d017-47ce-9016-7b3f978721cc", "6848f6f2-3155-4f86-b6f5-263eeeab3143");
        long t0 = System.nanoTime();
        ok(call(dev, 3, fd(ADDRESS, ADDRESS), wstr(devId), client), "Open");
        System.out.printf("open %d ms%n", (System.nanoTime() - t0) / 1_000_000);
        MemorySegment out = A.allocate(ADDRESS);
        ok(call(dev, 5, fd(ADDRESS), out), "Content");
        content = out.get(ADDRESS, 0);
        ok(call(content, 4, fd(ADDRESS), out), "Properties");
        props = out.get(ADDRESS, 0);

        MemorySegment dv = values("DEVICE", K_SERIAL, K_MODEL, K_MANUF, K_FRIENDLY);
        System.out.println("DEVICE serial=" + getStr(dv, K_SERIAL) + " model=" + getStr(dv, K_MODEL) + " manuf=" + getStr(dv, K_MANUF) + " friendly=" + getStr(dv, K_FRIENDLY));

        String storage = null;
        for (String c : children("DEVICE")) {
            MemorySegment v = values(c, K_NAME, K_PUID, K_CTYPE);
            System.out.println(" storage id=" + c + " name=" + getStr(v, K_NAME) + " puid=" + getStr(v, K_PUID) + " ctype=" + getGuid(v, K_CTYPE));
            storage = c;
        }
        // walk to DCIM/Camera
        String cur = storage;
        for (String part : (args.length > 0 ? args[0] : "DCIM/Camera").split("/")) {
            String found = null;
            for (String c : children(cur)) if (part.equals(nameOf(c))) { found = c; break; }
            System.out.println(" " + part + " -> " + found);
            cur = found;
        }
        t0 = System.nanoTime();
        List<String> files = children(cur);
        System.out.printf("list %d children in %d ms%n", files.size(), (System.nanoTime() - t0) / 1_000_000);
        t0 = System.nanoTime();
        int shown = 0;
        String first = null;
        for (String f : files) {
            MemorySegment v = shown < 6 ? values(f, K_NAME, K_ORIG, K_PUID, K_SIZE, K_DCREATED, K_DMOD, K_DAUTH, K_HIDDEN, K_CTYPE, K_CANDEL) : values(f, System.getProperty("k","8").equals("2") ? new MemorySegment[]{K_ORIG, K_SIZE} : new MemorySegment[]{K_NAME, K_ORIG, K_PUID, K_SIZE, K_DCREATED, K_DMOD, K_HIDDEN, K_CTYPE});
            if (shown++ < 6) {
                System.out.println("  id=" + f + " name=" + getStr(v, K_NAME) + " orig=" + getStr(v, K_ORIG) + " size=" + getU64(v, K_SIZE)
                        + "\n     puid=" + getStr(v, K_PUID) + " ctype=" + getGuid(v, K_CTYPE)
                        + "\n     created=" + getAny(v, K_DCREATED) + "\n     modified=" + getAny(v, K_DMOD) + "\n     authored=" + getAny(v, K_DAUTH)
                        + "\n     hidden=" + getAny(v, K_HIDDEN) + " canDelete=" + getAny(v, K_CANDEL));
                if (first == null) first = f;
            }
            call(v, 2, fd());
        }
        System.out.printf("props of %d files in %d ms%n", files.size(), (System.nanoTime() - t0) / 1_000_000);

        // read first file
        ok(call(content, 5, fd(ADDRESS), out), "Transfer");
        MemorySegment res = out.get(ADDRESS, 0);
        MemorySegment opt = A.allocate(JAVA_INT);
        t0 = System.nanoTime();
        ok(call(res, 5, fd(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS), wstr(first), K_RES_DEFAULT, 0, opt, out), "GetStream");
        MemorySegment stream = out.get(ADDRESS, 0);
        System.out.println("optimal buffer=" + opt.get(JAVA_INT, 0));
        MemorySegment buf = A.allocate(1 << 20);
        MemorySegment read = A.allocate(JAVA_INT);
        long total = 0;
        while (true) {
            int hr = call(stream, 3, fd(ADDRESS, JAVA_INT, ADDRESS), buf, 1 << 20, read);
            ok(hr, "Read");
            int r = read.get(JAVA_INT, 0);
            if (r == 0) break;
            total += r;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("read %d bytes in %d ms (%.1f MB/s)%n", total, ms, total / 1048576.0 / Math.max(ms, 1) * 1000);
        call(stream, 2, fd());
        call(dev, 8, fd());
    }
}
