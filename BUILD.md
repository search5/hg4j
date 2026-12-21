# Building and testing

## Requirements

- JDK 21.
- The Gradle wrapper in this repository (`./gradlew`).
- Mercurial 7.2 on the `PATH` for the tests that run the real `hg` program as a black box. Tests that need it are
  skipped when it is missing. The tests of the `topic` extension also need the `hg-evolve` extension and are skipped
  without it.

## Commands

```
./gradlew --no-daemon compileJava compileTestJava   # warnings are errors (-Xlint:all -Werror)
./gradlew --no-daemon test                          # unit and replay tests
./gradlew --no-daemon heavyTest                     # large inputs, -Xmx256m, JUnit tag "heavy"
./gradlew --no-daemon javadoc                       # public API only, doclint all,-missing, no warnings allowed
./gradlew --no-daemon jar                           # build/libs/hg4j-<version>.jar
```

- `test` runs in three groups that `gradlew test` starts together: `test` (two JVMs, split by class), `slowTest` (the
  slow replays) and `serialTest` (tests that must not run in parallel). `--tests '*RepoLockTest'` applies to all three.
  `-Ptest.forks=1` runs everything serially.
- `heavyMarginTest` (tag `heavyMargin`, `-Xmx128m`) runs after `heavyTest`. `measureTest` (tag `measure`) runs
  measurements and is not part of `test` or `heavyTest`.
- Always use `--no-daemon` so that no Gradle daemon is left behind.

## Recorded expected values

Behavior that must match Mercurial is checked against input and expected output recorded from the real `hg`:

- `vectors/` holds the data. The location can be changed with the system property `hg4j.vectors.dir`.
- `src/test/resources/hg-recordings/` holds recordings of differential tests. They are replayed by default.
  `HG4J_HG_LIVE=1` runs them against a real `hg` instead and records again (this needs a standard and a Rust build of
  `hg` 7.2 and takes several minutes).

## Artifacts

- `build/libs/hg4j-<version>.jar`: the classes of `src/main` and `META-INF` (`LICENSE`, `NOTICE`, `licenses/`).
- sources jar and Javadoc jar: made for publishing. The sources jar holds `src/main/java` only.
- Publishing is configured in `build.gradle.kts` (`mavenPublishing`) for Maven Central with an Apache License 2.0 POM.
  The order is: (1) `version` must not end in `-SNAPSHOT`, (2) run `./gradlew publishToMavenCentral`, which only uploads,
  (3) check the file list and the POM in the Central Portal and release by hand. Central cannot delete or change a
  released version. The signing key and the user token belong in `~/.gradle/gradle.properties`, never in the repository.
- Check the content of an artifact with `unzip -Z1 build/libs/*.jar | grep -v '\.class$'`.

## Running requirements

- `java.io.tmpdir` must be writable, have free space and must not be mounted `noexec`: zstd-jni unpacks its native
  library there. Otherwise an `UnsatisfiedLinkError` leaves the servlet. Use `-Djava.io.tmpdir=<directory>` to change it.
- The number of concurrent pushes is limited by the application or a front end. The permits of
  `HgLimits.maxConcurrentRequests` (default 32) do not count write requests, and each zstd decompression stream can
  keep up to 128 MiB of native memory, with no total limit.
- Everything under `io.github.search5.hg4j.internal` is not a supported API.

## Dependencies

| Dependency | Version | Use |
|---|---|---|
| `org.jspecify:jspecify` (api) | 1.0.0 | nullness annotations |
| `jakarta.servlet-api` (compile only) | 6.1.0 | the HTTP server; the container provides it |
| `bcpg-jdk18on`, `bcprov-jdk18on` | 1.87 | signatures (includes security fixes made after 1.85) |
| `sshd-core`, `sshd-common` | 2.20.1 | SSH client and server (Apache MINA SSHD); both modules must have the same version |
| `zstd-jni` | 1.6.0-1 | zstd compression (bundles libzstd 1.6.0), behind an interface |
| `org.tukaani:xz` | 1.12 | `txz` archives and `.xz` data (the JDK has no xz compressor) |

Test only (not on the compile or runtime class path of the product): JUnit 5.10.2, AssertJ 3.27.7, ByteBuddy 1.18.11,
Apache Tomcat Embed 11.0.25 and Eclipse Jetty 12.1.12 (tests on a real servlet container). The licenses of the
runtime dependencies are in [NOTICE](NOTICE).
