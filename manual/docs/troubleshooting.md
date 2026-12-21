# Troubleshooting and FAQ

Each entry gives the symptom, the cause and what to do. Error kinds are described in [Errors](errors.md).

## Opening and writing

**`HgRepositoryException(NOT_A_REPOSITORY)` on a directory that looks right.**
: `.hg` is missing, or it is half-created (neither `requires` nor `00changelog.i` exists). Open the directory that
  contains `.hg`, not `.hg` itself.

**`HgRepositoryException(LOCKED)` on a write.**
: Another writer holds the repository lock for longer than `min(ui.timeout, lockTimeout)` (default 600 s).
  `lockState()` shows host and pid for operators. If the owner is dead, use
  [`breakLock`](maintenance.md) after checking; the library never breaks a lock itself.

**Every write fails with `ABANDONED` or `ROLLBACK_INCOMPLETE`.**
: A previous write was interrupted. Reads keep working. Run [`recover`](maintenance.md#recover) once; if it
  reports that nothing was left, check the lock state.

**`HgRejectedException(CONCURRENT)`.**
: The expected parent or bookmark target changed between your read and your write. Reload and decide again.

**`HgRejectedException(HOOK)` with no useful message.**
: A hook returned `false` or threw something other than `HgHookAbortException`. Throw `HgHookAbortException` with a
  reason that is safe to show if the client should see one ([Hooks](hooks.md#rejecting)).

**`IllegalStateException` on a command.**
: A command runs once, and setters are refused after the run. Create a new command for each call.

**`IllegalArgumentException: a start changeset is required` from `log()`.**
: `log()` needs `setStart`; pass the result of `tip()` for the newest changeset.

## Reading

**A changeset exists but `UNKNOWN` is returned.**
: It is secret and your handle has the default scope. Only code you write can ask for
  `hg.includingSecret()`; a node or revision text never changes the scope. See [Core concepts](concepts.md).

**`resolve().setName("1:5")` or `setName("x~2")` gives `UNKNOWN`.**
: Revset expressions are not accepted. The text is looked up as a name.

**Iterating a cursor throws `HgCursorException`.**
: A failure (corruption, a missing LFS object, a deadline) happened after the first item. `e.failure()` has the
  original exception; the cursor can only be closed.

**`cat()` fails with `TOO_LARGE`.**
: The `byte[]` convenience form refuses content above `catInMemoryMaxBytes` (64 MiB by default). Use `copyTo` or
  `openStream`.

## Serving

**A normal user's push is answered `401`.**
: The server does not know who the user is. Pass `remoteUser(...)`; without it the server asks the request's
  `getRemoteUser()`, which is empty when your container does not authenticate. Do not use `allowAnonymousPush(true)`
  to work around it.

**Requests get `400`.**
: The `cmd` is unknown, duplicated or percent-encoded, or an LFS path carries a `cmd`.

**`503` with `Retry-After: 1`.**
: Either no request permit was free within `requestGateWait`, or the server refused a request because heap was short.
  Retry after the delay; consider raising the permits or the heap ([Concurrency](operations.md)).

**A large `hg clone` or `pull` fails with an HTTP header error.**
: A big `getbundle` argument arrives as many `X-HgArg-N` headers. Raise the container's request header size and count.

**An `hg push` with `remote: abort` lines.**
: A hook rejected it; the text after `abort:` is the hook's reason.

## Resources

**`OutOfMemoryError` or `HgLimitException(RESOURCE)` on a huge repository.**
: The heap lower bound grows with the number of revisions. See the [memory section](operations.md#memory).

**The JVM dies at start under `ulimit -v`.**
: Set `MALLOC_ARENA_MAX=2` and an explicit `-Xmx`.

**`HgRepositoryException` of kind `IO` ("the zstd native library could not be loaded") on the first compression or decompression.**
: `java.io.tmpdir` is not writable, is full or is mounted `noexec`; zstd-jni extracts a native library there. Set another directory with `-DZstdTempFolder=<dir>`, or load a prepared library with `-DZstdNativePath=<file>`.

**The first request after a restart is slow.**
: The first branch map of a repository with no cache has to be computed. Call
  [`warmBranchCache()`](maintenance.md#warming-the-branch-cache) after writes or at deployment.

## FAQ

**Can I check out a working copy?** No. hg4j has no working copy; see [Differences](differences.md).

**Can I push to another server?** No. hg4j receives pushes (server side) and pulls from remotes.

**Does it need Mercurial installed?** No. It runs no external program; only shell hooks from `[hooks]` use `/bin/sh`.

**Is it safe to share one `Hg` between threads?** No. Share the environment, open one `Hg` per job
([thread-safety rules](operations.md#thread-safety-rules)).

**How do I see what was ignored in a configuration file?** Register an `eventListener` on the environment and look for
`WARNING` events ([Hooks and events](hooks.md#events)).
