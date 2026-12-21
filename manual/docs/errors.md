# Errors

hg4j reports failures with a small hierarchy of exceptions. **The class is the unit your application handles
differently; the `kind()` is the detail.**

## Hierarchy

```
HgException (checked, sealed)
├── HgRepositoryException     cannot open or write: NOT_A_REPOSITORY, LOCKED, ABANDONED, CORRUPT, CONFIG, IO ...
├── HgLookupException         a name, node, path or object was not found: UNKNOWN, HIDDEN, AMBIGUOUS, LFS_MISSING ...
├── HgRejectedException       the request breaks a rule: CONCURRENT, BOOKMARK, HOOK, USER, TAGEXISTS, CONFLICT ...
├── HgLimitException          a limit was exceeded: TOO_LARGE, TOO_BIG, RESOURCE, LIMIT_EXCEEDED, BUSY
├── HgTransportException      a remote failed: TRANSPORT, REMOTE_NOT_FOUND, UNRELATED
│   ├── HgAuthException           AUTH
│   └── HgAddressRejectedException  ADDRESS_REJECTED
├── HgFormatException         received bytes are malformed: BAD_BUNDLE, PROTOCOL, BAD_FORMAT
└── HgCancelledException      CANCELLED, TIMEOUT

Unchecked, not below HgException:
  HgHookAbortException   thrown by your hook to reject a request (kind HOOK)
  HgCursorException      carries an HgException raised while reading a lazy cursor (not an unexpected error)
  HgInternalException    an unexpected internal error (kind INTERNAL)
```

Programming errors (a `null`, an out-of-range value, a missing required input, running a command twice) throw
`IllegalArgumentException` or `IllegalStateException` before the repository is touched.

```java
try {
    hg.commit().setParent(new ParentSpec.Bookmark("main")).setUser(new HgUser("Ada")).setMessage("Edit")
            .addChange(new FileChange.Delete("old.txt")).call();
} catch (HgRejectedException e) {
    switch (e.kind()) {
        case CONCURRENT -> System.out.println("someone else changed it; reload");
        case HOOK -> System.out.println("blocked: " + e.getMessage());
        case MISSING -> System.out.println("no such file");
        default -> throw e;
    }
} catch (HgLookupException e) {
    System.out.println("not found: " + e.kind());
} catch (HgException e) {
    System.out.println("failed: " + e.kind());       // repository, limit, transport, cancelled ...
}
```

## What is guaranteed

* **The repository is unchanged** on every rejection of kind lookup, rejected, limit, cancelled and format, and
  on `HgRepositoryException(CORRUPT)` from a read. An interruption in the middle of a write is handled by the
  transaction rollback.
* **The message is safe to show to users.** `getMessage()` contains no server path, password, or the description,
  path or user of a secret changeset. A repository is named only by the display name you gave. A configuration
  syntax error reads `config error at <file name only>:<line>: <line text>`.
* **The cause may contain paths.** Do not show `getCause()` text to users; the library does not copy it into its
  own message.
* **Conflicts and skipped items are not exceptions.** A merge conflict, a skipped graft source, an LFS object that
  could not be fetched or a verify problem is reported in the result object.
* **`HgInternalException`** means an unexpected internal failure (kind `INTERNAL`): a programming error, such as a
  `RuntimeException` out of internal code, that is neither an input/output error nor one of the library's classified
  failures. The command wrote nothing to the repository and left no lock or temporary file. It is an unchecked exception
  and **not** a `HgException`, so `catch (HgException e)` does not catch it: let it propagate and map it to a server error
  (HTTP 500), and keep the cause for your logs (`getCause()`; it may contain paths, so do not show it). A real
  `IOException` is still `HgRepositoryException(IO)`. Every command that can fail this way, reads and writes, exchange and
  merge commands alike, uses the same rule.
* Exceptions are immutable and thread safe; serialization compatibility is not promised.

## Error kinds

Names follow Mercurial's rejection wording. New kinds are only appended; when one rule fits two kinds, a fixed
priority order makes the kind stable.

### HgRepositoryException

| Kind | Meaning |
|---|---|
| `NOT_A_REPOSITORY` | `.hg` is missing, or empty or half-created (neither `requires` nor `00changelog.i` exists) |
| `UNSUPPORTED_REQUIREMENT` | unsupported requirement (pending formats included), or a share-safe marker that does not match the source; the message lists requirement names only |
| `ALREADY_EXISTS` | the target `.hg` of init, or a non-empty target of fork |
| `LOCKED` | the lock was not obtained within the lock wait; `lockState()` returns the owner seen (`null` when none was readable) |
| `ABANDONED` | a previous write was abandoned, so writes are refused (reads are not blocked); fix with [recover](maintenance.md#recover) |
| `ROLLBACK_INCOMPLETE` | a marker exists and writes are refused, or the rollback of an aborted transaction itself failed and a `journal` remains (the write carries the original failure as the cause; use `recover`) |
| `CORRUPT` | corrupt stored data (`requires`, a revlog, a changeset, ...). A read guarantees it changed nothing; in the middle of a cursor it is carried by `HgCursorException` |
| `CONFIG` | a configuration value error, an invalid `largefiles.patterns` or `.hgeol` pattern met by a commit, or a syntax error in `.hglfs` |
| `IO` | an input or output failure, including a target that is a file, missing permission and an exception from your `OutputStream`; the cause is attached |

### HgLookupException

| Kind | Meaning |
|---|---|
| `UNKNOWN` | a name, node, number or path was not found. In the default scope a secret changeset gives this. A path that cannot open a filelog (a `..` component, absolute, NUL; `.` components and repeated or trailing `/` are removed first) is treated like a missing path |
| `HIDDEN` | the changeset is hidden (obsolete, or archived or internal) and the handle's scope does not include hidden changesets; a handle made by `includingSecretAndHidden()` never gives it, and write commands give it for a hidden target in every scope |
| `AMBIGUOUS` | a prefix matches more than one changeset |
| `NOT_A_FILE`, `NOT_A_FOLDER` | the path is not a file / not a folder |
| `LFS_MISSING` | an LFS object is missing; `missingObjects()` lists path, oid and size |
| `CENSORED` | the revision was censored. Raised unless `censor.policy` is exactly `ignore` (then a censored revision reads as empty); any other value, such as `warn`, behaves as the default `abort` without an error |
| `TAGMISSING` | the tag to remove does not exist |
| `TIMEOUT` | on read queries: the deadline set with `setTimeout` passed (see below) |
| `CANCELLED` | on read queries: the progress monitor cancelled or the thread was interrupted (see below) |

### HgRejectedException

| Kind | Meaning |
|---|---|
| `CONCURRENT` | the expected parent or bookmark target differs from the actual one |
| `BOOKMARK` | a bookmark rule was violated |
| `HOOK` | a hook rejected the request |
| `USER`, `MESSAGE`, `DATE`, `EXTRA`, `BRANCH` | bad user text, description, date, extra entry, branch name. `EXTRA`: an empty key, the keys `branch` and `close`, a key with `:`, NUL or a newline, or a value with a NUL byte (`addExtra` of commit, merge, squash and graft). A graft also refuses the keys `source` and `intermediate-source` |
| `CLOSEHEAD` | rejection related to a closed head |
| `NOCHANGE` | nothing changed (also: no rollback information) |
| `TAGNAME`, `TAGEXISTS`, `TAGHEAD` | bad tag name; the tag already exists; the tag target is not a head |
| `NULL` | the zero node was given as a target |
| `SECRET` | a secret rule was violated (a secret target, or a less hidden commit) |
| `PATH`, `SYMLINK`, `MISSING` | a dangerous or invalid path; a symlink rule; a file named by the input does not exist |
| `CONFLICT` | content conflict in the input |
| `ANCESTOR` | a merge was refused because of an ancestor relation |
| `NOTHING`, `EMPTY` | there is nothing to do; an empty result or input |
| `SIGNATURE` | signature error |
| `UNSUPPORTED_OPTION` | an unsupported option or combination (including a pending format) |
| `USAGE` | wrong use: rejected format name, bad pattern, a disabled rollback, `BundleCommand.setObsolescence(true)` while the evolution exchange is off, or markers requested for a bundle1 specification, ... |
| `FILTER` | a content filter threw an exception |
| `NOMERGE` | the changeset is not a merge, but its second parent was asked for (for example `diff` with `setParentIndex(2)`) |

### HgLimitException

| Kind | Meaning |
|---|---|
| `TOO_LARGE` | a file whose size is known only by reading it exceeded its limit |
| `TOO_BIG` | a commit input limit was exceeded |
| `RESOURCE` | a resource limit (for example of diff, or `maxSuccessorResults` and `maxSuccessorVisits` in a successor or predecessor lookup; the message names the limit and its value, never counts or nodes). A list command, a merge or a receive that cannot fit in the heap also ends with this kind instead of `OutOfMemoryError` |
| `LIMIT_EXCEEDED` | an input limit (bytes or count) from `HgLimits` was exceeded, for example `maxObsMarkerBytes` or `maxObsMarkerRecords` while receiving markers, or `maxTopicEntries` in a topic answer |
| `BUSY` | a concurrent request permit was not obtained in time (the server answers `503` or `abort: server busy`; no exception of this kind is created today) |

### Transport, format and cancellation

| Kind | Class | Meaning |
|---|---|---|
| `TRANSPORT` | `HgTransportException` | a failed connection or read |
| `REMOTE_NOT_FOUND` | `HgTransportException` | the remote repository was not found |
| `UNRELATED` | `HgTransportException` | no common ancestor (use `setForce`) |
| `AUTH` | `HgAuthException` | authentication required or failed |
| `ADDRESS_REJECTED` | `HgAddressRejectedException` | the address policy rejected the address; no connection was attempted |
| `BAD_BUNDLE` | `HgFormatException` | a bundle format error |
| `PROTOCOL` | `HgFormatException` | a wire protocol error |
| `BAD_FORMAT` | `HgFormatException` | a format error in other received bytes (corruption of data already stored is `CORRUPT`); accepted by the mapping, not raised today |
| `CANCELLED` | `HgCancelledException` | the application cancelled (`isCancelled()` or thread interrupt) |
| `TIMEOUT` | `HgCancelledException` | the deadline passed |
| `INTERNAL` | `HgInternalException` | an unexpected internal error |

## Deadlines and cancellation

Two mechanisms stop a command early:

* **Deadline.** `setTimeout(Duration)` counts from the start of the call. When it passes the command stops with
  kind `TIMEOUT`.
* **Cancellation.** `HgProgressMonitor.isCancelled()` returning `true`, or a thread interrupt, stops it with kind
  `CANCELLED`.

For long-running commands and writes (`CancellableCommand`: pull, bundle, unbundle, fork, fetchObjects, verify, archive,
cloneBundles, the merge family, write commands and `annotate`) both end with `HgCancelledException`, **after the
transaction was rolled back**. Both are also observed while the command waits for the repository lock, blocks in a
read, or downloads LFS objects.

The read queries behave differently, because their cursors are lazy (see [Reading](reading.md#deadlines)): a deadline
that passes inside `call()` throws `HgLookupException` of kind `TIMEOUT` with no partial result, and a deadline that
passes while you iterate a cursor throws `HgCursorException` whose `kind()` is `TIMEOUT` (items already delivered stay
valid). A thread interrupt gives `CANCELLED`. The `HgErrorKind` documentation lists `TIMEOUT` under
`HgCancelledException`; for read queries catch `HgLookupException` (or `HgCursorException`) and test `kind()`.

```java
try {
    hg.pull().setSource(url).setTimeout(Duration.ofMinutes(5)).setProgressMonitor(monitor).call();
} catch (HgCancelledException e) {
    System.out.println(e.kind() == HgErrorKind.TIMEOUT ? "timed out" : "cancelled");   // nothing was applied
}
```

The lock wait is separate from the command deadline: if only the lock wait limit passes the result is
`HgRepositoryException(LOCKED)`; if the command's deadline passes while waiting it is `HgCancelledException(TIMEOUT)`.
See [Configuration](configuration.md#lock-waits-and-uitimeout).

## Handling cursors

```java
try (HgCursor<Changeset> log = hg.log().setStart(node).call()) {
    for (Changeset c : log) { /* ... */ }
} catch (HgCursorException e) {
    HgException original = e.failure();       // corruption, a missing LFS object, a deadline ...
    System.out.println(e.kind());             // same as original.kind()
}
```

A failure known *before* the first item (an unknown revision, not a folder) is thrown by `call()` as a checked
exception instead. After an `HgCursorException` the cursor can only be closed. `HgCursorException` carries only the library's own
failures; an unexpected programming error in the middle of a cursor is not wrapped and leaves as `HgInternalException`
(see above), and the cursor is then closed too.

## Notes

* Map exception classes and kinds, not message text, to your own behavior; messages are safe to show to users.
* `HgRepositoryException(LOCKED)` carries a `LockState` (lock kind, owner host, pid, whether it is stale) for every command that
  waits for a lock; it is `null` when the lock file was empty or unreadable at the timeout, so check for `null` before use. It is for the operator, not for users, and can be passed to `breakLock().setExpected(...)`.
* `HgHookAbortException`, `HgInternalException` and `HgCursorException` are `RuntimeException`s, so a `catch (HgException e)` does not
  catch them. A rejected request surfaces from `call()` as `HgRejectedException(HOOK)`, never as
  `HgHookAbortException`.
