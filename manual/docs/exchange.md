# Pull, bundles and fork

These commands move changesets between repositories. All of them apply what they receive in **one
transaction**: after a failure, rejection, disconnect or cancellation the repository equals its state before the
call. The remote is never trusted: received data is verified and a mismatch cancels everything with
`HgFormatException`.

!!! note "No push client"
    hg4j receives pushes (see [Serving](serving.md)) but has no command that pushes to another server. To
    move changesets out of a repository, make a bundle.

## Pull

`hg.pull()` fetches changesets from a remote and applies them. Nothing is written to the remote and no working
copy is created.

```java
PullResult result = hg.pull()
        .setSource("https://hg.example.org/team/project")
        .setCredentials(Credentials.password("ada", "secret".toCharArray()))
        .setTimeout(Duration.ofMinutes(10))
        .call();
System.out.println(result.newNodes().size() + " new changesets");
```

The source is an `http(s)://` or `ssh://[user@]host[:port]/path` address, or a local path or `file:` address
that the environment's [`AddressPolicy`](security.md#remote-addresses) allows. A `#fragment` selects a branch,
tag, changeset or bookmark like `setRevisions`. `path://` aliases are not resolved and are rejected, and so are
http addresses with a query or control characters.

| Setter | Effect |
|---|---|
| `setRevisions`, `setBranches`, `setBookmarks` | pull only these (like `-r`, `-b`, `-B`) |
| `setNewAsSecret(true)` | newly arriving changesets are secret from the start; existing phases do not change and remote bookmarks are not applied |
| `setBookmark(name, node, force)` | place a local bookmark in the same transaction |
| `setFetchObjects(false)` | do not fetch LFS and largefile objects (default `true`) |
| `setUseCloneBundles(false)` | do not use clone bundles (default `true`) |
| `setStream(true)` | stream clone; only for a trusted remote, and used only if there is no revision selection, the pull is not secret, no bookmark is placed, the target is not a share and is empty, and the remote advertises a stream (otherwise a normal pull is done) |
| `setForce(true)` | allow unrelated repositories |
| `setVerifyReceived(false)` | skip recomputing each revision's hash; trusted sources only |
| `setMaxReceiveBytes(n)` | cap the bytes received (default: `HgLimits.receiveMaxBytes`, no limit) |
| `setLfsUrl`, `setLfsUrlFromSource` | where to fetch LFS objects from |

`PullResult` reports `newNodes()`, `bookmarkMoves()`, `phaseChanges()`, `skippedBookmarks()` (a remote bookmark
with a bad name or value is skipped alone), `unfetchedObjects()` and `usedCloneBundle()`.

Data is first received completely into a temporary file; only then is the lock taken and the data applied. While
receiving, pushes and reads of the same repository do not wait. A successful pull leaves an undo record and one
`rollback` undoes all of it, bookmarks included. A pull with nothing to receive succeeds with an empty `newNodes()` (Mercurial's `no changes found`); it can still list `phaseChanges()` when the remote's phases lowered those of changesets you already have.

### Credentials

Credentials come from, in this order: `user[:password]@` in the address, what the application gave
(`setCredentials` or `setCredentialsProvider`), then the `[auth]` configuration. The library never prompts and
never writes a password into the repository, logs, errors or results. After a redirect to another origin the
credentials are not sent again.

```java
CredentialsProvider provider = address -> address.host().equals("hg.example.org")
        ? Credentials.password("ada", "secret".toCharArray()) : null;
hg.pull().setSource("https://hg.example.org/team/project").setCredentialsProvider(provider).call();
```

A provider is called only when authentication is needed; returning `null` ends the command with
`HgAuthException`.

### Phases and bookmarks

From a **publishing** server received changesets become public (a local draft or secret changeset that also
exists on the remote becomes public). From a non-publishing server the remote's phases are followed, but local
phases only move toward lower values. Bookmarks are created or moved as in Mercurial's pull, and a diverged one
creates `X@n`. Names excluded by the environment's `bookmarkExclusion` are never created, moved or deleted.
Secret and hidden changesets of the remote do not arrive. Obsolescence markers are exchanged only when the evolution
exchange is on (see below).

## Bundles: moving changesets without a server

`hg.bundle()` writes a bundle file (or stream) and does not write the repository. `hg.unbundle()` applies one
bundle in one transaction. Together they carry a pull request between a fork and its upstream.

```java
BundleResult bundled = hg.bundle()
        .setSpec(BundleSpec.parse("none-v3"))
        .setRevisions(List.of(new RevisionSelector.Node(node)))
        .setDestination(upstream)                    // everything the upstream already has is left out
        .setOutput(Path.of("/tmp/pr-7.hg"))
        .call();
if (bundled.written()) {
    UnbundleResult applied = upstream.includingSecret().unbundle()
            .setSource(Path.of("/tmp/pr-7.hg"))
            .setNewAsSecret(true)
            .setBookmark("pr/7", node, true)
            .call();
    System.out.println(applied.newNodes() + " " + applied.unfetchedObjects());
}
```

(`upstream` is a second open `Hg` handle.)

* The bundle holds the ancestors (inclusive) of the selection minus the ancestors (inclusive) of the base. `BundleResult.changesetCount()`
  counts those ancestors too: selecting only revision 2 of a linear history 0, 1, 2 gives 3. With a
  destination, the base is what the destination already has; only its visible range is considered.
* `setSpec` defaults to `bzip2-v2` (`bzip2-v1` for a repository without generaldelta). Use `none-v3` when LFS is
  involved (LFS needs version 3). `streamv2` bundles carry the whole file set and accept only `setAll`.
* With nothing to bundle, no file is created and `written()` is `false`.
* The bundle is streamed into a temporary file in the same directory and renamed; on failure the partial file is
  removed.
* `unbundle` takes a file or a stream (`setSource`; the caller closes a stream). Truncated input fails with
  `BAD_BUNDLE` and nothing is applied.
* New changesets from a bundle without phase information are draft (secret if a parent is secret). A bundle
  never changes the phase of an existing changeset and cannot release secret changesets. With
  `setNewAsSecret(true)` all new changesets are secret.
* The `bookmarks` part of the file is only checked for form; no bookmark is created or moved by it (the
  number of ignored entries is reported). Place bookmarks you need with `setBookmark`, which is part of the same
  transaction and may use names excluded from exchange.

!!! warning "Stream bundles"
    A stream bundle lays down revlog files unchanged and only into an empty repository. The revision
    verification of a normal pull does not happen, so use it only for files from a trusted source. Making a stream
    bundle (and serving a stream clone) holds each store file by a hard link made under the repository lock, so the
    store must be on a file system that supports hard links; there is no fallback that copies the files.

## Evolution exchange (obsolescence markers)

Off by default. `OpenOptions.defaults().evolutionExchange(true)` turns it on for a repository handle, and
`setEvolutionExchange(true|false)` on `PullCommand`, `UnbundleCommand` and `BundleCommand` overrides it for one call.

```java
try (Hg hg = Hg.open(Path.of("/srv/repos/team/project"), OpenOptions.defaults().evolutionExchange(true))) {
    PullResult result = hg.pull().setSource("https://hg.example.org/team/project").call();
    System.out.println(result.obsMarkers().newMarkers() + " new markers, "
            + result.obsMarkers().obsoletedChangesets() + " changesets became obsolete");
}
```

* `pull` asks for markers (`obsmarkers=1`, `bundlecaps` `obsmarkers=V0,V1`), appends the new ones in the transaction of the
  changesets and reports `PullResult.obsMarkers()`: `newMarkers` (duplicates are not counted) and `obsoletedChangesets`.
  The same `HgLimits` limits (`maxObsMarkerBytes`, `maxObsMarkerRecords`) and format checks as on the server apply, and a
  breach is an `HgLimitException` or `HgFormatException` with nothing changed. There is no policy callback.
  The hook variable `HG_NEW_OBSMARKERS` is set for `pretxnclose` and `txnclose`.
* `unbundle` applies the `obsmarkers` parts of a file the same way (`UnbundleResult.obsMarkers()`). With the switch off, a
  mandatory part is refused and an advisory one is dropped.
* `bundle` carries markers only when asked: `setObsolescence(true)` or `obsolescence=yes` in the specification (either one is
  enough). The markers go in a mandatory `OBSMARKERS` part, version 1, and only markers that concern the bundled changesets
  and no secret, archived or internal changeset. With the switch off `setObsolescence(true)` is refused with `HgRejectedException`, and an `obsolescence=` attribute in a given specification is accepted and the file is made without markers.
  Stream bundles of a repository with markers stay refused.

```java
BundleResult withMarkers = hg.bundle()
        .setSpec(BundleSpec.parse("none-v2"))
        .setObsolescence(true)                       // needs the evolution exchange to be on
        .setOutput(Path.of("/tmp/with-markers.hg"))
        .call();
```

## Fork

`hg.fork()` clones the repository **inside the server** without a working copy: only the changesets visible in the
source are copied, hard-linked when nothing is invisible.

```java
ForkResult fork = hg.fork().setDestination(Path.of("/srv/repos/ada/project")).setDestinationName("ada/project").call();
System.out.println(fork.changesetCount() + " changesets, hard linked: " + fork.hardLinked());
```

* The target must not exist or must be an empty directory (`ALREADY_EXISTS` otherwise). After a failure nothing
  is left in it; deleting the folder after a failed fork is the application's job.
* Secret and hidden changesets, the manifest and file revisions that belong only to them, and bookmarks that point
  at them appear in no file of the target.
* The source's `.hg/hgrc` is **not** copied (hooks, `paths`, extensions); write the settings you want with
  `configure()`. A `share` source becomes an independent repository.
* For a publishing source all target changesets become public; otherwise phases are kept. All visible bookmarks are
  copied except names excluded from exchange.
* The target is one point-in-time state even if pushes hit the source meanwhile. If the source has a leftover
  transaction or rollback marker the call is rejected with `ABANDONED`.

## LFS and largefile objects

Both LFS and largefiles are supported. Objects live outside the revlogs (`RepositoryInfo.lfsObjectsDir()`,
`largefilesDir()`). Pull fetches them by default; if it cannot, the pull still commits the changesets and the
result lists what is missing (`unfetchedObjects()`). `unbundle` never fetches objects; it adds the `lfs` and
`largefiles` requirements and lists the missing ones.

```java
List<LfsFile> files = hg.lfsFiles().setRevision(node).setMode(LfsMode.ALL).setCheckObjects(true).call();
for (LfsFile f : files) System.out.println(f.path() + " " + f.size() + " " + f.objectState());
```

`lfsFiles` reads only pointers; with `setCheckObjects(true)` each entry reports `PRESENT` or `MISSING` for the object
file in this repository (no hash is recomputed and user caches are not consulted). `LfsMode.CHANGED_BY` (the default)
lists the files a changeset changed, which is what a pull request would move; `ALL` lists the whole manifest.

`fetchObjects()` fetches only the missing objects:

```java
FetchObjectsResult fetched = hg.fetchObjects()
        .setSourceRepository(forkHandle)             // a local source: objects are hard-linked
        .setChangesets(List.of(node))
        .call();
System.out.println(fetched.unfetchedObjects().size() + " still missing");
```

A remote source is given with `setSource(url)` (the LFS batch API over HTTP(S), and the largefile wire commands over HTTP(S) and SSH; an SSH source has
no object transfer, so give `setLfsUrl`). Every object is stored only after its SHA-256 (LFS) or SHA-1 (largefile)
and size are verified. A failure of one object does not cancel the job; it is listed with a reason. With
`setListOnly(true)` nothing is fetched and no connection is made: the missing objects are listed with the reason
`NO_SOURCE`.

An LFS object that is needed but absent gives `HgLookupException` of kind `LFS_MISSING`;
`missingObjects()` lists path, oid and size.

## Clone bundles

`hg.cloneBundles()` runs a clone-bundle check now (Mercurial's `admin::clone-bundles-refresh`): it generates
bundles, maintains the manifest and calls your `CloneBundlePublisher`. The library never runs the
`upload-command` or `delete-command` settings; you register the callback on the environment:

```java
CloneBundlePublisher publisher = CloneBundlePublisher.of(
        published -> System.out.println("upload " + published),
        withdrawn -> System.out.println("delete " + withdrawn));
HgEnvironment env = HgEnvironment.builder().cloneBundlePublisher(publisher).build();
```

Bundles are made only if the format list (`clone-bundles.auto-generate.formats`, or `ServerFeatures`) is not
empty. Valid names are `gzip-v2`, `zstd-v2`, `none-v2` and `bzip2-v2`. Only visible changesets are bundled. A bundle
is listed only after the callback succeeds, and `clone-bundles.url-template` is then required; an empty value is refused with
`USAGE`, as an absent one is, before any bundle is built. Without a callback,
or with `serve-inline=true`, bundles are only served inline. If a check of the same repository is already running
the call skips with `ALREADY_RUNNING`.

## Clone bundles in a pull

A pull into an empty repository without a revision selection looks for a clone bundle unless
`setUseCloneBundles(false)` or the setting `ui.clonebundles=false` is used. Only the first usable manifest entry is
tried. An entry is usable if its URL is a lower-case `http://` or `https://` URL or an inline `peer-bundle-cache://`
entry, its `BUNDLESPEC` is supported, its `REQUIREDRAM` fits the physical memory, and its `DIGEST` is well formed
(a comma-separated list of `name:hex` that includes `sha256` or `sha512`). If the download cannot start, the pull fails
with `TRANSPORT`, unless `ui.clonebundlefallback` is true, in which case a normal pull follows. A download whose
`DIGEST` does not match fails with `BAD_BUNDLE` and never falls back.

## Notes

* **Limits.** Responses collected in memory are bounded by `HgLimits.remoteResponseBufferMaxBytes` (64 MiB).
  Total bytes received can be capped with `setMaxReceiveBytes` or `HgLimits.receiveMaxBytes`; exceeding it is
  `HgLimitException(LIMIT_EXCEEDED)`. One counter covers response bodies, a clone bundle download and LFS and largefile
  object downloads, including those on a separate connection. Connect and read timeouts default to 30 and 60 seconds, and the deadline of
  a whole remote operation to 24 hours (`remoteTimeout`).
* **Cancellation.** Observed while blocked in a read and while fetching LFS objects, and by unbundle while receiving
  and applying, but not after the change has been committed.
* **Hooks.** Pull runs hooks with `HG_SOURCE=pull`; unbundle with `HG_SOURCE=unbundle` and
  `HG_URL=bundle:<display name>`. With no new changeset, the `changegroup` and `incoming` hooks are skipped.
  `fork` runs the *source* repository's `prelock` and `preoutgoing` hooks and the target has none.
* **Errors.** Pull can throw `HgAuthException`, `HgAddressRejectedException`, `HgTransportException`
  (`TRANSPORT`, `REMOTE_NOT_FOUND`, `UNRELATED`), `HgLookupException`, `HgFormatException`, `HgRejectedException`,
  `HgRepositoryException`, `HgLimitException` and `HgCancelledException`; the repository is unchanged on all of them.
* **SSH.** Only the built-in SSH client is used; `ui.ssh` is not read. Host keys are verified (there is no way to
  turn verification off); see [Security](security.md#remote-addresses).
* **Sources for pull requests.** Secret changesets of a fork must not reach another fork: `fork` and bundles built
  from a default handle leave them out.

## Bundles and the hidden scope

A bundle made from a hidden-scope handle (`bundle().setAll(true)`) contains the hidden changesets too (all 33 revisions
of the test repository against 21 for the secret scope and 19 for the default one). **Warning:** unless the
bundle carries the obsolescence markers, whoever applies it sees every changeset as visible, because the receiving
repository has no marker that hides them. Mitigation: `setObsolescence(true)` (needs the evolution switch) puts the markers in the
file. A selection whose ancestor is not shown by the scope is refused with `USAGE`. `fork`, `pull`, `unbundle` and
`cloneBundles` are not affected by the scope of the handle: they use the served set only, and `fetchObjects` takes only a
default-scope source repository.
