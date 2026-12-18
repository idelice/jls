package org.javacs;

import com.sun.source.tree.ArrayTypeTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.PrimitiveTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeParameterTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.util.Elements;
import org.javacs.lsp.Location;

public class FindHelper {
    private static final Map<URI, URI> jarUriCache = new ConcurrentHashMap<>();
    private static Path jarCacheDir;

    /** Enclosing classes from inner to outer; true means only static members are available. */
    public static Map<TreePath, Boolean> findEnclosingTypeScopes(TreePath path) {
        var scopes = new LinkedHashMap<TreePath, Boolean>();
        var staticContext = false;
        for (; path != null; path = path.getParentPath()) {
            var leaf = path.getLeaf();
            if (leaf instanceof MethodTree method && method.getModifiers().getFlags().contains(Modifier.STATIC)
                    || leaf instanceof VariableTree variable && variable.getModifiers().getFlags().contains(Modifier.STATIC)
                    || leaf instanceof BlockTree block && block.isStatic()) staticContext = true;
            if (leaf instanceof ClassTree type) {
                scopes.put(path, staticContext);
                if (type.getModifiers().getFlags().contains(Modifier.STATIC) || implicitlyStatic(type)) {
                    staticContext = true;
                }
            }
        }
        return scopes;
    }

    // Nested records, enums, interfaces and annotations are implicitly static.
    private static boolean implicitlyStatic(ClassTree type) {
        return switch (type.getKind()) {
            case RECORD, ENUM, INTERFACE, ANNOTATION_TYPE -> true;
            default -> false;
        };
    }

    public static String[] erasedParameterTypes(CompileTask task, ExecutableElement method) {
        var types = task.types;
        var erasedParameterTypes = new String[method.getParameters().size()];
        for (var i = 0; i < erasedParameterTypes.length; i++) {
            var p = method.getParameters().get(i).asType();
            erasedParameterTypes[i] = types.erasure(p).toString();
        }
        return erasedParameterTypes;
    }

    /** Returns whether either method overrides the other, from its own declaring type's perspective. */
    public static boolean overridesEither(Elements elements, ExecutableElement a, ExecutableElement b) {
        if (a == null || b == null) return false;
        if (!(a.getEnclosingElement() instanceof TypeElement typeA)
                || !(b.getEnclosingElement() instanceof TypeElement typeB)) {
            return false;
        }
        return elements.overrides(a, b, typeA) || elements.overrides(b, a, typeB);
    }

    public static MethodTree findMethod(
            ParseTask task, String className, String methodName, String[] erasedParameterTypes) {
        var classTree = findType(task, className);
        // Type variables in scope: the method's own, plus every enclosing class's (inner classes see the outer's).
        var classVariables = new HashMap<String, TypeParameterTree>();
        for (var tree : TreePath.getPath(task.root(), classTree)) {
            if (tree instanceof ClassTree enclosing) {
                for (var parameter : enclosing.getTypeParameters()) {
                    classVariables.putIfAbsent(parameter.getName().toString(), parameter);
                }
            }
        }
        for (var member : classTree.getMembers()) {
            if (member.getKind() != Tree.Kind.METHOD) continue;
            var method = (MethodTree) member;
            if (!method.getName().contentEquals(methodName)) continue;
            if (!isSameMethodType(classVariables, method, erasedParameterTypes)) continue;
            return method;
        }
        throw new RuntimeException("no method");
    }

    public static VariableTree findField(ParseTask task, String className, String memberName) {
        var classTree = findType(task, className);
        for (var member : classTree.getMembers()) {
            if (member.getKind() != Tree.Kind.VARIABLE) continue;
            var variable = (VariableTree) member;
            if (!variable.getName().contentEquals(memberName)) continue;
            return variable;
        }
        throw new RuntimeException("no variable");
    }

    public static ClassTree findType(ParseTask task, String className) {
        return new FindTypeDeclarationNamed().scan(task.root(), className);
    }

    public static ExecutableElement findMethod(
            CompileTask task, String className, String methodName, String[] erasedParameterTypes) {
        var type = task.elements.getTypeElement(className);
        for (var member : type.getEnclosedElements()) {
            if (member.getKind() != ElementKind.METHOD) continue;
            var method = (ExecutableElement) member;
            if (isSameMethod(task, method, className, methodName, erasedParameterTypes)) {
                return method;
            }
        }
        return null;
    }

    private static boolean isSameMethod(
            CompileTask task,
            ExecutableElement method,
            String className,
            String methodName,
            String[] erasedParameterTypes) {
        var types = task.types;
        var parent = (TypeElement) method.getEnclosingElement();
        if (!parent.getQualifiedName().contentEquals(className)) return false;
        if (!method.getSimpleName().contentEquals(methodName)) return false;
        if (method.getParameters().size() != erasedParameterTypes.length) return false;
        for (var i = 0; i < erasedParameterTypes.length; i++) {
            var erasure = types.erasure(method.getParameters().get(i).asType());
            var same = erasure.toString().equals(erasedParameterTypes[i]);
            if (!same) return false;
        }
        return true;
    }

    private static boolean isSameMethodType(
            Map<String, TypeParameterTree> classVariables, MethodTree candidate, String[] erasedParameterTypes) {
        if (candidate.getParameters().size() != erasedParameterTypes.length) {
            return false;
        }
        var typeVariables = new HashMap<>(classVariables);
        for (var parameter : candidate.getTypeParameters()) typeVariables.put(parameter.getName().toString(), parameter);
        for (var i = 0; i < candidate.getParameters().size(); i++) {
            if (!typeMatches(candidate.getParameters().get(i).getType(), erasedParameterTypes[i], typeVariables)) {
                return false;
            }
        }
        return true;
    }

    /** A type variable erases to its first bound, e.g. {@code <T extends CharSequence> T...} to {@code CharSequence[]}. */
    private static boolean typeMatches(Tree candidate, String erasedType, Map<String, TypeParameterTree> typeVariables) {
        if (candidate instanceof IdentifierTree && typeVariables.get(candidate.toString()) instanceof TypeParameterTree variable) {
            var bounds = variable.getBounds();
            if (bounds.isEmpty()) return erasedType.equals("java.lang.Object");
            var others = new HashMap<>(typeVariables);
            others.remove(candidate.toString());
            return typeMatches(bounds.get(0), erasedType, others);
        }
        if (candidate instanceof ParameterizedTypeTree parameterized) {
            return typeMatches(parameterized.getType(), erasedType, typeVariables);
        }
        if (candidate instanceof PrimitiveTypeTree) {
            return candidate.toString().equals(erasedType);
        }
        if (candidate instanceof IdentifierTree) {
            // A nested type from a class file whose outer class is unresolved erases to Outer$Inner.
            var erased = erasedType.replace('$', '.');
            return erased.equals(candidate.toString()) || erased.endsWith("." + candidate);
        }
        if (candidate instanceof MemberSelectTree) {
            var erased = erasedType.replace('$', '.');
            return erased.equals(candidate.toString()) || erased.endsWith("." + candidate);
        }
        if (candidate instanceof ArrayTypeTree array) {
            if (!erasedType.endsWith("[]")) return false;
            var erasedElement = erasedType.substring(0, erasedType.length() - "[]".length());
            return typeMatches(array.getType(), erasedElement, typeVariables);
        }
        return true;
    }

    public static Location location(CompileTask task, TreePath path) {
        return location(task.trees, path, "");
    }

    public static Location location(CompileTask task, TreePath path, CharSequence name) {
        return location(task.trees, path, name);
    }

    public static Location location(ParseTask task, Tree tree, CharSequence name) {
        if (tree == null) return null;
        var path = TreePath.getPath(task.root(), tree);
        return path == null ? null : location(Trees.instance(task.task()), path, name);
    }

    public static String locationKey(Location location) {
        return location.uri + ":" + location.range;
    }

    private static Location location(Trees trees, TreePath path, CharSequence name) {
        var pos = trees.getSourcePositions();
        var root = path.getCompilationUnit();
        var start = -1;
        var end = -1;
        for (var current = path; current != null; current = current.getParentPath()) {
            start = (int) pos.getStartPosition(current.getCompilationUnit(), current.getLeaf());
            end = (int) pos.getEndPosition(current.getCompilationUnit(), current.getLeaf());
            if (start >= 0 && end >= start) {
                break;
            }
        }
        if (name.isEmpty() && path.getLeaf() instanceof MethodTree method) {
            name = method.getName();
            if ("<init>".contentEquals(name) && path.getParentPath() != null
                    && path.getParentPath().getLeaf() instanceof ClassTree type) {
                name = type.getSimpleName();
            }
            // Start after annotations/return type so the range cannot land on @Override.
            var anchor = method.getReturnType() != null ? method.getReturnType() : method.getModifiers();
            var anchorEnd = (int) pos.getEndPosition(root, anchor);
            if (anchorEnd > start) start = anchorEnd;
        }
        if (!name.isEmpty() && start >= 0 && end >= start) {
            var namedStart = FindHelper.findNameIn(path.getCompilationUnit(), name, start, end);
            if (namedStart >= 0) {
                start = namedStart;
                end = start + name.length();
            }
        }
        if (start < 0 || end < start) {
            return null;
        }
        var range = LspPosition.range(root, start, end);
        var uri = normalizeUri(root.getSourceFile().toUri());
        return new Location(uri, range);
    }

    public static URI normalizeUri(URI uri) {
        if (uri == null) return null;
        if (!"jar".equals(uri.getScheme())) return uri;
        var cached = jarUriCache.get(uri);
        if (cached != null) {
            return cached;
        }
        var extracted = extractJarUri(uri);
        jarUriCache.put(uri, extracted);
        return extracted;
    }

    private static URI extractJarUri(URI uri) {
        try {
            URL url = uri.toURL();
            JarURLConnection connection = (JarURLConnection) url.openConnection();
            String entryName = connection.getEntryName();
            URL jarFileUrl = connection.getJarFileURL();
            if (entryName == null || jarFileUrl == null) return uri;

            Path base = jarCacheDir();
            String jarKey = Integer.toHexString(jarFileUrl.toString().hashCode());
            Path out = base.resolve(jarKey).resolve(entryName);
            if (!Files.exists(out)) {
                Files.createDirectories(out.getParent());
                try (InputStream in = connection.getInputStream()) {
                    Files.copy(in, out);
                }
            }
            return out.toUri();
        } catch (IOException e) {
            return uri;
        }
    }

    private static Path jarCacheDir() throws IOException {
        if (jarCacheDir != null) return jarCacheDir;
        Path base = Paths.get(System.getProperty("java.io.tmpdir")).resolve("jls-jar-sources");
        Files.createDirectories(base);
        jarCacheDir = base;
        return jarCacheDir;
    }

    public static int findNameIn(CompilationUnitTree root, CharSequence name, int start, int end) {
        return findNameIn(root, name, start, end, -1);
    }

    public static int findNameIn(
            CompilationUnitTree root, CharSequence name, int start, int end, long cursor) {
        CharSequence contents;
        try {
            contents = root.getSourceFile().getCharContent(true);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        var escaped = Pattern.quote(name.toString());
        var pattern = Pattern.compile("\\b" + escaped + "\\b");
        var matcher = pattern.matcher(contents);
        matcher.region(start, end);
        // Let \b see the characters just outside [start,end) so a name whose boundary sits exactly
        // at the region edge (e.g. a chained call's identifier ending right before '(') still matches.
        matcher.useTransparentBounds(true);
        matcher.useAnchoringBounds(false);
        int firstMatch = -1;
        while (matcher.find()) {
            var nameStart = matcher.start();
            if (isInsideComment(contents, nameStart)) continue;
            if (firstMatch < 0) firstMatch = nameStart;
            var nameEnd = matcher.end();
            if (nameStart <= cursor && cursor <= nameEnd) {
                return nameStart;
            }
        }
        return firstMatch;
    }

    static boolean isInsideComment(CharSequence contents, int position) {
        boolean inLine = false, inBlock = false, inString = false, inChar = false;
        for (int i = 0; i < position && i < contents.length(); i++) {
            char c = contents.charAt(i);
            char next = i + 1 < contents.length() ? contents.charAt(i + 1) : '\0';
            if (inLine) {
                if (c == '\n') inLine = false;
            } else if (inBlock) {
                if (c == '*' && next == '/') { inBlock = false; i++; }
            } else if (inString) {
                if (c == '\\') i++;
                else if (c == '"') inString = false;
            } else if (inChar) {
                if (c == '\\') i++;
                else if (c == '\'') inChar = false;
            } else {
                if (c == '/' && next == '/') { inLine = true; i++; }
                else if (c == '/' && next == '*') { inBlock = true; i++; }
                else if (c == '"') inString = true;
                else if (c == '\'') inChar = true;
            }
        }
        return inLine || inBlock;
    }
}
