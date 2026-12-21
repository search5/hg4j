# Upgrading from 1.1.x

This page lists the general changes you should expect when moving an application from a 1.1.x release of hg4j to
1.2. It does not list individual renamed methods; compile against 1.2 and follow the compiler.

!!! warning "Review serving code first"
    The server side changed behavior for safety. A server that worked unchanged on 1.1.x may refuse requests until
    you tell it who the user is.

## Behavior that changes

| Area | 1.1.x | 1.2 |
|---|---|---|
| HTTP write without an authenticated user | accepted | `401`; set `remoteUser(...)` so real users are recognized. `allowAnonymousPush(true)` allows anonymous writes, and `web.allow-push=*` alone does not |
| Requests with an ambiguous `cmd` (several values, percent-encoded) or a `cmd` on an LFS path | processed | `400` |
| Deciding whether a request writes | your own command lookup | ask the server: `isWriteRequest(request)`; a write hidden in a `batch` is covered |
| `batch` containing `pushkey` | no hooks | the same pre and post hooks run as for a direct `pushkey` |
| Web permissions | judged on the `cmd` in the query string only | judged on the execution arguments, including body arguments |
| Concurrent requests | not limited by permits | permits (reads 32, writes 16, uploads 64, anonymous 8) and `503` on timeout; see [limits](configuration.md#limits) |
| Lock wait of a stream bundle | `ui.timeout` (default 600 s); deadlines and cancellation were not observed | `min(ui.timeout, lockTimeout)`, and deadlines and cancellation are observed |
| Events | none (no event API) | warnings for ignored configuration, unknown character sets, hook problems and lock waits ([events](hooks.md#events)) |
| `addExtra` on commit, merge, squash and graft | a key with a newline or NUL byte, or a value with a NUL byte, was accepted | `HgRejectedException` of kind `EXTRA`; such entries would change meaning when the changeset text is read back. Changesets that arrive by push or pull are stored as they are |
| Unexpected failures (a `RuntimeException` inside the library) | reached the caller as it was; the HTTP server answered `200` with `abort: <message>`, the SSH server closed the connection | `HgInternalException` (unchecked, not an `HgException`: add a catch or let it map to your own failure); the HTTP server answers `500` without details |

## New in 1.2

* `hg.annotate()` now returns an `AnnotatedFile` and has a limit on file size and line count (`RESOURCE` above it).
* Cancellation and deadlines are observed while waiting for a lock, and the application can receive lock-wait events.
* Typed hook points, `HgEvent`s and `HgLimits`; see [Hooks and events](hooks.md) and [Configuration](configuration.md#limits).
* **Evolution exchange**, off by default: obsolescence markers can be received and sent by the servers, by `pull` and
  `unbundle`, and written into a bundle (`setObsolescence`). Switches: `HgServerPolicy.Builder.evolutionExchange`,
  `OpenOptions.evolutionExchange` and `setEvolutionExchange` on `PullCommand`, `UnbundleCommand` and `BundleCommand`.
  `PullResult` and `UnbundleResult` gain `obsMarkers()` (empty effects when the switch is off). See
  [Evolution exchange](exchange.md#evolution-exchange-obsolescence-markers) and
  [serving](serving.md#evolution-exchange-obsolescence-markers).
* **Topic list commands**, off by default (`HgServerPolicy.Builder.topicSupport`): lets a client of the Mercurial `topic`
  extension push a new topic head without `-f`. See [Topic list commands](serving.md#topic-list-commands).
* **Publishing pushes**: `rejectPublishCreatingHeads` and `publishPolicy` judge a push that makes drafts public. See
  [Publishing pushes](serving.md#publishing-pushes).
* **Server callbacks**: `ObsMarkerPolicy`, `PublishPolicy`, `Decision`, `RequestContext`, `ObsMarker` and `PublishSummary` in
  `io.github.search5.hg4j.server`.
* **New limits**: `maxObsMarkerBytes`, `maxObsMarkerRecords` and `maxTopicEntries` ([limits](configuration.md#limits)).
* The hook variable `HG_NEW_OBSMARKERS` ([hooks](hooks.md#notes)).
* `GraftCommand.addExtra(key, bytes)` adds application extras to every changeset a graft creates (the keys `source` and `intermediate-source` are refused with `EXTRA`).

The rest of this manual describes the 1.2 API as a whole.

## Checklist

1. Compile against 1.2 and fix the API changes the compiler reports.
2. In every server entry point, supply `remoteUser(...)` and use `isWriteRequest` for authorization instead of
   inspecting `cmd` yourself.
3. Raise the request header limit of your container if large clones fail.
4. Decide memory settings from the [operations page](operations.md) and test with your largest repository.
5. Register an `eventListener` and watch the warnings during the first runs.
6. Have an operator procedure for interrupted writes ([recover](maintenance.md#recover)).
7. Review `AddressPolicy` for outbound pulls; local sources are refused unless you allow them.
8. If you switch on the evolution exchange of a server, review who may push: a user who may push can hide other users' drafts with a marker (see [serving](serving.md#evolution-exchange-obsolescence-markers)).
9. If your code passes extra entries with a newline or NUL in the key or a NUL in the value, expect `EXTRA`.

## Notes

* Compile against 1.2 first; renamed or moved API shows up as compile errors.

## 1.2.0: the third scope value

`HgScope` is sealed and has a third value, `INCLUDING_SECRET_AND_HIDDEN`. Code that switches over `HgScope` without a default
(Java `switch` patterns, Kotlin `when` without `else`) needs the new branch and stops compiling otherwise. Code that treated
"not `VISIBLE`" as "includes secret only" must use `includesHidden()` to tell the third value apart; `includesSecret()` is
true for both wider scopes. A handle with a scope that includes hidden changesets cannot be served. Write commands still reject a hidden target with `HIDDEN`
in every scope. A bundle made from a hidden-scope handle holds hidden changesets (see [Exchange](exchange.md#bundles-and-the-hidden-scope)).
The text of a `HIDDEN` error is unchanged, and its `--hidden` hint never widens the scope. New in this release:
`hg.includingSecretAndHidden()`, `hg.successors()`, `hg.predecessors()`, `HgLimits.maxSuccessorResults()` and
`maxSuccessorVisits()`.
