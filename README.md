# hg4j

hg4j is a Java 21 library that reads, writes, serves and exchanges [Mercurial](https://www.mercurial-scm.org/)
repositories **inside your own server process**, without running the `hg` program. It is written for applications
that host repositories, for example a web application with a pull-request workflow. The repositories it writes are
compatible with Mercurial 7.2.

```java
try (Hg hg = Hg.open(Path.of("/srv/repos/team/project"))) {
    NodeId tip = hg.tip().call();
    System.out.println(tip.toHex());
}
```

## Features

| Area | What hg4j offers |
|---|---|
| Read | log, ancestry, file content, manifests, folder trees, status, diff, annotate, tags, branches, bookmarks, signatures |
| Write without a working copy | commit, tag, sign, bookmarks, phases, configuration |
| Merge | merge changeset, squash, graft, a "can these be merged" test, dry runs |
| Exchange | pull over http, https and ssh, bundles, fork, LFS and largefile objects, clone bundles |
| Repair | verify, recover, rollback, break a stale lock, rebuild the fncache |
| Serve | an HTTP servlet and an SSH (stdio) server that speak the Mercurial wire protocol, so that a stock `hg` client can clone, pull and push |

See the [user manual](manual/docs/index.md) for the full list, what hg4j is not, and the differences from Mercurial.

## Getting started

The coordinates are `io.github.search5.hg4j:hg4j`.

```kotlin
dependencies {
    implementation("io.github.search5.hg4j:hg4j:1.2.0")
}
```

hg4j needs Java 21. `jakarta.servlet-api` 6.1 is compile-only: add it yourself if you use the HTTP server.
Classes under `io.github.search5.hg4j.internal` are not a supported API.

## Documentation

* [User manual](manual/docs/index.md): getting started, concepts, reading, writing, merging, exchange, serving,
  configuration, hooks, errors, security model, and [upgrading from 1.1.x](manual/docs/upgrading.md).
  Build it with MkDocs; see [manual/README.md](manual/README.md).
* API reference: `./gradlew javadoc`.
* Building and testing: [BUILD.md](BUILD.md).
* Changes: [CHANGELOG.md](CHANGELOG.md). Reporting a vulnerability: [SECURITY.md](SECURITY.md).
  Contributing: [CONTRIBUTING.md](CONTRIBUTING.md).

## How it was written

hg4j 1.2 was written again from the beginning. Implementation teams did not read the source code of Mercurial or
of earlier hg4j versions. They worked from written specifications of the behavior and from recorded output of the
real `hg` program run as a black box. The maintainer keeps a record of what each team read.

## License

hg4j is licensed under the Apache License, Version 2.0. The full text is in the [LICENSE](LICENSE) file. The
[NOTICE](NOTICE) file lists the third-party components that hg4j needs at run time and their licenses.
