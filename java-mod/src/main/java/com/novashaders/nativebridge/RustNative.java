package com.novashaders.nativebridge;

import com.novashaders.ModConfig;
import com.novashaders.NovaShadersMod;

import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Bridge to the Rust core ({@code novashaders_core}) through the Foreign
 * Function &amp; Memory API — final in Java 22+, and Minecraft 26.1.2 runs
 * Java 25, so no JNA/JNI dependency is needed at all.
 *
 * <p>The library is extracted from the mod jar ({@code /natives/...}) to
 * {@code <gameDir>/novashaders/natives/} on first run. If anything about
 * the native load fails, callers fall back to {@link JavaGovernor} and the
 * mod keeps working (just without the Rust preprocessor).</p>
 */
public final class RustNative {

    public interface GovernorBridge {
        double update(double frameMs);

        double scale();

        int tier();

        double emaMs();
    }

    // Never closed: segments handed to native code point into it for the
    // whole process lifetime (governor handles are raw pointers anyway).
    private static final Arena ARENA = Arena.ofConfined();

    private static MethodHandle governorNew;
    private static MethodHandle governorNewEx; // optional (older dlls lack it)
    private static MethodHandle governorUpdate;
    private static MethodHandle governorTier;
    private static MethodHandle governorEmaMs;
    private static MethodHandle governorFree;
    private static MethodHandle hashHandle;
    private static MethodHandle preprocessFileHandle;
    private static MethodHandle lastErrorHandle;
    private static MethodHandle tierDefinesHandle;

    private static boolean available = false;
    private static String loadedVersion = "none";

    private RustNative() {
    }

    public static synchronized boolean init(Path gameDir) {
        if (available) return true;
        try {
            Path lib = extractNative(gameDir);
            if (lib == null) {
                NovaShadersMod.LOGGER.warn("NovaShaders: no embedded native library for this OS/arch — running Java fallback governor.");
                return false;
            }
            SymbolLookup lookup = SymbolLookup.libraryLookup(lib, ARENA);
            Linker linker = Linker.nativeLinker();

            governorNew = downcall(linker, lookup, "rs_governor_new",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE));
            governorNewEx = lookup.find("rs_governor_new_ex")
                    .map(addr -> linker.downcallHandle(addr,
                            FunctionDescriptor.of(ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE)))
                    .orElse(null);
            governorUpdate = downcall(linker, lookup, "rs_governor_update",
                    FunctionDescriptor.of(ValueLayout.JAVA_DOUBLE, ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE));
            governorTier = downcall(linker, lookup, "rs_governor_tier",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            governorEmaMs = downcall(linker, lookup, "rs_governor_ema_ms",
                    FunctionDescriptor.of(ValueLayout.JAVA_DOUBLE, ValueLayout.ADDRESS));
            governorFree = downcall(linker, lookup, "rs_governor_free",
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
            hashHandle = downcall(linker, lookup, "rs_hash",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            preprocessFileHandle = downcall(linker, lookup, "rs_preprocess_file",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            lastErrorHandle = downcall(linker, lookup, "rs_last_error",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            tierDefinesHandle = downcall(linker, lookup, "rs_tier_defines",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));

            MethodHandle versionHandle = downcall(linker, lookup, "rs_version",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT));
            int v = (int) versionHandle.invokeExact();
            loadedVersion = (v >>> 16) + "." + (v & 0xffff);
            available = true;
            NovaShadersMod.LOGGER.info("NovaShaders: native core {} loaded from {}", loadedVersion, lib);
            return true;
        } catch (Throwable t) {
            NovaShadersMod.LOGGER.warn("NovaShaders: native core failed to load, Java fallback active: {}", t.toString());
            available = false;
            return false;
        }
    }

    private static MethodHandle downcall(Linker linker, SymbolLookup lookup, String name, FunctionDescriptor fd) {
        Optional<MemorySegment> addr = lookup.find(name);
        if (addr.isEmpty()) {
            throw new IllegalStateException("native symbol missing: " + name);
        }
        return linker.downcallHandle(addr.get(), fd);
    }

    public static boolean isAvailable() {
        return available;
    }

    public static String version() {
        return loadedVersion;
    }

    /** Creates a governor bridge backed by Rust when present, else Java. */
    public static GovernorBridge newGovernor(ModConfig config) {
        if (available) {
            try {
                MemorySegment handle;
                if (governorNewEx != null) {
                    handle = (MemorySegment) governorNewEx.invokeExact(
                            config.targetFps, config.minScale, 1.0);
                } else {
                    handle = (MemorySegment) governorNew.invokeExact(config.targetFps);
                }
                if (handle != MemorySegment.NULL) {
                    return new NativeGovernor(handle);
                }
            } catch (Throwable t) {
                NovaShadersMod.LOGGER.warn("NovaShaders: rs_governor_new failed, Java fallback: {}", t.toString());
            }
        }
        return new JavaGovernor(config.targetFps, config.minScale);
    }

    /** FNV-1a hash of a shader source via Rust, or null when unavailable. */
    public static String hash(String source) {
        if (!available) return null;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment in = arena.allocateFrom(source);
            MemorySegment out = arena.allocate(64);
            int len = (int) hashHandle.invokeExact(in, out, 64);
            if (len < 0) return null;
            return out.getString(0);
        } catch (Throwable t) {
            NovaShadersMod.LOGGER.debug("rs_hash failed: {}", t.toString());
            return null;
        }
    }

    /**
     * Runs one shaderpack file through the Rust preprocessor.
     * Returns the processed source, or throws with the Rust error message.
     */
    public static String preprocessFile(Path entryRelative, Path baseDir, String defines, int tier, boolean minify) {
        if (!available) {
            throw new IllegalStateException("native core not loaded");
        }
        int cap = 64 * 1024;
        for (int attempt = 0; attempt < 4; attempt++) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment entrySeg = arena.allocateFrom(entryRelative.toString().replace('\\', '/'));
                MemorySegment baseSeg = arena.allocateFrom(baseDir.toAbsolutePath().toString().replace('\\', '/'));
                MemorySegment defSeg = arena.allocateFrom(defines == null ? "" : defines);
                MemorySegment out = arena.allocate(cap);
                int len = (int) preprocessFileHandle.invokeExact(
                        entrySeg, baseSeg, defSeg, tier, minify ? 1 : 0, out, cap);
                if (len >= 0) {
                    if (len >= cap) {
                        cap = len + 64 * 1024;
                        continue; // retry with the buffer Rust asked for
                    }
                    return out.getString(0);
                }
                throw new IllegalStateException("Rust preprocessor: " + lastError(arena));
            } catch (IllegalStateException e) {
                throw e;
            } catch (Throwable t) {
                throw new IllegalStateException("rs_preprocess_file failed: " + t, t);
            }
        }
        throw new IllegalStateException("processed shader too large (>" + cap + " bytes)");
    }

    private static String lastError(Arena arena) {
        try {
            MemorySegment buf = arena.allocate(4096);
            int len = (int) lastErrorHandle.invokeExact(buf, 4096);
            return len > 0 ? buf.getString(0) : "unknown error";
        } catch (Throwable t) {
            return "unknown error (" + t + ")";
        }
    }

    private static Path extractNative(Path gameDir) throws Exception {
        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "").toLowerCase();
        String fileName;
        if (os.contains("win")) {
            fileName = "novashaders_core.dll";
        } else if (os.contains("mac")) {
            fileName = "libnovashaders_core.dylib";
        } else {
            fileName = "libnovashaders_core.so";
        }
        if (!arch.contains("64")) {
            NovaShadersMod.LOGGER.warn("NovaShaders: 32-bit JVMs are not supported by the native core.");
            return null;
        }
        try (InputStream in = RustNative.class.getResourceAsStream("/natives/" + fileName)) {
            if (in == null) return null;
            Path dir = gameDir.resolve("novashaders").resolve("natives");
            Files.createDirectories(dir);
            Path dest = dir.resolve(fileName);
            // Re-extract when the shipped binary changed (size differs).
            byte[] bytes = in.readAllBytes();
            if (!Files.exists(dest) || Files.size(dest) != bytes.length) {
                Files.write(dest, bytes);
            }
            return dest;
        }
    }

    private static final class NativeGovernor implements GovernorBridge {
        private final MemorySegment handle;
        private double lastScale = 1.0;

        NativeGovernor(MemorySegment handle) {
            this.handle = handle;
        }

        @Override
        public double update(double frameMs) {
            try {
                lastScale = (double) governorUpdate.invokeExact(handle, frameMs);
                return lastScale;
            } catch (Throwable t) {
                return lastScale;
            }
        }

        @Override
        public double scale() {
            return lastScale;
        }

        @Override
        public int tier() {
            try {
                return (int) governorTier.invokeExact(handle);
            } catch (Throwable t) {
                return 0;
            }
        }

        @Override
        public double emaMs() {
            try {
                return (double) governorEmaMs.invokeExact(handle);
            } catch (Throwable t) {
                return 0.0;
            }
        }
    }
}
