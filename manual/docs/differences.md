# Differences from Mercurial

hg4j follows Mercurial 7.2 for stored formats, hashes, wire protocol and the behavior of the operations it offers, so
a stock `hg` client and a stock repository interoperate with it. This page lists where it **deliberately differs**.
Each row comes from the `@apiNote` of the API it concerns; the Javadoc has the full text.

## Scope

| Mercurial feature | hg4j |
|---|---|
| Working copy: checkout, update, add, commit from files, revert | not offered: writes take their input (`ParentSpec`, `FileChange`) and produce changesets directly |
| Push client | not offered; the server side of push (`unbundle`) is |
| Revset expressions | not accepted: `hg.resolve()` treats the text as a name |
| Extensions and external commands | only built-in behavior; `ui.ssh` and similar keys are ignored |
| Command hooks (`pre-<command>`, `post-<command>`, `fail-<command>`, `preupdate`, `update`) | not supported; they do not run |
| `pre-init` and `post-init` hooks | not run by `init` |
| Interactive prompts | none; credentials are given in code |
| Web UI, command-line interface | not part of the library; `HgHttpServer` and `HgSshServer` serve the wire protocol only |

## Reading

| Area | Difference |
|---|---|
| Name resolution | order is `tip`, `null`, `.`, number (negative counts from the end), 40-digit node, name (bookmark, tag, branch), hex prefix. Inputs such as `x~2`, `0:3`, an empty string are looked up as names and give `UNKNOWN` |
| Secret changesets | invisible by default and `UNKNOWN`; visible only through a handle made by `hg.includingSecret()`, never through the text of a revision or a node argument |
| Annotate | copies are followed by default as in Mercurial; `--skip` is not offered; the result text is the revision's original text with no added newline after a last line that lacks one |
| Diff | `--stat` text is written only by `copyTo` with `DiffFormat.STAT`; the entry stream (`call()`) has no stat text, its statistics are in the entries and `DiffSummary`; entries for missing, too large or skipped objects write no text |
| Branches | secret changesets are not part of head computation in the default scope; obsolete changesets count neither as heads nor descendants |
| Tags | private tags are listed (marked `PRIVATE`) only with a secret-including handle; one entry shows the merged value |
| Verify | `setCheckLargefiles(true)` equals `verify --large --lfa --lfc`; a repository without a working copy has no working-copy parent to check when only the narrowest check is on |

## Writing

| Area | Difference |
|---|---|
| Commit | the node equals what `hg commit` produces in a working copy with the same parent, user, time, message and branch. `.hg/bookmarks.current` is never read or written |
| Extra entries | `EXTRA` also for a key with NUL or a newline and a value with NUL; Mercurial 7.2 accepts some of them but they would change meaning when read back. Entries that arrive by push are kept byte for byte |
| Bookmark on commit | moving a bookmark whose target differs gives `CONCURRENT`; creation needs the `Absent` expectation; no expectation and no bookmark gives `BOOKMARK` |
| Bookmark names | `:`, NUL, line breaks, `tip`, `.`, `null`, whitespace-only names and integers (an optional sign and digits, such as `007` or `+5`) are rejected, and so is the name of an existing branch unless `setForce` is used |
| Hidden targets | always rejected for phase, bookmark and similar changes, with no option |
| Merge, squash, graft | no working copy; a conflict is reported in the result and nothing is written; in some criss-cross shapes, where an earlier observation of Mercurial 7.2 aborted, a conflict is reported and the repository is left unchanged. `merge.preferancestor` ambiguity rejects the whole merge |
| Merge hooks | like Mercurial's in-memory merge, `precommit` and `commit` hooks are not run |
| `setAllowAncestorMerge` | no Mercurial counterpart: allows the `--no-ff`-style merge and ancestor squash |
| Squash | copy records are kept only when the operation in Mercurial would leave them; an ancestor squash keeps them |
| Graft | an all-skipped graft is `GraftOutcome.NoChange`, not an error; an empty result creates an empty changeset by default |
| Dry runs | merge, squash and graft can be previewed with `setDryRun`; a rollback preview reports what would be undone and changes nothing, but still takes the lock and runs the lock hooks as Mercurial does |
| Sign | a local signature appends to `.hg/localsigs` with no commit; reading signatures does not depend on branches or on a working copy |
| `rebuildFncache` | a leftover transaction or interrupted rollback is rejected with `ABANDONED` |
| `init` | no `.hg/hgrc` is written unless you ask; an empty path is rejected instead of meaning the current directory |
| `fork` | does not copy the source's `.hg/hgrc`, dirstate, working files, `journal` and `undo`; a share becomes independent |

## Exchange

| Area | Difference |
|---|---|
| Pull | the data is received completely into a temporary file before the lock is taken, and the repository is re-checked inside the lock |
| Verification of received data | recomputing hashes can be turned off for trusted sources only (`setVerifyReceived(false)`); a received push always verifies |
| Unbundle phases | new changesets from a bundle without phase information are draft (secret if a parent is); phases of existing changesets are never raised or lowered by a file. This is stricter than Mercurial |
| Unbundle bookmarks | the `bookmarks` part of a file is checked for form only; place bookmarks with `setBookmark` in the same transaction |
| Clone bundles | only visible changesets are bundled (secret and hidden are excluded); the lock is not held while bundling |
| Bundle formats | auto-generated bundles accept the four required format names only (`gzip-v2`, ...); `zstd-v1`, upper-case names, short names and names with attributes are rejected with `USAGE` |
| Bundle1 settings | a `null` component means unset; Mercurial's default is `true` and push and pull follow `enabled`; the advertised capabilities do not change |
| Obsolescence markers | off by default; when on, markers that name a secret, archived or internal changeset are never sent (Mercurial 7.2 sends them and so reveals the node); a marker that version 0 cannot hold (for example a `date` key) is refused; `pushkey obsolete` is always refused; a bundle carries markers only when `obsolescence=yes` or `setObsolescence(true)` is given, and the setter is refused when the exchange is off |
| Topic list commands | offered only with `topicSupport`; the server never runs the `topic` extension |
| Publishing pushes | `rejectPublishCreatingHeads` refuses a push that makes drafts public and raises the head count, even with `-f`; Mercurial has no such check |
| Pushvars in hooks | a pushvar value is passed to the hook as text; bytes that are not valid UTF-8 are replaced with U+FFFD, where Mercurial passes the bytes unchanged |
| Local sources for pull | refused by default (`AddressPolicy.allowLocalSources`) |
| Remote addresses | loopback, link-local and metadata addresses are refused by default |

## Configuration and errors

| Area | Difference |
|---|---|
| Settings the application sets | cannot be changed by a repository `hgrc` (trust boundary); overrides beat every file |
| Environment variables | given as a map, because the JVM cannot change its own |
| Untrusted `hgrc` | the whole file is ignored; paths are not reported in events |
| Errors | one sealed hierarchy of checked exceptions with `HgErrorKind` (plus the unchecked `HgInternalException`, `HgCursorException` and `HgHookAbortException`); messages never contain server paths. Conflicts are results, not exceptions |
| Out of memory | list-shaped commands, merges and receives that cannot fit end with `HgLimitException(RESOURCE)` |

## Notes

* **A difference you meet is a bug or a missing row.** Where output has to be identical (node hashes, bundles, wire
  replies) hg4j matches Mercurial 7.2; if you find a mismatch there, it is not intended.
* **Stricter on purpose.** Where hg4j is stricter (secret handling, bundles, bookmarks, paths) the reason is that a
  server receives data from untrusted parties.
