# Reading a repository

Read commands never write into the repository and take no repository lock. Every one of them runs in the
[scope](concepts.md#phases-and-scopes) of the handle: with a default handle, secret changesets do not
exist.

Pattern for all examples: get the command from `hg`, set inputs, call. Commands that return a list of
small results return a `List`; commands whose output can grow with the repository return an
[`HgCursor`](concepts.md#hgcursor-lazy-closeable-results) that you must close.

| Question | Command | Result |
|---|---|---|
| What does this name mean? | `resolve()` | `NodeId` |
| What is the newest changeset? | `tip()` | `NodeId` |
| Details of known nodes | `changesets()` | `Map<NodeId, Changeset>` |
| History of one changeset | `log()` | `HgCursor<Changeset>` |
| What a pull request adds | `range()` | `HgCursor<Changeset>` |
| Is A an ancestor of B? | `ancestry()` | `Boolean` |
| Files of a folder | `tree()` | `HgCursor<TreeEntry>` |
| All files of a revision | `manifest()` | `HgCursor<ManifestEntry>` or one `PathEntry` |
| File content | `cat()` | `byte[]`, stream or size |
| Changed files between two changesets | `status()` | `HgCursor<FileStatus>` |
| Line diff | `diff()` | `DiffStream` or text |
| Who changed each line | `annotate()` | `AnnotatedFile` |
| Tags, branches, bookmarks | `tags()`, `branches()`, `bookmarks()` | lists |
| Where was a file copied from | `copySource()` | `CopySource` or `null` |
| Archive of a revision | `archive()` | zip, tar variants or a directory |

## Resolving names

```java
NodeId node = hg.resolve().setName("default").call();     // bookmark, tag or branch named "default"
```

`setName` applies the full order from [Core concepts](concepts.md#revisionselector). A name that does not
exist gives `HgLookupException` of kind `UNKNOWN`, a hidden changeset `HIDDEN`, and a prefix that matches
several changesets `AMBIGUOUS`:

```java
try {
    node = hg.resolve().setName(userInput).call();
} catch (HgLookupException e) {
    if (e.kind() == HgErrorKind.UNKNOWN) { /* show "not found" */ } else { throw e; }
}
```

`hg.tip().call()` returns the visible changeset with the highest revision number, or the zero node for an
empty repository.

`hg.changesets()` fetches several known nodes at once. The map keeps request order; unknown nodes,
nodes outside the handle's scope and the zero node are silently omitted.

```java
Map<NodeId, Changeset> found = hg.changesets().addNode(node).addNode(other).call();
Changeset c = found.get(node);
System.out.println(c.user().text() + " " + c.date() + " " + c.files() + " " + c.phase());
```

## History

```java
try (HgCursor<Changeset> log = hg.log().setStart(node).setMaxCount(20).call()) {
    for (Changeset c : log) {
        System.out.println(c.node().toShortHex(12) + " " + c.description());
    }
}
```

`log()` returns the ancestors of the start changeset (itself included) in descending revision order,
equivalent to Mercurial's `reverse(::R)`. `setPath` limits it to changesets that touched a file or
anything below a folder, `setFollow(true)` follows a file across renames, and `setSkip` / `setMaxCount`
page through it. A negative or zero `setMaxCount` throws `IllegalArgumentException`.

Without a path condition changeset bodies are not read, so the first ten entries are cheap even for a
large history.

`range()` answers "what would this pull request add": the changesets in B that are not ancestors of A.

```java
try (HgCursor<Changeset> added = hg.range().setInclude(other).setExclude(node).call()) {
    System.out.println(added.toBoundedList(100).size());
}
```

`setExclude` also accepts a collection (everything reachable from any of them is excluded).
`hg.ancestry().setAncestor(a).setDescendant(b).call()` returns a `Boolean`; a changeset is an ancestor
of itself. The zero node is an ancestor of itself only, not of any other changeset.

## Files and folders

`tree()` lists one folder (depth 1 by default), several levels, or everything. Entries come in sort-key
order with a folder immediately before its contents.

```java
try (HgCursor<TreeEntry> entries = hg.tree().setRevision(node).setFolder("src")
        .setIncludeSize(true).setIncludeLastChange(true).call()) {
    for (TreeEntry e : entries) {
        switch (e) {
            case TreeEntry.File f -> System.out.println(f.path() + " " + f.size() + " " + f.kind());
            case TreeEntry.Folder d -> System.out.println(d.path() + "/");
        }
    }
}
```

Sizes and last-change nodes are computed only when requested. To page through a very large tree pass the
`sortKey()` of the last entry you received to `setAfterKey` and cap each page with `setMaxEntries`; give
the **node** again on every page, not a name that could move in between.

`manifest()` lists every file of a revision (`ManifestEntry`: path, file node, `FileKind`), or looks up one
path with `findOne()` (`PathEntry.File`, `PathEntry.Folder`, or `null`). For large repositories prefer
`tree()`.

```java
PathEntry entry = hg.manifest().setRevision(node).setPath("README.md").findOne();
boolean exists = entry instanceof PathEntry.File;
```

`cat()` reads a file. Call exactly one consumption method:

```java
byte[] all = hg.cat().setRevision(node).setPath("README.md").call();            // refuses > 64 MiB by default
long written = hg.cat().setRevision(node).setPath("big.bin").copyTo(out);       // no size limit
byte[] head = hg.cat().setRevision(node).setPath("big.bin").readHead(8192);      // e.g. binary detection
long size = hg.cat().setRevision(node).setPath("big.bin").size();
try (InputStream in = hg.cat().setRevision(node).setPath("big.bin").openStream()) {
    in.read();
}
```

LFS and largefile files return their real content. No line-ending conversion or `[decode]` filter is
applied. Length and hash are verified while reading.
The size recorded in the revlog index is not trusted: a wrong value never causes an internal error, and the result is the real content or a `CORRUPT` error if the stored data is damaged.

## Changes between changesets

`status()` lists the files that differ between two changesets without reading file content:

```java
try (HgCursor<FileStatus> files = hg.status().setFrom(node).setTo(other).call()) {
    for (FileStatus s : files) {
        System.out.println(s.status() + " " + s.path() + (s.copySource() != null ? " (from " + s.copySource() + ")" : ""));
    }
}
```

The result is a *candidate list*: a file counts as modified when its file revision differs, even if the
content is identical. Use `diff()` for the real comparison. `setOtherRepository(otherHg)` resolves side B
in another repository (for example a fork).

`diff()` returns a line-based unified diff that matches `hg diff` line for line. There are two input forms:
`setFrom`/`setTo` ("what changed from A to B"), or `setChangeset` (a changeset against its first parent;
`setParentIndex(2)` for the second parent of a merge).

```java
try (DiffStream diffs = hg.diff().setFrom(node).setTo(other)
        .setOptions(DiffOptions.builder().git(true).build()).call()) {
    for (FileDiff d : diffs) {
        System.out.println(d.path() + " " + d.status() + " " + d.body().getClass().getSimpleName());
        d.writeText(out);                                  // the text Mercurial would print
    }
    DiffSummary summary = diffs.summary();                 // valid after reading to the end
    System.out.println(summary.files() + " files, +" + summary.added() + " -" + summary.removed());
}
```

To get the whole text in one call use `copyTo(OutputStream)`, which returns the final `DiffSummary`.
Consume the result one way only. A file that exceeds a size limit is not an error: its entry has a
`DiffBody` that says "too large", "skipped" or "object missing", and the diff continues. `DiffLimits`
defaults: 32 MiB and 1,250,000 lines per side, 8 MiB per line, no other limits. `DiffLimits.Builder.build()` throws
`IllegalArgumentException` for a value that is zero or negative (`null` means no limit). See the
[Limits table](configuration.md#limits) for the limits in `HgLimits`.

## Annotate

`annotate()` reports the changeset that last changed each line:

```java
AnnotatedFile file = hg.annotate().setRevision(node).setPath("src/Main.java").call();
if (!file.isBinary()) {
    for (int i = 0; i < file.lineCount(); i++) {
        AnnotateOrigin origin = file.origin(i);
        System.out.println(origin.author() + " " + origin.node().toShortHex(8) + " " + new String(file.lineBytes(i)));
    }
}
```

Copies and renames are followed by default (`setFollowCopies(false)` stops at the changeset that created
the file). A binary file yields no lines and `isBinary()` is `true` unless `setTreatAsText(true)`. Files
larger than `annotateFileMaxBytes` (32 MiB) or `annotateFileMaxLines` (1,250,000) raise
`HgLimitException` of kind `RESOURCE`. The command is cancellable (`setTimeout`, `setProgressMonitor`).

## Tags, branches and bookmarks

```java
for (TagInfo t : hg.tags().call()) System.out.println(t.name() + " " + t.node().toShortHex(12));
for (BranchHead b : hg.branches().setIncludeClosed(true).call()) System.out.println(b.branch().value() + " " + b.state());
for (BookmarkInfo b : hg.bookmarks().call()) System.out.println(b.name() + " " + b.node().toShortHex(12));
```

* **Tags** are read from the `.hgtags` of all heads the scope shows, overridden by `.hg/localtags`; the virtual
  tag `tip` is included. A tag whose target the scope does not show is left out. A default handle shows no private tags
  and `visibility()` is `null`; `hg.includingSecret().tags()` and `hg.includingSecretAndHidden().tags()` mark each entry
  public or private. `PRIVATE` means only that the same name and node is not in the default list: it does not tell a tag
  that depends on a secret changeset from one that is shown only because hidden changesets are included, so do not use it
  alone to decide what may be shown. Read the phase of the target with `changesets()` when you need to know why.
* **Branches**: one `BranchHead` (name, tip, `OPEN` / `INACTIVE` / `CLOSED`) per branch, closed branches
  left out unless `setIncludeClosed(true)`. `setBranch(name)` lists all heads of one branch. An obsolete changeset is
  never a head, in any scope, so a branch whose heads are all obsolete is missing even in the hidden scope; a hidden
  archived or internal changeset that is not obsolete does count as a head in the hidden scope.
* **Bookmarks** are returned sorted by name, including reserved names; the ones that point at a secret
  changeset appear only with a secret-including handle. Names excluded from exchange are listed locally.

`copySource()` returns the copy source *recorded on one file revision* (source path and file node), or
`null`; use `status()` to follow copies across intermediate commits.

## Archives

```java
ArchiveResult r = hg.archive().setRevision(node).setFormat(ArchiveFormat.ZIP).setOutput(out).setPrefix(".").call();
System.out.println(r.fileCount() + " files");
```

Give exactly one destination: `setDestination(Path)` (a file, or a directory for the `files` format; the
format and prefix can be derived from the name) or `setOutput(OutputStream)` (the format must then be
given). Members are streamed; no temporary file is used. `.hg_archival.txt` is included unless
`setMeta(false)`. A caller stream is never closed.

Include and exclude patterns (also the patterns of content filters) have limits: pattern files (`listfile:`,
`include:` and similar) must be regular files under the repository, at most 1 MiB each, nested 16 deep, 1000 files
and 100000 patterns per request; a regular expression may have 65536 characters, nesting 256 and 10^8 matching steps;
a `set:` expression may nest 1000 deep, and `grep` works over overlapping 32 MiB windows for larger files (a single
match longer than 1 MiB may be missed). Exceeding a limit is kind `RESOURCE`.

## Deadlines

The long-running read queries (`status`, `log`, `range`, `ancestry`, `manifest`, `tree`, `cat`, `diff`,
`tags`, `branches`, and `annotate`) accept `setTimeout(Duration)`. The deadline is counted from the start of
the call:

* For a call that returns a plain result, expiry throws `HgLookupException` of kind `TIMEOUT` with no
  partial result.
* For a lazy cursor (`log`, `range`, `manifest`, `tree`, `diff`) the deadline is re-checked on every
  `hasNext()` / `next()`; once it has passed that call throws `HgCursorException` (cause kind
  `TIMEOUT`) and items already delivered stay valid.
* A thread interrupt gives kind `CANCELLED`.
* Inside long loops the check runs roughly every 1,024 steps, so a very small deadline on a small
  repository may never fire.
* `annotate` is a `CancellableCommand` and reports expiry as `HgCancelledException` instead.

Following copy sources (`status`, and the rename detection of git-format `diff`) has no step limit, so use a
deadline for inputs that can be long. The queries without a `setTimeout` (`resolve`, `tip`, `changesets`,
`copySource`, `bookmarks`) do not have a loop that grows with repository size.

## Notes

* **Memory.** `cat().call()` refuses content above `HgLimits.catInMemoryMaxBytes` (64 MiB) with
  `HgLimitException(TOO_LARGE)`; use `copyTo` or `openStream` for big files. A diff holds one file at a
  time in memory. List-shaped commands, merges and receives that cannot fit in the heap end with
  `HgLimitException(RESOURCE)` instead of an `OutOfMemoryError`.
* **Path input.** `.` components and repeated or trailing `/` are removed first, as on the Mercurial command line. A path with a `..`
  component, an absolute path or a NUL byte is reported as `UNKNOWN`, exactly like a missing path, and the message does not
  reveal the path structure.
  Write commands report such a path as `HgRejectedException` of kind `PATH`.
* **Corruption.** `HgRepositoryException(CORRUPT)` on a read guarantees the repository was not changed;
  in the middle of a cursor it arrives as `HgCursorException`.
* **Secret changesets** are `UNKNOWN` (or `HIDDEN` for numbers) in the default scope; messages never
  reveal their node, description or paths.
* **First branch query.** A repository that has no `.hg/cache/hg4j-branchcache` computes the branch map
  over the whole changelog on the first request, which is slow for very large repositories; see
  [Maintenance](maintenance.md#warming-the-branch-cache).

## Successors and predecessors

`hg.successors()` and `hg.predecessors()` answer what replaced a changeset and what it replaced, from the obsolescence
markers. Required input: `setRevision(...)` (a `NodeId`, a number or any selector; it is resolved in the handle's scope, so
a hidden target needs `hg.includingSecretAndHidden()`). Optional: `setLimit`, `setTimeout`.

```java
try (Hg all = hg.includingSecretAndHidden()) {
    SuccessorsResult r = all.successors().setRevision(new RevisionSelector.Rev(2)).call();
    r.fate();        // NONE, PRUNED, REWRITTEN, SPLIT or DIVERGED
    r.markers();     // markers whose precursor is the target, in obsstore order
    r.immediate();   // direct successors (ObsNode: node, phase, hidden)
    r.finalSets();   // the final replacement sets, each a list of nodes
    r.all();         // every successor reached, ordered by revision
}
```

The result always has a value: a target that no marker applies to, and a public changeset, has `fate` `NONE` and empty lists.
`node` is the resolved 20-byte node, not the text you gave. `predecessors()` returns `PredecessorsResult` (`node`, `markers`,
`immediate`, `all`) and has no `fate` or `finalSets`. In both results `markers` keep the order of the obsstore, and
`immediate` and `all` list only changesets that the scope shows, by ascending revision number. `all` follows markers through
changesets the scope does not show, so it can name a visible changeset even when `immediate` is empty; it contains the target
itself only when the target lies on a cycle. Public changesets are followed and listed (`ObsNode.phase()` is `PUBLIC`); archived
and internal changesets are reported with the phase `SECRET`.

* The **final successors** (`finalSets`) are where the marker chain ends; they are the sets named in the `HIDDEN` error
  text, and `fate` is read from them (`PRUNED` for none, `REWRITTEN` for one set of one changeset, `SPLIT` for one set of
  several, `DIVERGED` for several sets). They differ from `{obsfate}`, which shows only the nearest replacement: a changeset
  rewritten once and then pruned is `PRUNED` here. A cycle counts as pruned; more than 64 final sets give `DIVERGED`, set
  `finalSetsOverflow` and return no sets.
* A marker with no successors is a prune; `successorsPartial` tells whether a marker lost successors that are not
  in the scope. Markers that record a 32-byte node are skipped.
* In the default scope a marker that mentions a secret changeset is neither listed nor followed. If the target is the
  precursor of such a marker the result looks like a real prune: fate `PRUNED` with empty `markers`, `immediate`,
  `finalSets` and `all`. **Limit:** `PRUNED` with an empty `markers` list therefore reveals that a filtered marker
  exists (the marker content, the nodes and their number are not disclosed). `predecessors()` only drops the filtered markers.
  The scopes that include secret changesets are not filtered. The text of a `HIDDEN` error does go through secret changesets,
  so it can name a replacement that this lookup does not list.
* Limits: `HgLimits.maxSuccessorResults()` (default 10000, lowered per call with `setLimit`) bounds markers, `immediate`,
  `all` and the members of the final sets together, and the successor and parent entries of the markers up to ten times as
  many; `maxSuccessorVisits()` (default 1000000) bounds the marker-graph visits (hidden and missing nodes count), even when
  the answer is empty. Either gives `HgLimitException` of kind `RESOURCE`; the message names the limit and its value but
  carries no counts or nodes, and markers filtered out as above are not counted. A server that lets users start this lookup
  should also set `setTimeout` and a low limit.
