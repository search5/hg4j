# Maintenance and recovery

These commands are for operators and for application start-up and shutdown code. In normal operation you do not
need them, except possibly `warmBranchCache()`.

| Command | Purpose | Writes? |
|---|---|---|
| `hg.health()` | report locks, a leftover transaction and a rollback marker | no |
| `hg.verify()` | check the repository and report problems | no |
| `hg.recover()` | roll back a leftover transaction | yes |
| `hg.rollback()` | undo the last transaction (discouraged, as in Mercurial) | yes |
| `hg.breakLock()` | break a stale lock if it still matches what the operator saw | yes |
| `hg.clearRollbackMarker()` | remove a leftover rollback marker if it still matches | yes |
| `hg.rebuildFncache()` | rebuild the `fncache` from history | yes |
| `hg.warmBranchCache()` | create or refresh the branch cache file | yes |

## What a crash leaves behind

The library **never repairs automatically**. If a process died in the middle of a write, the next write is
refused (`ABANDONED` for a leftover transaction, `ROLLBACK_INCOMPLETE` for a half-finished rollback). Reads are
not blocked. An operator inspects the state and then decides:

```java
RepositoryHealth health = hg.health().call();
System.out.println("locks: " + health.locks());
System.out.println("interrupted transaction: " + health.interrupted() + " " + health.interruptedName());
System.out.println("rollback marker: " + health.rollbackMarker());
```

`health()` is read-only: it does not break stale locks, leave a marker or take a lock. After a container
restart the host or pid namespace may have changed, so a lock owned by a process that no longer exists cannot be
recognized as stale by the library. The operator breaks it explicitly, passing the observed value back so that
the command acts only if nothing changed in between:

```java
for (LockState lock : hg.health().call().locks()) {
    System.out.println(lock.kind() + " " + lock.ownerHost() + " " + lock.ownerPid() + " stale=" + lock.stale());
}
LockState observed = hg.health().call().locks().get(0);
hg.breakLock().setExpected(observed).call();
```

If the current lock differs from the expected one (owner changed, or the lock is already gone) nothing is broken
and `HgRejectedException` of kind `CONCURRENT` is thrown. `LockState` contains host and pid, so keep it for
operators and do not show it to users (the `LOCKED` exception message states only the kind; its
`lockState()` carries the owner seen at the timeout, or is `null` when none was readable).

## Recover

```java
RecoverResult recovered = hg.recover().call();
if (recovered.recovered()) {
    System.out.println("rolled back the leftover transaction");
}
```

`recover()` takes the repository lock and rolls back a leftover transaction (`journal`). If there is none it does
nothing (`recovered()` is `false`) and leaves an interrupted-rollback marker alone; on success it removes the marker
too. The rollback always runs to the end, so this is not a cancellable command. Errors: `LOCKED`, `CORRUPT` (a
`journal` that cannot be rolled back), `ROLLBACK_INCOMPLETE`, `IO`.

If you repaired the repository with Mercurial itself and only the marker remains, clear it:
`hg.clearRollbackMarker().setExpected(health.rollbackMarker()).call()`. Without an expected value the call throws
`HgRejectedException` of kind `USAGE` (also for `breakLock`); a marker that differs or is absent gives `CONCURRENT`. The library
writes no log or event for either command, so record them in your application.

## Rollback

```java
RollbackResult preview = hg.rollback().setDryRun(true).call();
System.out.println("would undo " + preview.transactionName() + ", applied=" + preview.applied());
```

Every server write leaves a correct undo record, so one rollback undoes a whole request. Only one step can be
undone. Rollback is discouraged, exactly as in Mercurial. The record is first converted into a leftover transaction
and then applied, so a crash in the middle can be finished with `recover`. With nothing to undo the call is
rejected with `NOCHANGE` (also in a dry run), after the lock hooks have run.

## Verify

```java
VerifyReport report = hg.verify().setMaxKeptProblems(100).call();
System.out.println(report.ok() + " " + report.changesets() + " changesets, " + report.errorCount() + " errors");
for (VerifyProblem p : report.problems()) {
    System.out.println(p.severity() + " " + p.target() + " " + p.description());
}
```

`verify()` is read-only and covers the changelog, the manifest, cross-checks between them, filelogs, the fncache,
LFS objects (never fetched; a missing object is an error), censored revisions and optionally largefiles
(`setCheckLargefiles(true)` equals `--large --lfa --lfc`). Damage is reported in the `VerifyReport` rather than as
an exception, and the remaining checks continue. A corrupt nodemap is a warning. Only when the check cannot start
does it throw (`LOCKED`, `CONFIG`, `CORRUPT`, `IO`, or `HgCancelledException`).

* It holds the store lock; if another process holds it, it waits for the lock wait and then fails with `LOCKED`.
  `setLockless(true)` checks without the lock, only up to the changelog as it was at the start, so writes are not
  blocked meanwhile. With a stale lock the check runs without the lock, adds a warning and sets
  `report.lockless()`.
* It is a `CancellableCommand`; progress goes to the `HgProgressMonitor`.
* Heap use is proportional to the number of revisions and files. At most `setMaxKeptProblems` items are kept,
  counts stay exact, and `problemsTruncated()` says whether items were dropped.

## Rebuilding the fncache

```java
RebuildFncacheResult r = hg.rebuildFncache().call();
System.out.println(r.added() + " added, " + r.removed() + " removed");
```

Call it when `verify()` warns about files missing from the fncache (a stream clone does not send a file whose line
is missing). Missing lines are added; lines of files that do not exist and blank lines are removed. If nothing
must change nothing is written; if the repository has no `fncache` requirement nothing is done. A leftover
transaction is rejected with `ABANDONED`.

## Warming the branch cache

```java
BranchCacheWarmResult warmed = hg.warmBranchCache().call();
System.out.println(warmed.state());       // CREATED, UPDATED, UNCHANGED or UNAVAILABLE
```

The first branchmap or heads request on a repository that never had the cache file
`.hg/cache/hg4j-branchcache` (or after a change written directly by Mercurial) computes over the whole changelog.
The maintainers measured about 0.7 s for 300,000 revisions and 1.5 s for 1,000,000. Call the command once before
you start serving, or right after publishing a repository. It writes inside the repository lock, atomically, and
writes nothing if a matching file exists. Queries and server read requests never create the file and do not warm
it automatically. It is cancellable but has no hooks.

## Notes

* **Hooks.** `rebuildFncache` runs lock hooks and, only when something changes, transaction hooks
  (operation `REBUILD_FNCACHE`). `recover` and `rollback` have their own `RECOVER` and `ROLLBACK` operation kinds.
  `warmBranchCache` has no hooks, events or operation kind.
* **Rollback and bookmarks.** `RollbackResult` and `RecoverResult` report whether bookmarks were not rolled back and
  under which name they were preserved.
* **Local filesystems.** Use a local filesystem for repositories. Cleanup of temporary files on filesystems that
  cannot lock files has not been verified.
* **Share repositories** lock the source's store; the branch cache of a share is written in the share's own
  `.hg/cache`.
* **Cancellation vs. repair.** Cancelling `verify`, `rebuildFncache` or `warmBranchCache` changes nothing; cancelling
  `recover` or `rollback` is not possible once started.
