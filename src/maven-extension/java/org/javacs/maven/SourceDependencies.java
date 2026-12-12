package org.javacs.maven;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.*;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.graph.*;
import org.eclipse.aether.resolution.*;

/** Runs inside Maven, using its effective projects, repositories, mediation and partial results. */
public final class SourceDependencies extends AbstractMavenLifecycleParticipant {
    private ProjectDependenciesResolver projectResolver;
    private RepositorySystem repositorySystem;

    @Override public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        String graph = session.getUserProperties().getProperty("jls.dependencies.graph");
        if (graph != null) { dumpGraphModel(session, graph); return; }
        String output = session.getUserProperties().getProperty("jls.dependencies.output");
        String dir = session.getUserProperties().getProperty("jls.dependencies.dir");
        if (output == null && dir == null) return;
        String selected = session.getUserProperties().getProperty("jls.dependencies.project");
        Map<String, MavenProject> projects = new LinkedHashMap<>();
        for (MavenProject project : session.getAllProjects()) projects.put(project.getGroupId() + ":" + project.getArtifactId() + ":" + project.getVersion(), project);
        if (output != null) {
            // Single-module mode (lazy): one file for the selected module.
            MavenProject target = projects.get(selected);
            if (target == null) throw new MavenExecutionException("JLS module not found: " + selected, (File) null);
            Properties result = new Properties();
            result.setProperty("complete", "true");
            resolveScope(session, target, projects, false, result);
            resolveScope(session, target, projects, true, result);
            try (OutputStream stream = new FileOutputStream(output)) {
                result.store(stream, "JLS external dependencies; workspace artifacts resolved as sources");
            } catch (IOException failure) {
                throw new MavenExecutionException("Cannot write JLS dependencies", failure);
            }
        } else {
            // Eager whole-reactor mode: write one file per module as soon as it resolves, so the
            // server can persist each module's classpath incrementally instead of after the full run.
            for (MavenProject project : session.getAllProjects()) {
                String key = project.getGroupId() + "." + project.getArtifactId() + "." + project.getVersion();
                Properties result = new Properties();
                result.setProperty("complete", "true");
                resolveScope(session, project, projects, false, result);
                resolveScope(session, project, projects, true, result);
                File tmp = new File(dir, key + ".properties.tmp");
                File dest = new File(dir, key + ".properties");
                try (OutputStream stream = new FileOutputStream(tmp)) {
                    result.store(stream, null);
                } catch (IOException failure) {
                    throw new MavenExecutionException("Cannot write JLS dependencies", failure);
                }
                try {
                    Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException failure) {
                    throw new MavenExecutionException("Cannot write JLS dependencies", failure);
                }
            }
        }
    }

    /** Emit the full module graph (tree, source/output dirs, deps, compiler args) so the server
     * can build its module model from Maven itself instead of re-parsing effective poms. */
    private static void dumpGraphModel(MavenSession session, String graphFile) throws MavenExecutionException {
        Properties out = new Properties();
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
        }
        try (OutputStream stream = new FileOutputStream(graphFile)) { out.store(stream, "JLS module graph"); }
        catch (IOException e) { throw new MavenExecutionException("Cannot write JLS module graph", e); }
    }

    private static List<String> compilerArgs(MavenProject project) {
        String release = prop(project, "maven.compiler.release");
        if (set(release)) return Arrays.asList("--release", release);
        String pluginRelease = pluginValue(project, "release");
        if (set(pluginRelease)) return Arrays.asList("--release", pluginRelease);
        String source = prop(project, "maven.compiler.source");
        String target = prop(project, "maven.compiler.target");
        if (set(source) && set(target)) return Arrays.asList("-source", source, "-target", target);
        String pluginSource = pluginValue(project, "source");
        String pluginTarget = pluginValue(project, "target");
        if (set(pluginSource) && set(pluginTarget)) return Arrays.asList("-source", pluginSource, "-target", pluginTarget);
        return Collections.emptyList();
    }

    private static String prop(MavenProject project, String name) {
        return project.getProperties() == null ? null : project.getProperties().getProperty(name);
    }

    private static String pluginValue(MavenProject project, String name) {
        if (project.getBuild() == null || project.getBuild().getPlugins() == null) return null;
        for (org.apache.maven.model.Plugin p : project.getBuild().getPlugins()) {
            if ("maven-compiler-plugin".equals(p.getArtifactId())
                    && p.getConfiguration() instanceof org.codehaus.plexus.util.xml.Xpp3Dom) {
                org.codehaus.plexus.util.xml.Xpp3Dom dom = (org.codehaus.plexus.util.xml.Xpp3Dom) p.getConfiguration();
                org.codehaus.plexus.util.xml.Xpp3Dom c = dom.getChild(name);
                if (c != null && c.getValue() != null) return c.getValue().trim();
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
