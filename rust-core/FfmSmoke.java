import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Standalone FFM smoke test for novashaders_core.dll — same downcall shapes
 * the mod's RustNative bridge uses. Run:
 *   javac FfmSmoke.java && java --enable-native-access=ALL-UNNAMED FfmSmoke <path-to-dll> <pack-dir>
 */
public final class FfmSmoke {
    public static void main(String[] args) throws Throwable {
        Path dll = Path.of(args[0]).toAbsolutePath();
        Path packDir = Path.of(args[1]).toAbsolutePath();
        Arena arena = Arena.ofConfined();
        SymbolLookup lookup = SymbolLookup.libraryLookup(dll, arena);
        Linker linker = Linker.nativeLinker();

        MethodHandle version = linker.downcallHandle(find(lookup, "rs_version"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT));
        int v = (int) version.invokeExact();
        System.out.println("rs_version = " + (v >>> 16) + "." + (v & 0xffff));

        MethodHandle hash = linker.downcallHandle(find(lookup, "rs_hash"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        try (Arena a = Arena.ofConfined()) {
            MemorySegment in = a.allocateFrom("void main(){}");
            MemorySegment out = a.allocate(64);
            int len = (int) hash.invokeExact(in, out, 64);
            System.out.println("rs_hash len=" + len + " value=" + out.getString(0));
        }

        MethodHandle govNew = linker.downcallHandle(find(lookup, "rs_governor_new"),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE));
        MethodHandle govUpdate = linker.downcallHandle(find(lookup, "rs_governor_update"),
                FunctionDescriptor.of(ValueLayout.JAVA_DOUBLE, ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE));
        MethodHandle govTier = linker.downcallHandle(find(lookup, "rs_governor_tier"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        MethodHandle govFree = linker.downcallHandle(find(lookup, "rs_governor_free"),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));

        MemorySegment gov = (MemorySegment) govNew.invokeExact(60.0);
        double scale = 1.0;
        for (int i = 0; i < 600; i++) {
            scale = (double) govUpdate.invokeExact(gov, 33.0);
        }
        int tier = (int) govTier.invokeExact(gov);
        System.out.printf("governor after 600x33ms: scale=%.2f tier=%d%n", scale, tier);
        govFree.invokeExact(gov);
        if (scale > 0.75) throw new AssertionError("governor did not drop scale: " + scale);

        MethodHandle tierDefines = linker.downcallHandle(find(lookup, "rs_tier_defines"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        MethodHandle preprocess = linker.downcallHandle(find(lookup, "rs_preprocess_file"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                        ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        MethodHandle lastError = linker.downcallHandle(find(lookup, "rs_last_error"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));

        try (Arena a = Arena.ofConfined()) {
            MemorySegment out = a.allocate(256);
            int len = (int) tierDefines.invokeExact(3, out, 256);
            System.out.println("rs_tier_defines(3) len=" + len + " -> " + out.getString(0));
        }

        try (Arena a = Arena.ofConfined()) {
            MemorySegment entry = a.allocateFrom("shaders/program/gbuffers_terrain.fsh");
            MemorySegment base = a.allocateFrom(packDir.toString().replace('\\', '/'));
            MemorySegment defs = a.allocateFrom("");
            MemorySegment out = a.allocate(64 * 1024);
            int len = (int) preprocess.invokeExact(entry, base, defs, 3, 1, out, 64 * 1024);
            if (len < 0) {
                MemorySegment err = a.allocate(4096);
                lastError.invokeExact(err, 4096);
                throw new AssertionError("preprocess failed: " + err.getString(0));
            }
            String src = out.getString(0);
            System.out.println("rs_preprocess_file len=" + len + " firstLine=" + src.lines().findFirst().orElse(""));
            if (!src.contains("#define RS_TIER 3")) throw new AssertionError("tier define missing");
            if (!src.contains("float(2)")) throw new AssertionError("cheap branch not selected");
        }
        System.out.println("FFM SMOKE OK");
    }

    private static MemorySegment find(SymbolLookup lookup, String name) {
        Optional<MemorySegment> s = lookup.find(name);
        if (s.isEmpty()) throw new IllegalStateException("missing symbol " + name);
        return s.get();
    }
}
