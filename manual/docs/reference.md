# Reference

## Javadoc

The complete API documentation is generated from the source:

```bash
./gradlew javadoc
```

The HTML is written to `build/docs/javadoc`. Every public type has a description; `@apiNote` blocks hold the
caveats that the pages of this manual repeat.

## Packages

| Package | Contents |
|---|---|
| `io.github.search5.hg4j` | `NodeId`, `RepoPath`, `HgCursor`, `HgEnvironment`, `HgLimits`, `OpenOptions`, scope and phase types |
| `io.github.search5.hg4j.api` | `Hg` and the command interfaces |
| `io.github.search5.hg4j.model` | results: `Changeset`, `MergeOutcome`, `PullResult`, ... |
| `io.github.search5.hg4j.write` | inputs of writes: `ParentSpec`, `FileChange`, expectations |
| `io.github.search5.hg4j.query` | read-side value types |
| `io.github.search5.hg4j.repo` | `RepositoryFormat`, `ServerFeatures`, `OptionCatalog` |
| `io.github.search5.hg4j.errors` | exception hierarchy and `HgErrorKind` |
| `io.github.search5.hg4j.hooks` | `HgHooks`, `HookPoint`, contexts |
| `io.github.search5.hg4j.server` | `HgHttpServer`, `HgSshServer`, `HgServerPolicy`, `ObsMarkerPolicy`, `PublishPolicy`, `Decision`, `WireCommands` |
| `io.github.search5.hg4j.transport` | `AddressPolicy`, `Credentials`, `SshHostVerification` |
| `io.github.search5.hg4j.lfs` | LFS types |
| `io.github.search5.hg4j.verify` | verification results |
| `io.github.search5.hg4j.spi` | interfaces you implement: `HgEvent`, `Signer`, `ContentFilter`, `CloneBundlePublisher`, ... |

## Glossary

| Term | Meaning |
|---|---|
| Changeset | one commit; identified by a `NodeId` |
| Node | the 20-byte SHA-1 identifier of a changeset (40 hex digits) |
| Revlog | Mercurial's append-only storage file for changelog, manifest and file history |
| Changelog, manifest, filelog | the changesets; the file lists with file nodes per changeset; the history of one file |
| Phase | `PUBLIC`, `DRAFT` or `SECRET`; says whether a changeset may be shared |
| Scope | which changesets a handle can see: visible, including secret, or including secret and hidden |
| Bookmark | a movable name for a changeset |
| Head | a changeset without children (in its branch) |
| Bundle | a file or stream of changesets exchanged between repositories |
| Changegroup | the part of a bundle that carries revisions |
| Pushkey | the wire command that updates bookmarks and phases |
| Fncache | the store index of encoded file names |
| Dry run | running a write without changing anything |
| Share | a repository that uses another repository's store |
| LFS | large file storage: content kept outside the revlog, referenced by a pointer |
| Hook | code run at a point of a transaction; may reject (pre) or only observe (post) |
| Permit | a slot for a concurrent server request |
| Obsolescence marker | a record that a changeset (the precursor) was replaced by others or pruned; exchanged only when the evolution exchange is on ([exchange](exchange.md#evolution-exchange-obsolescence-markers)) |
| Evolution exchange | the switch that makes servers, `pull`, `unbundle` and `bundle` receive and send obsolescence markers; off by default |
| Topic | a name in the `topic` extra of a draft changeset; changesets of one branch with different topics form separate head groups when `topicSupport` is on ([serving](serving.md#topic-list-commands)) |
| Publish | to change changesets from draft to public, for example by a push of phases; see [Publishing pushes](serving.md#publishing-pushes) |
