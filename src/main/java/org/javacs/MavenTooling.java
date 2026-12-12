package org.javacs;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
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

/**
 * All Maven knowledge: module graph resolution, dependency resolution, compiler args inference,
 * caching, and mvn subprocess management.
 */
public final class MavenTooling {
    private static final Logger LOG = Logger.getLogger("main");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int CACHE_VERSION = 9;

    /** Any goal builds the reactor and fires the extension's afterProjectsRead hook. help:help is
     * cheap and needs no effective-pom computation. */
    private static final String REACTOR_GOAL =
            "org.apache.maven.plugins:maven-help-plugin:3.5.2:help";

    private MavenTooling() {}

    static final record PomStamp(String path, long size, long contentHash) {}

    static final record MavenCache(
            int version,
            List<PomStamp> poms,
            List<CachedMavenModule> modules,
            Map<String, List<String>> dependencyGoals) {}
    static final record CachedMavenModule(
            String projectPath,
            String projectDir,
            List<String> sourceDirs,
            List<String> testSourceDirs,
            String mainOutputDir,
            String testOutputDir,
            List<String> moduleDeps,
            List<String> testModuleDeps,
            String sourceCompatibility,
            List<String> compilerArgs,
            String artifactId,
            String coordinates) {}

    // In-memory session layer: normalized workspace root -> the parsed-and-validated MavenCache
    // for this server lifetime. Avoids re-reading/re-hashing the on-disk JSON on repeated lookups
    // within one generation
    private static final Cache<Path, MavenCache> SESSION_CACHE =
            Caffeine.newBuilder().maximumSize(16).build();

    static void invalidateCacheInputsSnapshot() {
        SESSION_CACHE.invalidateAll();
    }
    static final record MavenDependencies(
            Set<Path> classpath, Set<Path> sources, Set<Path> sourceRoots) {
        MavenDependencies(Set<Path> classpath, Set<Path> sources) {
            this(classpath, sources, Set.of());
        }
    }
    static final record MavenWorkspace(Path buildRoot, ModuleGraph graph) {}

    // =========================================================================
    // Module Graph Resolution
    // =========================================================================

    static ModuleGraph resolveModuleGraph(
            Path workspaceRoot, Path mavenHome, Map<String, String> envVars) {
        var pom = normalizePath(workspaceRoot).resolve("pom.xml");
        if (!Files.exists(pom)) return ModuleGraph.EMPTY;
        return resolveMavenModel(pom, mavenHome, envVars);
    }

    static MavenWorkspace resolveWorkspace(
            Path workspaceRoot, Path candidateBuildRoot, Path mavenHome, Map<String, String> envVars) {
        var workspace = normalizePath(workspaceRoot);
        var buildRoot = normalizePath(candidateBuildRoot);
        var graph = resolveModuleGraph(buildRoot, mavenHome, envVars);
        if (ownsWorkspace(graph, workspace)) {
            return new MavenWorkspace(buildRoot, graph);
        }

        var projectRoot = findProjectRoot(workspace);
        if (projectRoot == null || projectRoot.equals(buildRoot)) {
            return new MavenWorkspace(buildRoot, graph);
        }
        var result = new MavenWorkspace(projectRoot, resolveModuleGraph(projectRoot, mavenHome, envVars));
        return result;
    }

    private static boolean ownsWorkspace(ModuleGraph graph, Path workspace) {
        for (var module : graph.modules().values()) {
            if (workspace.equals(module.projectDir())) return true;
            for (var sourceDir : module.sourceDirs()) {
                if (workspace.startsWith(sourceDir) || sourceDir.startsWith(workspace)) return true;
            }
        }
        return false;
    }

    private static ModuleGraph resolveMavenModel(
            Path pomXml, Path mavenHome, Map<String, String> envVars) {
        var cacheHome = cacheHome(envVars);
        var cached = loadCachedMavenModel(pomXml, mavenHome, cacheHome);
        if (cached != null) {
            CacheAudit.hit("infer_config.maven_model");
            CacheAudit.load("infer_config.maven_model");
            return cached;
        }
        CacheAudit.miss("infer_config.maven_model");

        var graph = resolveModuleGraphFromExtension(pomXml, envVars);
        if (graph != ModuleGraph.EMPTY) {
            storeCachedMavenModel(pomXml, mavenHome, cacheHome, graph);
            CacheAudit.store("infer_config.maven_model");
        }
        return graph;
    }

    /** Ask the Maven extension to dump the effective module model in one run. */
    private static ModuleGraph resolveModuleGraphFromExtension(Path pomXml, Map<String, String> envVars) {
        var buildRoot = normalizePath(pomXml).getParent();
        Path output = null;
        try {
            output = Files.createTempFile("jls-module-graph", ".properties");
            var command = List.of(findMvnCommand(buildRoot, envVars), "--batch-mode",
                    "-Dmaven.ext.class.path=" + dependencyExtension(),
                    "-Djls.dependencies.graph=" + output,
                    REACTOR_GOAL);
            var process = trackProcess(new ProcessBuilder(command).directory(buildRoot.toFile())
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start());
            int exit;
            try { exit = process.waitFor(); } finally { untrackProcess(process); }
            if (!Files.exists(output)) return ModuleGraph.EMPTY;
            if (exit != 0) LOG.warning("[maven] module_graph exit=" + exit);
            var properties = new Properties();
            try (var input = Files.newInputStream(output)) { properties.load(input); }
            return parseModuleGraphFromProperties(buildRoot, properties);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return ModuleGraph.EMPTY;
        } catch (IOException | RuntimeException failure) {
            LOG.warning("[maven] module_graph_failed cause=" + failure.getMessage());
            return ModuleGraph.EMPTY;
        } finally {
            if (output != null) deleteIfExists(output);
        }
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

    static MavenDependencies resolveModuleDependencies(
            Path pomXml, Path mavenHome, Map<String, String> envVars, ModuleGraph graph,
            ModuleGraph.ModuleInfo module, boolean testSources) {
        var buildRoot = normalizePath(pomXml).getParent();
        var selector = moduleSelector(buildRoot, module);
        var cacheHome = cacheHome(envVars);
        var scope = testSources ? "test" : "main";
        var classpath = loadCachedMavenDependencies(pomXml, "source-classpath-" + scope, mavenHome, cacheHome, selector);
        var sourceRoots = loadCachedMavenDependencies(pomXml, "source-roots-" + scope, mavenHome, cacheHome, selector);
        var needsResolution = classpath == null || sourceRoots == null || classpath.stream().anyMatch(path -> !Files.exists(path));
        if (needsResolution) {
            var resolved = resolveSourceDependencies(buildRoot, envVars, module, selector);
            var cache = goalsFromProperties(resolved, graph, module);
            if (hasClasspath(cache)) storeCachedMavenDependencies(pomXml, mavenHome, cacheHome, cache, selector);
            classpath = cache.get("source-classpath-" + scope);
            sourceRoots = cache.get("source-roots-" + scope);
        }
        var external = graph.externalClasspath(classpath);
        var sources = new LinkedHashSet<Path>();
        for (var dependency : external) {
            var name = dependency.getFileName().toString();
            if (!name.endsWith(".jar")) continue;
            var source = dependency.resolveSibling(name.substring(0, name.length() - 4) + "-sources.jar");
            if (Files.isRegularFile(source)) sources.add(source);
        }
        return new MavenDependencies(external, Set.copyOf(sources), sourceRoots);
    }

    /** Resolve the whole reactor in one mvn run and populate every module's cache, so later module
     * lookups are disk-cache hits instead of spawning one mvn per module. Modules are persisted
     * incrementally as the Maven process resolves them. */
    static void prefetchAllModuleDependencies(
            Path pomXml, Path mavenHome, Map<String, String> envVars, ModuleGraph graph) {
        var buildRoot = normalizePath(pomXml).getParent();
        var cacheHome = cacheHome(envVars);
        var started = System.nanoTime();
        Path dir = null;
        try {
            dir = Files.createTempDirectory("jls-maven-prefetch");
            var command = List.of(findMvnCommand(buildRoot, envVars), "--batch-mode",
                    "-Dmaven.ext.class.path=" + dependencyExtension(),
                    "-Djls.dependencies.dir=" + dir,
                    REACTOR_GOAL);
            var process = trackProcess(new ProcessBuilder(command).directory(buildRoot.toFile())
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start());
            var byKey = new HashMap<String, ModuleGraph.ModuleInfo>();
            for (var module : graph.modules().values()) {
                byKey.put(module.coordinates().replace(':', '.'), module);
            }
            var stored = new HashSet<String>();
            while (process.isAlive()) {
                drainModuleFiles(dir, byKey, graph, pomXml, mavenHome, cacheHome, stored);
                try { Thread.sleep(100); } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                int exit = process.waitFor();
                drainModuleFiles(dir, byKey, graph, pomXml, mavenHome, cacheHome, stored);
                LOG.info("[maven] prefetch_all modules=" + stored.size() + " total=" + graph.modules().size()
                        + " exit=" + exit + " ms=" + (System.nanoTime() - started) / 1_000_000);
            } finally {
                untrackProcess(process);
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            LOG.warning("[maven] prefetch_all interrupted");
        } catch (IOException | RuntimeException failure) {
            LOG.warning("[maven] prefetch_all_failed cause=" + failure.getMessage());
        } finally {
            if (dir != null) {
                try (var walk = Files.walk(dir)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(MavenTooling::deleteIfExists);
                } catch (IOException ignored) {}
            }
        }
    }

    private static void drainModuleFiles(Path dir, Map<String, ModuleGraph.ModuleInfo> byKey,
            ModuleGraph graph, Path pomXml, Path mavenHome, Path cacheHome, Set<String> stored) {
        var buildRoot = normalizePath(pomXml).getParent();
        List<Path> files;
        try (var stream = Files.list(dir)) { files = stream.toList(); }
        catch (IOException failure) { return; }
        for (var file : files) {
            var name = file.getFileName().toString();
            if (!name.endsWith(".properties")) continue;
            var key = name.substring(0, name.length() - ".properties".length());
            var module = byKey.get(key);
            if (module == null) { deleteIfExists(file); continue; }
            var selector = moduleSelector(buildRoot, module);
            if (!stored.add(selector)) { deleteIfExists(file); continue; }
            var properties = new Properties();
            try (var input = Files.newInputStream(file)) { properties.load(input); }
            catch (IOException failure) { continue; } // torn write; retry next poll
            deleteIfExists(file);
            var goals = goalsFromProperties(properties, graph, module);
            if (!hasClasspath(goals)) continue;
            storeCachedMavenDependencies(pomXml, mavenHome, cacheHome, goals, selector);
        }
    }

    /** Turn an extension dump's main/test path+source properties into per-scope cache goals. */
    private static Map<String, Set<Path>> goalsFromProperties(
            Properties properties, ModuleGraph graph, ModuleGraph.ModuleInfo module) {
        var goals = new LinkedHashMap<String, Set<Path>>();
        for (var scope : List.of("main", "test")) {
            var classpath = propertyPaths(properties, scope + ".path.");
            var sources = propertyPaths(properties, scope + ".source.");
            var roots = new LinkedHashSet<>(graph.transitiveSourceDirs(module.projectPath(), scope.equals("test")));
            roots.addAll(sources);
            goals.put("source-classpath-" + scope, classpath);
            goals.put("source-roots-" + scope, Set.copyOf(roots));
        }
        return goals;
    }

    private static boolean hasClasspath(Map<String, Set<Path>> goals) {
        return !goals.get("source-classpath-main").isEmpty()
                || !goals.get("source-classpath-test").isEmpty();
    }

    private static Properties resolveSourceDependencies(
            Path buildRoot, Map<String, String> envVars, ModuleGraph.ModuleInfo module, String selector) {
        var result = new Properties();
        Path output = null;
        try {
            output = Files.createTempFile("jls-maven-dependencies", ".properties");
            var command = List.of(findMvnCommand(buildRoot, envVars), "--batch-mode",
                    "-Dmaven.ext.class.path=" + dependencyExtension(),
                    "-Djls.dependencies.output=" + output,
                    "-Djls.dependencies.project=" + module.coordinates(),
                    "-pl", selector, "-am", REACTOR_GOAL);
            var started = System.nanoTime();
            var process = trackProcess(new ProcessBuilder(command).directory(buildRoot.toFile())
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start());
            int exit;
            try { exit = process.waitFor(); } finally { untrackProcess(process); }
            try (var input = Files.newInputStream(output)) { result.load(input); }
            LOG.info("[maven] source_dependencies module=" + module.projectPath() + " exit=" + exit
                    + " complete=" + result.getProperty("complete", "false")
                    + " ms=" + (System.nanoTime() - started) / 1_000_000);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            LOG.warning("[maven] partial_dependencies module=" + module.projectPath() + " cause=" + failure.getMessage());
        } finally {
            if (output != null) deleteIfExists(output);
        }
        return result;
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

    private static String moduleSelector(Path buildRoot, ModuleGraph.ModuleInfo module) {
        var selector = buildRoot.relativize(module.projectDir()).toString();
        return selector.isBlank() ? "." : selector.replace(File.separatorChar, '/');
    }

    // =========================================================================
    // Caching
    // =========================================================================

    static Set<Path> loadCachedMavenDependencies(Path pomXml, String goal, Path mavenHome, Path cacheHome, String modulePath) {
        var workspaceRoot = normalizePath(pomXml).getParent();
        var cache = readValidatedCache(workspaceRoot, cacheHome, modulePath);
        if (cache == null || cache.dependencyGoals() == null) {
            LOG.fine("[maven-cache] miss goal=" + goal + " module=" + modulePath + " reason=no_valid_cache");
            return null;
        }
        var dependencies = cache.dependencyGoals().get(goal);
        if (dependencies == null) {
            LOG.fine("[maven-cache] miss goal=" + goal + " module=" + modulePath + " reason=no_entry");
            return null;
        }
        LOG.fine("[maven-cache] hit goal=" + goal + " module=" + modulePath + " deps=" + dependencies.size());
        var result = new LinkedHashSet<Path>();
        for (var dependency : dependencies) result.add(Paths.get(dependency));
        return Set.copyOf(result);
    }

    static boolean hasValidMavenCache(Path workspaceRoot, Map<String, String> envVars) {
        return readValidatedCache(normalizePath(workspaceRoot), cacheHome(envVars), null) != null;
    }

    private static ModuleGraph loadCachedMavenModel(
            Path pomXml, Path mavenHome, Path cacheHome) {
        var workspaceRoot = normalizePath(pomXml).getParent();
        var cache = readValidatedCache(workspaceRoot, cacheHome, null);
        if (cache == null || cache.modules() == null) {
            return null;
        }

        var modules = new LinkedHashMap<String, ModuleGraph.ModuleInfo>();
        for (var cached : cache.modules()) {
            var sourceDirs = cached.sourceDirs() == null
                    ? List.<Path>of()
                    : cached.sourceDirs().stream().map(Paths::get).toList();
            modules.put(cached.projectPath(), new ModuleGraph.ModuleInfo(
                    cached.projectPath(),
                    Paths.get(cached.projectDir()),
                    sourceDirs,
                    cached.testSourceDirs() == null ? List.of() : cached.testSourceDirs().stream().map(Paths::get).toList(),
                    cached.mainOutputDir() == null ? null : Paths.get(cached.mainOutputDir()),
                    cached.testOutputDir() == null ? null : Paths.get(cached.testOutputDir()),
                    List.of(),
                    cached.moduleDeps() == null ? List.of() : cached.moduleDeps(),
                    cached.testModuleDeps() == null ? List.of() : cached.testModuleDeps(),
                    cached.sourceCompatibility(),
                    cached.compilerArgs() == null ? List.of() : cached.compilerArgs(),
                    cached.artifactId(),
                    cached.coordinates()));
        }
        return new ModuleGraph(Collections.unmodifiableMap(modules));
    }

    private static void storeCachedMavenModel(
            Path pomXml, Path mavenHome, Path cacheHome, ModuleGraph graph) {
        var workspaceRoot = normalizePath(pomXml).getParent();
        var cacheFile = workspaceCacheFile(workspaceRoot, cacheHome, null);
        var cache = readCacheFile(cacheFile);
        var poms = stampWorkspacePoms(workspaceRoot, mavenHome);
        var modules = graph.modules().values().stream()
                .map(module -> new CachedMavenModule(
                        module.projectPath(),
                        module.projectDir().toString(),
                        module.sourceDirs().stream().map(Path::toString).toList(),
                        module.testSourceDirs().stream().map(Path::toString).toList(),
                        module.mainOutputDir() == null ? null : module.mainOutputDir().toString(),
                        module.testOutputDir() == null ? null : module.testOutputDir().toString(),
                        module.moduleDeps(),
                        module.testModuleDeps(),
                        module.sourceCompatibility(),
                        module.compilerArgs(),
                        module.artifactId(),
                        module.coordinates()))
                .toList();
        var goals = cacheValid(cache) && cache.dependencyGoals() != null
                ? cache.dependencyGoals() : Map.<String, List<String>>of();
        writeCache(cacheFile, workspaceRoot, true, new MavenCache(CACHE_VERSION, poms, modules, goals));
    }

    static synchronized void storeCachedMavenDependencies(
            Path pomXml,
            Path mavenHome,
            Path cacheHome,
            Map<String, Set<Path>> dependencies,
            String modulePath) {
        var workspaceRoot = normalizePath(pomXml).getParent();
        var cacheFile = workspaceCacheFile(workspaceRoot, cacheHome, modulePath);
        var cache = readCacheFile(cacheFile);
        var valid = cacheValid(cache);
        var poms = valid ? cache.poms() : stampWorkspacePoms(workspaceRoot, mavenHome);
        var goals = new LinkedHashMap<String, List<String>>();
        if (valid && cache.dependencyGoals() != null) goals.putAll(cache.dependencyGoals());
        var modules = valid && cache.modules() != null ? cache.modules() : List.<CachedMavenModule>of();
        for (var dependencySet : dependencies.entrySet()) {
            var dependencyStrings = dependencySet.getValue().stream()
                    .map(path -> path.toAbsolutePath().normalize().toString()).sorted().toList();
            goals.put(dependencySet.getKey(), dependencyStrings);
        }
        writeCache(cacheFile, workspaceRoot, false, new MavenCache(CACHE_VERSION, poms, modules, goals));
    }

    private static void writeCache(Path cacheFile, Path workspaceRoot, boolean isRoot, MavenCache cache) {
        try {
            Files.createDirectories(cacheFile.getParent());
            try (Writer writer = Files.newBufferedWriter(cacheFile)) {
                GSON.toJson(cache, writer);
            }
            if (isRoot) SESSION_CACHE.put(normalizePath(workspaceRoot), cache);
        } catch (IOException e) {
            LOG.fine(String.format("Failed to write Maven cache %s: %s", cacheFile, e.getMessage()));
        }
    }

    private static MavenCache readValidatedCache(Path workspaceRoot, Path cacheHome, String modulePath) {
        var normalizedRoot = normalizePath(workspaceRoot);
        // Session cache holds the root (modules==null) cache. Module-scoped files share the same pom
        // stamps, so a session-cache hit on the root proves disk poms are unchanged for this generation.
        if (modulePath == null) {
            var session = SESSION_CACHE.getIfPresent(normalizedRoot);
            if (session != null) {
                LOG.fine("[maven-cache] hit reason=session module=root");
                return session;
            }
        }
        var cache = readCacheFile(workspaceCacheFile(normalizedRoot, cacheHome, modulePath));
        if (!cacheValid(cache)) {
            LOG.fine("[maven-cache] miss module=" + modulePath + " reason=invalid_or_missing");
            return null;
        }
        if (modulePath == null) SESSION_CACHE.put(normalizedRoot, cache);
        return cache;
    }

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

    static Path workspaceCacheFile(Path workspaceRoot, Path cacheHome, String modulePath) {
        var normalizedRoot = normalizePath(workspaceRoot);
        var dir = workspaceCacheDirectory(normalizedRoot, cacheHome);
        var moduleDir = (modulePath == null || modulePath.isBlank()) ? "root" : modulePath.replace(",", "_").replace("/", "_");
        var result = dir.resolve(moduleDir).resolve("maven-inference.json");
        return result;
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

    private static Path findProjectRoot(Path workspace) {
        for (var directory = workspace; directory != null; directory = directory.getParent()) {
            if (Files.exists(directory.resolve("pom.xml"))) return directory;
        }
        return null;
    }

    private static boolean declaresModuleContaining(Path pom, Path projectDir, Path workspace) {
        var document = parseXml(pom);
        if (document == null) return false;
        var moduleNames = new ArrayList<String>();
        var directModules = firstChild(document.getDocumentElement(), "modules");
        moduleNames.addAll(childTexts(directModules, "module"));
        var profiles = firstChild(document.getDocumentElement(), "profiles");
        if (profiles != null) {
            for (var profile : elements(profiles.getChildNodes())) {
                moduleNames.addAll(childTexts(firstChild(profile, "modules"), "module"));
            }
        }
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
