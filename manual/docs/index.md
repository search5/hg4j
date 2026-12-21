# hg4j overview

hg4j is a Java 21 library that reads, writes and serves [Mercurial](https://www.mercurial-scm.org/)
repositories **inside your own server process**. It is written for applications that host repositories,
for example a web application with a pull-request workflow. It does not start a `hg` process: the
repository files on disk are read and written by the library itself, and the result is compatible with
Mercurial 7.2.

```java
try (Hg hg = Hg.open(Path.of("/srv/repos/team/project"))) {
    NodeId tip = hg.tip().call();
    System.out.println(tip.toHex());
}
```

## What you can do with it

| Area | What hg4j offers | Page |
|---|---|---|
| Read | log, range, ancestry, file content, manifests, folder trees, status, diff, annotate, tags, branches, bookmarks, copy sources, signatures | [Reading](reading.md) |
| Write without a working copy | commit, tag, sign, bookmarks, phases, configuration | [Writing](writing.md) |
| Merge | merge changeset, squash, graft (a replacement for rebase), a "can these be merged" test, dry runs | [Merging](merging.md) |
| Exchange | pull from http, https or ssh, bundles, unbundle, fork, LFS and largefile objects, clone bundles | [Exchange](exchange.md) |
| Repair | verify, recover, rollback, break a stale lock, rebuild the fncache, warm the branch cache | [Maintenance](maintenance.md) |
| Serve | an HTTP servlet and an SSH (stdio) server that speak the Mercurial wire protocol, so that a stock `hg` client can clone, pull and push; optional exchange of obsolescence markers, topic list commands for the `topic` extension, and policies for pushes that publish changesets | [Serving](serving.md) |

## What hg4j is not

* **It is not a Mercurial client for pushing elsewhere.** There is no command that pushes to another
  server (a server receives pushes; see [Serving](serving.md)).
* **It has no working copy.** A commit is made from a parent changeset plus a list of file changes, not
  from files on disk. There is no `update`, `add`, `status` of a working directory, or `.hg/dirstate`
  handling.
* **It does not run external programs on your behalf.** `ui.ssh`, merge tools, `gpg`, and the
  `clone-bundles` upload and delete commands are not run; the application supplies callbacks instead
  (`Signer`, `CloneBundlePublisher`, `CredentialsProvider`). The one exception is shell hooks
  configured in `[hooks]`, see [Hooks and events](hooks.md).
* **It does not start interactive prompts.** Credentials come from the application.
* **It is not a general Mercurial extension host.** Only the features listed in
  [Supported repositories](#supported-repositories) work.

## Supported repositories

* **Requirements.** Repositories whose `requires` file names a feature that hg4j does not support are
  refused at open time with `HgRepositoryException` of kind `UNSUPPORTED_REQUIREMENT`.
  Repositories created by hg4j use the same defaults as current Mercurial: `store`, `fncache`,
  `dotencode`, `generaldelta`, `sparserevlog`, `share-safe` and zstd revlog compression (see
  [`RepositoryFormat`](configuration.md#repository-format) for every switch).
* **Not supported** (`RepositoryFormat` has no field for them and they appear as unsupported when
  detected): treemanifest, revlog v2, changelog v2, copies side data, the archived phase, fileindex v1,
  narrow clones, revlog compression `none`, and automatic format upgrades. There is no `upgrade`
  command.
* **Large files.** Both LFS (the `lfs` extension) and largefiles are understood; see
  [Exchange](exchange.md#lfs-and-largefile-objects).
* **Phases and secret changesets.** `public`, `draft` and `secret` are supported and drive what a
  handle can see; see [Core concepts](concepts.md#phases-and-scopes).

## Requirements

* Java 21 or newer.
* The `java.io.tmpdir` directory must be writable, have free space and allow execution (not mounted
  `noexec`): the zstd-jni dependency unpacks a native library there.
* `jakarta.servlet-api` 6.1 on the class path **only** if you use `HgHttpServer`; it is a compile-only
  dependency of the library.

## How to read this manual

1. [Getting started](getting-started.md) shows the dependency, opening a repository and a complete
   program. Read its *Conventions* section first: it explains the variables that code fragments in the
   other pages assume.
2. [Core concepts](concepts.md) explains the types that every page uses.
3. Pick the task pages you need. Every page ends with a *Notes* section that lists defaults, limits
   and special behavior taken from the API documentation.
4. [Errors](errors.md), [Concurrency and resource use](operations.md) and the
   [Security model](security.md) are worth reading before you deploy.

!!! note "Supported surface"
    Only the packages below `io.github.search5.hg4j` that do **not** contain `internal` in their name are
    supported API. Classes in `internal` packages are visible in the jar but may change or disappear in
    any release.
