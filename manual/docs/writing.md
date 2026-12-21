# Commits, tags, bookmarks and phases

Write commands change the repository. Each one is **one transaction**: it takes the repository lock, writes,
and either commits completely or leaves nothing behind (an undo record is kept for `rollback`). Every write
command accepts a deadline, a progress monitor and per-request hooks (see
[Concepts](concepts.md#cancellablecommand-and-hgprogressmonitor) and [Hooks and events](hooks.md)).

There is no working copy. You describe the new changeset: its **parent**, the **file changes** relative to
that parent, the author, a message and optionally a bookmark to move.

## Committing

```java
CommitResult result = hg.commit()
        .setParent(new ParentSpec.Bookmark("main"))
        .setBookmark("main", new BookmarkExpectation.At(seen))
        .setUser(new HgUser("Ada <ada@example.org>"))
        .setMessage("Update the docs")
        .addChange(new FileChange.Put("docs/index.md", FileContent.of(bytes), null))
        .addChange(new FileChange.Delete("docs/old.md"))
        .addChange(new FileChange.Rename("a.txt", "b.txt", null, null))
        .call();
NodeId created = result.node();
```

(`seen` is the node the user was looking at when they started editing; `bytes` is a `byte[]`.)

Required: `setUser`, `setMessage`, a parent and at least one change. With no change the call fails with
`NOCHANGE` unless `setAllowEmpty(true)` (the same as `ui.allowemptycommit=true`).

### Choosing the parent

`ParentSpec` names the parent; pick exactly one form:

| Form | Parent |
|---|---|
| `Node(NodeId)` | that changeset |
| `Rev(long)` | a revision number of this repository |
| `Bookmark(String)` | the target of a bookmark |
| `Branch(BranchName)` | the open head with the highest revision number of the branch (the highest closed head if all are closed) |
| `Root()` | no parent: the first commit |

If you set no parent, the target of the bookmark given to `setBookmark` is the parent; if neither is set,
`call()` fails with `HgLookupException` of kind `UNKNOWN`.

### File changes

`FileChange` values are declarations relative to the parent's manifest; their order has no meaning:

| Change | Effect |
|---|---|
| `Put(path, content, mode)` | the path gets this content and mode (`REGULAR`, `EXECUTABLE`, `SYMLINK` or `KEEP`; `null` is `KEEP`) |
| `Delete(path)` | the path leaves the manifest |
| `Rename(from, to, content, mode)` | the source leaves; the target becomes a copy revision of the source. `null` content means the parent's content of the source |
| `Copy(from, to, content, mode)` | the source stays; the target becomes a copy revision |

Content is a `FileContent` supplier and is never loaded whole into the heap, so a 384 MiB file can be committed
with a 256 MiB heap. The supplier must return a **new** stream at the start each time it is opened, because the
content may be read twice (for example for filtering and size checks).

```java
FileContent fromDisk = () -> Files.newInputStream(Path.of("/tmp/upload.bin"));
```

The source of a delete, rename or copy must exist in the parent as a file (otherwise `MISSING`); the same path
twice as a target, a delete that overlaps a target, or a result that holds both file `a` and `a/...` gives
`CONFLICT`. A path that newly appears goes through safety checks and a violation is `HgRejectedException`
of kind `PATH`.

### Preventing lost updates

Two commits on the same node both succeed and leave two heads, which is normal in Mercurial. To implement
"only if nothing changed since the user looked", state what you expect:

* a `Bookmark` parent (or `Node` parent) plus `setBookmark(name, new BookmarkExpectation.At(seen))`: the
  bookmark must still point at `seen`, otherwise `HgRejectedException(CONCURRENT)`;
* a `Branch` parent plus `setExpectedParent(seen)`;
* for the first commit of an empty repository, `Branch(default)` with `setExpectedParent(NodeId.zero())`.

`BookmarkExpectation.Absent()` means the name must not exist; it is the only way to create a new bookmark.
The expectation is checked inside the lock, so of two overlapping requests with the same expectation exactly one
succeeds.

```java
try {
    hg.commit().setParent(new ParentSpec.Bookmark("main"))
            .setBookmark("main", new BookmarkExpectation.At(seen))
            .setUser(new HgUser("Ada")).setMessage("Edit")
            .addChange(new FileChange.Put("a.txt", FileContent.of(bytes), null)).call();
} catch (HgRejectedException e) {
    if (e.kind() == HgErrorKind.CONCURRENT) { /* someone moved the bookmark: reload and retry */ } else { throw e; }
}
```

### Other commit inputs

| Setter | Meaning |
|---|---|
| `setBranch`, `setForceBranch` | the branch of the new changeset (default: the parent's); an existing name that differs from the parent's needs force |
| `setClose(true)` | close the branch (extra `close=1`); the parent must be a head of that branch (`CLOSEHEAD`) |
| `setDate(OffsetDateTime)` | commit time; the default comes from the environment clock |
| `setPhase(Phase)` | phase of the new commit (never lower than the maximum of its parents' phases) |
| `addExtra(key, bytes)` | application extra entry. Refused with `EXTRA` when the key is empty, is `branch` or `close`, or contains `:`, a NUL byte or a newline, or when the value contains a NUL byte; such entries would change meaning when the changeset text is read back. The same rule holds for `addExtra` of merge, squash and graft; a graft also refuses the keys `source` and `intermediate-source`, which it writes itself |
| `setContentFilters(ContentFilters)` | convert content from working form to stored form (see below) |

The result `CommitResult` has `node()`, `alreadyExisted()` (the same input produced the same changeset, so
nothing was added) and `bookmarkMoves()`.

!!! note "Same input, same node"
    With the same input (parent, file changes, user, time, message, branch) the node equals what `hg commit`
    produces in a working copy that has that parent checked out.

Content filters apply only to commit input. The built-in `eol` conversion uses `.hgeol` rules, and you can
bind your own `ContentFilter` to a pattern:

```java
ContentFilters filters = ContentFilters.builder()
        .builtinEol(true)
        .add("glob:*.sql", (path, input, outStream) -> outStream.write(input.readAllBytes()))
        .build();
```

The filter is called on the calling thread, once per matching rule for each file whose content is given with a `Put`, `Rename` or `Copy` (content copied from the parent, with no content given, is not filtered), while the commit holds the repository locks (they are held for the whole request), so it must not wait long or use the same repository. An exception from a
filter becomes `HgRejectedException` of kind `FILTER`, a bad pattern `USAGE`. The `[encode]`, `[decode]` and
`[patterns]` configuration sections are not read.

## Tags

A tag is a commit that appends lines to `.hgtags`, exactly like `hg tag`:

```java
TagResult tag = hg.tag()
        .setNames(List.of("v1.0"))
        .setTarget(node)
        .setParent(new ParentSpec.Branch(new BranchName("default")))
        .setUser(new HgUser("Release Bot"))
        .call();
```

* `setNames` takes one or more names; with several, all succeed or all are rejected.
* The default message is `Added tag <names> for changeset <first 12 digits>`, or `Removed tag <names>`.
* `setRemove(true)` removes; the target is not used. `setForce(true)` allows moving an existing tag and
  committing on a parent that is not an open head.
* Errors: `TAGNAME`, `TAGEXISTS`, `TAGHEAD`, `TAGMISSING` (see the [table](errors.md#error-kinds)).
* A name whose `.hgtags` line would exceed `HgLimits.hgtagsLineMaxBytes` (1 MiB) is rejected with `TAGNAME`.
* Private tags: create them from a secret-including handle and make the tag commit secret:
  `hg.includingSecret().tag().setNames(...).setTarget(secretNode).setPhase(Phase.SECRET)`; removing a private tag
  also needs `setPhase(Phase.SECRET)` (otherwise `SECRET`). Local tags cannot be created.

## Bookmarks

`BookmarkCommand` sets, deletes or renames **one** bookmark per call:

```java
hg.bookmark().setName("feature/x").setTarget(node).call();                       // create or move
hg.bookmark().setName("feature/x").setRename("feature/y").call();               // rename
hg.bookmark().setName("feature/y").setDelete(true).call();                      // delete
hg.bookmark().setName("main").setTarget(other).setExpectedTarget(node).call(); // compare-and-set
```

`setForce(true)` moves an existing name without the divergent-name rule, overwrites on rename, and allows
a name equal to a branch name. Without force a move forward also removes divergent names of the same head
(`BookmarkResult.removedDivergent()`). `setExpectedTarget` and `setExpectedAbsent` give optimistic
concurrency. The command reads `.hg/bookmarks.current` but never sets it:
after a rename the file follows the new name, and deleting the active bookmark (or placing it on a target that is not
the working directory parent) removes it; a rollback does not restore the file. Names excluded from
exchange by the environment's `bookmarkExclusion` are still accepted by this local command.

## Phases

```java
PhaseResult r = hg.phase().setRevisions(List.of(node)).setPhase(Phase.PUBLIC).call();
System.out.println(r.changed() + " changed, " + r.notMoved() + " not moved");
```

Lowering (toward `PUBLIC`) always works and also moves the ancestors of the targets. Raising (toward
`SECRET`) happens only with `setForce(true)` and also moves descendants; without force the targets that
would have to be raised count as *not moved* and stay unchanged. A phase change touches only `phaseroots`. The
transaction is named `phase` and hooks such as `pretxnclose-phase` are supplied with `setHooks`.

## Signing

`hg.sign()` signs existing changesets by appending lines to `.hgsigs` in a commit, or to `.hg/localsigs`
without a commit (`setLocal(true)`). You supply the signing facility; the library never handles keys,
passphrases or external programs:

```java
interface SigningService { byte[] signDetached(byte[] text) throws Exception; }   // your gpg wrapper, HSM client...
SigningService service = text -> { throw new UnsupportedOperationException("plug in your signer"); };
Signer signer = service::signDetached;       // receives 41 bytes: 40 hex digits and "\n"
SignResult signed = hg.sign().setTargets(List.of(node)).setSigner(signer)
        .setParent(new ParentSpec.Node(node)).setUser(new HgUser("Release Bot")).call();
```

The signer is called once per target, on the calling thread, **without** the repository lock. It must
return an OpenPGP detached signature; an exception, an empty value or bytes that are not a signature packet
make the command fail with `SIGNATURE` and write nothing. Pre-made signatures can be passed with
`setSignatures`. `hg.signatures()` reads and verifies signatures with public keys you give it, and
`hg.sigLinesAt()` lists the `.hgsigs` lines visible in one revision. `signatures()` streams the entries of the
`.hgsigs` head revisions by descending filelog revision number, then those of `.hg/localsigs`; the
`VALID_ONLY` listing sorts by the revision number of the signed changeset, highest first.

## Notes

* **Transactions.** Every write is one transaction; on failure nothing remains and an undo record is kept
  for the successful ones. A rejection (`HgRejectedException`), a lookup error and a limit error leave the
  repository unchanged.
* **Hooks run first.** For commit, tag and sign, `prewlock` and `prelock` run first, then `precommit` (a local `phase` change runs only `prelock`; see [Hooks](hooks.md)). These commands do not run
  `prepushkey` or `prechangegroup`. A Java hook at `PRE_COMMIT_CHANGESET` can read the new changeset.
* **Scope.** A secret parent, secret head or name that resolves to nothing visible is `UNKNOWN` with a
  default handle. The phase of the new commit (`setPhase`) is a separate input from the read scope.
* **Text checks.** User and message are trimmed; `HG:` lines are not removed. An empty user or one with a
  line break is `USER`; an empty message is `MESSAGE`; a date out of range is `DATE`.
* **LFS and largefiles on commit.** They apply only when the `lfs` or `largefiles` extension is on or its
  requirement is present. With an `.hglfs` file in the resulting tree only its rules apply; otherwise a file becomes
  an LFS object when `lfs.track` (default `none()`) matches or its size exceeds `lfs.threshold` (0 means no size
  rule). A new largefile matches `largefiles.patterns` or is at least `largefiles.minsize` MiB (default 10; 0 turns
  the size rule off). A malformed setting, an invalid `largefiles.patterns` entry or an invalid pattern in `.hgeol` fails the commit with `CONFIG`. The LFS user cache is used only if
  `experimental.lfs.disableusercache=false` (`lfs.usercache`, else `$XDG_CACHE_HOME/lfs`, else `~/.cache/lfs`); the
  largefiles user cache only if `largefiles.usercache` names an absolute path.
* **Bookmarks on commit.** With a `null` bookmark name no bookmark is touched and the library never reads or
  writes `.hg/bookmarks.current`. A move also deletes a divergent bookmark of the same base name that points
  to an ancestor of the new commit.
* **Idempotence.** If a commit with the same input exists, no revision is added and the call succeeds with
  that node.
* **Failure of the data source.** If reading a `FileContent` fails, the command ends with
  `HgRepositoryException` of kind `IO`.
