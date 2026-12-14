package org.javacs;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import org.javacs.index.WorkspaceTypeIndex;

/** Resolves build metadata and owns one analysis environment per module/source scope. */
final class ModuleCompilerRegistry implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger("main");
    private final JavaLanguageServer server;
    final Map<String, ModuleCompiler> moduleCompilers = new ConcurrentHashMap<>();
    private final Map<String, ModuleGraph.ModuleInfo> pending = new HashMap<>();
    private final Map<String, GradleTooling.ResolvedModule> gradleDependencies = new HashMap<>();
    InferConfig inferredConfig;
    boolean moduleScopedMaven;
    boolean moduleScopedGradle;

    static final class ModuleCompiler implements AutoCloseable {
        final JavaCompilerService compiler;
        final Set<Path> sourceRoots;
        private long indexVersion = -1;
        private WorkspaceTypeIndex workspaceIndex = WorkspaceTypeIndex.EMPTY;

        ModuleCompiler(JavaCompilerService compiler, Set<Path> sourceRoots) {
            this.compiler = compiler;
            this.sourceRoots = Set.copyOf(sourceRoots);
        }

        synchronized WorkspaceTypeIndex typeIndex(JavaLanguageServer.CompletionSnapshot snapshot) {
            if (indexVersion != snapshot.version()) {
                workspaceIndex = snapshot.workspaceIndex().restrictTo(sourceRoots);
                indexVersion = snapshot.version();
            }
            return workspaceIndex;
        }

        @Override public void close() {
            compiler.close();
        }
    }

    ModuleCompilerRegistry(JavaLanguageServer server) { this.server = server; }

    void clear() {
        close();
        moduleScopedMaven = false;
        moduleScopedGradle = false;
        inferredConfig = null;
    }

    @Override public void close() {
        moduleCompilers.values().forEach(ModuleCompiler::close);
        moduleCompilers.clear();
        pending.clear();
        gradleDependencies.clear();
    }

    String moduleCompilerKey(Path file) {
        var module = server.moduleGraph.moduleForFile(file).orElse(null);
        if (module == null) return "";
        return module.projectPath() + (module.isTestSource(file) ? "#test" : "#main");
    }

    synchronized JavaCompilerService compilerFor(Path file) {
        if (!moduleScopedMaven && !moduleScopedGradle) return server.getOrCreateCompiler();
        var module = server.moduleGraph.moduleForFile(file).orElse(null);
        if (module == null) return server.getOrCreateCompiler();
        var key = moduleCompilerKey(file);
        var existing = moduleCompilers.get(key);
        if (existing != null) {
            return existing.compiler;
        }
        if (moduleScopedMaven && Boolean.FALSE.equals(inferredConfig.mavenModuleReady(module))) {
            var roots = server.moduleGraph.transitiveSourceDirs(module.projectPath(), module.isTestSource(file));
            includeSources(roots);
            var provisional = new JavaCompilerService(Set.of(), Set.of(), server.settings.addExports(), compilerArguments(module));
            provisional.setSourceRoots(roots);
            moduleCompilers.put(key, new ModuleCompiler(provisional, roots));
            pending.put(key, module);
            LOG.info("[module] provisional id=" + key);
            return provisional;
        }
        var started = System.nanoTime();
        // A single-module project resolves once at startup; announcing it only adds UI noise.
        var token = multiModule() ? server.progress.begin("Resolving module", module.projectPath()) : null;
        try {
            var inputs = resolveInputs(module, module.isTestSource(file));
            includeSources(inputs.sourceRoots());
            var next = new JavaCompilerService(server.moduleGraph.externalClasspath(inputs.classpath()),
                    inputs.sources(), server.settings.addExports(), compilerArguments(module));
            next.setSourceRoots(inputs.sourceRoots());
            moduleCompilers.put(key, new ModuleCompiler(next, inputs.sourceRoots()));
            // Make source JARs available to the main (fallback) compiler so definition
            // lookups inside JAR sources can resolve types across JARs.
            var mainCompiler = server.getOrCreateCompiler();
            if (mainCompiler != null && mainCompiler != next) {
                mainCompiler.addDocPathEntries(inputs.sources());
                mainCompiler.addClassPathEntries(next.classPath);
                // Warm the docs file manager's ZIP indexes so first definition doesn't stall.
                try { mainCompiler.docsFileManager.list(
                        StandardLocation.SOURCE_PATH, "", Set.of(JavaFileObject.Kind.SOURCE), false);
                } catch (IOException ignored) {}
            }
            LOG.info("[module] ready id=" + key + " sources=" + inputs.sourceRoots().size()
                    + " dependencies=" + next.classPath.size() + " workspace_binaries=0 ms="
                    + (System.nanoTime() - started) / 1_000_000);
            return next;
        } finally {
            if (token != null) server.progress.end(token, "Module resolved");
        }
    }

    synchronized boolean isProvisional(Path file) {
        return pending.containsKey(moduleCompilerKey(file));
    }

    /** Drops provisional compilers whose Maven module file now exists and returns their keys. */
    synchronized Set<String> upgradePending() {
        var upgraded = new HashSet<String>();
        for (var entry : new ArrayList<>(pending.entrySet())) {
            var ready = inferredConfig.mavenModuleReady(entry.getValue());
            if (Boolean.FALSE.equals(ready)) continue;
            pending.remove(entry.getKey());
            if (ready == null) {
                LOG.warning("[module] provisional_final id=" + entry.getKey() + " (Maven run ended without module file)");
                continue;
            }
            var old = moduleCompilers.remove(entry.getKey());
            if (old != null) old.close();
            upgraded.add(entry.getKey());
            LOG.info("[module] upgraded id=" + entry.getKey());
        }
        return upgraded;
    }

    boolean multiModule() {
        return server.moduleGraph.modules().size() > 1;
    }

    private MavenTooling.MavenDependencies resolveInputs(ModuleGraph.ModuleInfo module, boolean test) {
        try {
            if (moduleScopedMaven) return inferredConfig.mavenModuleDependencies(module, test);
            var resolved = gradleDependencies.get(module.projectPath());
            if (resolved == null) {
                var targets = server.moduleGraph.transitiveModulePathsIncludingSelf(module.projectPath());
                targets.addAll(server.moduleGraph.transitiveModuleDependencies(module.projectPath(), test));
                gradleDependencies.putAll(GradleTooling.resolveClasspath(inferredConfig.buildRoot(),
                        targets.stream().distinct().toList()).modules());
                resolved = gradleDependencies.get(module.projectPath());
            }
            if (resolved != null) {
                // Dependency sources also need their own compile-only/implementation dependencies.
                var classpath = new LinkedHashSet<Path>(test ? resolved.testClasspath() : resolved.externalClasspath());
                for (var dependency : server.moduleGraph.transitiveModuleDependencies(module.projectPath(), test)) {
                    var inputs = gradleDependencies.get(dependency);
                    if (inputs != null) classpath.addAll(inputs.externalClasspath());
                }
                return new MavenTooling.MavenDependencies(classpath, Set.of(),
                        server.moduleGraph.transitiveSourceDirs(module.projectPath(), test));
            }
        } catch (RuntimeException failure) {
            LOG.warning("[module] partial_dependencies id=" + module.projectPath() + " cause=" + failure.getMessage());
        }
        return new MavenTooling.MavenDependencies(Set.of(), Set.of(),
                server.moduleGraph.transitiveSourceDirs(module.projectPath(), test));
    }

    private List<String> compilerArguments(ModuleGraph.ModuleInfo module) {
        var args = new ArrayList<>(server.settings.extraCompilerArgs());
        if (!JavaLanguageServer.hasExplicitJavaLevelOverride(args)) {
            if (!module.compilerArgs().isEmpty()) args.addAll(module.compilerArgs());
            else if (module.sourceCompatibility() != null) {
                args.add("--release");
                args.add(module.sourceCompatibility().replaceFirst("^1\\.", ""));
            }
        }
        return args;
    }

    void includeSources(Collection<Path> sources) {
        var expanded = new LinkedHashSet<>(FileStore.workspaceRoots());
        if (expanded.addAll(sources)) FileStore.setWorkspaceRoots(expanded);
    }

    void batchResolveModulesForFiles(Path[] files) {
        if (!moduleScopedGradle && !moduleScopedMaven) return;
        var selected = new LinkedHashMap<String, Path>();
        for (var file : files) selected.putIfAbsent(moduleCompilerKey(file), file);
        selected.values().forEach(this::compilerFor);
    }

    WorkspaceTypeIndex typeIndexFor(Path file) {
        var snapshot = server.completionSnapshotRef.get();
        var context = moduleCompilers.get(moduleCompilerKey(file));
        return context == null ? snapshot.workspaceIndex() : context.typeIndex(snapshot);
    }

    boolean isClasspathTypeForIndexing(Path file, JavaCompilerService parsingCompiler, String name) {
        if (!moduleScopedMaven && !moduleScopedGradle) return parsingCompiler.isTopLevelTypeOnClasspath(name);
        var context = moduleCompilers.get(moduleCompilerKey(file));
        if (context != null) return context.compiler.isTopLevelTypeOnClasspath(name);
        for (var candidate : moduleCompilers.values()) {
            if (candidate.compiler == parsingCompiler && candidate.sourceRoots.stream().anyMatch(file::startsWith)) {
                return candidate.compiler.isTopLevelTypeOnClasspath(name);
            }
        }
        return false;
    }

    CompilerProvider compilerForClass(String className) {
        var declaration = server.getOrCreateCompiler().findTypeDeclaration(className);
        return declaration == CompilerProvider.NOT_FOUND ? server.getOrCreateCompiler() : compilerFor(declaration);
    }

    void includeReferenceSources() {
        for (var module : server.moduleGraph.modules().values()) includeSources(module.sourceDirs());
    }

    boolean canReferenceModule(Path declaration, Path candidate) {
        if ((!moduleScopedMaven && !moduleScopedGradle) || declaration == null || candidate == null
                || declaration == CompilerProvider.NOT_FOUND) return true;
        var owner = server.moduleGraph.moduleForFile(declaration).orElse(null);
        var consumer = server.moduleGraph.moduleForFile(candidate).orElse(null);
        if (owner == null || consumer == null || owner.projectPath().equals(consumer.projectPath())) return true;
        var context = moduleCompilers.get(moduleCompilerKey(candidate));
        return context != null ? context.sourceRoots.stream().anyMatch(declaration::startsWith)
                : server.moduleGraph.transitiveModuleDependencies(consumer.projectPath(), consumer.isTestSource(candidate))
                        .contains(owner.projectPath());
    }
}
