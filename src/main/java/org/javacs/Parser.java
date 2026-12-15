package org.javacs;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;
import javax.lang.model.element.*;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import org.javacs.lsp.*;

class Parser {
    private static final JavaCompiler COMPILER = ServiceLoader.load(JavaCompiler.class).iterator().next();
    private static final SourceFileManager FILE_MANAGER = fileManager();

    /** An empty processor path stops every parse from scanning JLS's own jars for javac plugins. */
    private static SourceFileManager fileManager() {
        var fileManager = new SourceFileManager();
        try {
            fileManager.setLocationFromPaths(StandardLocation.ANNOTATION_PROCESSOR_PATH, List.of());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return fileManager;
    }

    /** Create a task that compiles a single file */
    private static JavacTask singleFileTask(
            JavaFileObject file, DiagnosticCollector<JavaFileObject> diagnostics) {
        return (JavacTask)
                COMPILER.getTask(null, FILE_MANAGER, diagnostics, List.of("-proc:none"), List.of(), List.of(file));
    }

    final JavacTask task;
    final CompilationUnitTree root;
    final boolean hasSyntaxErrors;

    private Parser(JavaFileObject file) {
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        this.task = singleFileTask(file, diagnostics);
        try {
            this.root = task.parse().iterator().next();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        this.hasSyntaxErrors = diagnostics.getDiagnostics().stream()
                .anyMatch(diagnostic -> diagnostic.getKind() == javax.tools.Diagnostic.Kind.ERROR);
    }

    static void parseFile(Path file) {
        parseJavaFileObject(new SourceFileObject(file));
    }

    static Parser parseJavaFileObject(JavaFileObject file) {
        // Parse directly from the current SourceFileObject document contents.
        // This avoids cross-request stale AST races on shared global parse state.
        return new Parser(file);
    }
}
