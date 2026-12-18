# Java Language Server for Neovim

A Java [Language Server Protocol](https://github.com/Microsoft/vscode-languageserver-protocol) implementation built on the [Java compiler API](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.compiler/module-summary.html), optimized for Neovim.

Fork of [georgewfraser/java-language-server](https://github.com/georgewfraser/java-language-server).

## Requirements

- **Neovim 0.10+**
- **Java 25** (runtime — bundled JRE is included in releases)

## Setup

### Option 1: nvim-jls plugin (Recommended)

[nvim-jls](https://github.com/idelice/nvim-jls) handles configuration and diagnostics, and installs JLS through Mason.

### Option 2: Mason + lspconfig

```lua
require('mason').setup()
require('mason-lspconfig').setup()
require('lspconfig').jls.setup({})
```

### Option 3: Manual

Build from source:

```bash
./scripts/build.sh
```

Then configure lspconfig:

```lua
require('lspconfig').jls.setup({
    cmd = { '<path-to-jls>/dist/lang_server_mac.sh' }, -- or linux/windows
})
```

## Features

- **Autocomplete** — symbols, members, imports
- **JDK completion** — class names follow the project's `--release` and configured JDK
- **Go-to-definition** — workspace files, dependency JARs (with source), decompiled classes
- **Find references** — all usages across workspace
- **Find type** — find type definition
- **Find implementation** — find implementations
- **Type/call hierachy** — find type/call hierachy 
- **Hover** — type information, compile-time constants, and Javadoc
- **Diagnostics** — shows errors/warnings from javac
- **Workspace compile** — `java.compileWorkspace` command checks all sources and publishes their diagnostics (annotation processors and javac plugins don't run; Lombok is supported)
- **Signature help** — parameter info for methods and constructors
- **Inlay hints** — parameter name hints at call sites
- **Code actions** — refactoring, quick fixes, code generation
- **Rename** — classes, methods, variables across workspace
- **Document symbols** — outline view of classes, methods, fields
- **Folding ranges** — collapse imports, classes, methods, blocks
- **Formatting** — whole-document formatting
- **Lombok** — generated accessors and builders, including records and hand-written partial builders
- **JAR navigation** — go-to-definition into dependency source JARs
- **Multi-module Gradle/Maven support** (experimental)

### Code actions

Code actions are computed lazily — the list appears instantly, edits are computed on apply.

**Refactoring (on selection):**
- Surround with try-catch
- Extract to local variable

**Code generation (cursor inside a class):**
- Generate constructor, equals, hashCode, toString
- Generate getters/setters (field picker)
- Override inherited method

**Lombok (cursor inside a class, Lombok on classpath):**
- Add @Data, @Getter, @Setter, @Builder, @Value, @SuperBuilder, @AllArgsConstructor, @NoArgsConstructor, @RequiredArgsConstructor, @ToString, @EqualsAndHashCode, @With, @Slf4j

**Quick fixes:**
- Import unresolved type
- Add `throws`
- Implement abstract methods
- Generate constructor for fields
- Create missing method
- Remove unused variable/field/class/method/throws
- Suppress 'unchecked' warning

## Configuration

The server accepts these settings under `settings.java` in any LSP client.
The example shows every setting with its default value:

```lua
settings = {
    java = {
        richFormatter = true,
        inlayHints = false,
        externalDependencies = {},
        classPath = {},
        docPath = {},
        extraCompilerArgs = {},
        addExports = {},
    },
}
```

The empty Lua tables above represent empty JSON arrays (`[]`).

| Setting | Default | Purpose |
|---------|---------|---------|
| `richFormatter` | `true` | Readable diagnostic messages. Set `false` for the previous messages. |
| `inlayHints` | `false` | Compute and push parameter name hints through `java/inlayHints`. The client must support this notification to display them. |
| `externalDependencies` | `[]` | Maven coordinates to look up in local Maven/Gradle caches, such as `"junit:junit:4.12"`. Empty by default; build dependencies are discovered automatically. |
| `classPath` | `[]` | Explicit classpath entries. When empty, dependencies are discovered from the build or environment. |
| `docPath` | `[]` | Source JARs/directories for documentation and navigation when an explicit `classPath` is supplied. Otherwise, source paths are discovered from the build. |
| `extraCompilerArgs` | `[]` | Additional javac arguments, such as `"--release 21"`. The Java level is inferred from the build unless explicitly overridden. |
| `addExports` | `[]` | Additional `--add-exports` values, such as `"jdk.compiler/com.sun.tools.javac.api"`. |

Settings are read once at startup and reused for the server's lifetime. The initial
client settings must arrive before the first compiler request; clients that send
no settings use the defaults. Later configuration notifications are ignored.
Restart JLS after changing client settings or `.java-language-server.json`.

### With nvim-jls

`settings` passes server settings through. The plugin maps `rich_formatter.enabled`
to `richFormatter` and `inlay_hints.enabled` to `inlayHints`:

```lua
require("jls").setup({
    rich_formatter = { enabled = true },
    inlay_hints = { enabled = false },
    settings = {
        java = {
            extraCompilerArgs = { "--release 21" },
            addExports = { "jdk.compiler/com.sun.tools.javac.api" },
        },
    },
})
```

Use these plugin options with nvim-jls: they override the corresponding values in
`settings.java`. Disabling inlay hints stops both server hint computation and client display.
Client options such as `jvm_args` and `auto_restart` are documented
in the [nvim-jls configuration](https://github.com/idelice/nvim-jls#configuration).

### Build configuration

The server auto-detects dependencies from Maven (`pom.xml`), Gradle (`build.gradle`), or Bazel (`BUILD`).

A loose `.java` file without a build system uses the JDK and any `*.jar` next to
that file or under a sibling `lib/` directory (searched recursively). Use
`settings.java.classPath` for an explicit classpath, or `CLASSPATH` to override
automatic classpath discovery.

### `.java-language-server.json`

The project-root file supports `addExports` and `extraCompilerArgs`. Both default
to `[]` and are combined with their corresponding client settings:

```json
{
    "addExports": [
        "jdk.compiler/com.sun.tools.javac.api",
        "jdk.compiler/com.sun.tools.javac.tree"
    ],
    "extraCompilerArgs": [
        "--release 21"
    ]
}
```

The other settings in the table must be supplied through the LSP client.

### Private repositories

Ensure Maven credentials are in `~/.m2/settings.xml`, then:

```bash
mvn dependency:sources
```

The server inherits your environment and uses Maven credentials automatically.

## Memory Management

Default JVM flags:
```
-Xmx2g -Xms512m -XX:MaxHeapFreeRatio=50 -XX:MinHeapFreeRatio=20 -XX:+UseStringDeduplication
```

Override via `JLS_JVM_OPTS`:
```bash
export JLS_JVM_OPTS="-Xmx1g -Xms256m"
```

The nvim-jls client exposes a `jvm_args` config field that sets this automatically.

Launchers read shared JVM flags from `jvm.options`, then apply `JLS_JVM_OPTS` in place of the default memory flags when it is set.

## Multi-Module Support (Experimental)

JLS supports multi-module Maven and Gradle projects. Maven resolves the whole reactor in one run per POM change, active module first, and continues resolving the rest in the background. Gradle resolves modules on demand.

### Prerequisites

None beyond resolvable dependencies. The server reads your build's model (module graph, source
directories, inter-module dependencies, external artifacts) and analyzes everything else from
source. It never compiles your project, so an unbuilt or freshly cloned reactor works.

External artifacts still have to be downloadable or already cached. If an artifact is missing, the
affected module is analyzed with a partial classpath instead of failing.

### Maven Daemon (recommended for Maven)

For large reactors (50+ modules), install the [Maven Daemon](https://github.com/apache/maven-mvnd):

```bash
sdk install mvnd
```

JLS caches the reactor result on disk, so an unchanged Maven project skips Maven on later starts. When Maven runs, JLS auto-detects `mvnd` on PATH and uses it instead of `mvn`/`mvnw`.

### Limitations

- Maven reads the reactor graph during startup, which can take several seconds on very large projects; dependency resolution then continues in the background without blocking the LSP thread
- Gradle resolves a module synchronously on first access, which can block the LSP thread for several seconds
- A module whose dependencies resolve only partially is still analyzed; unresolved external types are reported as errors
- Find references skip Maven modules that are still resolving and warn that results may be incomplete

## Debugging

### Prerequisites

Install a debug adapter client:

Using `vim.pack.add`:
```lua
vim.pack.add({
    { src = "https://github.com/mfussenegger/nvim-dap" },
    { src = "https://github.com/nvim-neotest/nvim-nio" },
    { src = "https://github.com/rcarriga/nvim-dap-ui" },
})
```

Using lazy.nvim:
```lua
{
    "mfussenegger/nvim-dap",
    dependencies = {
        "nvim-neotest/nvim-nio",
        "rcarriga/nvim-dap-ui",
    },
}
```

### Configuration

```lua
require('dapui').setup()
local dap = require('dap')
dap.adapters.java = {
    type = 'executable',
    command = 'absolute path to jls/dist/debug_adapter_mac.sh', -- or linux/windows
}
dap.configurations.java = {
    {
        type = 'java',
        request = 'attach',
        name = "Debug (Attach) - Remote",
        hostName = "127.0.0.1",
        port = 5005,
        sourceRoots = { os.getenv("SOURCE_ROOT") },
    },
}
```

### Usage

1. Compile with debug info: `javac -g ...`
2. Run with debug agent:
   ```
   java -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005 -jar your_app.jar
   ```
3. Set `SOURCE_ROOT` to your `src/main/java` path
4. In Neovim: `:DapNew` → select the attach configuration
5. Set breakpoints and use `:lua require('dapui').open()`

## Architecture

Features are split across two resolution strategies and some times mixed to provide the best experience:

- **Compile-based** (javac attribution): go-to-definition, hover, diagnostics, code actions, find-references, member completion, signature help
- **Index-based** (parse + workspace index): identifier completion, inlay hints

### Source-only analysis

Your code is always read from source; only dependencies are read as bytecode.

- Annotation processors and javac plugins never run (`-proc:none`), and the server emits no `.class` files.
- Workspace build output (`target/classes`, `build/classes`, reactor jars, and their local-repository
  copies) is excluded from every classpath, index and navigation lookup. A stale or missing build
  cannot affect results.
- Sibling modules resolve through their source directories, so an unbuilt reactor behaves the same
  as a built one, and unsaved edits in one module are visible to another immediately.
- External dependencies and the JDK are still read as bytecode, with source jars used for hover and
  navigation.
- Lombok members are modeled from source (see below) instead of being read back from compiled
  output.
- Generated sources are indexed as ordinary sources when they exist on disk. Code that only exists
  after a generator runs is unavailable until you run your normal build once.
- `module-info.java` is not part of analysis. A reactor usually spans many named modules, and one
  javac task can only compile one of them from source, so the workspace is analysed as unnamed code.
  Everything resolves and navigates normally; the cost is that module-visibility errors (a package
  that a module does not export) are not reported.

## Building from source

Prerequisites: Java 25, Maven.

```bash
./scripts/build.sh
```

Output: `dist/lang_server_{linux|mac|windows}.sh`

## Logs

The server logs to stderr. Startup prints the active JDK version.

## Troubleshooting

### Find references returns incomplete results

If Maven modules are still resolving, find-references skips them and warns that results may be incomplete; retry after resolution finishes.

A module whose external dependencies resolved only partially can also miss references that depend on those types. Check the server logs for warnings like:

```
[module] partial_dependencies id=:some-module cause=...
```

A module whose external dependencies resolved only partially can miss references that depend on
those types. Fix the dependency (network, repository, or credentials), then save the build file to
re-resolve.

### Server unresponsive after opening a file

Startup reads the Maven reactor graph, which can take several seconds on a large project; dependency resolution then continues in the background. Gradle resolves a module's classpath synchronously on first access, so that first request can block the LSP thread for a few seconds. Later requests are cached.

If the server stays unresponsive for more than 30s, check if Maven/Gradle is hanging (network issues, misconfigured repositories, or missing local artifacts).

### Diagnostics show errors that don't exist

The server analyzes your sources with `-proc:none`, so a type that only exists after annotation
processing has no declaration to resolve. Common causes:

- A code generator (MapStruct, Dagger, Immutables, protobuf) has never run. Run your normal build
  once so the generated `.java` files exist; they are indexed as ordinary sources.
- A generator emits only `.class` files. Those declarations cannot be recovered from source.
- An external dependency failed to resolve. Check the log for `partial_dependencies`.

Lombok is modeled directly from source and needs no build.
