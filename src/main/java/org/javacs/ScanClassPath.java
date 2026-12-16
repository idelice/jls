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

    // TODO delete this and implement findPublicTypeDeclarationInJdk some other way
    /** All exported modules that are present in JDK 10 or 11 */
    static String[] JDK_MODULES = {
        "java.activation",
        "java.base",
        "java.compiler",
        "java.corba",
        "java.datatransfer",
        "java.desktop",
        "java.instrument",
        "java.jnlp",
        "java.logging",
        "java.management",
        "java.management.rmi",
        "java.naming",
        "java.net.http",
        "java.prefs",
        "java.rmi",
        "java.scripting",
        "java.se",
        "java.se.ee",
        "java.security.jgss",
        "java.security.sasl",
        "java.smartcardio",
        "java.sql",
        "java.sql.rowset",
        "java.transaction",
        "java.transaction.xa",
        "java.xml",
        "java.xml.bind",
        "java.xml.crypto",
        "java.xml.ws",
        "java.xml.ws.annotation",
        "javafx.base",
        "javafx.controls",
        "javafx.fxml",
        "javafx.graphics",
        "javafx.media",
        "javafx.swing",
        "javafx.web",
        "jdk.accessibility",
        "jdk.aot",
        "jdk.attach",
        "jdk.charsets",
        "jdk.compiler",
        "jdk.crypto.cryptoki",
        "jdk.crypto.ec",
        "jdk.dynalink",
        "jdk.editpad",
        "jdk.hotspot.agent",
        "jdk.httpserver",
        "jdk.incubator.httpclient",
        "jdk.internal.ed",
        "jdk.internal.jvmstat",
        "jdk.internal.le",
        "jdk.internal.opt",
        "jdk.internal.vm.ci",
        "jdk.internal.vm.compiler",
        "jdk.internal.vm.compiler.management",
        "jdk.jartool",
        "jdk.javadoc",
        "jdk.jcmd",
        "jdk.jconsole",
        "jdk.jdeps",
        "jdk.jdi",
        "jdk.jdwp.agent",
        "jdk.jfr",
        "jdk.jlink",
        "jdk.jshell",
        "jdk.jsobject",
        "jdk.jstatd",
        "jdk.localedata",
        "jdk.management",
        "jdk.management.agent",
        "jdk.management.cmm",
        "jdk.management.jfr",
        "jdk.management.resource",
        "jdk.naming.dns",
        "jdk.naming.rmi",
        "jdk.net",
        "jdk.pack",
        "jdk.packager.services",
        "jdk.rmic",
        "jdk.scripting.nashorn",
        "jdk.scripting.nashorn.shell",
        "jdk.sctp",
        "jdk.security.auth",
        "jdk.security.jgss",
        "jdk.snmp",
        "jdk.unsupported",
        "jdk.unsupported.desktop",
        "jdk.xml.dom",
        "jdk.zipfs",
    };

    public static Set<String> jdkTopLevelClasses() {
        var javaHome = JavaHomeHelper.javaHome();
        var cached = JDK_TOP_LEVEL_CLASSES_CACHE.get(javaHome);
        if (cached != null) {
            return cached;
        }
        LOG.info("Searching for top-level classes in the JDK");
        var started = Instant.now();

        var classes = new HashSet<String>();
        var jdkImage = openJdkImage(javaHome);
        var fs = jdkImage != null ? jdkImage : FileSystems.getFileSystem(URI.create("jrt:/"));
        try {
            for (var m : JDK_MODULES) {
                var moduleRoot = fs.getPath(String.format("/modules/%s/", m));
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
                        JDK_MODULES.length, classes.size(), Duration.between(started, Instant.now()).toMillis()));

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

                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException e) {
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
