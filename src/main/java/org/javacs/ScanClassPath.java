package org.javacs;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;
import java.util.logging.Logger;

public class ScanClassPath {
    private static final Map<Path, Set<String>> JDK_TOP_LEVEL_CLASSES_CACHE = new ConcurrentHashMap<>();
    private static final Map<Path, Set<String>> CLASS_PATH_TOP_LEVEL_CLASSES_CACHE = new ConcurrentHashMap<>();
    private static final Map<Integer, Set<String>> RELEASE_TOP_LEVEL_CLASSES_CACHE = new ConcurrentHashMap<>();

    /**
     * The JDK type names a project can use. With {@code --release N} below the running Java, that is the
     * API javac itself exposes for N, which is not the JDK that happens to be installed.
     */
    public static Set<String> jdkTopLevelClasses(int release) {
        if (release > 0 && release < Runtime.version().feature()) {
            var api = RELEASE_TOP_LEVEL_CLASSES_CACHE.computeIfAbsent(release, ScanClassPath::scanReleaseApi);
            if (!api.isEmpty()) return api;
        }
        return jdkTopLevelClasses();
    }

    /** Reads the same {@code lib/ct.sym} sections javac reads for {@code --release}; empty if unavailable. */
    private static Set<String> scanReleaseApi(int release) {
        var ctSym = Path.of(System.getProperty("java.home"), "lib", "ct.sym");
        if (!Files.exists(ctSym)) return Set.of();
        var version = Integer.toString(release, Character.MAX_RADIX).toUpperCase();
        var started = Instant.now();
        var classes = new HashSet<String>();
        try (var fs = FileSystems.newFileSystem(ctSym, (ClassLoader) null);
                var sections = Files.newDirectoryStream(fs.getRootDirectories().iterator().next())) {
            for (var section : sections) {
                var name = section.getFileName().toString();
                if (!name.contains(version) || name.contains("-")) continue;
                try (var modules = Files.newDirectoryStream(section)) {
                    for (var module : modules) {
                        try (var files = Files.walk(module)) {
                            for (var file : (Iterable<Path>) files::iterator) {
                                var relative = module.relativize(file).toString();
                                if (relative.endsWith(".sig") && !relative.contains("$")
                                        && !relative.equals("module-info.sig")) {
                                    classes.add(relative.substring(0, relative.length() - ".sig".length())
                                            .replace(File.separatorChar, '.'));
                                }
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            LOG.warning("Failed reading ct.sym for release " + release + ": " + e.getMessage());
            return Set.of();
        }
        LOG.info(String.format("[perf] release_api_scan release=%d classes=%d took=%dms",
                release, classes.size(), Duration.between(started, Instant.now()).toMillis()));
        return Set.copyOf(classes);
    }

    public static Set<String> jdkTopLevelClasses() {
        var javaHome = JavaHomeHelper.javaHome();
        var cached = JDK_TOP_LEVEL_CLASSES_CACHE.get(javaHome);
        if (cached != null) {
            return cached;
        }
        LOG.info("Searching for top-level classes in the JDK");
        var started = Instant.now();

        var classes = new HashSet<String>();
        var modules = 0;
        var jdkImage = openJdkImage(javaHome);
        var fs = jdkImage != null ? jdkImage : FileSystems.getFileSystem(URI.create("jrt:/"));
        try (var moduleRoots = Files.newDirectoryStream(fs.getPath("/modules"))) {
            for (var moduleRoot : moduleRoots) {
                modules++;
                try (var stream = Files.walk(moduleRoot)) {
                    var it = stream.iterator();
                    while (it.hasNext()) {
                        var classFile = it.next();
                        var relative = moduleRoot.relativize(classFile).toString();
                        if (relative.endsWith(".class") && !relative.contains("$")) {
                            var trim = relative.substring(0, relative.length() - ".class".length());
                            var qualifiedName = trim.replace(File.separatorChar, '.');
                            classes.add(qualifiedName);
                        }
                    }
                } catch (IOException ignored) {
                }
            }
        } catch (IOException e) {
            LOG.warning("Failed listing JDK modules: " + e.getMessage());
        } finally {
            if (jdkImage != null) {
                try {
                    jdkImage.close();
                } catch (IOException ignored) {
                }
            }
        }

        LOG.info(
                String.format(
                        "[perf] jdk_class_scan modules=%d classes=%d took=%dms",
                        modules, classes.size(), Duration.between(started, Instant.now()).toMillis()));

        var immutable = Set.copyOf(classes);
        JDK_TOP_LEVEL_CLASSES_CACHE.put(javaHome, immutable);
        return immutable;
    }

    private static FileSystem openJdkImage(Path javaHome) {
        try {
            return FileSystems.newFileSystem(URI.create("jrt:/"), Map.of("java.home", javaHome.toString()));
        } catch (IOException | RuntimeException e) {
            LOG.info("No JDK module image at " + javaHome + ", scanning the bundled runtime: " + e.getMessage());
            return null;
        }
    }

    public static Set<String> classPathTopLevelClasses(Set<Path> classPath) {
        // Cached per jar: modules share most jars, so each is scanned once and its names are shared.
        var started = Instant.now();
        var classes = new HashSet<String>();
        var scanned = 0;
        for (var entry : classPath) {
            var cached = CLASS_PATH_TOP_LEVEL_CLASSES_CACHE.get(entry);
            if (cached == null) {
                cached = scanEntry(entry);
                CLASS_PATH_TOP_LEVEL_CLASSES_CACHE.put(entry, cached);
                scanned++;
            }
            classes.addAll(cached);
        }
        LOG.info(String.format(
                "[perf] classpath_scan locations=%d scanned=%d classes=%d took=%dms",
                classPath.size(), scanned, classes.size(), Duration.between(started, Instant.now()).toMillis()));
        return Set.copyOf(classes);
    }

    private static Set<String> scanEntry(Path entry) {
        var classes = new HashSet<String>();
        scan(entry, classes, new HashSet<>());
        return Set.copyOf(classes);
    }

    private static void scan(Path path, Set<String> classes, Set<Path> seen) {
        try {
            if (!Files.exists(path) || !seen.add(path.toRealPath())) return;
            if (Files.isDirectory(path)) {
                Files.walkFileTree(path, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE, new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (!attrs.isDirectory()) addClass(classes, path.relativize(file).toString().replace(File.separatorChar, '/'));
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException e) {
                        if (!(e instanceof FileSystemLoopException)) addClass(classes, path.relativize(file).toString().replace(File.separatorChar, '/'));
                        return FileVisitResult.CONTINUE;
                    }

                });
                return;
            }
            JarFile jar;
            try {
                jar = new JarFile(path.toFile());
            } catch (IOException e) {
                return;
            }
            try (jar) {
                var manifest = jar.getManifest();
                var classPath = manifest == null ? null : manifest.getMainAttributes().getValue("Class-Path");
                for (var s : classPath == null ? new String[0] : classPath.split(" ")) {
                    if (s.isEmpty()) continue;
                    try {
                        var url = new URL(path.toUri().toURL(), s);
                        if (!url.getProtocol().equals("file")) continue;
                        try {
                            scan(Path.of(url.toURI()), classes, seen);
                        } catch (URISyntaxException e) {
                            scan(Path.of(url.getPath()), classes, seen);
                        }
                    } catch (MalformedURLException ignored) {
                    }
                }
                jar.stream().filter(e -> !e.isDirectory()).forEach(e -> addClass(classes, e.getName()));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void addClass(Set<String> classes, String resource) {
        if (resource.endsWith(".class")) {
            var name = resource.substring(0, resource.length() - ".class".length()).replace('/', '.');
            if (name.indexOf('$') == -1) classes.add(name);
        }
    }

    private static final Logger LOG = Logger.getLogger("main");
}
