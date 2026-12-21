# Concurrency and resource use

This page collects what you need to size and run an application that embeds hg4j: which objects may be shared
between threads, what is locked when, and how much memory and disk to plan for.

## Thread-safety rules

| Object | Rule |
|---|---|
| `HgEnvironment`, `HgLimits`, `HgHooks`, `OpenOptions`, `AddressPolicy`, `HgServerPolicy`, `NodeId`, `RepoPath`, `RevisionSelector`, result records | immutable, thread safe. Share one environment for the whole application |
| `Hg` handle | **one request, one job**: confined to one thread at a time, never used concurrently. For concurrent reads, every thread calls `Hg.open` itself |
| sibling handle from `includingSecret()` or `includingSecretAndHidden()` | shares the open resources of its parent; used on the same thread as the parent; closing it releases nothing |
| command objects | confined to the thread that created them and usable only while their `Hg` is open; they run once |
| `HgCursor` | not thread safe; use it only on the creating thread while the `Hg` is open; always close it |
| `HgHttpServer`, `HgSshServer` | after `build()` several threads may call `service` / `handle` concurrently (one object when installed as a servlet) |
| callbacks you supply (`HgEventListener`, `AddressChecker`, `HgProgressMonitor.isCancelled`, `bookmarkExclusion`) | may be called from several threads at once; keep them fast and thread safe |

A hook's `repository()` handle is a read-only view valid only while the hook runs and only on the hook's thread.

After opening, reads are consistent with the files at that moment. To see what other processes (or other handles) wrote
since, reopen. A cursor holds no repository lock and its results do not become inconsistent when someone writes.

## Locking

* **Reads** take no repository lock and never write into the repository directory.
* **Writes** take the working-directory lock (`wlock`) and then the store lock for the transaction; a local `phase` change takes only the store lock. `LockState.kind()` tells which one was seen. While waiting, the command observes its deadline and
  cancellation. The wait is `min(ui.timeout, HgLimits.lockTimeout)`, default 600 seconds; when it passes the call
  fails with `LOCKED` ([Configuration](configuration.md#lock-waits-and-uitimeout)).
* **The lock is not held** while calling your signing facility (`Signer`) or publish callback (a content filter of a commit runs while the commit
  holds the locks), and not
  while a `pull` is receiving data (data goes to a temporary file first, then the lock is taken for applying). A slow
  upload to the server likewise does not block other pushes, because the body is received completely before the lock.
* **`configure()`** edits `.hg/hgrc` atomically without the write lock.
* A lock records its owner (host and pid). A crash can leave a stale lock or a leftover
  transaction; see [Maintenance](maintenance.md#what-a-crash-leaves-behind). The library never breaks a lock on its
  own.
* A share repository uses the source's store lock.

## Permits for server requests

Inside the environment the server limits how many requests run at once (see the [limits table](configuration.md#limits)):

* reads: `maxConcurrentRequests` (32); anonymous requests may use `maxConcurrentAnonymousRequests` (8) of each class;
* applying writes (`unbundle`, `pushkey`, a `batch` with writes): `maxConcurrentWriteRequests` (16), counting requests
  that wait for the repository lock;
* object uploads (`putlfile`, LFS `PUT`): `maxConcurrentUploadRequests` (64).

A request that cannot get a permit within `requestGateWait` (2 s) is answered `503` with `Retry-After: 1` over HTTP and
refused over SSH. Write and upload permits are taken after authorization and before the body is read. The memory
per admitted request has an upper bound, so total memory is bounded in proportion to the number of permits. The
number of concurrent pushes is otherwise **your** responsibility (or your front end's): the read permit does not count
writes.

## Memory

hg4j streams large data (file content, bundles, LFS objects, archives, `copyTo`) and does not collect whole
responses or bundles on the heap. The heap does depend on the repository and on the operation:

* **Heap lower bound grows with the revision count.** The open changelog and manifest keep an index of about 60 bytes
  per revision per revlog, and it does not grow while a command runs. As measured by the maintainers on a
  1,000,000-revision repository, that was about 66 MB for the changelog right after opening and about 129 MB after
  the manifest had been read. Pull, bundle and server clone of such a repository needed a heap of about 700 MB or more;
  600 MB and below ended in out-of-memory. Plan the heap from the largest repository you serve, not from the average.
* **Diff** holds one file at a time: roughly 5 to 8 times the text size in heap (for example about 100 MB for a
  16 MB file of 400,000 lines). A file that does not fit is reported for that file as `RESOURCE`.
* **Merge** loads the file lists of both sides, the base and the result as per-file objects; heap grows with the number of
  files and the size and line count of the biggest file being merged. The defaults (128 MiB and 8 Mi lines) cap the
  largest file; raising them is outside what the library guarantees.
* **List-shaped commands, merges and receives** that cannot fit in the heap end with `HgLimitException(RESOURCE)` instead
  of `OutOfMemoryError`. Applications should tell it apart by the kind.
* **Off-heap.** While zstd-compressed input is decompressed, each stream may keep up to 128 MiB of off-heap memory (the
  window size limit), so for write requests the bound per request is the memory part total
  (`memoryPartsTotalMaxBytes`, 64 MiB) plus up to 128 MiB off-heap. There is no agreed upper bound for the sum over all
  concurrent pushes: limit concurrent pushes in your application.
* **Cat and commit.** `cat().call()` refuses more than `catInMemoryMaxBytes` (64 MiB); `copyTo` and `openStream` use heap
  independent of file size. Commit content is a stream supplier and never loaded whole (a 384 MiB file can be committed
  with a 256 MiB heap).

### `MALLOC_ARENA_MAX` and virtual memory limits

Under an address-space limit (`ulimit -v`, `RLIMIT_AS`) glibc reserves virtual memory for every thread arena and the
JVM can occasionally die with a native allocation failure. This is JVM and glibc behavior, not library code. In such
environments set `MALLOC_ARENA_MAX=2`, give an explicit `-Xmx`, and consider a smaller `-XX:CompressedClassSpaceSize`.
In the maintainers' test with `ulimit -v 4000000` (16 cores), a JVM without `-Xmx` or with `-Xmx2g` failed to start without `MALLOC_ARENA_MAX=2`; `-Xmx1g` started, but a long-running pull could still die when the malloc of a JIT thread failed. More cores make this worse.
A very large `-Xmx` also lets the JVM use more resident memory than the working set needs; size containers
accordingly.

## Disk and temporary files

* `java.io.tmpdir` must be writable, have free space and allow execution (not `noexec`): zstd-jni extracts its native
  library there. If it cannot be loaded, or the directory is full, the operation fails with `HgRepositoryException` of kind `IO` (cause: `the zstd native library could not be loaded`), and a repository that uses zstd cannot be read or written until it is fixed; operations that do not touch zstd data, such as `log`, still work. Choose another directory with
  `-Djava.io.tmpdir=<dir>` or `-DZstdTempFolder=<dir>` (zstd-jni only).
* **Pushes and pulls** receive their data completely into a temporary file first (an `unbundle` stream goes to a
  temporary file on the repository's file system), so plan free space for the largest expected body.
* **A very large file revision.** When a received file revision does not fit the heap budget, applying it keeps the base
  text and the new text as two temporary files. For a 384 MiB file the maintainers measured up to about 1.45 GB of
  temporary and rollback data at the peak for the second revision, and zero afterwards. The same repository is written
  by one request at a time, and the server-wide peak is bounded by the received bodies of the concurrent write permits
  (16 by default) plus the largest texts of each concurrent apply on different repositories.
* **Bundles** are streamed into a temporary file in the destination directory and renamed. `archive` uses no temporary
  file.
* On a full disk the write fails with `IO`, the repository stays unchanged and no temporary file remains.

## Sizing checklist

| Question | Where to look |
|---|---|
| How many revisions does the biggest repository have? | heap lower bound above; test with your data |
| How many concurrent pushes do you allow? | `maxConcurrentWriteRequests`, front end |
| How big is the biggest file you accept? | `inflatedMaxBytes` (32 GiB default), `revisionMaxBytes`, `uploadObjectMaxBytes` (8 GiB) |
| Is the first request after start-up too slow? | [`warmBranchCache()`](maintenance.md#warming-the-branch-cache); the first JVM request is also slower than later ones, so send one request yourself after starting |
| Is `/tmp` big and executable enough? | `-Djava.io.tmpdir` |
| Are you in a container with `ulimit -v`? | `MALLOC_ARENA_MAX=2` |

## Notes

* **Defaults need tuning.** The connect and read timeouts and the concurrent request counts are starting points,
  not fixed target values; tune them by measurement.
* **One request, one handle.** Server objects open the repository anew for each request; creating a server per request
  is cheap.
* **Branch cache.** `.hg/cache/hg4j-branchcache` is created by the first write or by `warmBranchCache()`; reads never
  create it.
