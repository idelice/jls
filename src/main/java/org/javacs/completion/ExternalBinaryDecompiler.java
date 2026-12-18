package org.javacs.completion;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.time.Instant;
import java.util.jar.Manifest;
import java.util.logging.Logger;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import org.javacs.resolve.TypeNames;
import org.jetbrains.java.decompiler.api.Decompiler;
import org.jetbrains.java.decompiler.main.extern.IFernflowerLogger;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;

public final class ExternalBinaryDecompiler {
    private static final Logger LOG = Logger.getLogger("main");
    private static final long STALE_CACHE_DAYS = 7;

    private final List<Path> classPathRoots;
    private final String classPathFingerprint;
    private final ClassLoader classLoader;

    public ExternalBinaryDecompiler(Set<Path> classPathRoots, String classPathFingerprint, ClassLoader classLoader) {
        this.classPathRoots = classPathRoots == null ? List.of() : List.copyOf(classPathRoots);
        this.classPathFingerprint = classPathFingerprint == null ? "" : classPathFingerprint;
        this.classLoader = classLoader == null ? ExternalBinaryDecompiler.class.getClassLoader() : classLoader;
        pruneStaleCache();
    }

    /** Deletes other classpaths' decompile caches older than {@link #STALE_CACHE_DAYS}. */
    private void pruneStaleCache() {
        var tmp = Path.of(System.getProperty("java.io.tmpdir"));
        var cutoff = Instant.now().minus(STALE_CACHE_DAYS, ChronoUnit.DAYS);
        for (var cacheRoot : List.of(tmp.resolve("jls-binary-decompiled"), tmp.resolve("jls-binary-inputs"))) {
            if (!Files.isDirectory(cacheRoot)) continue;
            try (var stream = Files.list(cacheRoot)) {
                for (var fingerprintDir : stream.toList()) {
                    if (!Files.isDirectory(fingerprintDir)) continue;
                    var name = fingerprintDir.getFileName().toString();
                    if (name.equals(classPathFingerprint)) continue; // keep current session
                    try {
                        var modified = Files.getLastModifiedTime(fingerprintDir).toInstant();
                        if (modified.isBefore(cutoff)) {
                            deleteTree(fingerprintDir);
                            LOG.fine(String.format("[external-binary] pruned stale cache dir %s", fingerprintDir));
                        }
                    } catch (IOException ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (IOException ignored) {}
            });
        }
    }

    public Optional<Path> decompileSourcePath(String qualifiedName) {
        if (qualifiedName == null || qualifiedName.isBlank() || classPathRoots.isEmpty()) {
            return Optional.empty();
        }
        try (var fileManager = ToolProvider.getSystemJavaCompiler().getStandardFileManager(null, null, null)) {
            fileManager.setLocationFromPaths(StandardLocation.CLASS_PATH, classPathRoots);
            var topLevel = classPathTopLevel(fileManager, qualifiedName);
            if (topLevel != null) return decompile(qualifiedName, topLevel, classPathInputs(fileManager, topLevel));
        } catch (IOException | RuntimeException ex) {
            LOG.fine(String.format("[external-binary] classpath lookup failed type=%s reason=%s",
                    qualifiedName, ex.getClass().getSimpleName()));
            return Optional.empty();
        }
        var jdkClass = jdkTopLevel(qualifiedName);
        if (jdkClass == null) return Optional.empty();
        try {
            return decompile(qualifiedName, jdkClass.getName(), jdkInputs(jdkClass));
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    private Optional<Path> decompile(String requestedQualifiedName, String topLevelQualifiedName, Map<String, byte[]> classFiles) {
        var outputRoot = decompiledOutputRoot(topLevelQualifiedName);
        var fileName = TypeNames.simpleName(topLevelQualifiedName) + ".java";
        var outputFile = findGeneratedSource(outputRoot, fileName);
        if (Files.isRegularFile(outputFile)) {
            return Optional.of(outputFile);
        }
        if (classFiles.isEmpty()) {
            return Optional.empty();
        }
        var inputRoot =
                Path.of(System.getProperty("java.io.tmpdir"))
                        .resolve("jls-binary-inputs")
                        .resolve(classPathFingerprint)
                        .resolve(topLevelQualifiedName.replace('.', '/'));
        try {
            Files.createDirectories(inputRoot);
            Files.createDirectories(outputRoot);
            var inputs = new ArrayList<Path>();
            for (var entry : classFiles.entrySet()) inputs.add(copyToInputRoot(inputRoot, entry.getKey(), entry.getValue()));
            try (var saver = new SourceFileSaver(outputRoot)) {
                var builder =
                        Decompiler.builder()
                                .inputs(inputs.stream().map(Path::toFile).toArray(File[]::new))
                                .libraries(
                                        classPathRoots.stream()
                                                .filter(Files::exists)
                                                .map(Path::toFile)
                                                .toArray(File[]::new))
                                .output(saver)
                                .logger(IFernflowerLogger.NO_OP)
                                .option(IFernflowerPreferences.REMOVE_SYNTHETIC, "1")
                                .option(IFernflowerPreferences.REMOVE_BRIDGE, "1")
                                .option(IFernflowerPreferences.DECOMPILER_COMMENTS, "0")
                                .option(IFernflowerPreferences.SOURCE_FILE_COMMENTS, "0")
                                .option(IFernflowerPreferences.USE_METHOD_PARAMETERS, "1")
                                .option(IFernflowerPreferences.DECOMPILE_PREVIEW, "1")
                                .option(IFernflowerPreferences.INDENT_STRING, "    ");
                builder.build().decompile();
            }
            var generated = findGeneratedSource(outputRoot, fileName);
            return Files.isRegularFile(generated) ? Optional.of(generated) : Optional.empty();
        } catch (IOException | RuntimeException ex) {
            LOG.fine(
                    String.format(
                            "[external-binary] vineflower miss type=%s reason=%s",
                            requestedQualifiedName,
                            ex.getClass().getSimpleName()));
            return Optional.empty();
        }
    }

    private static String classPathTopLevel(StandardJavaFileManager fileManager, String qualifiedName) throws IOException {
        for (var binaryName : binaryNameCandidates(qualifiedName)) {
            if (fileManager.getJavaFileForInput(StandardLocation.CLASS_PATH, binaryName, JavaFileObject.Kind.CLASS) == null) continue;
            var dollar = binaryName.indexOf('$');
            return dollar < 0 ? binaryName : binaryName.substring(0, dollar);
        }
        return null;
    }

    private static Map<String, byte[]> classPathInputs(StandardJavaFileManager fileManager, String topLevel) throws IOException {
        var files = new LinkedHashMap<String, byte[]>();
        var top = fileManager.getJavaFileForInput(StandardLocation.CLASS_PATH, topLevel, JavaFileObject.Kind.CLASS);
        if (top == null) return files;
        put(files, topLevel, top);
        var dot = topLevel.lastIndexOf('.');
        var pkg = dot < 0 ? "" : topLevel.substring(0, dot);
        for (var file : fileManager.list(StandardLocation.CLASS_PATH, pkg, Set.of(JavaFileObject.Kind.CLASS), false)) {
            var binaryName = fileManager.inferBinaryName(StandardLocation.CLASS_PATH, file);
            if (binaryName.startsWith(topLevel + "$") && !files.containsKey(relativePath(binaryName))) put(files, binaryName, file);
        }
        return files;
    }

    private static void put(Map<String, byte[]> files, String binaryName, JavaFileObject file) throws IOException {
        try (var in = file.openInputStream()) {
            files.put(relativePath(binaryName), in.readAllBytes());
        }
    }

    private static String relativePath(String binaryName) {
        return binaryName.replace('.', '/') + ".class";
    }

    /** JDK classes are not on the project classpath. Named modules only, so JLS's own jars are excluded. */
    private Class<?> jdkTopLevel(String qualifiedName) {
        for (var binaryName : binaryNameCandidates(qualifiedName)) {
            try {
                var topLevel = Class.forName(binaryName, false, classLoader);
                while (topLevel.getEnclosingClass() != null) {
                    topLevel = topLevel.getEnclosingClass();
                }
                return topLevel.getModule().isNamed() ? topLevel : null;
            } catch (ClassNotFoundException | LinkageError ignored) {
            }
        }
        return null;
    }

    private Map<String, byte[]> jdkInputs(Class<?> topLevel) throws IOException {
        var files = new LinkedHashMap<String, byte[]>();
        try (var in = classLoader.getResourceAsStream(relativePath(topLevel.getName()))) {
            if (in == null) return files;
            files.put(relativePath(topLevel.getName()), in.readAllBytes());
        }
        try {
            for (var inner : topLevel.getDeclaredClasses()) {
                try (var in = classLoader.getResourceAsStream(relativePath(inner.getName()))) {
                    if (in != null) files.put(relativePath(inner.getName()), in.readAllBytes());
                }
            }
        } catch (LinkageError ignored) {
        }
        return files;
    }

    private Path copyToInputRoot(Path inputRoot, String relativePath, byte[] bytes) throws IOException {
        var output = inputRoot.resolve(relativePath);
        Files.createDirectories(output.getParent());
        Files.write(output, bytes);
        return output;
    }

    private Path decompiledOutputRoot(String topLevelQualifiedName) {
        return Path.of(System.getProperty("java.io.tmpdir"))
                .resolve("jls-binary-decompiled")
                .resolve(classPathFingerprint)
                .resolve(topLevelQualifiedName.replace('.', '_'));
    }

    private Path findGeneratedSource(Path outputRoot, String fileName) {
        if (!Files.exists(outputRoot)) {
            return outputRoot.resolve(fileName);
        }
        try (var stream = Files.walk(outputRoot)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().equals(fileName))
                    .findFirst()
                    .orElse(outputRoot.resolve(fileName));
        } catch (IOException ignored) {
            return outputRoot.resolve(fileName);
        }
    }

    private static List<String> binaryNameCandidates(String qualifiedName) {
        var candidates = new ArrayList<String>();
        var seen = new LinkedHashSet<String>();
        var candidate = qualifiedName;
        while (candidate != null && seen.add(candidate)) {
            candidates.add(candidate);
            var dot = candidate.lastIndexOf('.');
            candidate = dot < 0 ? null : candidate.substring(0, dot) + "$" + candidate.substring(dot + 1);
        }
        return candidates;
    }

    private static final class SourceFileSaver implements IResultSaver {
        private final Path outputRoot;

        SourceFileSaver(Path outputRoot) {
            this.outputRoot = outputRoot.toAbsolutePath().normalize();
        }

        @Override
        public void saveFolder(String path) {
            var dir = resolve(path);
            if (dir == null) return;
            try {
                Files.createDirectories(dir);
            } catch (IOException ignored) {
            }
        }

        @Override
        public void copyFile(String source, String path, String entryName) {}

        @Override
        public void saveClassFile(String path, String qualifiedName, String entryName, String content, int[] mapping) {
            write(path, entryName, content);
        }

        @Override
        public void createArchive(String path, String archiveName, Manifest manifest) {}

        @Override
        public void saveDirEntry(String path, String archiveName, String entryName) {}

        @Override
        public void copyEntry(String source, String path, String archiveName, String entry) {}

        @Override
        public void saveClassEntry(
                String path, String archiveName, String qualifiedName, String entryName, String content) {
            write(path, entryName, content);
        }

        @Override
        public void closeArchive(String path, String archiveName) {}

        private void write(String path, String entryName, String content) {
            var dir = resolve(path);
            if (dir == null) return;
            var file = dir.resolve(entryName).normalize();
            if (!file.startsWith(outputRoot)) return;
            try {
                Files.createDirectories(file.getParent());
                Files.writeString(file, content);
            } catch (IOException ignored) {
            }
        }

        /** Names come from the class files being decompiled, so anything leaving the output root is dropped. */
        private Path resolve(String path) {
            if (path == null || path.isBlank()) {
                return outputRoot;
            }
            var resolved = outputRoot.resolve(path).normalize();
            return resolved.startsWith(outputRoot) ? resolved : null;
        }
    }
}
