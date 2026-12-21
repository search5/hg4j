# Configuration

hg4j has two layers of configuration:

* **The environment** (`HgEnvironment`) is set by your application in code. It holds the clock, limits, hooks,
  address policy, callbacks and configuration overrides. A repository's own `hgrc` can never change it.
* **Repository and user settings** (`hgrc` files) are read like Mercurial reads them and exposed read-only through
  `hg.config()`.

## HgEnvironment

Create one environment at application start and pass it to every `Hg.open` / `Hg.init`. It is immutable and
thread safe (only the request permit counters and the callback executor inside are synchronized).

```java
HgEnvironment env = HgEnvironment.builder()
        .clock(Clock.systemUTC())
        .limits(HgLimits.builder().lockTimeout(Duration.ofSeconds(30)).build())
        .hooks(hooks)
        .eventListener(event -> System.out.println(event.kind() + " " + event.message()))
        .bookmarkExclusion(name -> name.startsWith("pr/"))
        .addressPolicy(AddressPolicy.builder().deny("10.0.0.0/8").build())
        .build();
```

| Builder method | Meaning and default |
|---|---|
| `clock(Clock)` | time source for new changesets without an explicit date and for signature validity. Default `Clock.systemDefaultZone()` (JVM time zone, including daylight saving). Tests can pass `Clock.fixed(...)` |
| `limits(HgLimits)` | size and time limits; see the [table](#limits) |
| `hooks(HgHooks)` | application hooks; see [Hooks and events](hooks.md) |
| `eventListener(HgEventListener)` | receives `HgEvent`s; without one, warnings go only to `System.Logger` |
| `bookmarkExclusion(Predicate<String>)` | names excluded from exchange. Must answer the same for the same name within one request; if it throws, the request fails and nothing is written; it may be called twice for a diverged name `X@n` and its base `X` |
| `addressPolicy(AddressPolicy)` | which remote addresses may be contacted; see [Security](security.md#remote-addresses) |
| `cloneBundlePublisher(CloneBundlePublisher)` | publish and withdraw clone bundles; without it bundles are only served inline |
| `callbackExecutor(Executor)` | runs the on-change clone-bundle check separately from writes. Default: a virtual-thread executor |
| `hgExecutableForHooks(Path)` | the path given to shell hooks in the `HG` variable; `null` uses `hg` found on `PATH`, and the variable is not set if there is none |
| `configOverride(section, name, value)` | one value that beats every configuration file |
| `environmentVariables(Map)` | replaces (does not add to) the process environment as seen by configuration reading, for example `HGRCPATH` |
| `strictNodemap(boolean)` | when `true`, a read that meets a corrupt nodemap fails with `HgRepositoryException(CORRUPT)`; default `false`. A code setting, not an `hgrc` key |

The builder may be built several times; each result is independent. There is no facility to run external programs;
the only exception is a shell hook from `[hooks]` (which receives the `HG` variable).

## Settings files

`hg.config()` is a read-only view valid while the `Hg` handle is open:

```java
HgConfig config = hg.config();
String user = config.get("ui", "username");                       // null if not set
boolean flag = config.getBoolean("lfs", "disableusercache", false);
long seconds = config.getLong("ui", "timeout", 600);
long bytes = config.getByteSize("lfs", "maxsize", 0);
List<String> engines = config.getList("server", "compressionengines");
Set<String> sections = config.sections();
```

A value that cannot be read as the requested type throws `HgRepositoryException` of kind `CONFIG`. Keys that name
external commands (`ui.ssh`, `upload-command`) are never acted on. The view is not filtered, so it still returns the
text configured for such a key; opening a repository where one is set emits a `WARNING` event.

### Where values come from

Later sources win:

1. The global files: the files listed in `HGRCPATH` if you supply that variable (an empty value means no files),
   otherwise on Unix `/etc/mercurial/hgrc`, `/etc/mercurial/hgrc.d`, `~/.hgrc` and `$XDG_CONFIG_HOME/hg/hgrc`. Use
   `environmentVariables(Map.of("HGRCPATH", ...))` to isolate the library from the machine's own configuration.
2. The repository's `.hg/hgrc` (and `.hg/hgrc-not-shared`; for a share-safe share also the source's `hgrc`).
3. `HgEnvironment.configOverride(...)` values, which beat every file.

A repository's `hgrc` cannot change anything the application set in code (limits, hooks, address policy).

### Trust

A settings file in the repository whose owner is neither the process user nor listed in `[trusted] users` (or
whose group is not in `[trusted] groups`) is **ignored as a whole**, and a `WARNING` event without paths is emitted
(`kind=untrusted-config`, not emitted if `ui.report_untrusted=false`). The trust lists come from the global files
and overrides, not from the repository file being judged. See [Security](security.md#configuration-files).

### Writing settings

`hg.configure()` writes `.hg/hgrc` atomically (readers see the old or new content, never half a file; comments and
other lines are preserved). It does not take the repository write lock, accepts no deadline and cannot change the
repository format.

```java
ConfigureResult result = hg.configure()
        .setServerFeatures(ServerFeatures.builder().publishing(false).lfs(true).build())
        .setValue("web", "allow-read", "*")
        .unsetValue("ui", "foo")
        .call();
System.out.println(result.changedKeys());
```

Writing an identical value is not a change; if nothing changes the file is not rewritten. `ServerFeatures` entries
that are `null` are not written (an existing key is left as it is). The command takes no lock, so two concurrent edits of the same file can lose a change. Keys the library ignores on reading (`ui.ssh`, the
clone-bundles `upload-command` and `delete-command`, `[encode]`, `[decode]`, `[merge-tools]`, `[pager]`, `ui.merge`, `ui.editor`, `ui.pager`, `ui.formatted`) cannot be set: `setValue` fails with
`HgRejectedException(USAGE)`.

`ServerFeatures` maps to these keys: `streamClone` (`server.uncompressed`), `streamCloneAllowSecret`
(`server.uncompressedallowsecret`), `preferStream` (`server.preferuncompressed`), `disableFullBundle`
(`server.disablefullbundle`), `cloneBundles` (`extensions.clonebundles`), `cloneBundleAutoGenerateFormats`
(`clone-bundles.auto-generate.formats`), `lfs` (`extensions.lfs`), `lfsTrack` (`lfs.track`),
`largefiles` (`extensions.largefiles`), `largefilesMinSizeMiB`, `largefilesPatterns`, `publishing`
(`phases.publish`), `concurrentPushMode` (`server.concurrent-push-mode`: `CHECK_RELATED` by default or `STRICT`),
`bundle1` and `bundle1GeneralDelta`, `compressionEngines`, `zlibLevel`, `zstdLevel` and `revlogZstdLevel`.
`ServerFeatures.Builder.build()` throws `IllegalArgumentException` for a value outside its range (`zlibLevel` -1 to 9,
`zstdLevel` at most 22, `revlogZstdLevel` 0 to 22, `largefilesMinSizeMiB` not negative). A wrong value that someone put
into the `hgrc` by hand fails a request only when that compression is actually used.
`Hg.init()` itself does not create an `hgrc`; `InitCommand.setInitialConfiguration` writes the same features right
after creation.

## Repository format

`Hg.init()` builds the format from the effective `format.*` settings (a wrong value such as
`format.usestore=maybe` gives `HgRepositoryException(CONFIG)`; a key that would create an unsupported format gives
`HgRejectedException(UNSUPPORTED_OPTION)`; both happen before anything is created). To choose explicitly:

```java
RepositoryFormat format = RepositoryFormat.builder()
        .generaldelta(true)
        .revlogCompression(RevlogCompression.ZSTD)
        .build();
Hg created = Hg.init().setDirectory(dir).setFormat(format).call();
```

| Option | Key | Default |
|---|---|---|
| `useStore` | `format.usestore` | `true` |
| `useFncache` | `format.usefncache` | `true` |
| `dotencode` | `format.dotencode` | `true` |
| `generaldelta` | `format.usegeneraldelta` | `true` |
| `sparseRevlog` | `format.sparse-revlog` | `true` |
| `revlogCompression` | `format.revlog-compression` | `ZSTD` |
| `nodemap` | `format.use-persistent-nodemap` | `OFF` |
| `dirstateV2` | `format.use-dirstate-v2` | `false` |
| `dirstateTrackedHint` | `format.use-dirstate-tracked-hint` | `false` |
| `shareSafe` | `format.use-share-safe` | `true` |
| `bookmarksInStore` | `format.bookmarks-in-store` | `false` |
| `deltaInfoFlags` | `format.use-delta-info-flags` | `false` |
| `internalPhase` | `format.use-internal-phase` | `false` |

When the format is built from `format.*` settings (no `setFormat`), turning `store` off also removes `fncache`, `dotencode`, `share-safe` and `bookmarks-in-store`; without `fncache` there is no `dotencode`;
turning `generaldelta` off also removes `sparserevlog`. An explicit `RepositoryFormat` is not adjusted; an incompatible combination is rejected with `UNSUPPORTED_OPTION` by
`InitCommand.call()`, not by `build()`. `OptionCatalog.all()` lists every format and server option as data (id,
Mercurial key, type, allowed values, default, `SUPPORTED` / `UNSUPPORTED` / `FIXED`), which is enough to build a
"new repository" form.

## Limits

`HgLimits` is an immutable value. `HgLimits.builder()` starts from the defaults below; `build()` throws
`IllegalArgumentException` for a zero or negative value (except `lockTimeout`, which allows `0`). A setter taking
`null` removes the setting (for the nullable limits). Exceeding an input limit raises `HgLimitException` with the
kind shown; failing to get a request permit is answered `503` (HTTP) or refused (SSH); no exception is thrown to the application.

| Limit | Default | Effect |
|---|---|---|
| `lfsBatchBodyMaxBytes` | 32 MiB | largest LFS batch request body |
| `uploadObjectMaxBytes` | 8 GiB (`null` = none) | largest LFS object `PUT` and `putlfile` upload; larger is answered `413` |
| `remoteResponseBufferMaxBytes` | 64 MiB | largest remote response collected in memory |
| `receiveMaxBytes` | none | total bytes received from a remote, counted once per pull over response bodies, a clone bundle and LFS and largefile objects (also on a separate connection); `PullCommand.setMaxReceiveBytes` overrides per command; `LIMIT_EXCEEDED` |
| `connectTimeout` | 30 s | connect timeout for remote connections |
| `readTimeout` | 60 s | read timeout for remote connections |
| `remoteTimeout` | 24 h (`null` = none) | default deadline of one whole remote operation, used only when the command has no `setTimeout` |
| `pushBodyMaxBytes` | none | largest push body |
| `maxObsMarkerBytes` | 64 MiB | total payload of the `obsmarkers` parts of one request (evolution exchange); duplicates count |
| `maxObsMarkerRecords` | 1,000,000 | markers one request may read, stored ones included |
| `maxTopicEntries` | 100,000 | heads plus lines in one answer of the topic commands |
| `maxSuccessorResults` | 10,000 | most items one `successors()` or `predecessors()` call may return (markers, immediate and transitive changesets, members of the final sets; marker successors and parents up to ten times this); `setLimit` lowers it per call; `HgLimitException` `RESOURCE`, no partial result |
| `maxSuccessorVisits` | 1,000,000 | most nodes one such call may visit, hidden and missing ones included, even when the answer is empty; `HgLimitException` `RESOURCE` |
| `inflatedMaxBytes` | 32 GiB (`null` = none) | largest push body after decompression; rejected the moment the decompressed bytes exceed it, exactly the value is allowed; push receiving only |
| `revisionMaxBytes` | none | largest total of the delta pieces of one revision in a received changegroup |
| `partHeaderMaxBytes` | 512 KiB | largest bundle part header |
| `streamParamMaxBytes` | 64 KiB | largest bundle stream parameter block |
| `fileNameChunkMaxBytes` | 64 KiB | largest file name chunk in a bundle |
| `memoryPartMaxBytes` | 16 MiB | largest bundle part payload collected in memory; exceeding it rejects the bundle (`LIMIT_EXCEEDED`); exactly the value is allowed |
| `memoryPartsTotalMaxBytes` | 64 MiB | largest total of parts collected in memory |
| `partCountMax` | 100,000 | largest number of parts in one bundle (unknown and interleaved parts count); exceeding it rejects the bundle (`LIMIT_EXCEEDED`) |
| `hgtagsLineMaxBytes` | 1 MiB | longest `.hgtags` line; when reading a longer line is skipped, when creating a tag it is `TAGNAME` |
| `mergeFileMaxBytes` | 128 MiB | largest of the three inputs of a line merge (`TOO_LARGE`) |
| `mergeFileMaxLines` | 8,388,608 | most lines among the three inputs of a line merge (`TOO_LARGE`); only positive values |
| `requestArgumentMaxBytes` | 32 MiB | largest total of request arguments |
| `sshArgumentCountMax` | 100,000 | largest number of SSH arguments |
| `lockTimeout` | none (follow `ui.timeout`) | how long to wait for the repository lock; see below |
| `batchResponseMaxBytes` | 32 MiB | largest total size of a `batch` reply; exceeding it makes the server treat that request as failed, with no exception for the application |
| `lfsBatchVerifyMaxBytes` | none | sum of object bytes hashed for one LFS batch request; an object over it gets its own `error` (code 429) while the response stays 200 |
| `catInMemoryMaxBytes` | 64 MiB | largest content returned by `byte[]` convenience methods (`TOO_LARGE`) |
| `annotateFileMaxBytes` | 32 MiB | largest file annotate reads (`RESOURCE`) |
| `annotateFileMaxLines` | 1,250,000 | most lines annotate reads (`RESOURCE`) |
| `maxConcurrentRequests` | 32 | read requests a server object handles at once |
| `maxConcurrentWriteRequests` | 16 | applying write requests at once (`unbundle`, `pushkey`, a `batch` with writes), including those waiting for the lock |
| `maxConcurrentUploadRequests` | 64 | object uploads at once (`putlfile`, LFS `PUT`) |
| `maxConcurrentAnonymousRequests` | 8 | the share of each of the three limits above that anonymous requests may use; a share larger than a pool is cut to the pool size. Pool sizes and the share must be positive (`build()` throws `IllegalArgumentException` otherwise) |
| `requestGateWait` | 2 s | how long a request waits for a permit; then HTTP `503` with `Retry-After: 1` or an SSH refusal |

Diff limits are not here: they belong to the diff command (`DiffLimits`, see [Reading](reading.md#changes-between-changesets)).
The connect timeout, read timeout and the concurrent request counts are starting points to tune by measurement.
Raising the merge limits is outside what the library guarantees.

### Lock waits and `ui.timeout`

A write waits for the repository lock for `min(ui.timeout, lockTimeout)`, so an application can only *shorten* the
wait. `ui.timeout` defaults to 600 seconds; `lockTimeout` defaults to `null` (follow only the configuration). `0`
means do not wait. Waiting forever is possible only with a negative `ui.timeout` in the configuration. When the wait
passes, the write throws `HgRepositoryException` of kind `LOCKED` (its `lockState()` is the owner seen, or `null` when none was readable); if the
command's own deadline (`setTimeout`) passes first the result is `HgCancelledException` of kind `TIMEOUT`.
`ui.timeout.warn` seconds after starting to wait, a `WARNING` event with the lock kind is emitted, and a
`got lock after N seconds` event when it is obtained.

## Notes

* **Environment variables.** The JVM cannot change its own environment, so environment variables for configuration
  are given as a map and *replace* the process environment.
* **Builders.** The `HgLimits` builder is mutable and not thread safe; each `build()` result is independent.
* **No `hgrc` can raise a limit.** Limits, hooks (other than `[hooks]` entries), address policy and callbacks are
  code settings.
