package org.javacs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.Collectors;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import org.javacs.completion.ExternalBinaryDecompiler;

class JavaCompilerService implements CompilerProvider, AutoCloseable {
    private static final Logger LOG = Logger.getLogger("main");

    Set<Path> classPath;
    final Set<Path> docPath;
    final Set<String> addExports;
    final List<String> extraArgs;
    final int release;
    final ReusableCompiler compiler = new ReusableCompiler();
    final Set<String> jdkClasses, classPathClasses;
    final boolean lombokPresentOnClasspath;
    SourceFileManager fileManager;
    private long sourceRevision = -1;
    private List<String> publicTopLevelTypesCache;
    private long publicTopLevelTypesRevision = -1;
    final SourceFileManager docsFileManager;
    private Set<Path> sourceRoots = Set.of();

    JavaCompilerService(Set<Path> classPath, Set<Path> docPath, Set<String> addExports, Collection<String> extraArgs) {
        this.classPath = new LinkedHashSet<>(classPath);
        this.docPath = Set.copyOf(docPath);
        this.addExports = Set.copyOf(addExports);
        this.extraArgs = List.copyOf(javacArgs(extraArgs, this.addExports));
        this.release = value(this.extraArgs, "--release");
        this.jdkClasses = ScanClassPath.jdkTopLevelClasses(release);
        this.classPathClasses = ScanClassPath.classPathTopLevelClasses(classPath);
        this.lombokPresentOnClasspath = lombokPresentOnClasspath(classPath);
        this.fileManager = new SourceFileManager(this::ownsSourceType);
        var knownSourceRoots = FileStore.sourceRoots();
        setSourceRoots(knownSourceRoots);
        this.docsFileManager = new Docs(docPath).createFileManager();
    }

    /** Value of {@code flag value} or {@code flag=value} as a Java level ("1.8" is 8), or -1. */
    private static int value(List<String> args, String flag) {
        for (var i = 0; i < args.size(); i++) {
            var arg = args.get(i);
            var value = arg.equals(flag) && i + 1 < args.size() ? args.get(i + 1)
                    : arg.startsWith(flag + "=") ? arg.substring(flag.length() + 1) : null;
            if (value == null) continue;
            try {
                return Integer.parseInt(value.replaceFirst("^1\\.", ""));
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return -1;
    }

    /** The Java level the args select: --release, else -source, else -target; -1 if none. */
    static int javaLevel(List<String> args) {
        return Stream.of("--release", "-source", "-target").mapToInt(flag -> value(args, flag)).filter(n -> n > 0)
                .findFirst().orElse(-1);
    }

    /**
     * Turns raw javac args into the ones used for analysis. Equal -source and -target mean the project's API is
     * that release, unless JDK exports are configured, which javac forbids with --release. Otherwise, without
     * --release or --system, javac compiles against JLS's own trimmed runtime, which lacks modules such as
     * java.net.http, so use the user's JDK as their own build would.
     */
    static List<String> javacArgs(Collection<String> args, Set<String> addExports) {
        var list = new ArrayList<>(args);
        if (list.stream().anyMatch(arg -> arg.startsWith("--release") || arg.startsWith("--system"))) return list;
        var exports = !addExports.isEmpty() || list.stream().anyMatch(arg -> arg.startsWith("--add-exports"));
        var source = value(list, "-source");
        if (source >= 8 && source <= Runtime.version().feature() && source == value(list, "-target") && !exports) {
            var result = new ArrayList<String>();
            for (var i = 0; i < list.size(); i++) {
                if (list.get(i).equals("-source") || list.get(i).equals("-target")) i++;
                else result.add(list.get(i));
            }
            result.add("--release");
            result.add(Integer.toString(source));
            return result;
        }
        var level = javaLevel(list);
        var javaHome = JavaHomeHelper.javaHome();
        if ((level > 0 && level <= 8) || javaHome.toString().isEmpty()
                || !Files.exists(javaHome.resolve("lib").resolve("modules"))) return list;
        list.add("--system");
        list.add(javaHome.toString());
        return list;
    }

    // Convenience constructor for tests
    JavaCompilerService(Set<Path> classPath, Set<Path> docPath, Set<String> addExports, Set<String> extraArgs) {
        this(classPath, docPath, addExports, (Collection<String>) extraArgs);
    }

    void addDocPathEntries(Set<Path> entries) {
        if (entries.isEmpty()) return;
        try {
            var merged = new LinkedHashSet<>(docPath);
            if (merged.addAll(entries)) {
                docsFileManager.setLocationFromPaths(StandardLocation.SOURCE_PATH, merged);
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    void addClassPathEntries(Set<Path> entries) {
        if (entries.isEmpty() || classPath.containsAll(entries)) return;
        classPath.addAll(entries);
        decompiler = null;
        compiler.discard("classpath_extended");
    }

    static boolean lombokPresentOnClasspath(Collection<Path> classPath) {
        return classPath.stream().anyMatch(path -> {
            var name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase();
            return name.startsWith("lombok") && (name.endsWith(".jar") || name.endsWith("-all.jar"));
        });
    }

    void setSourceRoots(Set<Path> sourceRoots) {
        this.sourceRoots = Set.copyOf(sourceRoots);
        configureSourcePath(this.sourceRoots);
        compiler.discard("source_roots_changed");
    }

    private void configureSourcePath(Collection<Path> sourceRoots) {
        try {
            fileManager.setLocationFromPaths(StandardLocation.SOURCE_PATH, sourceRoots);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    void prepareFileManager() {
        if (sourceRevision == FileStore.sourceRevision()) return;
        compiler.discard("source_inventory_changed");
        try { fileManager.close(); } catch (IOException e) { LOG.fine(e.getMessage()); }
        fileManager = new SourceFileManager(this::ownsSourceType);
        configureSourcePath(sourceRoots);
        sourceRevision = FileStore.sourceRevision();
    }

    private boolean isSourceVisible(Path file) {
        return sourceRoots.isEmpty() || sourceRoots.stream().anyMatch(file::startsWith);
    }

    @Override
    public CompileTask compile(Path... files) {
        var sources = new ArrayList<JavaFileObject>(files.length);
        for (var f : files) sources.add(new SourceFileObject(f));
        return compile(sources);
    }

    @Override
    public CompileTask compile(Collection<? extends JavaFileObject> sources) {
        var batch = new CompileBatch(this, sources);
        return new CompileTask(batch.task, batch.trees, batch.elements, batch.types, batch.roots, batch.diagnostics, batch::close);
    }

    @Override
    public ParseTask parse(Path file) {
        var parser = Parser.parseJavaFileObject(new SourceFileObject(file));
        return new ParseTask(parser.task, parser.root, parser.hasSyntaxErrors);
    }

    @Override
    public ParseTask parse(JavaFileObject file) {
        var parser = Parser.parseJavaFileObject(file);
        return new ParseTask(parser.task, parser.root, parser.hasSyntaxErrors);
    }

    // --- Type/symbol lookups ---

    private static final Pattern PACKAGE_EXTRACTOR = Pattern.compile("^([a-z][_a-zA-Z0-9]*\\.)*[a-z][_a-zA-Z0-9]*");
    private static final Pattern SIMPLE_EXTRACTOR = Pattern.compile("[A-Z][_a-zA-Z0-9]*$");
    private static final Pattern IMPORT_CLASS = Pattern.compile("^import +(static +)?([\\w\\.]+\\.\\w+);");
    private static final Pattern IMPORT_STAR = Pattern.compile("^import +(static +)?([\\w\\.]+\\.\\*);");

    private String packageName(String className) {
        var m = PACKAGE_EXTRACTOR.matcher(className);
        return m.find() ? m.group() : "";
    }

    private String simpleName(String className) {
        var m = SIMPLE_EXTRACTOR.matcher(className);
        return m.find() ? m.group() : "";
    }

    private static final Cache<String, Boolean> cacheContainsWord = new Cache<>("helper.contains_word");

    private boolean containsWord(Path file, String word) {
        return cacheContainsWord.getOrLoad(
                file, word, () -> StringSearch.containsWord(file, word));
    }

    private static final Cache<Void, List<String>> cacheContainsType = new Cache<>("helper.contains_type");

    private boolean containsType(Path file, String className) {
        return declaredTypes(file).contains(className);
    }

    static List<String> declaredTypes(Path file) {
        return cacheContainsType.getOrLoad(file, null, () -> {
            var root = Parser.parseJavaFileObject(new SourceFileObject(file)).root;
            var types = new ArrayList<String>();
            new FindTypeDeclarations().scan(root, types);
            return types;
        });
    }

    private boolean ownsSourceType(String name) {
        return findTypeDeclaration(name.replace('$', '.')) != NOT_FOUND;
    }

    private final Cache<Void, List<String>> cacheFileImports = new Cache<>("helper.file_imports");

    private List<String> readImports(Path file) {
        return cacheFileImports.getOrLoad(file, null, () -> loadImports(file));
    }

    private static final Pattern CLASS_DECLARATION_PATTERN = Pattern.compile("\\b(class|interface|enum|record)\\b");

    private List<String> loadImports(Path file) {
        var list = new ArrayList<String>();
        try (var lines = FileStore.lines(file)) {
            for (var line = lines.readLine(); line != null; line = lines.readLine()) {
                if (!line.startsWith("import ") && !line.startsWith("package ")
                        && CLASS_DECLARATION_PATTERN.matcher(line).find()) break;
                var matchesClass = IMPORT_CLASS.matcher(line);
                if (matchesClass.matches()) {
                    list.add(matchesClass.group(2));
                }
                var matchesStar = IMPORT_STAR.matcher(line);
                if (matchesStar.matches()) {
                    list.add(matchesStar.group(2));
                }
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return list;
    }

    private boolean containsImport(Path file, String className) {
        var pkg = packageName(className);
        if (pkg.equals(FileStore.packageName(file))) return true;
        if (pkg.equals("java.lang")) return true;
        var packageStar = pkg + ".*";
        var staticStar = className + ".*";
        var staticMemberPrefix = className + ".";
        for (var i : readImports(file)) {
            if (i.equals(className)
                    || className.startsWith(i + ".")
                    || i.equals(packageStar)
                    || i.equals(staticStar)
                    || i.startsWith(staticMemberPrefix))
                return true;
        }
        return false;
    }

    // --- CompilerProvider interface ---

    @Override
    public boolean lombokPresentOnClasspath() {
        return lombokPresentOnClasspath;
    }

    @Override
    public boolean isTopLevelTypeOnClasspath(String name) {
        return jdkClasses.contains(name) || classPathClasses.contains(name);
    }

    @Override
    public Set<String> imports() {
        var all = new HashSet<String>();
        for (var f : FileStore.all()) {
            if (!isSourceVisible(f)) continue;
            all.addAll(readImports(f));
        }
        return all;
    }

    @Override
    public List<String> publicTopLevelTypes() {
        if (publicTopLevelTypesCache != null && publicTopLevelTypesRevision == FileStore.sourceRevision()) {
            return publicTopLevelTypesCache;
        }
        var all = new ArrayList<String>();
        for (var file : FileStore.all()) {
            if (!isSourceVisible(file)) continue;
            var fileName = file.getFileName().toString();
            if (!fileName.endsWith(".java")) continue;
            var className = fileName.substring(0, fileName.length() - ".java".length());
            var packageName = FileStore.packageName(file);
            if (packageName != null && !packageName.isEmpty()) {
                className = packageName + "." + className;
            }
            all.add(className);
        }
        all.addAll(classPathClasses);
        all.addAll(jdkClasses);
        publicTopLevelTypesCache = all;
        publicTopLevelTypesRevision = FileStore.sourceRevision();
        return all;
    }

    @Override
    public Set<Path> classPathRoots() {
        return classPath;
    }

    @Override
    public Iterable<Path> search(String query) {
        Predicate<Path> test = f -> StringSearch.containsWordMatching(f, query);
        return () -> FileStore.all().stream().filter(this::isSourceVisible).filter(test).iterator();
    }

    @Override
    public Optional<JavaFileObject> findAnywhere(String className) {
        var fromSource = findTypeDeclaration(className);
        if (fromSource != NOT_FOUND) return Optional.of(new SourceFileObject(fromSource));
        var fromDocs = findPublicTypeDeclarationInDocPath(className);
        if (fromDocs.isPresent()) return fromDocs;
        var fromJdk = findPublicTypeDeclarationInJdk(className);
        if (fromJdk.isPresent()) return fromJdk;
        return Optional.empty();
    }

    private Optional<JavaFileObject> findPublicTypeDeclarationInDocPath(String className) {
        try {
            var found = docsFileManager.getJavaFileForInput(
                    StandardLocation.SOURCE_PATH, className, JavaFileObject.Kind.SOURCE);
            return Optional.ofNullable(found);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private final Map<String, Optional<JavaFileObject>> jdkSourceCache = new ConcurrentHashMap<>();

    private Optional<JavaFileObject> findPublicTypeDeclarationInJdk(String className) {
        var cached = jdkSourceCache.get(className);
        if (cached != null) return cached;
        try {
            for (var modules : docsFileManager.listLocationsForModules(StandardLocation.MODULE_SOURCE_PATH)) {
                for (var moduleLocation : modules) {
                    var found = docsFileManager.getJavaFileForInput(moduleLocation, className, JavaFileObject.Kind.SOURCE);
                    if (found != null) {
                        var result = Optional.of(found);
                        jdkSourceCache.put(className, result);
                        return result;
                    }
                }
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        var notFound = Optional.<JavaFileObject>empty();
        jdkSourceCache.put(className, notFound);
        return notFound;
    }

    @Override
    public Path findTypeDeclaration(String className) {
        var fastFind = findPublicTypeDeclaration(className);
        if (fastFind != NOT_FOUND) return fastFind;
        var pkg = packageName(className);
        var simple = simpleName(className);
        for (var f : FileStore.list(pkg)) {
            if (!isSourceVisible(f)) continue;
            if (containsWord(f, simple) && containsType(f, className)) {
                return f;
            }
        }
        return NOT_FOUND;
    }

    private Path findPublicTypeDeclaration(String className) {
        JavaFileObject source;
        try {
            source = fileManager.getJavaFileForInput(
                    StandardLocation.SOURCE_PATH, className, JavaFileObject.Kind.SOURCE);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        if (source == null) return NOT_FOUND;
        if (!source.toUri().getScheme().equals("file")) return NOT_FOUND;
        var file = Paths.get(source.toUri());
        if (!isSourceVisible(file)) return NOT_FOUND;
        if (!containsType(file, className)) return NOT_FOUND;
        return file;
    }

    @Override
    public Path[] findTypeReferences(String className, Collection<Path> candidates) {
        var result = new ArrayList<Path>();
        for (var file : candidates != null ? candidates : FileStore.all()) {
            if (referencesType(file, className)) result.add(file);
        }
        return result.toArray(Path[]::new);
    }

    private boolean referencesType(Path file, String className) {
        var pkg = packageName(className);
        if (!containsWord(file, simpleName(className))) return false;
        // containsImport also covers java.lang and same-package types, whose uses never spell out
        // the package name.
        if (containsImport(file, className)) return true;
        return pkg.isEmpty() || containsWord(file, className);
    }

    @Override
    public Path[] findMemberReferences(String className, String memberName, Collection<Path> candidates) {
        return findMemberReferences(Set.of(className), Set.of(memberName), candidates);
    }

    @Override
    public Path[] findMemberReferences(
            Collection<String> classNames, Collection<String> memberNames, Collection<Path> candidates) {
        if (classNames.isEmpty() || memberNames.isEmpty()) return new Path[0];
        var packages = classNames.stream().map(this::packageName).toList();
        var result = new ArrayList<Path>();
        var scanned = candidates != null ? candidates : FileStore.all();
        for (var f : scanned) {
            if (memberNames.stream().noneMatch(name -> containsWord(f, name))) continue;
            var filePackage = FileStore.packageName(f);
            var visible = false;
            var i = 0;
            for (var className : classNames) {
                if (packages.get(i++).equals(filePackage) || containsImport(f, className)) {
                    visible = true;
                    break;
                }
            }
            if (visible) result.add(f);
        }
        return result.toArray(Path[]::new);
    }

    private volatile ExternalBinaryDecompiler decompiler;

    @Override
    public Optional<Path> decompileClass(String qualifiedName) {
        if (ownsSourceType(qualifiedName)) return Optional.empty();
        if (decompiler == null) {
            synchronized (this) {
                if (decompiler == null) {
                    var fingerprint = Integer.toHexString(
                            classPath.stream()
                                    .map(p -> p.toAbsolutePath().normalize().toString())
                                    .sorted()
                                    .collect(Collectors.joining("|"))
                                    .hashCode());
                    decompiler = new ExternalBinaryDecompiler(classPath, fingerprint, getClass().getClassLoader());
                }
            }
        }
        return decompiler.decompileSourcePath(qualifiedName);
    }

    @Override
    public Optional<byte[]> findClassFile(String qualifiedName) {
        if (ownsSourceType(qualifiedName)) return Optional.empty();
        try {
            var fo = fileManager.getJavaFileForInput(
                    StandardLocation.CLASS_PATH, qualifiedName, JavaFileObject.Kind.CLASS);
            if (fo != null) {
                try (var in = fo.openInputStream()) {
                    return Optional.of(in.readAllBytes());
                }
            }
        } catch (IOException e) {
            LOG.fine("[classfile] file manager lookup failed for " + qualifiedName + ": " + e.getMessage());
        }
        // JDK classes are not on the project classpath — fall back to the system classloader.
        var relative = qualifiedName.replace('.', '/') + ".class";
        try (var in = ClassLoader.getSystemResourceAsStream(relative)) {
            if (in != null) return Optional.of(in.readAllBytes());
        } catch (IOException e) {
            LOG.fine("[classfile] failed to read JDK class " + qualifiedName + ": " + e.getMessage());
        }
        return Optional.empty();
    }
    @Override
    public void close() {
        compiler.discard("compiler_closed");
        try {
            fileManager.close();
            docsFileManager.close();
        } catch (IOException e) {
            LOG.fine("Closing compiler file managers: " + e.getMessage());
        }
    }
}
