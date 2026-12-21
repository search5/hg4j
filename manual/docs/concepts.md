# Core concepts

The types on this page appear in almost every call. They are small, immutable and thread safe unless
noted otherwise.

## NodeId

`NodeId` is the 20-byte identifier of a changeset. Public APIs take a `NodeId` rather than a hex string,
so a resolved value cannot be confused with user input.

```java
NodeId a = NodeId.fromHex("9b4591fb916367f0e561e54ce06c191f3db8c95a");
String shortForm = a.toShortHex(12);       // for display only
byte[] raw = a.toBytes();                  // 20 bytes
boolean none = a.isZero();                 // the zero node means "none"
```

* The **zero node** (20 zero bytes, `NodeId.zero()`) stands for "no changeset": the tip of an empty
  repository, or the missing second parent of an ordinary commit.
* `fromHex` accepts exactly 40 hex digits and `fromBytes` exactly 20 bytes; otherwise
  `IllegalArgumentException`.
* Equality and hash code depend on the 20 bytes. Ordering is by unsigned byte order and has nothing to
  do with revision numbers.
* A short hex prefix is not unique and must not be used for security decisions.

## RevisionSelector

When a user types "which changeset", resolve it with `hg.resolve()`. A `RevisionSelector` states the
*shape* of the input:

| Selector | Resolves |
|---|---|
| `Any(text)` | user text, tried in this order: `tip`, `null`, `.`, revision number, 40-digit node, bookmark, tag, branch, hex prefix |
| `Rev(n)` | a revision number only; a negative number counts from the end |
| `Node(id)` | one full node (the zero node is allowed) |
| `HexPrefix(hex)` | a hex prefix only, for example to turn commit ids in text into links |
| `Name(name)` | a bookmark, tag or branch name only |
| `Tip()`, `NullRevision()`, `WorkingParent()` | the reserved words `tip`, `null` and `.` |

```java
NodeId byName = hg.resolve().setName("v1.0").call();               // Any(...)
NodeId byPrefix = hg.resolve().setHexPrefixOnly("9b4591fb").call();
NodeId viaSelector = hg.resolve().setSelector(new RevisionSelector.Rev(0)).call();
```

Most read commands accept either a `NodeId` or a `RevisionSelector` for their revision input
(`setRevision(node)` or `setRevision(new RevisionSelector.Any(text))`).

!!! warning "Not accepted"
    The empty string, revset expressions (`.^`, `0:3`, `max(...)`) and the 40-character `f` node are not
    valid input. `hg.resolve()` treats the text as a plain name and reports `UNKNOWN` when no such name
    exists. Ranges are not a selector shape; use `hg.range()` for "in B but not an ancestor of A".

On a server repository `.` is normally the zero node because there is no working copy.

## RepoPath: paths are bytes

A Mercurial path is a sequence of bytes. Almost every API takes a plain `String` path and finds the bytes
by the rule *UTF-8 if it matches, else ISO-8859-1*. Use `RepoPath` only when you must address a file by
its exact bytes (a non-UTF-8 name, or two names that decode to the same string):

```java
RepoPath exact = RepoPath.ofBytes(new byte[] {'a', (byte) 0xE9, '.', 't', 'x', 't'});
byte[] content = hg.cat().setRevision(node).setPath(exact).call();
String text = exact.text();     // decoded as UTF-8, or ISO-8859-1 if the bytes are not valid UTF-8
```

Result objects offer `rawPath()` accessors that share the same bytes at no extra memory cost. Paths use
`/` as separator; a path is never a pattern.

## Phases and scopes

Every changeset has a **phase**: `PUBLIC`, `DRAFT` or `SECRET` (in that order of increasing hiding). A new
commit is at least as high as the maximum phase of its parents.

A handle has a **scope** (`HgScope`) that decides which changesets it can see:

* `HgScope.VISIBLE` (the default): secret and hidden changesets are treated as absent. They are
  left out of tip, branches, heads, tags, bookmarks, name resolution, cat, manifest, trees, history,
  status and archive.
* `HgScope.INCLUDING_SECRET`: secret changesets are visible; hidden ones are not.
* `HgScope.INCLUDING_SECRET_AND_HIDDEN`: like `hg --hidden`. Changesets hidden by obsolescence markers (and the
  changesets hidden with them) are visible as well, and **secret changesets are visible too**: this scope implies the
  previous one. It can also show abandoned drafts. Get it from `hg.includingSecretAndHidden()`.

!!! warning "The hidden scope shows what the other scopes hide"
    Never serve, return or log what a hidden-scope handle reads without deciding that the caller may see
    hidden and secret changesets. A server (`HgHttpServer`, `HgSshServer`) rejects a secret or hidden handle at build time.
    A hook receives a read-only view; `view.includingSecretAndHidden()` gives a read-only sibling that ends with the hook.
    Do not put content read through such a handle into a response. A server that calls it needs a timeout on the call,
    because a hidden-scope lookup follows marker chains (see `maxSuccessorVisits`).

Hidden changesets are named or numbered in the hidden scope only; write commands (commit parents, bookmark, tag, phase,
sign, graft, merge, squash, tree merge) reject a hidden target with `HIDDEN` even through a hidden-scope handle, and the
repository is left unchanged. A hidden changeset that a bookmark, a local tag or the working copy parent holds on to is not
hidden in any scope. In the hidden scope `tip` can be a hidden changeset, a negative number counts back from the last
revision of the repository whether or not it is visible, and `tags()` also reads the `.hgtags` of hidden heads. A hex
prefix counts hidden changesets as candidates in every scope, so a prefix that fits a hidden and a visible changeset is
`AMBIGUOUS` even in the hidden scope. A changeset that is obsolete never makes a branch head, not even in the hidden scope.
Read-only commands such as `verify()`, `health()` and `warmBranchCache()` ignore the scope of the handle, and `pull`,
`fork` and `unbundle` use only what the remote or the served set shows; see [Exchange](exchange.md#bundles-and-the-hidden-scope)
for bundles.

Only application code decides the scope. The library never derives it from user input.

```java
try (Hg hg = Hg.open(dir)) {
    // ordinary requests use hg
    try (Hg all = hg.includingSecret()) {          // sibling handle, shares the open resources
        NodeId tipWithSecrets = all.tip().call();
    }
}
```

`includingSecret()` and `includingSecretAndHidden()` return a *sibling handle*: it shares the open files with the handle it
came from, has the wider scope, and is used on the same thread. A handle that already has the scope returns itself, and there
is no way back to a narrower scope. Closing a sibling releases nothing; the handle
opened first releases the resources. Commands have no per-command "include secret" switch, and naming a
node or number directly is not an explicit request to include secrets.

In the default scope a number, node or name that points to a secret changeset is reported as
`HgLookupException` of kind `UNKNOWN` (or `HIDDEN` for numbers); the message never contains the node,
description or paths of the secret changeset. A hex prefix that fits only secret changesets is `UNKNOWN`.

You can also open a handle with the wider scope directly:
`OpenOptions.defaults().scope(HgScope.INCLUDING_SECRET)` or `HgScope.INCLUDING_SECRET_AND_HIDDEN`.

The error text differs from `hg`'s: a hidden changeset named in a narrower scope gives kind `HIDDEN` with the text
"hidden revision 'N' was rewritten as: <node>" or "was pruned", and the successors in that text are the final ones
that `hg` shows for the hidden revision (the final-successor rule), not the `{obsfate}` template, which describes the
latest marker only. The text of the error is only a hint: the `(use --hidden to access hidden revisions)` line never changes the
scope, because only application code chooses it.

## HgCommand and the command life cycle

Every operation implements `HgCommand<R>`: configure, then `call()` once.

* Setters return the command itself, so calls chain.
* Streaming read commands such as `cat()` offer consumption methods (`copyTo`, `openStream`) in addition to or instead of
  `call()` under the same run-once rule.
* A command is confined to the thread that created it and is usable only while its `Hg` is open.
* Results are immutable. Results that depend on repository resources (lazy cursors, the text of a
  conflicting file) may be used only while the `Hg` is open and on the same thread.
* Every rejection leaves the repository unchanged, and error text never contains server paths.

## CancellableCommand and HgProgressMonitor

Commands that may run long (pull, bundle, unbundle, fork, fetchObjects, verify, archive, cloneBundles,
the merge family and the write commands) implement `CancellableCommand`:

```java
AtomicBoolean cancelled = new AtomicBoolean();
hg.pull().setSource("https://hg.example.org/project")
        .setTimeout(Duration.ofMinutes(10))
        .setProgressMonitor(new HgProgressMonitor() {
            @Override public boolean isCancelled() { return cancelled.get(); }
            @Override public void beginTask(String title, long totalWork) { System.out.println(title); }
            @Override public void remoteOutput(String line) { /* escape before showing it to users */ }
        })
        .call();
```

* `setTimeout(Duration)` sets a deadline for the whole operation; the default is none.
* `HgProgressMonitor` is also the cancellation token: implement `isCancelled()` and the other methods
  default to doing nothing (in Kotlin `HgProgressMonitor { flag.get() }`). It must be thread safe,
  because another thread sets the flag, and it is called on the thread that runs the command, so it
  must return quickly.
* When the deadline passes the command ends with `HgCancelledException` of kind `TIMEOUT`; a cancel
  request or a thread interrupt gives kind `CANCELLED`. The transaction is rolled back. The checks also
  happen while the command waits for the repository lock, blocks in a read, or downloads LFS objects.
* `remoteOutput(String)` receives text that the remote produced for people (SSH stderr, hook output).
  The remote chooses that text and it may contain control characters, so escape it before putting it in
  a terminal, HTML or logs.

Read queries have their own, lighter deadline contract; see [Reading](reading.md#deadlines).

## HgCursor: lazy, closeable results

Outputs whose size can grow with the repository (history, trees, diffs, status) come back as an
`HgCursor<T>`: an `Iterable` and `AutoCloseable` that reads lazily.

```java
try (HgCursor<Changeset> cursor = hg.log().setStart(node).call()) {
    List<Changeset> firstTen = cursor.toBoundedList(10);   // reads at most ten items
}
```

* Always close it (try-with-resources). Closing is idempotent and releases file handles and temporary
  files even if you did not read to the end.
* Treat it as single-pass and single-thread: use it only on the thread that created it, while the `Hg`
  handle is open. `iterator()` is meant to be called once; `HgCursor.empty()` and `HgCursor.of(list)`
  (for test doubles) enforce that with `IllegalStateException`, but the cursors returned by commands
  such as `log()` did not throw on a second call in the version this manual describes, so do not rely on
  iterating twice.
* `toBoundedList(max)` collects up to `max` items. It deliberately has a different name from Kotlin's
  unbounded `toList()` extension.
* A cursor holds no repository lock. A concurrent write does not make its results inconsistent with the
  state when it was opened.
* A failure *while reading* (corruption, a missing LFS object, a deadline) is thrown from the iterator as
  the unchecked `HgCursorException`; `failure()` returns the original checked exception and `kind()` its
  kind. Afterwards only `close()` may be used. A failure known before the first item is thrown by
  `call()` itself.

## Small value types

| Type | Meaning |
|---|---|
| `HgUser(String text)` | author text such as `Ada <ada@example.org>`; validated when a write command runs |
| `BranchName(String value)` | a named branch; the default branch is `default`; validated when a write command runs |
| `FileContent` | supplier of file content for commits; `FileContent.of(byte[])` for small content |
| `BookmarkMove(name, oldNode, newNode)` | one bookmark move reported by a write |
| `Phase` | `PUBLIC`, `DRAFT`, `SECRET` |
| `OperationKind` | the kind of write that hooks and events refer to |

`HgUser` and `BranchName` never throw from their constructors; the writing command's `call()` trims them and
rejects bad values with `HgRejectedException` of kind `USER` or `BRANCH`.

## Notes

* `NodeId`, `RevisionSelector`, `RepoPath`, `HgScope`, `OpenOptions`, `HgEnvironment`, `HgLimits` and
  result records are immutable and thread safe. `Hg`, commands and cursors are not.
* The date of a `Changeset` is an `OffsetDateTime` with second resolution. Mercurial stores the zone as
  seconds *west* of UTC; `Changeset.date()` uses the usual (opposite) sign, and `tzSeconds()` keeps the
  stored Mercurial value, which you need when you rewrite the same changeset.
* Text read from a repository is UTF-8, or ISO-8859-1 if the bytes are not valid UTF-8.
