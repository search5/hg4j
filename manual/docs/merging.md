# Merge, squash and graft

The merge family creates changesets from two or more existing ones, without a working copy and without
running external merge tools. All input changesets are `NodeId` values: resolve user input first with
`hg.resolve()`.

| Command | Result changeset | Typical use |
|---|---|---|
| `hg.treeMerge()` | none: writes nothing | "can these two be merged, and which files conflict?" |
| `hg.merge()` | a merge changeset with two parents | merge a pull request |
| `hg.squash()` | one changeset with a single parent whose tree is the merge result | squash-merge |
| `hg.graft()` | one new changeset per source, replayed on a destination | rebase-style merge (graft replaces rebase) |

Content is merged as stored bytes: no content filters are applied, merge tool settings are not read, and no
external program is run.

## Asking "can this be merged?"

`TreeMergeCommand` writes nothing: no store, cache, lock file or hook. A conflict is **not** an exception.

```java
TreeMergeResult result = hg.treeMerge().setOurs(node).setTheirs(other).call();
if (result.conflicts().isEmpty()) {
    System.out.println(result.additions().size() + " files to add or change, "
            + result.deletions().size() + " to delete");
} else {
    for (ConflictedFile f : result.conflicts()) {
        System.out.println(f.path() + " " + f.kind());     // PATH, LARGE, DELETE, SYMLINK, BINARY or CONTENT
    }
}
```

`additions()` lists the files to add or change on top of "ours" (read the content through
`MergedFile.openContent()`), `deletions()` the files to remove, and `warnings()` things such as a file
renamed differently on both sides. If ours is an ancestor of theirs there is no conflict and the result holds
the whole difference; if theirs is an ancestor of (or equal to) ours the result is empty.

## Creating a merge changeset

```java
MergeOutcome outcome = hg.merge()
        .setP1(node)                       // the receiving side
        .setP2(other)                      // the side merged in
        .setUser(new HgUser("Ada <ada@example.org>"))
        .setMessage("Merge pull request #7")
        .call();
switch (outcome) {
    case MergeOutcome.Created c -> System.out.println("merged: " + c.node().toHex());
    case MergeOutcome.Conflicted c -> c.files().forEach(f -> System.out.println("conflict in " + f.path()));
    case MergeOutcome.NoChange n -> System.out.println("nothing to do");
}
```

`MergeOutcome` is a sealed type with three cases:

* `Created`: `node()`, `written()` (false in a dry run), `alreadyExisted()`, `bookmarkMoves()`, `published()`.
* `Conflicted`: `files()` lists **all** conflicting files. For a `CONTENT` conflict `openMarkedText()` returns
  the merged text with markers (by default the labels Mercurial 7.2 writes for the matching command: `<<<<<<< working copy` ... `>>>>>>> merge rev`
  for `merge`, `squash` and `treeMerge`, `<<<<<<< local` ... `>>>>>>> graft` for `graft`; change them with
  `setMarkerLabels`, where `null` means the default and an empty text means no label).
* `NoChange`: returned by squash only; merge never returns it (a merge whose result equals p1 still creates a
  changeset).

Rules worth knowing:

* p1 equal to p2 is always `ANCESTOR`. Without `setAllowAncestorMerge(true)`, p2 being an ancestor of p1 gives
  `ANCESTOR`, and p1 being an ancestor of p2 with the same branch name gives `NOTHING`. Enabling the option
  allows both (the `--no-ff` style merge). This option has no Mercurial counterpart.
* The branch of the result defaults to p1's branch; the name of either parent's branch is accepted, any other
  existing name is `BRANCH`.
* `setBase(node)` forces one merge base (otherwise the bases are chosen from the common ancestors). Pass the same
  value to a dry run.
* Two roots without a common ancestor can be merged. Closed heads are accepted as parents and the result never
  carries `close`.
* `setUnionHgsigs(true)` merges `.hgsigs` at the root as a union instead of reporting a content conflict.
* If the changeset to be created already exists (the same request again), it is not added twice and its node is
  returned; a later `rollback` does not undo the earlier request's changeset.

### Landing: bookmark and phase in the same transaction

`Landing` combines the result with a bookmark move and publication in one transaction:

```java
Landing landing = new Landing("main", new BookmarkExpectation.At(node), true, null);
MergeOutcome outcome = hg.merge().setP1(node).setP2(other)
        .setUser(new HgUser("Ada")).setMessage("Merge")
        .setLanding(landing)
        .call();
```

Arguments: the bookmark to move or create (`null` for none), its expectation (required when a bookmark is
given), `publish` (make the result and all its ancestors public) and the phase of the result (`null` follows
`phases.new-commit`; the "at least the phase of the parents" rule still holds). The expectation is checked
once *before* the merge is computed, also in a dry run, and again inside the lock; a difference gives
`HgRejectedException(CONCURRENT)`. When nothing results (conflict, rejection, no change) the landing is not
applied.

## Dry runs

`setDryRun(true)` runs the same code, returns the same result type and throws the same exceptions, but writes
nothing and takes no lock or hook. In a dry run `written()` is `false`. `node()` is the node that would be created when both `setUser` and `setMessage` were given (`setDate` is optional; without it
the current time is used, so the real run may produce a different node), and `null` when either is missing. A graft keeps
the source's user and message by default and always has a `node()`.

```java
MergeOutcome preview = hg.merge().setP1(node).setP2(other).setAllowAncestorMerge(true).setDryRun(true).call();
boolean mergeable = !(preview instanceof MergeOutcome.Conflicted);
```

`addExtra(key, bytes)` is available on merge, squash and graft as on a commit and follows the same rule: an empty key, `branch`, `close`, a key with `:`, NUL or a newline, or a value with a NUL byte fails with `EXTRA` ([Writing](writing.md#other-commit-inputs)). A graft also refuses the keys `source` and `intermediate-source` with `EXTRA`, because it writes them itself and later skip checks read them; merge, squash and commit accept them.

A dry run sees one consistent snapshot; a change between the dry run and the real run is caught by the
expectations of the landing. `TOO_LARGE` for a file is decided from its size before its content is read, so
a dry run reports it cheaply.

## Squash

`hg.squash()` takes the same inputs as `merge()` but creates a changeset with the single parent p1 whose tree
is the merge result. It can return `NoChange` when the resulting tree equals p1. The filelog revisions of p2
are not made parents, and copy records are kept only when Mercurial would leave them (an ancestor squash is the
exception and keeps them).

## Graft

`hg.graft()` re-applies source changesets one by one on top of a destination and is the replacement for
rebase. It creates the same nodes as `hg graft --to`. The sources stay in the repository: obsolescence
markers and source removal are not done.

```java
GraftOutcome outcome = hg.graft()
        .setDestination(node)
        .setSources(List.of(other))
        .setUser(new HgUser("Ada"))
        .call();
switch (outcome) {
    case GraftOutcome.Applied a -> a.steps().forEach(s -> System.out.println(s.source() + " -> " + s.result()));
    case GraftOutcome.Conflicted c -> System.out.println("blocked by " + c.blockedSource() + ", unprocessed " + c.unprocessed());
    case GraftOutcome.NoChange n -> System.out.println("all skipped: " + n.skipped());
}
```

* Sources are processed in the given order and each result becomes the destination of the next.
* Without an explicit base a source is **skipped** when it is a merge changeset, an ancestor of the destination
  or already grafted there. Skipped sources are listed in `skipped()`; if all are skipped the outcome is
  `NoChange`, not a rejection.
* It is **all or nothing**: if one source conflicts, everything created before is rolled back and later sources
  are not processed. `LFS_MISSING` and `RESOURCE` failures carry `blockedSource()` and `unprocessedSources()` on
  the exception.
* `setBase(node)` forces the base of a single source (several sources with a base give `CONFIG`; a base equal to the source gives
  `ANCESTOR`, as Mercurial refuses it with "merging with a working directory ancestor has no effect"). Skip checks are not done with an explicit base.
* By default the user, date and message of each source are kept; `setUser`, `setDate` and `setLogSourceNote`
  change that; `setSkipEmpty(true)` skips a source whose result would be empty instead of creating an empty changeset. New changesets take the destination's branch. Their extras are `source` (and
  `intermediate-source` when the source was itself grafted) plus the entries given with `addExtra`; the extras of the
  source are not copied. The entries go on every changeset the request creates, including empty ones, and a dry run
  computes the nodes with them.

## Notes

* **Secret changesets** are not accepted as input by default (`UNKNOWN` / `HIDDEN`, with a message that does not
  reveal them). Use a command made from `hg.includingSecret()`; naming the node does not count. The phase of the
  result still follows the normal rules, so a secret changeset is not published by itself.
* **Transaction.** One transaction covers the resulting changesets, bookmark moves and phase publication
  (signatures are excluded). Hook order: `prewlock`, `prelock`, `pretxnopen`, `pretxncommit` per changeset
  (once for a squash), `pretxnclose`, then close and `txnclose*`. Like Mercurial's in-memory merge,
  `precommit` and `commit` hooks are not run. A conflict, `NoChange` or an all-skipped graft runs no hooks.
* **Limits.** If the largest of the three inputs of a line merge exceeds `HgLimits.mergeFileMaxBytes` (128 MiB)
  or the one with most lines exceeds `mergeFileMaxLines` (8 Mi lines), the call fails with
  `HgLimitException(TOO_LARGE)`. Concurrent merges that exhaust the heap give `RESOURCE`. Raising these limits
  is outside what the library guarantees.
* **Errors.** Lookup (`UNKNOWN`, `HIDDEN`, `LFS_MISSING`, `CENSORED`), repository (`CONFIG`, `LOCKED`,
  `ABANDONED`, `ROLLBACK_INCOMPLETE`, `IO`), rejected (`USER`, `MESSAGE`, `DATE`, `EXTRA`, `BRANCH`,
  `CONCURRENT`, `BOOKMARK`, `HOOK`, `PATH`, `SYMLINK` and command-specific kinds), limit and cancellation.
  A `CONFIG` error can come from an ambiguous `merge.preferancestor` when there are several lowest common
  ancestors, which rejects the whole merge as Mercurial does. The repository is unchanged in every case.
* **Differences from Mercurial.** In some criss-cross shapes that depend on the node order, an earlier observation of Mercurial 7.2 aborted in the middle of
  the merge (`No such file or directory`); this library reports a conflict and leaves the repository unchanged. Merge tool
  configuration is not read.
