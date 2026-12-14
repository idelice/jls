package org.javacs;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;
import java.util.logging.Logger;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Runs Maven with the JLS extension once per build root, caches its output and tracks mvn processes. */
public final class MavenTooling {
    private static final Logger LOG = Logger.getLogger("main");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int CACHE_VERSION = 10;
    private static final String GRAPH_FILE = "graph.properties";
    private static final String STAMP_FILE = "stamp.json";

    /** Any goal loads the reactor and triggers the extension; help:help does no other work. */
    private static final String REACTOR_GOAL =
            "org.apache.maven.plugins:maven-help-plugin:3.5.2:help";

    private MavenTooling() {}

    static final record PomStamp(String path, long size, long contentHash) {}

    static final record MavenCache(int version, List<PomStamp> poms) {}
    static final record MavenDependencies(
            Set<Path> classpath, Set<Path> sources, Set<Path> sourceRoots) {}

    /** {@code dir} holds the extension output; {@code process} is null when it came from the cache. */
    private record Run(Path dir, Process process) {}

    private static final Map<Path, Run> RUNS = new HashMap<>();

    /** Kills and forgets the current runs; the next lookup checks the cache or starts a new run. */
    static synchronized void invalidateCacheInputsSnapshot() {
        for (var run : RUNS.values()) {
            if (run.process() != null) run.process().destroyForcibly();
        }
        RUNS.clear();
    }

    // =========================================================================
    // Maven Run
    // =========================================================================

    private static synchronized Run run(Path buildRoot, Path mavenHome, Map<String, String> envVars, Path first) {
        var run = RUNS.get(buildRoot);
        if (run != null) return run;
        var dir = workspaceCacheDirectory(buildRoot, cacheHome(envVars));
        if (cacheValid(readCacheFile(dir.resolve(STAMP_FILE))) && Files.exists(dir.resolve(GRAPH_FILE))) {
            LOG.info("[maven] run cached=true");
            run = new Run(dir, null);
        } else {
            run = new Run(dir, start(buildRoot, mavenHome, envVars, dir, first));
        }
        RUNS.put(buildRoot, run);
        return run;
    }

    private static Process start(Path buildRoot, Path mavenHome, Map<String, String> envVars, Path dir, Path first) {
        var started = System.nanoTime();
        var startedMs = System.currentTimeMillis();
        try {
            var stamps = stampWorkspacePoms(buildRoot, mavenHome);
            if (Files.exists(dir)) {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(MavenTooling::deleteIfExists);
                }
            }
            Files.createDirectories(dir);
            var command = new ArrayList<>(List.of(findMvnCommand(buildRoot, envVars), "--batch-mode",
                    "-Dmaven.ext.class.path=" + dependencyExtension(),
                    "-Djls.dependencies.dir=" + dir));
            // The extension resolves the module containing this path first.
            if (first != null) command.add("-Djls.dependencies.first=" + first);
            command.add(REACTOR_GOAL);
            var process = trackProcess(new ProcessBuilder(command).directory(buildRoot.toFile())
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start());
            process.onExit().thenAccept(done -> {
                untrackProcess(done);
                try {
                    var graph = dir.resolve(GRAPH_FILE);
                    long graphMs = Files.exists(graph)
                            ? Files.getLastModifiedTime(graph).toMillis() - startedMs
                            : -1;
                    long modules;
                    try (var files = Files.list(dir)) {
                        modules = files.filter(f -> f.toString().endsWith(".properties")).count() - 1;
                    }
                    LOG.info("[maven] run graph_ms=" + graphMs + " modules=" + modules + " total_ms="
                            + (System.nanoTime() - started) / 1_000_000 + " exit=" + done.exitValue());
                    if (done.exitValue() == 0) {
                        Files.writeString(dir.resolve(STAMP_FILE), GSON.toJson(new MavenCache(CACHE_VERSION, stamps)));
                    }
                } catch (IOException | RuntimeException failure) {
                    LOG.warning("[maven] run_finish_failed cause=" + failure.getMessage());
                }
            });
            return process;
        } catch (IOException | RuntimeException failure) {
            LOG.warning("[maven] run_failed cause=" + failure.getMessage());
            return null;
        }
    }

    /** Waits until the extension writes {@code name}; returns null if the process exits first. */
    private static Properties await(Run run, String name) {
        var file = run.dir().resolve(name);
        try {
            while (true) {
                var alive = run.process() != null && run.process().isAlive();
                if (Files.exists(file)) {
                    var properties = new Properties();
                    try (var input = Files.newInputStream(file)) { properties.load(input); }
                    return properties;
                }
                if (!alive) break;
                Thread.sleep(50);
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
        } catch (IOException failure) {
            LOG.warning("[maven] read_failed file=" + file + " cause=" + failure.getMessage());
        }
        LOG.warning("[maven] missing file=" + name + " process_alive="
                + (run.process() != null && run.process().isAlive()));
        return null;
    }

    // =========================================================================
    // Module Graph Resolution
    // =========================================================================

    static ModuleGraph resolveModuleGraph(
            Path workspaceRoot, Path mavenHome, Map<String, String> envVars, Path first) {
        var buildRoot = normalizePath(workspaceRoot);
        if (!Files.exists(buildRoot.resolve("pom.xml"))) return ModuleGraph.EMPTY;
        var properties = await(run(buildRoot, mavenHome, envVars, first), GRAPH_FILE);
        return properties == null ? ModuleGraph.EMPTY : parseModuleGraphFromProperties(buildRoot, properties);
    }

    private static ModuleGraph parseModuleGraphFromProperties(Path buildRoot, Properties properties) {
        var keys = new ArrayList<String>();
        for (var name : properties.stringPropertyNames()) {
            if (name.endsWith(".basedir")) keys.add(name.substring(0, name.length() - ".basedir".length()));
        }
        var paths = new HashMap<String, String>();
        for (var key : keys) {
            var basedir = Paths.get(property(properties, key + ".basedir")).toAbsolutePath().normalize();
            paths.put(key, projectPath(buildRoot, basedir));
        }
        var result = new LinkedHashMap<String, ModuleGraph.ModuleInfo>();
        for (var key : keys) {
            var basedir = Paths.get(property(properties, key + ".basedir")).toAbsolutePath().normalize();
            var sourceDirs = new ArrayList<Path>();
            sourceDirs.addAll(pathsFrom(properties, key + ".source."));
            sourceDirs.addAll(pathsFrom(properties, key + ".testsource."));
            var testSourceDirs = pathsFrom(properties, key + ".testsource.");
            var out = property(properties, key + ".out");
            var testOut = property(properties, key + ".testout");
            var compilerArgs = stringsFrom(properties, key + ".compilerArg.");
            var sourceCompatibility = compilerArgs.size() < 2 ? null : compilerArgs.get(1);
            var mainDeps = new ArrayList<String>();
            var testDeps = new ArrayList<String>();
            for (var dep : stringsFrom(properties, key + ".dep.")) {
                var target = paths.get(depKey(dep));
                if (target == null) continue;
                if (onMainClasspath(depScope(dep))) mainDeps.add(target);
                if (onTestClasspath(depScope(dep))) testDeps.add(target);
            }
            var modulePath = paths.get(key);
            result.put(modulePath, new ModuleGraph.ModuleInfo(
                    modulePath,
                    basedir,
                    List.copyOf(sourceDirs),
                    List.copyOf(testSourceDirs),
                    out.isEmpty() ? null : Paths.get(out).toAbsolutePath().normalize(),
                    testOut.isEmpty() ? null : Paths.get(testOut).toAbsolutePath().normalize(),
                    List.of(),
                    List.copyOf(mainDeps.stream().distinct().toList()),
                    List.copyOf(testDeps.stream().distinct().toList()),
                    sourceCompatibility,
                    List.copyOf(compilerArgs),
                    property(properties, key + ".artifactId"),
                    property(properties, key + ".groupId") + ":"
                            + property(properties, key + ".artifactId") + ":"
                            + property(properties, key + ".version")));
        }
        return new ModuleGraph(Collections.unmodifiableMap(result));
    }

    private static String property(Properties properties, String key) {
        var value = properties.getProperty(key);
        return value == null ? "" : value;
    }

    private static List<String> stringsFrom(Properties properties, String prefix) {
        var result = new ArrayList<String>();
        for (int i = 0; ; i++) {
            var value = properties.getProperty(prefix + i);
            if (value == null) break;
            result.add(value);
        }
        return result;
    }

    private static List<Path> pathsFrom(Properties properties, String prefix) {
        var result = new ArrayList<Path>();
        for (var value : stringsFrom(properties, prefix)) {
            if (!value.isEmpty()) result.add(Paths.get(value).toAbsolutePath().normalize());
        }
        return result;
    }

    private static String depKey(String dep) {
        var parts = dep.split(":");
        return parts.length >= 3 ? parts[0] + "." + parts[1] + "." + parts[2] : null;
    }

    private static String depScope(String dep) {
        var parts = dep.split(":");
        return parts.length > 3 ? parts[3] : null;
    }

    private static boolean onMainClasspath(String scope) {
        return scope == null || scope.isBlank() || "compile".equals(scope)
                || "provided".equals(scope) || "system".equals(scope);
    }

    private static boolean onTestClasspath(String scope) {
        return !"import".equals(scope);
    }

    private static String projectPath(Path workspaceRoot, Path moduleDir) {
        if (workspaceRoot.equals(moduleDir)) return ":";
        var relative = workspaceRoot.relativize(moduleDir);
        var parts = new ArrayList<String>();
        for (var part : relative) parts.add(part.toString());
        return ":" + String.join(":", parts);
    }

    private static List<String> childTexts(Element parent, String name) {
        if (parent == null) return List.of();
        var values = new ArrayList<String>();
        for (var child : elements(parent.getChildNodes())) {
            if (!name.equals(elementName(child))) continue;
            var value = child.getTextContent();
            if (value != null && !value.isBlank()) values.add(value.trim());
        }
        return List.copyOf(values);
    }

    private static boolean isConcrete(String value) {
        return value != null && !value.isBlank() && !value.contains("${");
    }

    // =========================================================================
    // Dependency Resolution
    // =========================================================================

    /** True if the module file exists, false while Maven is still running, null if it exited without it. */
    static Boolean moduleReady(Path pomXml, Path mavenHome, Map<String, String> envVars, ModuleGraph.ModuleInfo module) {
        var run = run(normalizePath(pomXml).getParent(), mavenHome, envVars, null);
        if (Files.exists(run.dir().resolve(module.coordinates().replace(':', '.') + ".properties"))) return true;
        return run.process() != null && run.process().isAlive() ? Boolean.FALSE : null;
    }

    /** Returns null while Maven is still resolving the module. */
    static MavenDependencies resolveModuleDependencies(
            Path pomXml, Path mavenHome, Map<String, String> envVars, ModuleGraph graph,
            ModuleGraph.ModuleInfo module, boolean testSources) {
        if (Boolean.FALSE.equals(moduleReady(pomXml, mavenHome, envVars, module))) return null;
        var run = run(normalizePath(pomXml).getParent(), mavenHome, envVars, null);
        var properties = await(run, module.coordinates().replace(':', '.') + ".properties");
        var scope = testSources ? "test" : "main";
        var classpath = properties == null ? Set.<Path>of() : propertyPaths(properties, scope + ".path.");
        var sourceRoots = new LinkedHashSet<>(graph.transitiveSourceDirs(module.projectPath(), testSources));
        if (properties != null) sourceRoots.addAll(propertyPaths(properties, scope + ".source."));
        var external = graph.externalClasspath(classpath);
        var sources = new LinkedHashSet<Path>();
        for (var dependency : external) {
            var name = dependency.getFileName().toString();
            if (!name.endsWith(".jar")) continue;
            var source = dependency.resolveSibling(name.substring(0, name.length() - 4) + "-sources.jar");
            if (Files.isRegularFile(source)) sources.add(source);
        }
        return new MavenDependencies(external, Set.copyOf(sources), Set.copyOf(sourceRoots));
    }

    private static Set<Path> propertyPaths(Properties properties, String prefix) {
        var paths = new LinkedHashSet<Path>();
        properties.stringPropertyNames().stream().filter(key -> key.startsWith(prefix)).sorted()
                .forEach(key -> paths.add(Path.of(properties.getProperty(key))));
        return Set.copyOf(paths);
    }

    private static Path dependencyExtension;

    private static synchronized Path dependencyExtension() throws IOException {
        if (dependencyExtension != null) {
            return dependencyExtension;
        }
        try (var resource = MavenTooling.class.getResourceAsStream("/org/javacs/maven/jls-maven-extension.jar")) {
            if (resource == null) throw new IOException("Missing Maven dependency extension");
            var jar = Files.createTempFile("jls-maven-extension", ".jar");
            Files.copy(resource, jar, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            jar.toFile().deleteOnExit();
            dependencyExtension = jar;
            return jar;
        }
    }

    // =========================================================================
    // Caching
    // =========================================================================

    private static boolean cacheValid(MavenCache cache) {
        if (cache == null || cache.version() != CACHE_VERSION || cache.poms() == null) return false;
        for (var stamp : cache.poms()) {
            if (stamp.size() == -1) {
                // Marker for a settings file that did not exist when the cache was written.
                if (Files.exists(Paths.get(stamp.path()))) return false;
                continue;
            }
            var current = stampIfExists(Paths.get(stamp.path()));
            if (current == null || current.size() != stamp.size() || current.contentHash() != stamp.contentHash()) {
                return false;
            }
        }
        return true;
    }

    private static MavenCache readCacheFile(Path cacheFile) {
        if (!Files.exists(cacheFile)) {
            return null;
        }
        try (Reader reader = Files.newBufferedReader(cacheFile)) {
            return GSON.fromJson(reader, MavenCache.class);
        } catch (IOException | JsonParseException e) {
            LOG.fine(String.format("Failed to read Maven cache file %s: %s", cacheFile, e.getMessage()));
            return null;
        }
    }

    private static Path workspaceCacheDirectory(Path workspaceRoot, Path cacheHome) {
        var name = workspaceRoot.getFileName() == null ? "workspace" : workspaceRoot.getFileName().toString();
        return cacheHome.resolve("jls").resolve(name + "-" + shortHash(workspaceRoot.toString()));
    }

    private static List<PomStamp> stampWorkspacePoms(Path workspaceRoot, Path mavenHome) {
        var files = new ArrayList<>(workspacePomFiles(workspaceRoot));
        var settings = normalizePath(mavenHome.resolve("settings.xml"));
        var stamps = new ArrayList<PomStamp>();
        for (var file : files) stamps.add(stampExistingFile(file));
        if (Files.exists(settings)) stamps.add(stampExistingFile(settings));
        else stamps.add(new PomStamp(settings.toString(), -1, 0));
        stamps.sort(Comparator.comparing(PomStamp::path));
        return List.copyOf(stamps);
    }

    private static boolean isGeneratedPom(Path pom) {
        var name = pom.getFileName().toString();
        return name.equals("flattened-pom.xml") || name.equals(".flattened-pom.xml");
    }

    private static PomStamp stampExistingFile(Path path) {
        try {
            var normalized = normalizePath(path);
            var bytes = Files.readAllBytes(normalized);
            var crc = new java.util.zip.CRC32();
            crc.update(bytes);
            return new PomStamp(normalized.toString(), bytes.length, crc.getValue());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static PomStamp stampIfExists(Path path) {
        return Files.exists(path) ? stampExistingFile(path) : null;
    }

    // =========================================================================
    // Maven Command Helpers
    // =========================================================================

    static Path findBuildRoot(Path workspaceRoot) {
        var workspace = normalizePath(workspaceRoot);
        var buildRoot = workspace;
        for (var directory = workspace.getParent(); directory != null; directory = directory.getParent()) {
            var pom = directory.resolve("pom.xml");
            if (Files.exists(pom) && declaresModuleContaining(pom, directory, workspace)) buildRoot = directory;
        }
        return buildRoot;
    }

    private static boolean declaresModuleContaining(Path pom, Path projectDir, Path workspace) {
        var document = parseXml(pom);
        if (document == null) return false;
        var moduleNames = childTexts(firstChild(document.getDocumentElement(), "modules"), "module");
        for (var moduleName : moduleNames) {
            if (!isConcrete(moduleName)) continue;
            var module = projectDir.resolve(moduleName).toAbsolutePath().normalize();
            if (module.getFileName() != null && module.getFileName().toString().equals("pom.xml")) {
                module = module.getParent();
            }
            if (workspace.startsWith(module)) return true;
        }
        return false;
    }

    // Track active Maven subprocesses for cleanup on shutdown
    private static final List<Process> activeProcesses = Collections.synchronizedList(new ArrayList<>());

    /** Kill all tracked Maven subprocesses. Call on server shutdown. */
    static void destroyAllProcesses() {
        var snapshot = new ArrayList<>(activeProcesses);
        activeProcesses.clear();
        for (var process : snapshot) {
            if (process.isAlive()) {
                process.destroyForcibly();
                LOG.info("[maven] killed orphaned subprocess pid=" + process.pid());
            }
        }
    }

    static Process trackProcess(Process process) {
        activeProcesses.add(process);
        return process;
    }

    static void untrackProcess(Process process) {
        activeProcesses.remove(process);
    }

    static String findMvnCommand(Path projectDir, Map<String, String> envVars) {
        // 1. Prefer mvnd (Maven Daemon) — dramatically faster for large reactors
        var mvnd = findMvnd(envVars);
        if (mvnd != null) {
            LOG.info("[maven] using mvnd: " + mvnd);
            return mvnd;
        }

        // 2. Try project wrapper (mvnw)
        var wrapperName = File.separatorChar == '\\' ? "mvnw.cmd" : "mvnw";
        for (var dir = projectDir; dir != null; dir = dir.getParent()) {
            var candidate = dir.resolve(wrapperName);
            if (Files.isRegularFile(candidate)) {
                if (!Files.isExecutable(candidate)) {
                    try {
                        var perms = Files.getPosixFilePermissions(candidate);
                        perms.add(PosixFilePermission.OWNER_EXECUTE);
                        Files.setPosixFilePermissions(candidate, perms);
                        LOG.info("[maven] set executable bit on wrapper: " + candidate);
                    } catch (IOException | UnsupportedOperationException e) {
                        LOG.warning("[maven] wrapper not executable and chmod failed: " + candidate + " — " + e.getMessage());
                        continue;
                    }
                }
                if (!Files.isRegularFile(dir.resolve(".mvn").resolve("wrapper").resolve("maven-wrapper.properties"))) {
                    LOG.warning("[maven] wrapper '" + candidate + "' has no .mvn/wrapper/maven-wrapper.properties."
                            + " Falling back to system mvn.");
                    break;
                }
                if (wrapperJarMismatch(dir)) {
                    LOG.warning("[maven] wrapper '" + candidate + "' has a SHA-256 mismatch on maven-wrapper.jar."
                            + " Falling back to system mvn; run 'mvn -N wrapper:wrapper' to repair it.");
                    break;
                }
                LOG.fine("[maven] using wrapper: " + candidate);
                return candidate.toString();
            }
        }

        // 3. System mvn
        LOG.fine("[maven] using system mvn");
        var command = getMvnCommand(envVars);
        return command;
    }

    private static String findMvnd(Map<String, String> envVars) {
        var name = File.separatorChar == '\\' ? "mvnd.cmd" : "mvnd";
        // 1. MVND_HOME env var (canonical, set by sdkman and manual installs)
        var mvndHome = envVars.getOrDefault("MVND_HOME", System.getenv("MVND_HOME"));
        if (mvndHome != null && !mvndHome.isBlank()) {
            var candidate = Path.of(mvndHome, "bin", name);
            if (Files.isExecutable(candidate)) return candidate.toString();
        }
        // 2. PATH (covers brew, macports, manual, sdkman, any install that modifies PATH)
        return findExecutableOnPath(name, envVars);
    }

    // mvnw self-validates maven-wrapper.jar against wrapperSha256Sum and exits 1 on mismatch (no fallback).
    // Detect that on disk without spawning a process, so a compromised/stale wrapper falls back to system mvn.
    private static boolean wrapperJarMismatch(Path dir) {
        var props = dir.resolve(".mvn").resolve("wrapper").resolve("maven-wrapper.properties");
        if (!Files.isRegularFile(props)) return false;
        try {
            String declared = null;
            for (var line : Files.readAllLines(props)) {
                var trimmed = line.strip();
                if (trimmed.startsWith("wrapperSha256Sum=")) {
                    declared = trimmed.substring("wrapperSha256Sum=".length()).strip();
                    break;
                }
            }
            if (declared == null || declared.isEmpty()) return false; // nothing to validate → wrapper usable
            var jar = dir.resolve(".mvn").resolve("wrapper").resolve("maven-wrapper.jar");
            if (!Files.isRegularFile(jar)) return true; // sum declared but jar missing → mvnw will fail
            var sha = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar));
            var actual = java.util.HexFormat.of().formatHex(sha);
            return !actual.equalsIgnoreCase(declared);
        } catch (IOException | java.security.NoSuchAlgorithmException e) {
            return false; // on error, let mvnw try rather than suppress it
        }
    }

    static String getMvnCommand(Map<String, String> envVars) {
        var mvnCommand = "mvn";
        if (File.separatorChar == '\\') {
            mvnCommand = findExecutableOnPath("mvn.cmd", envVars);
            if (mvnCommand == null) mvnCommand = findExecutableOnPath("mvn.bat", envVars);
        }
        return mvnCommand == null ? "mvn" : mvnCommand;
    }

    // =========================================================================
    // XML / Path Helpers
    // =========================================================================

    private static Path cacheHome(Map<String, String> envVars) {
        var xdg = envVars.get("XDG_CACHE_HOME");
        if (xdg != null && !xdg.isBlank()) return Paths.get(xdg);
        return Paths.get(System.getProperty("user.home")).resolve(".cache");
    }

    private static Path normalizePath(Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static String shortHash(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString().replace("-", "").substring(0, 8);
    }

    private static Document parseXml(Path xmlFile) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            var result = factory.newDocumentBuilder().parse(xmlFile.toFile());
            return result;
        } catch (Exception e) {
            LOG.fine(String.format("Failed to parse Maven XML %s: %s", xmlFile, e.getMessage()));
            return null;
        }
    }

    private static List<Path> workspacePomFiles(Path workspaceRoot) {
        var result = new ArrayList<Path>();
        try {
            Files.walkFileTree(workspaceRoot, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    var name = dir.getFileName();
                    if (name != null && !dir.equals(workspaceRoot)
                            && (name.toString().equals("target") || name.toString().equals("build"))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (file.getFileName().toString().equals("pom.xml") && !isGeneratedPom(file)) {
                        result.add(normalizePath(file));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
            result.sort(Comparator.naturalOrder());
            return List.copyOf(result);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static void deleteIfExists(Path path) {
        try { Files.deleteIfExists(path); } catch (IOException ignored) {}
    }

    private static String findExecutableOnPath(String name, Map<String, String> envVars) {
        String pathEnv = envVars.get("PATH");
        if (pathEnv == null) return null;
        for (var dirname : pathEnv.split(File.pathSeparator)) {
            var file = new File(dirname, name);
            if (file.isFile() && file.canExecute()) return file.getAbsolutePath();
        }
        return null;
    }

    // Shared XML helpers (used by build-root detection)
    private static Element firstChild(Element parent, String localName) {
        if (parent == null) return null;
        var children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element el && localName.equals(elementName(el))) return el;
        }
        return null;
    }

    private static List<Element> elements(NodeList nodes) {
        var result = new ArrayList<Element>();
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i) instanceof Element el) result.add(el);
        }
        return result;
    }

    private static String elementName(Element element) {
        return element.getLocalName() == null ? element.getNodeName() : element.getLocalName();
    }
}
