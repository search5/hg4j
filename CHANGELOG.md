# Changelog

All notable changes are listed here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).
Versions after 1.1 use [Semantic Versioning](https://semver.org/) as far as the public API
(`io.github.search5.hg4j`, without `internal`) is concerned.

## [1.2.0] - 2026-12-21

### Changed
- The code base was written again from the beginning from specifications and recorded `hg` behavior.
  The license stays the Apache License 2.0.
- The server side refuses more by default. An HTTP write without an authenticated user is answered with `401`
  (use `remoteUser(...)`, or `allowAnonymousPush(true)` to allow anonymous writes). A request with an ambiguous
  `cmd` is answered with `400`. Web permissions are judged on the execution arguments, including body arguments.
  Concurrent requests are limited by permits and answered with `503` on timeout.
- `addExtra` rejects keys and values that would change meaning when the changeset text is read back
  (`HgRejectedException` of kind `EXTRA`).
- `annotate()` returns an `AnnotatedFile` and has a limit on file size and line count.
- An unexpected `RuntimeException` inside the library reaches the caller as `HgInternalException`.

### Added
- Typed hook points, `HgEvent`s and `HgLimits`.
- Cancellation and deadlines are observed while waiting for a lock; lock-wait events.
- Exchange of obsolescence markers (off by default) and the list commands of the `topic` extension.
- Maven Central publishing configuration (sources and Javadoc jars).

See [manual/docs/upgrading.md](manual/docs/upgrading.md) for the full list of behavior changes.

## [1.1.0] to [1.1.3] - 2026-11
Published to Maven Central under the Apache License 2.0.

## [1.0.0], [1.0.1]
First releases, published to Maven Central under the Apache License 2.0.
