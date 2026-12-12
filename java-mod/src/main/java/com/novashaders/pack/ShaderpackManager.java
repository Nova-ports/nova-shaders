package com.novashaders.pack;

import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.novashaders.ModConfig;
import com.novashaders.NovaShadersMod;
import com.novashaders.ScaleManager;
import com.novashaders.nativebridge.RustNative;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.repository.PackRepository;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Standalone Iris-pack runner — no Iris mod required.
 *
 * <p>What it does: finds packs in {@code <gameDir>/shaderpacks} (.zip/.jar or
 * extracted folders, exactly where Iris looks), extracts them, runs the
 * screen-space {@code composite}/{@code final} fragment programs through the
 * Rust preprocessor, converts the handful of Iris conventions vanilla
 * PostChain needs (sampler names, {@code gl_FragColor}, {@code varying}),
 * writes a generated resource pack and enables it through the vanilla
 * resource reload + PostChain machinery (which runs after the world and
 * before the GUI, backend-agnostic).</p>
 *
 * <p>Honest scope: gbuffers/deferred/shadow passes are NOT executed — those
 * need Iris's whole render interception. A pack's composite/final effects
 * (bloom, DOF-ish blurs, tonemapping, vignette, color grading...) run on top
 * of the vanilla-lit frame, which is exactly the part that works standalone.</p>
 */
public final class ShaderpackManager {

    public static final String GENERATED_PACK_ID = "NovaShadersStandalone";
    public static final Identifier PACK_POST_EFFECT =
            Identifier.fromNamespaceAndPath(NovaShadersMod.MOD_ID, "pack");
    private static final Identifier SCREENQUAD =
            Identifier.fromNamespaceAndPath("minecraft", "core/screenquad");
    private static final Identifier BLIT_FRAGMENT =
            Identifier.fromNamespaceAndPath("minecraft", "post/blit");

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "novashaders-pack");
        t.setDaemon(true);
        return t;
    });

    private record Pass(String fileName, boolean usesDepth) {
    }

    private static Path gameDir;
    private static String activeName;
    private static boolean pending;
    private static boolean configuredAttempted;
    private static List<Pass> pendingPasses = List.of();
    private static String pendingName;
    private static Path pendingEntry;
    private static int pendingTier;
    private static Path activeEntry;
    private static int builtTier = -1;
    private static long lastBuildMs;
    /** Actual repository id of the generated pack (may carry a prefix). */
    private static String resolvedPackId;

    private ShaderpackManager() {
    }

    public static void init(Path dir) {
        gameDir = dir;
    }

    public static boolean isActive() {
        return activeName != null;
    }

    public static String activeName() {
        return activeName;
    }

    public static boolean isPending() {
        return pending;
    }

    /**
     * If the governor has been sitting at a worse tier than the one the
     * active pack was built with, rebuild the pack with the cheaper tier
     * defines (RS_LOW/RS_ULTRA_LOW) — at most once per 20 s, only downward.
     * Called every frame from ScaleManager; cheap when idle.
     */
    public static void maybeAutoRetier() {
        if (!isActive() || pending || activeEntry == null) return;
        ModConfig cfg = ScaleManager.config();
        if (cfg == null || !cfg.autoRetier || cfg.shaderpackTier >= 0) return;
        int tier = ScaleManager.tier();
        if (tier <= builtTier) return;
        long now = System.currentTimeMillis();
        if (now - lastBuildMs < 20_000L) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return;
        NovaShadersMod.LOGGER.info("NovaShaders: auto-retier pack {} -> {} rebuild", builtTier, tier);
        startBuild(mc, activeEntry);
    }

    // ------------------------------------------------------------------ API

    /** One-shot: enable the pack named in config, if any. Called per tick. */
    public static void tryEnableConfigured(Minecraft mc) {
        if (configuredAttempted || mc == null || gameDir == null) return;
        ModConfig cfg = ScaleManager.config();
        if (cfg == null || cfg.shaderpack == null || cfg.shaderpack.isBlank()) {
            configuredAttempted = true;
            return;
        }
        configuredAttempted = true;
        String status = enableNamed(mc, cfg.shaderpack);
        if (!status.isBlank()) {
            NovaShadersMod.LOGGER.info("NovaShaders: configured shaderpack '{}' -> {}", cfg.shaderpack, status);
        }
    }

    /** Enable a pack by file/folder name from shaderpacks/. Returns status text. */
    public static synchronized String enableNamed(Minecraft mc, String name) {
        List<Path> packs = listShaderpacks();
        Path entry = resolveNamed(packs, name);
        if (entry == null) return "pack not found: " + name;
        startBuild(mc, entry);
        return entry.getFileName().toString();
    }

    /**
     * F7 cycle: none -> pack1 -> pack2 ... -> none. Returns a status line
     * for chat feedback.
     */
    public static synchronized String cycleNext(Minecraft mc) {
        List<Path> packs = listShaderpacks();
        if (packs.isEmpty()) {
            return "no packs — put a .zip in shaderpacks/";
        }
        String current = activeName != null ? activeName : configuredName();
        int idx = -1;
        for (int i = 0; i < packs.size(); i++) {
            if (packs.get(i).getFileName().toString().equals(current)) {
                idx = i;
                break;
            }
        }
        int next = idx + 1;
        if (next >= packs.size()) {
            disable(mc);
            return "shaderpack disabled";
        }
        Path entry = packs.get(next);
        startBuild(mc, entry);
        return entry.getFileName().toString();
    }

    public static synchronized void disable(Minecraft mc) {
        boolean wasActive = activeName != null;
        activeName = null; activeEntry = null;
        ScaleManager.refreshPostEffect();
        if (mc == null) return;
        try {
            PackRepository repo = mc.getResourcePackRepository();
            Set<String> selected = new LinkedHashSet<>(repo.getSelectedIds());
            boolean removed = selected.removeIf(id -> id.equals(GENERATED_PACK_ID)
                    || id.equals(resolvedPackId)
                    || id.endsWith("/" + GENERATED_PACK_ID));
            if (removed) {
                repo.setSelected(selected);
                syncOptions(mc, selected);
                if (wasActive) {
                    mc.reloadResourcePacks();
                }
            }
        } catch (Throwable t) {
            NovaShadersMod.LOGGER.warn("NovaShaders: could not deselect generated pack: {}", t.toString());
        }
    }

    // ------------------------------------------------------------- discovery

    public static List<Path> listShaderpacks() {
        if (gameDir == null) return List.of();
        Path dir = gameDir.resolve("shaderpacks");
        try {
            Files.createDirectories(dir);
            try (var stream = Files.list(dir)) {
                return stream
                        .filter(p -> Files.isDirectory(p) || isArchive(p))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                        .toList();
            }
        } catch (IOException e) {
            NovaShadersMod.LOGGER.warn("NovaShaders: cannot list shaderpacks/: {}", e.getMessage());
            return List.of();
        }
    }

    private static boolean isArchive(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".zip") || n.endsWith(".jar");
    }

    private static Path resolveNamed(List<Path> packs, String name) {
        for (Path p : packs) {
            String fileName = p.getFileName().toString();
            if (fileName.equals(name)) return p;
        }
        String wanted = stripExtension(name).toLowerCase(Locale.ROOT);
        for (Path p : packs) {
            if (stripExtension(p.getFileName().toString()).equalsIgnoreCase(wanted)) return p;
        }
        return null;
    }

    private static String configuredName() {
        ModConfig cfg = ScaleManager.config();
        return cfg != null && cfg.shaderpack != null && !cfg.shaderpack.isBlank() ? cfg.shaderpack : null;
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    // ---------------------------------------------------------------- build

    private static synchronized void startBuild(Minecraft mc, Path entry) {
        if (pending) {
            NovaShadersMod.LOGGER.info("NovaShaders: shaderpack build already pending, ignoring request");
            return;
        }
        pending = true;
        pendingName = entry.getFileName().toString();
        pendingEntry = entry;
        int tier = configuredTier();
        pendingTier = tier;
        // Write the generated pack into the directory the repository
        // actually scans (launchers can differ from the game dir).
        Path resourcePackDir;
        try {
            resourcePackDir = mc.getResourcePackDirectory();
        } catch (Throwable t) {
            resourcePackDir = null;
        }
        if (resourcePackDir == null) {
            resourcePackDir = gameDir.resolve("resourcepacks");
        }
        final Path rpDir = resourcePackDir;
        CompletableFuture
                .supplyAsync(() -> buildGenerated(entry, tier, rpDir), WORKER)
                .whenComplete((ok, err) -> mc.execute(() -> {
                    pending = false;
                    if (err != null) {
                        NovaShadersMod.LOGGER.error("NovaShaders: standalone pack build failed for {}: {}",
                                entry.getFileName(), rootMessage(err));
                        sendStatus(mc, "shaderpack build failed (see log): " + rootMessage(err));
                        return;
                    }
                    installGenerated(mc);
                }));
    }

    private static int configuredTier() {
        ModConfig cfg = ScaleManager.config();
        if (cfg != null && cfg.shaderpackTier >= 0) return Math.min(3, cfg.shaderpackTier);
        return ScaleManager.tier();
    }

    /** Background thread: extract + preprocess + write generated pack. */
    private static Boolean buildGenerated(Path entry, int tier, Path resourcePackDir) {
        try {
            Path packRoot = prepareExtracted(entry);
            Path shadersDir = findShadersDir(packRoot);
            if (!hasAnyPassFile(shadersDir)
                    && Files.isDirectory(shadersDir.resolve("program"))
                    && hasAnyPassFile(shadersDir.resolve("program"))) {
                shadersDir = shadersDir.resolve("program");
            }
            Path effectiveRoot = effectivePackRoot(packRoot, shadersDir);

            List<Pass> passes = discoverPasses(shadersDir);
            if (passes.isEmpty()) {
                throw new IllegalStateException(
                        "pack has no composite/final — standalone without Iris only supports those");
            }

            List<String> converted = new ArrayList<>();
            for (Pass pass : passes) {
                Path file = shadersDir.resolve(pass.fileName());
                String rel = effectiveRoot.relativize(file).toString().replace('\\', '/');
                String src;
                if (RustNative.isAvailable()) {
                    src = RustNative.preprocessFile(Path.of(rel), effectiveRoot, "", tier, false);
                } else {
                    src = Files.readString(file);
                }
                converted.add(convertFragment(src));
            }

            writeGeneratedPack(passes, converted, resourcePackDir);
            pendingPasses = passes;
            return Boolean.TRUE;
        } catch (Exception e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    /**
     * Locate the actual shaders directory inside an extracted pack.
     * Handles the layouts found in the wild: standard {@code shaders/} at
     * the root, the pack root itself being the shaders folder, and zips
     * that wrap everything in one nested folder (possibly several levels).
     */
    private static Path findShadersDir(Path packRoot) throws IOException {
        Path cur = packRoot;
        for (int depth = 0; depth < 4; depth++) {
            if (Files.isDirectory(cur.resolve("shaders"))) {
                return cur.resolve("shaders");
            }
            if (Files.isRegularFile(cur.resolve("shaders.properties"))
                    || Files.isRegularFile(cur.resolve("composite.fsh"))
                    || Files.isRegularFile(cur.resolve("final.fsh"))) {
                return cur;
            }
            Path onlyChild = null;
            try (var stream = Files.list(cur)) {
                List<Path> dirs = stream.filter(Files::isDirectory).toList();
                if (dirs.size() == 1) {
                    onlyChild = dirs.get(0);
                }
            }
            if (onlyChild == null) {
                break;
            }
            cur = onlyChild;
        }
        return packRoot;
    }

    private static boolean hasAnyPassFile(Path dir) {
        if (Files.isRegularFile(dir.resolve("final.fsh"))) {
            return true;
        }
        for (int i = 0; i <= 15; i++) {
            String name = i == 0 ? "composite.fsh" : "composite" + i + ".fsh";
            if (Files.isRegularFile(dir.resolve(name))) {
                return true;
            }
        }
        return false;
    }

    /** Root that include resolution (`/lib/...`) should be based on. */
    private static Path effectivePackRoot(Path packRoot, Path shadersDir) {
        Path fn = shadersDir.getFileName();
        if (fn != null && fn.toString().equals("program")
                && shadersDir.getParent() != null
                && "shaders".equals(String.valueOf(shadersDir.getParent().getFileName()))) {
            return shadersDir.getParent().getParent();
        }
        if (fn != null && fn.toString().equals("shaders")) {
            return shadersDir.getParent();
        }
        return packRoot;
    }

    private static List<Pass> discoverPasses(Path shadersDir) throws IOException {
        List<String> wanted = new ArrayList<>();
        for (int i = 0; i <= 15; i++) {
            String name = i == 0 ? "composite.fsh" : "composite" + i + ".fsh";
            if (Files.isRegularFile(shadersDir.resolve(name))) wanted.add(name);
        }
        if (Files.isRegularFile(shadersDir.resolve("final.fsh"))) wanted.add("final.fsh");

        Path properties = shadersDir.resolve("shaders.properties");
        if (!Files.isRegularFile(properties) && shadersDir.getParent() != null) {
            properties = shadersDir.getParent().resolve("shaders.properties");
        }
        Set<String> disabled = parseDisabledPrograms(properties);
        wanted.removeIf(name -> disabled.contains(stripExtension(name)));

        List<Pass> passes = new ArrayList<>();
        for (String name : wanted) {
            String text = Files.readString(shadersDir.resolve(name));
            boolean depth = Pattern.compile("\\bdepthtex0\\b").matcher(text).find();
            passes.add(new Pass(name, depth));
        }
        return passes;
    }

    /** program[.world0].<name>.enabled=false lines in shaders.properties. */
    private static Set<String> parseDisabledPrograms(Path properties) throws IOException {
        Set<String> disabled = new LinkedHashSet<>();
        if (!Files.isRegularFile(properties)) return disabled;
        Pattern p = Pattern.compile(
                "^program(?:\\.world0)?\\.([A-Za-z0-9_]+)\\.enabled\\s*=\\s*false\\s*$");
        for (String line : Files.readAllLines(properties)) {
            var m = p.matcher(line.trim());
            if (m.matches()) disabled.add(m.group(1));
        }
        return disabled;
    }

    private static Path prepareExtracted(Path entry) throws IOException {
        if (Files.isDirectory(entry)) {
            return entry;
        }
        long size = Files.size(entry);
        long mtime = Files.getLastModifiedTime(entry).toMillis();
        String stamp = Long.toHexString(size ^ (mtime * 31L));
        String safe = entry.getFileName().toString()
                .replaceAll("[^A-Za-z0-9._-]", "_");
        Path dest = gameDir.resolve("novashaders").resolve("pack-cache").resolve(safe + "-" + stamp);
        Path marker = dest.resolve(".novashaders-ok");
        if (Files.isRegularFile(marker)) {
            return dest;
        }
        deleteTree(dest);
        Files.createDirectories(dest);
        try (InputStream in = Files.newInputStream(entry);
             ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry ze;
            while ((ze = zip.getNextEntry()) != null) {
                String name = ze.getName().replace('\\', '/');
                Path out = dest.resolve(name).normalize();
                if (!out.startsWith(dest)) {
                    throw new IOException("zip slip blocked: " + name);
                }
                if (ze.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    Files.copy(zip, out);
                }
            }
        }
        Files.writeString(marker, size + ":" + mtime);
        return dest;
    }

    // ------------------------------------------------------------ conversion

    /**
     * Iris composite/final fragment -> vanilla post fragment conventions.
     * Sampler renames match the generated post_effect inputs
     * ("In" -> InSampler for colortex0, "Depth" -> DepthSampler for depth).
     */
    static String convertFragment(String src) {
        String out = src;
        out = Pattern.compile("(?<![A-Za-z0-9_])texture2D\\s*\\(").matcher(out).replaceAll("texture(");
        out = replaceWord(out, "colortex0", "InSampler");
        out = replaceWord(out, "depthtex0", "DepthSampler");
        // The screen-quad vertex shader only provides `texCoord`. Iris
        // packs may name their vec2 varying differently (uv, vUv, ...) —
        // unify every vec2 varying onto texCoord so linking succeeds.
        java.util.LinkedHashSet<String> vec2Varyings = new java.util.LinkedHashSet<>();
        var vm = Pattern.compile("\\bvarying\\s+vec2\\s+([A-Za-z_]\\w*)\\s*;").matcher(out);
        while (vm.find()) {
            vec2Varyings.add(vm.group(1));
        }
        for (String name : vec2Varyings) {
            if (!name.equals("texCoord")) {
                out = replaceWord(out, name, "texCoord");
            }
        }
        out = Pattern.compile("\\bvarying(\\s+vec2\\s+texCoord\\s*;)")
                .matcher(out).replaceAll("in$1");
        out = dedupeTexCoordDecl(out);
        if (!Pattern.compile("\\bin\\s+vec2\\s+texCoord\\b").matcher(out).find()
                && Pattern.compile("\\btexCoord\\b").matcher(out).find()) {
            out = injectAfterVersion(out, "in vec2 texCoord;");
        }
        // Remaining varyings: GLSL 330 fragment shaders want `in`.
        out = Pattern.compile("\\bvarying(\\s+(?:vec3|vec4|float|int|bool)\\s+)")
                .matcher(out).replaceAll("in$1");
        boolean usesGlFragColor = Pattern.compile("\\bgl_FragColor\\b").matcher(out).find();
        if (usesGlFragColor) {
            out = replaceWord(out, "gl_FragColor", "fragColor");
            if (!out.contains("out vec4 fragColor")) {
                out = injectAfterVersion(out, "out vec4 fragColor;");
            }
        }
        out = ensureVersionFirst(out);
        return out;
    }

    /** Keep only the first `in vec2 texCoord;` declaration. */
    private static String dedupeTexCoordDecl(String src) {
        var m = Pattern.compile("\\bin\\s+vec2\\s+texCoord\\s*;").matcher(src);
        StringBuilder sb = null;
        int last = 0;
        boolean seen = false;
        while (m.find()) {
            if (!seen) {
                seen = true;
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder();
            }
            sb.append(src, last, m.start());
            last = m.end();
        }
        if (sb == null) {
            return src;
        }
        sb.append(src.substring(last));
        return sb.toString();
    }

    private static String replaceWord(String src, String word, String replacement) {
        return Pattern.compile("\\b" + Pattern.quote(word) + "\\b")
                .matcher(src).replaceAll(replacement);
    }

    private static String injectAfterVersion(String src, String line) {
        int nl = src.indexOf('\n');
        if (nl >= 0 && src.substring(0, nl).trim().startsWith("#version")) {
            return src.substring(0, nl + 1) + line + "\n" + src.substring(nl + 1);
        }
        return line + "\n" + src;
    }

    private static String ensureVersionFirst(String src) {
        String trimmed = src.stripLeading();
        if (trimmed.startsWith("#version")) return src;
        String[] lines = src.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].trim().startsWith("#version")) {
                String version = lines[i];
                StringBuilder sb = new StringBuilder(version).append('\n');
                for (int j = 0; j < lines.length; j++) {
                    if (j != i) sb.append(lines[j]).append('\n');
                }
                return sb.toString();
            }
        }
        return src;
    }

    // ------------------------------------------- generated resource pack

    private static void writeGeneratedPack(List<Pass> passes, List<String> converted, Path resourcePackDir) throws IOException {
        Path genRoot = resourcePackDir.resolve(GENERATED_PACK_ID);
        Path assets = genRoot.resolve("assets");
        deleteTree(assets);
        Path postDir = assets.resolve(NovaShadersMod.MOD_ID).resolve("shaders").resolve("post");
        Path effectDir = assets.resolve(NovaShadersMod.MOD_ID).resolve("post_effect");
        Files.createDirectories(postDir);
        Files.createDirectories(effectDir);

        // resource format 84.0 == Minecraft 26.1.2 CLIENT_RESOURCES
        Files.writeString(genRoot.resolve("pack.mcmeta"), """
                {
                  "pack": {
                    "description": "Generated by NovaShaders standalone shaderpack loader",
                    "min_format": [84, 0],
                    "max_format": 84
                  }
                }
                """);

        for (int i = 0; i < passes.size(); i++) {
            Files.writeString(postDir.resolve("pack" + i + ".fsh"), converted.get(i));
        }
        Files.writeString(effectDir.resolve("pack.json"), buildPostEffectJson(passes));
    }

    private static String buildPostEffectJson(List<Pass> passes) {
        StringBuilder targets = new StringBuilder();
        targets.append("        \"rs_swap_a\": {}");
        if (passes.size() > 1) {
            targets.append(",\n        \"rs_swap_b\": {}");
        }
        StringBuilder json = new StringBuilder();
        json.append("{\n    \"targets\": {\n").append(targets).append("\n    },\n    \"passes\": [\n");

        String prev = "minecraft:main";
        for (int i = 0; i < passes.size(); i++) {
            String out = (i % 2 == 0) ? "rs_swap_a" : "rs_swap_b";
            json.append("        {\n");
            json.append("            \"vertex_shader\": \"minecraft:core/screenquad\",\n");
            json.append("            \"fragment_shader\": \"novashaders:post/pack").append(i).append("\",\n");
            json.append("            \"inputs\": [\n");
            json.append("                {\"sampler_name\": \"In\", \"target\": \"").append(prev).append("\", \"bilinear\": true}");
            if (passes.get(i).usesDepth()) {
                json.append(",\n                {\"sampler_name\": \"Depth\", \"target\": \"").append(prev)
                        .append("\", \"use_depth_buffer\": true}");
            }
            json.append("\n            ],\n");
            json.append("            \"output\": \"").append(out).append("\"\n");
            json.append("        },\n"); // blit pass follows, so every pack pass ends with a comma
            prev = out;
        }
        // Final blit swap -> main (vanilla pass, like minecraft:post/invert does).
        json.append("        {\n");
        json.append("            \"vertex_shader\": \"minecraft:core/screenquad\",\n");
        json.append("            \"fragment_shader\": \"minecraft:post/blit\",\n");
        json.append("            \"inputs\": [\n");
        json.append("                {\"sampler_name\": \"In\", \"target\": \"").append(prev).append("\"}\n");
        json.append("            ],\n");
        json.append("            \"uniforms\": {\n");
        json.append("                \"BlitConfig\": [\n");
        json.append("                    {\"name\": \"ColorModulate\", \"type\": \"vec4\", \"value\": [1.0, 1.0, 1.0, 1.0]}\n");
        json.append("                ]\n");
        json.append("            },\n");
        json.append("            \"output\": \"minecraft:main\"\n");
        json.append("        }\n");
        json.append("    ]\n}\n");
        return json.toString();
    }

    // ------------------------------------------------------------ activation

    private static void installGenerated(Minecraft mc) {
        try {
            PackRepository repo = mc.getResourcePackRepository();
            repo.reload();
            // The repository id of a folder pack is not guaranteed to be
            // the plain folder name (prefixes like "file/" exist) — find
            // the real id instead of guessing, otherwise the pack is
            // silently never selected and its shaders never load.
            String packId = findPackId(repo);
            if (packId == null) {
                NovaShadersMod.LOGGER.error(
                        "NovaShaders: generated pack '{}' not found by repository; available ids: {}",
                        GENERATED_PACK_ID, repo.getAvailableIds());
                sendStatus(mc, "generated pack not found in resourcepacks (see log)");
                return;
            }
            resolvedPackId = packId;
            Set<String> selected = new LinkedHashSet<>(repo.getSelectedIds());
            selected.add(packId);
            repo.setSelected(selected);
            syncOptions(mc, selected);
            NovaShadersMod.LOGGER.info("NovaShaders: enabling generated pack id '{}'", packId);
            mc.reloadResourcePacks().whenComplete((v, err) -> mc.execute(() -> finishInstall(mc, err)));
        } catch (Throwable t) {
            NovaShadersMod.LOGGER.error("NovaShaders: could not install generated pack: {}", t.toString());
            sendStatus(mc, "shaderpack was not applied (see log)");
        }
    }

    private static String findPackId(PackRepository repo) {
        String suffixed = null;
        for (String id : repo.getAvailableIds()) {
            if (id.equals(GENERATED_PACK_ID)) {
                return id;
            }
            if (id.endsWith("/" + GENERATED_PACK_ID)) {
                suffixed = id;
            }
        }
        return suffixed;
    }

    private static void finishInstall(Minecraft mc, Throwable err) {
        if (err != null) {
            NovaShadersMod.LOGGER.error("NovaShaders: resource reload for standalone pack failed: {}", rootMessage(err));
            activeName = null; activeEntry = null;
            ScaleManager.refreshPostEffect();
            sendStatus(mc, "shaderpack failed to load (see log)");
            return;
        }
        // Validate-compile every pack pass BEFORE enabling the post effect,
        // so a broken pack shader disables cleanly instead of crash-looping
        // through ShaderManager recovery.
        try {
            if (!validatePassPipelines(mc)) {
                activeName = null; activeEntry = null;
                ScaleManager.refreshPostEffect();
                sendStatus(mc, "shaderpack failed to compile — details in log, pack disabled");
                return;
            }
        } catch (Throwable t) {
            NovaShadersMod.LOGGER.error("NovaShaders: pack validation crashed: {}", t.toString());
            activeName = null; activeEntry = null;
            ScaleManager.refreshPostEffect();
            return;
        }
        activeName = pendingName;
        activeEntry = pendingEntry;
        builtTier = pendingTier;
        lastBuildMs = System.currentTimeMillis();
        ScaleManager.refreshPostEffect();
        NovaShadersMod.LOGGER.info("NovaShaders: standalone shaderpack '{}' active ({} passes)",
                activeName, pendingPasses.size());
        sendStatus(mc, "shaderpack (standalone): " + activeName);
    }

    private static boolean validatePassPipelines(Minecraft mc) {
        for (int i = 0; i < pendingPasses.size(); i++) {
            Identifier fragId = Identifier.fromNamespaceAndPath(
                    NovaShadersMod.MOD_ID, "post/pack" + i);
            // Distinguish "pack never loaded" (source missing from the
            // ShaderManager cache) from "source present but GLSL broken":
            // the fixes for those two are completely different.
            String source = null;
            try {
                source = mc.getShaderManager().getShader(fragId, ShaderType.FRAGMENT);
            } catch (Throwable t) {
                NovaShadersMod.LOGGER.error("NovaShaders: shader source lookup failed for pass {}: {}",
                        i, t.toString());
            }
            if (source == null) {
                NovaShadersMod.LOGGER.error(
                        "NovaShaders: standalone pass {} ({}) source not loaded — generated pack was not selected by the repository",
                        i, pendingPasses.get(i).fileName());
                return false;
            }
            var builder = RenderPipeline.builder(RenderPipelines.POST_PROCESSING_SNIPPET)
                    .withLocation(Identifier.fromNamespaceAndPath(NovaShadersMod.MOD_ID, "pack_validate_" + i))
                    .withVertexShader(SCREENQUAD)
                    .withFragmentShader(fragId)
                    .withSampler("InSampler");
            if (pendingPasses.get(i).usesDepth()) {
                builder.withSampler("DepthSampler");
            }
            builder.withUniform("SamplerInfo", UniformType.UNIFORM_BUFFER);
            CompiledRenderPipeline compiled;
            try {
                compiled = RenderSystem.getDevice().precompilePipeline(builder.build());
            } catch (Throwable t) {
                NovaShadersMod.LOGGER.error("NovaShaders: standalone pass {} ({}) compile threw: {}",
                        i, pendingPasses.get(i).fileName(), t.toString());
                return false;
            }
            if (compiled == null || !compiled.isValid()) {
                NovaShadersMod.LOGGER.error("NovaShaders: standalone pass {} ({}) failed to compile",
                        i, pendingPasses.get(i).fileName());
                return false;
            }
            NovaShadersMod.LOGGER.info("NovaShaders: standalone pass {} ({}) validated OK",
                    i, pendingPasses.get(i).fileName());
        }
        return true;
    }

    private static void syncOptions(Minecraft mc, Set<String> selected) {
        try {
            mc.options.resourcePacks.clear();
            mc.options.resourcePacks.addAll(selected);
            mc.options.save();
        } catch (Throwable t) {
            NovaShadersMod.LOGGER.debug("NovaShaders: options.resourcePacks sync skipped: {}", t.toString());
        }
    }

    // ---------------------------------------------------------------- misc

    private static void sendStatus(Minecraft mc, String msg) {
        try {
            if (mc != null && mc.player != null) {
                mc.player.sendSystemMessage(Component.literal("NovaShaders: " + msg));
            }
        } catch (Throwable ignored) {
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String m = cur.getMessage();
        return m != null && !m.isBlank() ? m : cur.toString();
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
