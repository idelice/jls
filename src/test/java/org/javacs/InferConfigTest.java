package org.javacs;

import static org.hamcrest.Matchers.*;
import static org.hamcrest.MatcherAssert.assertThat;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class InferConfigTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private Path workspaceRoot = Paths.get("src/test/examples/maven-project");
    private Path mavenHome = Paths.get("src/test/examples/home-dir/.m2");
    private Path gradleHome = Paths.get("src/test/examples/home-dir/.gradle");
    private Set<String> externalDependencies = Set.of("com.external:external-library:1.2");
    private InferConfig both = new InferConfig(workspaceRoot, externalDependencies, mavenHome, gradleHome, null);
    private InferConfig gradle = new InferConfig(workspaceRoot, externalDependencies, Paths.get("nowhere"), gradleHome, null);

    @Test
    public void mavenClassPath() {
        assertThat(
                both.classPath(),
                contains(mavenHome.resolve("repository/com/external/external-library/1.2/external-library-1.2.jar")));
        // v1.1 should be ignored
    }

    @Test
    public void gradleClasspath() {
        assertThat(
                gradle.classPath(),
                contains(
                        gradleHome.resolve(
                                "caches/modules-2/files-2.1/com.external/external-library/1.2/xxx/external-library-1.2.jar")));
        // v1.1 should be ignored
    }

    @Test
    public void mavenDocPath() {
        assertThat(
                both.buildDocPath(),
                contains(
                        mavenHome.resolve(
                                "repository/com/external/external-library/1.2/external-library-1.2-sources.jar")));
        // v1.1 should be ignored
    }

    @Test
    public void gradleDocPath() {
        assertThat(
                gradle.buildDocPath(),
                contains(
                        gradleHome.resolve(
                                "caches/modules-2/files-2.1/com.external/external-library/1.2/yyy/external-library-1.2-sources.jar")));
        // v1.1 should be ignored
    }

    // TODO: update to use MavenTooling.resolveDependencies() after mvnDependencies was deleted
    // @Test
    // public void dependencyList() {
    //     assertThat(
    //             MavenTooling.mvnDependencies(Paths.get("pom.xml"), "dependency:list", Paths.get(System.getProperty("user.home"), ".m2"), System.getenv()),
    //             not(empty()));
    // }

    @Test
    public void classpathFromEnvironmentVariable() {
        String dummyPath1 = "target/dummy1.jar";
        String dummyPath2 = "target/dummy2.jar";
        String dummyClassPath = dummyPath1 + File.pathSeparator + dummyPath2;
        Map<String, String> envVars = new HashMap<>();
        envVars.put("CLASSPATH", dummyClassPath);
        envVars.put("PATH", System.getenv("PATH"));

        InferConfig config = new InferConfig(Paths.get("."), Collections.emptySet(), null, null, envVars);
        Set<Path> classPath = config.classPath();
        assertThat(classPath, containsInAnyOrder(Paths.get(dummyPath1), Paths.get(dummyPath2)));
    }

    @Test
    public void fingerprintExistingFileThrowsForMissingPath() throws Exception {
        var method = MavenTooling.class.getDeclaredMethod("stampExistingFile", Path.class);
        method.setAccessible(true);

        try {
            method.invoke(null, temp.getRoot().toPath().resolve("missing-file"));
        } catch (InvocationTargetException e) {
            assertThat(e.getCause(), instanceOf(RuntimeException.class));
            return;
        }
        throw new AssertionError("Expected RuntimeException for missing file fingerprint");
    }

    @Test
    public void cacheHomeUsesXdgCacheHomeWhenProvided() throws Exception {
        var method = InferConfig.class.getDeclaredMethod("cacheHome", Map.class);
        method.setAccessible(true);
        Map<String, String> env = new HashMap<>();
        env.put("XDG_CACHE_HOME", "/tmp/jls-cache");

        var result = (Path) method.invoke(null, env);

        assertThat(result, equalTo(Paths.get("/tmp/jls-cache")));
    }

}
