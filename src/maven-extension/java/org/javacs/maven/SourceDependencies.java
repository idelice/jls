package org.javacs.maven;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.*;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.graph.*;
import org.eclipse.aether.resolution.*;

/** Runs inside Maven, using its effective projects, repositories, mediation and partial results. */
public final class SourceDependencies extends AbstractMavenLifecycleParticipant {
    private ProjectDependenciesResolver projectResolver;
    private RepositorySystem repositorySystem;

    @Override public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        String dir = session.getUserProperties().getProperty("jls.dependencies.dir");
        if (dir == null) return;
        Map<String, MavenProject> projects = new LinkedHashMap<>();
        for (MavenProject project : session.getAllProjects()) projects.put(project.getGroupId() + ":" + project.getArtifactId() + ":" + project.getVersion(), project);
        // The graph goes first so the server can start before dependencies resolve, then one file
        // per module. All files are written atomically.
        dumpGraphModel(session, new File(dir, "graph.properties"));
        List<MavenProject> order = new ArrayList<>(session.getAllProjects());
        String first = session.getUserProperties().getProperty("jls.dependencies.first");
        if (first != null) {
            Path path = Paths.get(first);
            MavenProject best = null;
            for (MavenProject project : order) {
                if (project.getBasedir() == null || !path.startsWith(project.getBasedir().toPath())) continue;
                if (best == null || project.getBasedir().toPath().getNameCount() > best.getBasedir().toPath().getNameCount()) best = project;
            }
            if (best != null) { order.remove(best); order.add(0, best); }
        }
        for (MavenProject project : order) {
            File dest = new File(dir, project.getGroupId() + "." + project.getArtifactId() + "." + project.getVersion() + ".properties");
            // Left by an interrupted run.
            if (dest.exists()) continue;
            Properties result = new Properties();
            result.setProperty("complete", "true");
            resolveScope(session, project, projects, false, result);
            resolveScope(session, project, projects, true, result);
            store(result, dest);
        }
    }

    private static void store(Properties properties, File dest) throws MavenExecutionException {
        File tmp = new File(dest.getPath() + ".tmp");
        try (OutputStream stream = new FileOutputStream(tmp)) {
            properties.store(stream, null);
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            throw new MavenExecutionException("Cannot write " + dest, failure);
        }
    }

    /** Writes the module graph: tree, source and output dirs, dependencies and compiler args. */
    private static void dumpGraphModel(MavenSession session, File graphFile) throws MavenExecutionException {
        Properties out = new Properties();
        // Every pom Maven loaded, including parents outside the workspace; the server's cache stamps these.
        Set<String> poms = new TreeSet<>();
        for (MavenProject project : session.getAllProjects()) {
            String k = project.getGroupId() + "." + project.getArtifactId() + "." + project.getVersion();
            out.setProperty(k + ".groupId", nz(project.getGroupId()));
            out.setProperty(k + ".artifactId", nz(project.getArtifactId()));
            out.setProperty(k + ".version", nz(project.getVersion()));
            out.setProperty(k + ".basedir", nz(project.getBasedir() == null ? null : project.getBasedir().getAbsolutePath()));
            out.setProperty(k + ".packaging", nz(project.getPackaging()));
            if (project.getParent() != null) {
                out.setProperty(k + ".parent", nz(project.getParent().getGroupId()) + ":" + nz(project.getParent().getArtifactId()) + ":" + nz(project.getParent().getVersion()));
            }
            int mi = 0;
            if (project.getModules() != null) for (String m : project.getModules()) out.setProperty(k + ".module." + mi++, nz(m));
            int si = 0;
            if (project.getCompileSourceRoots() != null) for (String s : project.getCompileSourceRoots()) out.setProperty(k + ".source." + si++, nz(s));
            int ti = 0;
            if (project.getTestCompileSourceRoots() != null) for (String s : project.getTestCompileSourceRoots()) out.setProperty(k + ".testsource." + ti++, nz(s));
            if (project.getBuild() != null) {
                out.setProperty(k + ".out", nz(project.getBuild().getOutputDirectory()));
                out.setProperty(k + ".testout", nz(project.getBuild().getTestOutputDirectory()));
            }
            int di = 0;
            if (project.getDependencies() != null) {
                for (org.apache.maven.model.Dependency d : project.getDependencies()) {
                    out.setProperty(k + ".dep." + di++, nz(d.getGroupId()) + ":" + nz(d.getArtifactId()) + ":" + nz(d.getVersion()) + ":" + nz(d.getScope()));
                }
            }
            List<String> args = compilerArgs(project);
            for (int ai = 0; ai < args.size(); ai++) out.setProperty(k + ".compilerArg." + ai, args.get(ai));
            for (MavenProject p = project; p != null; p = p.getParent()) {
                if (p.getFile() != null) poms.add(p.getFile().getAbsolutePath());
            }
        }
        int pi = 0;
        for (String pom : poms) out.setProperty("jls.pom." + pi++, pom);
        store(out, graphFile);
    }

    private static List<String> compilerArgs(MavenProject project) {
        List<String> args = new ArrayList<>(levelArgs(project));
        Xpp3Dom list = pluginChild(project, "compilerArgs");
        Xpp3Dom[] items = list == null ? new Xpp3Dom[0] : list.getChildren();
        for (int i = 0; i < items.length; i++) {
            String arg = nz(items[i].getValue()).trim();
            if (arg.equals("--add-exports") && i + 1 < items.length) {
                args.add(arg);
                args.add(nz(items[++i].getValue()).trim());
            } else if (arg.startsWith("--add-exports=")) {
                args.add("--add-exports");
                args.add(arg.substring("--add-exports=".length()));
            }
        }
        return args;
    }

    private static List<String> levelArgs(MavenProject project) {
        String release = parameter(project, "release", "maven.compiler.release");
        if (set(release)) return Arrays.asList("--release", release);
        String source = parameter(project, "source", "maven.compiler.source");
        String target = parameter(project, "target", "maven.compiler.target");
        if (set(source) && set(target)) return Arrays.asList("-source", source, "-target", target);
        return Collections.emptyList();
    }

    /** As in Maven, the plugin's element wins over the property, and an empty element clears it. */
    private static String parameter(MavenProject project, String name, String property) {
        Xpp3Dom child = pluginChild(project, name);
        return child != null ? nz(child.getValue()).trim() : prop(project, property);
    }

    private static String prop(MavenProject project, String name) {
        return project.getProperties() == null ? null : project.getProperties().getProperty(name);
    }

    private static Xpp3Dom pluginChild(MavenProject project, String name) {
        if (project.getBuild() == null || project.getBuild().getPlugins() == null) return null;
        for (Plugin p : project.getBuild().getPlugins()) {
            if ("maven-compiler-plugin".equals(p.getArtifactId()) && p.getConfiguration() instanceof Xpp3Dom) {
                return ((Xpp3Dom) p.getConfiguration()).getChild(name);
            }
        }
        return null;
    }

    private static boolean set(String value) {
        return value != null && !value.isEmpty() && !value.contains("${");
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    private void resolveScope(MavenSession session, MavenProject target, Map<String, MavenProject> projects,
            boolean tests, Properties output) {
        String prefix = tests ? "test" : "main";
        Map<String, Artifact> artifacts = new LinkedHashMap<>();
        Set<String> visited = new HashSet<>();
        Deque<MavenProject> pending = new ArrayDeque<>();
        pending.add(target);
        while (!pending.isEmpty()) {
            MavenProject project = pending.removeFirst();
            if (!visited.add(project.getId())) continue;
            boolean includeTests = tests && project == target;
            for (String root : project.getCompileSourceRoots()) output.setProperty(prefix + ".source." + root, root);
            if (includeTests) for (String root : project.getTestCompileSourceRoots()) output.setProperty(prefix + ".source." + root, root);
            DependencyFilter filter = (node, parents) -> node.getDependency() == null
                    || (visible(node.getDependency().getScope(), includeTests)
                        && !owns(projects, node.getDependency().getArtifact()));
            DependencyResolutionResult resolved;
            try {
                resolved = projectResolver.resolve(new DefaultDependencyResolutionRequest(project,
                        session.getRepositorySession()).setResolutionFilter(filter));
            } catch (org.apache.maven.project.DependencyResolutionException failure) {
                resolved = failure.getResult();
                output.setProperty("complete", "false");
                System.err.println("[jls-maven] partial project=" + project.getId() + " scope=" + prefix);
            }
            for (Dependency dependency : resolved.getResolvedDependencies()) addArtifact(artifacts, dependency.getArtifact());
            DependencyNode graph = resolved.getDependencyGraph();
            if (graph == null) continue;
            if (!resolved.getCollectionErrors().isEmpty()) recover(session, graph, filter, artifacts);
            graph.accept(new DependencyVisitor() {
                public boolean visitEnter(DependencyNode node) {
                    Dependency dependency = node.getDependency();
                    if (dependency != null && visible(dependency.getScope(), includeTests)) {
                        Artifact artifact = dependency.getArtifact();
                        MavenProject source = projects.get(projectId(artifact));
                        if (source != null && owns(projects, artifact)) {
                            pending.add(source);
                            if ("tests".equals(artifact.getClassifier())) {
                                for (String root : source.getTestCompileSourceRoots()) output.setProperty(prefix + ".source." + root, root);
                            }
                        }
                    }
                    return true;
                }
                public boolean visitLeave(DependencyNode node) { return true; }
            });
        }
        int index = 0;
        for (Artifact artifact : artifacts.values()) output.setProperty(prefix + ".path." + index++, artifact.getFile().getAbsolutePath());
    }

    private void recover(MavenSession session, DependencyNode graph, DependencyFilter filter, Map<String, Artifact> artifacts) {
        DependencyResult recovered;
        try {
            recovered = repositorySystem.resolveDependencies(session.getRepositorySession(), new DependencyRequest(graph, filter));
        } catch (org.eclipse.aether.resolution.DependencyResolutionException failure) {
            recovered = failure.getResult();
        }
        for (ArtifactResult artifact : recovered.getArtifactResults()) {
            if (artifact.isResolved()) addArtifact(artifacts, artifact.getArtifact());
        }
    }

    private static void addArtifact(Map<String, Artifact> artifacts, Artifact artifact) {
        if (artifact.getFile() == null || !artifact.getFile().isFile()) return;
        String key = artifact.getGroupId() + ':' + artifact.getArtifactId() + ':' + artifact.getExtension() + ':' + artifact.getClassifier();
        artifacts.putIfAbsent(key, artifact);
    }

    private static boolean visible(String scope, boolean tests) {
        return tests || "compile".equals(scope) || "provided".equals(scope) || "system".equals(scope);
    }

    private static boolean owns(Map<String, MavenProject> projects, Artifact artifact) {
        return projects.containsKey(projectId(artifact)) && "jar".equals(artifact.getExtension())
                && (artifact.getClassifier().isEmpty() || "tests".equals(artifact.getClassifier()));
    }

    private static String projectId(Artifact artifact) {
        return artifact.getGroupId() + ':' + artifact.getArtifactId() + ':' + artifact.getBaseVersion();
    }
}
