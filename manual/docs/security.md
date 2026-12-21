# Security model

hg4j is designed to sit behind your application, which owns users, sessions and policy. The library supplies the
protections that must hold *regardless* of what a client or a repository's contents say.

## Principles

* **No external programs.** The library runs no `hg`, `ssh` or `git`. The only exception is a shell hook from the
  `[hooks]` section, which you control through the trust rules below.
* **Anonymous means read-only.** The HTTP server treats a request without a remote user as anonymous. Anonymous reads
  are allowed (unless web permissions deny them); anonymous writes are refused with `401` unless you call
  `allowAnonymousPush(true)`.
* **Unknown or odd requests are refused.** An unknown `cmd`, a duplicated or percent-encoded `cmd` and an LFS path
  carrying a `cmd` give `400`.
* **Messages do not leak paths.** Exception messages, HTTP bodies, events and hook rejections contain no server
  paths, secret changeset data or configuration values. The only text you write yourself is an
  `HgHookAbortException` message.
* **Secret changesets stay hidden.** The wire exposes only the visible scope. `Hg` handles that include secret
  changesets cannot be given to a server.
* **Stricter than Mercurial where it matters for a server.** For example, a path with `..`, an absolute path or a
  NUL byte is refused, and a repository's `hgrc` cannot name programs.

## Remote addresses

Every outbound connection (pull source, redirects, clone bundles, LFS batch and objects, largefiles, the SSH host) is
checked against the environment's `AddressPolicy`. The check uses the **resolved address bytes**. For plain http the library connects to the checked IP literal, so the name is not
resolved again; for https the name is kept and the JDK resolves it again (the certificate name check protects that connection), and behind
a proxy the proxy resolves it. If a name resolves to several
addresses and any one is rejected, the connection is refused.

For plain http the `Host` header carries the host name only if the JVM option
`-Djdk.httpclient.allowRestrictedHeaders=host` is set (the library only reads it and never sets it); otherwise the IP
address is sent as `Host`, which is a known limit. https connects by name and is not affected.

Rejected by default:

* loopback (`127.0.0.0/8`, `::1`);
* link local (`169.254.0.0/16`, which contains cloud metadata services, and `fe80::/10`);
* unspecified (the whole `0.0.0.0/8` range and `::`);
* IPv6 notations that embed IPv4 (mapped, compatible, NAT64, 6to4, translated), judged by the embedded IPv4;
* known metadata addresses (`fd00:ec2::254`, `fd20:ce::254`, `100.100.100.200`).

Internal ranges such as `10.0.0.0/8` are **not** rejected by default: add them with `deny` if your application should
not reach them.

```java
AddressPolicy policy = AddressPolicy.builder()
        .deny("10.0.0.0/8")                       // internal network
        .allow("127.0.0.1")                       // for a local test mirror
        .checker(target -> !target.address().getHostAddress().startsWith("192.168."))
        .allowLocalSources(false)                 // default
        .build();
HgEnvironment env = HgEnvironment.builder().addressPolicy(policy).build();
```

A violation throws `HgAddressRejectedException` (`ADDRESS_REJECTED`) and the repository is unchanged. A rejection while
fetching LFS or largefile objects does not cancel the pull; the object is reported as not fetched with that reason.
Local paths, `file:` URLs and bundle files are not remote addresses; `allowLocalSources` (default `false`) decides
them for pull. `build()` throws `IllegalArgumentException` for a malformed address or CIDR text. Only numeric literals are accepted and no
name is ever resolved: host names, non-standard forms such as `127.1`, `0x7f.0.0.1` or `2130706433`, IPv6 zone ids
(`::1%1`) and prefix lengths such as `/+8` or `/08` are rejected. An IPv6 text keeps its IPv6 prefix length, so
`::ffff:0:0/96` covers every IPv4 address.

### Credentials and SSH

`Credentials` never prompts. HTTP supports Basic and Digest; passwords and passphrases are never written to any
repository file. The library never changes the array you pass in. Every use of a password or passphrase works on a fresh
`char[]` copy that is overwritten with zeros afterwards (including the copy made for proxy authentication). Two
limits remain: the secret becomes an immutable `String` where the JDK HTTP client or the SSH key loader takes it, and the
credentials object keeps its own copy until it is garbage collected. Clear your own array when you no longer need it. For SSH you choose the host-key verification: `SshHostVerification.KnownHostsFile` or
`SshHostVerification.PinnedFingerprints`. **There is no case that turns verification off.**
Without a choice, `~/.ssh/known_hosts` (under the JVM's `user.home`) is used and a host that is not listed there is
rejected. Keys and settings in `~/.ssh` (including `~/.ssh/config`) are never read.

## Configuration files

A repository's `.hg/hgrc` is data from the repository, not from you.

* A file whose owner is not the process user and is not listed in `[trusted] users` (or whose group is not in
  `[trusted] groups`) is ignored as a whole; a `WARNING` event (`kind=untrusted-config`) is emitted. The trust lists are
  read from global files and your overrides, never from the file being judged. Hooks defined there do not run, and a
  rejectable hook defined in an untrusted file stops the request instead of being silently skipped.
* Keys that name programs (`ui.ssh` and the clone-bundles command settings) are read-ignored; an ignored key produces a
  `WARNING` event with the key name but never the value.
* `configure()` refuses to write those keys.
* A repository's `hgrc` cannot change limits, hooks you registered, the address policy or callbacks.

Shell hooks run with your process permissions. Only trusted users should own the repositories you open.

## Serving checklist

| Concern | What to do |
|---|---|
| Authentication | in your container or filter; pass `remoteUser(...)` to the server |
| Authorization | `enforceWebPermissions(false)` and your own check with `isWriteRequest`, or use `web.*` settings |
| TLS | terminate it in front, and set `web.push_ssl` if pushes must be secure |
| Anonymous writes | leave `allowAnonymousPush` at `false` |
| Read-only periods | `readOnlyResolver(...)` or `HgServerPolicy.readOnly(true)` |
| Reserved bookmark names | `HgEnvironment.bookmarkExclusion` |
| Request flooding | permit limits and `requestGateWait` ([Concurrency](operations.md)) |
| Obsolescence markers | keep `evolutionExchange` off unless needed; with it on, a user who may push can hide other users' drafts, so refuse requests with `obsMarkerPolicy`, never allow anonymous push together with it |
| Publishing pushes | `rejectPublishCreatingHeads(true)` and `publishPolicy(...)` for servers that do not publish by themselves |
| Huge pushes | `pushBodyMaxBytes`, `inflatedMaxBytes`, `revisionMaxBytes` |
| Logging | the library puts no passwords or paths in messages, but your own request logs may |

## Notes

* **Secret and hidden data.** Pull bundles and files you place under the repository are served as they are without
  inspection; do not put secret or hidden changesets in them.
* **Signing** goes through the `Signer` you supply; the library starts no `gpg`.
* **Dry runs** of merge, squash and graft change nothing and call no hooks, so they are safe as a preview for untrusted callers (a rollback dry run still takes the lock and runs the lock hooks).
