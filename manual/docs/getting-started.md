# Getting started

This page adds the dependency, opens a repository, shows the command pattern and ends with a complete
program that you can paste into a project.

## Dependency

The coordinates are `io.github.search5.hg4j:hg4j`. The version built from this source tree is
`1.2.0`.

=== "Gradle (Kotlin DSL)"

    ```kts
    dependencies {
        implementation("io.github.search5.hg4j:hg4j:1.2.0")
    }
    ```

=== "Maven"

    ```xml
    <dependency>
      <groupId>io.github.search5.hg4j</groupId>
      <artifactId>hg4j</artifactId>
      <version>1.2.0</version>
    </dependency>
    ```

hg4j needs Java 21. Its own dependencies (`jspecify` as an API dependency, BouncyCastle for signatures,
Apache MINA SSHD for the SSH client, zstd-jni and XZ for compression) come in transitively.
`jakarta.servlet-api` 6.1 is *compile-only*: add it yourself if you use `HgHttpServer`
(a servlet container provides it at run time).

!!! note "Building from source"
    `./gradlew jar` creates `build/libs/hg4j-<version>.jar`; `./gradlew javadoc` creates the API
    documentation. See [Reference](reference.md).

## Opening a repository

`Hg` is both the entry point and the handle of one open repository.

```java
try (Hg hg = Hg.open(Path.of("/srv/repos/team/project"))) {
    System.out.println(hg.info().status());      // VALID
}
```

`Hg.open(Path)` takes the directory that contains `.hg`. It reads only the `requires` file and the
settings, so opening is cheap. It throws `HgRepositoryException` with kind `NOT_A_REPOSITORY`,
`UNSUPPORTED_REQUIREMENT`, `CONFIG` or `CORRUPT`.

To inspect a directory without exceptions, use `Hg.inspect`. It returns a `RepositoryInfo` whose
`status()` is `ABSENT`, `EMPTY_OR_PARTIAL`, `VALID`, `UNSUPPORTED` or `CORRUPT`:

```java
RepositoryInfo.Status status = Hg.inspect(dir, env).status();
```

For anything beyond the defaults, build a `HgEnvironment` once at application start and pass it through
`OpenOptions`:

```java
HgEnvironment env = HgEnvironment.builder()
        .limits(HgLimits.builder().lockTimeout(Duration.ofSeconds(30)).build())
        .build();
try (Hg hg = Hg.open(dir, OpenOptions.defaults().environment(env).displayName("team/project"))) {
    // ...
}
```

`displayName` is the only name of the repository that appears in error messages; the server path never
does. See [Configuration](configuration.md) for everything an environment holds.

## The command pattern

Every operation is a *command object*. You get it from the handle, configure it with `setXxx(...)` calls
(each returns the command), and run it with `call()`:

```java
HgCursor<Changeset> history = hg.log().setStart(node).setMaxCount(10).call();
```

* Required inputs that are missing make `call()` throw `IllegalArgumentException` before anything is
  touched.
* A command runs **once**. A second `call()` or a setter after the run throws `IllegalStateException`.
* Failures are checked exceptions below `HgException`; an unexpected internal error is the unchecked `HgInternalException`, and a failure while reading a cursor is the unchecked `HgCursorException`; see [Errors](errors.md).
* Results are immutable. Lazy results (`HgCursor`) must be closed.

## Closing handles

`Hg` is `AutoCloseable`; always use try-with-resources (Kotlin: `use { }`). Closing never throws. A handle
belongs to **one thread at a time**; to read concurrently, each thread calls `Hg.open` itself. See
[Concurrency and resource use](operations.md).

## Creating a repository

`Hg.init()` is the one static command:

```java
try (Hg hg = Hg.init().setDirectory(Path.of("/srv/repos/team/new")).call()) {
    System.out.println(hg.tip().call().isZero());   // true: the repository is empty
}
```

Without a format the new repository follows the `format.*` settings of the effective global
configuration. `setInitialConfiguration(ServerFeatures)` writes `.hg/hgrc` right after creation, for
example to turn on LFS or to make the repository non-publishing.

## A complete minimal program

This program creates a repository, commits twice without a working copy, lists the history and reads a
file. It compiles with `javac -cp hg4j.jar:jspecify.jar` and the runtime dependencies on the class path.

```java
import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class FirstSteps {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("hg4j-demo").resolve("project");
        try (Hg hg = Hg.init().setDirectory(dir).call()) {
            NodeId first = hg.commit()
                    .setParent(new ParentSpec.Root())
                    .setUser(new HgUser("Ada <ada@example.org>"))
                    .setMessage("Add README")
                    .addChange(new FileChange.Put("README.md",
                            FileContent.of("hello\n".getBytes(StandardCharsets.UTF_8)), null))
                    .call().node();

            NodeId second = hg.commit()
                    .setParent(new ParentSpec.Node(first))
                    .setUser(new HgUser("Bob <bob@example.org>"))
                    .setMessage("Extend README")
                    .addChange(new FileChange.Put("README.md",
                            FileContent.of("hello\nworld\n".getBytes(StandardCharsets.UTF_8)), null))
                    .call().node();

            try (HgCursor<Changeset> log = hg.log().setStart(second).call()) {
                for (Changeset c : log) {
                    System.out.println(c.node().toShortHex(12) + " " + c.user().text() + ": " + c.description());
                }
            }

            byte[] content = hg.cat().setRevision(second).setPath("README.md").call();
            System.out.print(new String(content, StandardCharsets.UTF_8));
            System.out.println("branch: " + hg.changesets().addNode(second).call().get(second).branch().value());
        } catch (HgException e) {
            System.err.println(e.kind() + ": " + e.getMessage());
        }
    }
}
```

Running it prints two history lines (newest first), the file content and `branch: default`.

!!! warning "Parent of the first commit"
    A commit needs a parent. In an empty repository use `ParentSpec.Root()` (or
    `ParentSpec.Branch(new BranchName("default"))`). Without a parent and without a bookmark that points
    somewhere, `call()` fails with `HgLookupException` of kind `UNKNOWN`.

## Conventions used in this manual

Code fragments omit imports. Every type lives in a package below `io.github.search5.hg4j`:
`api` (commands and `Hg`), `model` (results), `query`, `write`, `errors`, `hooks`, `server`, `spi`,
`transport`, `repo`, `lfs` and `verify`; value types such as `NodeId`, `HgUser`, `Phase` and
`HgEnvironment` are in the root package.

Fragments assume these variables exist:

| Variable | Type | Meaning |
|---|---|---|
| `hg` | `Hg` | an open repository handle |
| `node`, `other`, `seen` | `NodeId` | existing changesets |
| `dir` | `Path` | a repository directory |
| `env` | `HgEnvironment` | the application environment |
| `hooks` | `HgHooks` | application hooks |
| `out` | `OutputStream` | a caller-supplied stream |
| `bytes` | `byte[]` | some file content |
| `userInput` | `String` | text typed by a user |

Snippets that declare a class are complete programs.

## Notes

* **Cost.** Opening is cheap: only `requires` and the settings are read. A handle reads files lazily.
* **Reads never write.** Reading commands never write anything into the repository directory.
* **Consistency.** After opening, reads are consistent with the files at that moment; reopening shows
  what other processes wrote.
* **Settings from untrusted owners.** A settings file owned by an untrusted user is ignored as a whole
  and a `WARNING` event without paths is emitted; see [Security model](security.md).
* **`upgrade` does not exist.** Repository format upgrades are not offered.
