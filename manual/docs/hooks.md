# Hooks and events

Hooks let your application (or the repository's configuration) observe and veto changes. **Events** report
warnings and completed writes. Both work for the writes your own code makes (commit, merge, pull, ...) and for
the requests the [server](serving.md) receives.

## Where hooks come from

| Source | How it is written | Runs |
|---|---|---|
| Repository or global configuration, shell | `[hooks]` entry such as `pretxncommit.audit = ./check.sh` | via `/bin/sh -c` (`cmd.exe` on Windows) in the repository root, with the process environment plus `HG_*` variables |
| Repository or global configuration, Java | `[hooks]` entry `prepushkey.guard = java:ref-guard` | the named hook you registered in code |
| The environment | `HgEnvironment.Builder.hooks(HgHooks)` | for every repository opened with that environment |
| One request | `setHooks(HgHooks)` on a write command, or `HgServerPolicy.hooks(...)` on a server | only that request |

An `HgHooks` value holds *named* hooks and *unnamed* hooks:

```java
HgHooks hooks = HgHooks.builder()
        .named("audit-node", ctx -> { System.out.println("checking " + ctx.env().get("HG_NODE")); return true; })
        .namedPost("announce", ctx -> System.out.println("transaction closed"))
        .onPrePushkey(ctx -> !ctx.key().startsWith("reserved/"))
        .onPreCommitChangeset(ctx -> ctx.user().endsWith("@example.org"))
        .onPostChangegroup(ctx -> System.out.println(ctx.nodes().size() + " new changesets"))
        .build();
```

* A **named** hook is called from the configuration through `java:name`. A name matches `[A-Za-z0-9_.-]+`, is case
  sensitive and is trimmed. `named` registers a pre hook (it can reject), `namedPost` a post hook. A named hook
  receives the base `HookContext`; cast it to the typed context of the hook point if you need more.
* An **unnamed** hook is registered for one typed hook point (`onPreTransaction`, `onPreChangegroup`,
  `onPrePushkey`, `onPostPushkey`, `onPostChangegroup`, `onPreCommitChangeset`) and needs no configuration.
* Looking up a name checks the request's hooks first, then the environment's; on the same name the request wins.

Supported hook names in `[hooks]` are the ones below. `pre-<command>`, `post-<command>`, `fail-<command>`,
`preupdate` and `update` are not supported: if they appear in the configuration they simply do not run.

* Hooks that can reject: `prelock`, `prewlock`, `pretxnopen`, `prechangegroup`, `pretxnchangegroup`, `prepushkey`,
  `pretxnclose`, `pretxnclose-bookmark`, `pretxnclose-phase`, `preoutgoing`, `prelistkeys`,
  `pretransmit-inline-clone-bundle`, `precommit`, `pretxncommit`, `pretag`.
* Post hooks: `pushkey`, `txnclose`, `txnclose-bookmark`, `txnclose-phase`, `changegroup`, `incoming`, `outgoing`,
  `listkeys`, `txnabort`, `commit`, `tag`.

A settings file in the repository owned by an untrusted user is ignored as a whole, hooks included; see
[Security](security.md#configuration-files).

## Typed hook points

| `HookPoint` | When | Context |
|---|---|---|
| `PRE_TRANSACTION` | an extension: a gate before every write, called once per request **before the lock is taken** | `TransactionContext` (`operation()`) |
| `PRE_CHANGEGROUP` | once, before applying, for every `unbundle` request that changes the repository | `ChangegroupContext` (nodes not yet known) |
| `PRE_PUSHKEY` | for every bookmark or phase update | `PushkeyContext` (`namespace()`, `key()`, `oldValue()`, `newValue()`) |
| `POST_PUSHKEY` | only for a pushkey that was applied | `PushkeyContext` |
| `POST_CHANGEGROUP` | once for each changegroup that brought at least one new changeset, and also when it only released secret changesets (`revealedNodes()`) | `ChangegroupContext` (`nodes()`, `revealedNodes()`) |
| `PRE_COMMIT_CHANGESET` | for **each new changeset** of a write without a working copy (commit, tag, sign, merge, squash, graft) | `CommitContext` (`node()`, `parents()`, `branch()`, `user()`, `operation()`, `bookmarkMoves()`, `tagNames()`, `tagTarget()`) |

Other Mercurial hook names can only be wired with `java:name`; they receive the base `HookContext` and read values
through `env()`, whose keys and text values equal the `HG_*` variables of a shell hook (the process environment is
not mixed in; a variable without a value is the empty string). `point()` is `null` for such a hook.

`PushkeyContext` hooks run for the `pushkey` command (also inside `batch`) and for bookmark parts inside bundle2.
For the writes your own code makes (commit and the like) `PRE_PUSHKEY` is **not** called.

`HookContext.repository()` returns a **read-only** `Hg` that sees the repository as it is while the hook runs (the
changesets just received are visible). Its scope includes secret changesets (`INCLUDING_SECRET`); `includingSecretAndHidden()`
on it gives a read-only sibling that also shows hidden changesets and ends with the hook, so do not put what that sibling reads
into a response without deciding that the caller may see it. Calling a write command on it throws `IllegalStateException`; the
handle cannot be used after the hook returns or on another thread.

## Order

At one hook point:

1. shell hooks run first. For a hook type that can reject, **all** must succeed and the first failure stops the
   point. For a post type every shell hook runs, a failure is only a warning, and the Java hooks still follow;
2. then the Java hooks run: (a) the `java:` entries of the configuration, in configuration file order, (b) the
   environment's unnamed hooks, (c) the request's unnamed hooks.

If one rejects, the later ones do not run. For merges the transaction hooks run in this order: `prewlock`, `prelock`,
`pretxnopen`, `pretxncommit` per changeset, `pretxnclose`, close, `txnclose*`; for commit, tag and signing commits
`prewlock` and `prelock` run first and `precommit` after them. A local `phase` change takes only the repository (store) lock and runs only `prelock`, then `pretxnopen`, `pretxnclose-phase` once per changed changeset and `pretxnclose`; `prewlock` is not run, as with `hg phase`. A merge, squash or graft dry run calls no hooks; a rollback dry run still takes the lock and runs `prewlock` and `prelock`.

## Rejecting

A pre hook (`HgHook`) returns `true` to allow and `false` to reject, or throws:

```java
HgHook<CommitContext> freeze = ctx -> {
    if (ctx.branch().equals("release")) throw new HgHookAbortException("The release branch is frozen");
    return true;
};
```

| What the hook does | What the caller gets |
|---|---|
| returns `false` | `HgRejectedException` of kind `HOOK`, message `<hook name> hook failed` |
| throws `HgHookAbortException` | kind `HOOK`; the reason reaches the client **as written** (for example `pretxncommit.freeze hook failed: The release branch is frozen`) |
| throws any other exception | kind `HOOK`; the message carries no internal information, the exception stays only as the cause |
| a shell hook exits non-zero | kind `HOOK`, message `<hook name> hook exited with status N` |
| `java:name` that is not registered | kind `HOOK`, message `<hook name> hook is invalid: no such java hook` |

Because you write the reason of an `HgHookAbortException`, it is the one exception to the rule that messages never
reveal server paths. Do not put internal information in it. Over the wire a rejection is an error part such as
`error:abort`; the client sees `remote: ...` lines.

A rejection cancels the **whole** request and rolls back everything before it. The repository is unchanged.

## Post hooks

`HgPostHook` has no return value and cannot reject:

* It is called only for changes that were applied, never for a cancelled request.
* An exception does not undo the change and does not stop the server reply. It is reported as a
  `HgEvent.Kind.WARNING` event (or to `System.Logger` without a listener) and is **not** sent to the client.
* If one post hook fails the remaining ones still run, even if the client disconnected, as long as the change was
  applied. They run on the request's thread after the shell hooks.
* A failing **shell** hook of a post type does not stop the Java hooks that follow it; it is only a warning.
* A name that is not registered gives only a warning event. The `reason` attribute of these hook warnings is
  `unregistered-java-hook`, `post-hook-failed`, `python-hook` (a `python:` value is never run) or `untrusted-hook`
  (a hook defined only in an untrusted configuration file is not run). A name registered with `named` (a pre hook) but referenced
  from a post point is treated as unknown.

## Events

Set a listener on the environment:

```java
HgEnvironment env = HgEnvironment.builder()
        .eventListener(event -> {
            switch (event.kind()) {
                case WRITE_COMPLETED -> System.out.println(event.repositoryDisplayName() + " changed by " + event.operation());
                case WARNING -> System.err.println("warning: " + event.message() + " " + event.attributes());
            }
        })
        .build();
```

`HgEvent` has the kind, the repository display name (or `null`), the operation (for `WRITE_COMPLETED`), a message
that never contains server paths, and string attributes (keys in lower case with dots).

* `WRITE_COMPLETED` is emitted **once**, after a transaction that actually changed the repository is closed (at the
  same point as hooks, after the post hooks). A phase change, `rebuildFncache` or `recover` that changed nothing, and a
  rollback preview, emit none. `fork` emits none.
* `WARNING` covers a configuration key that was ignored unread (`kind=ignored-config`, `key`), an unknown character
  set, an extension that could not be loaded, hook problems (`source=hooks`, `hook`, `reason` such as
  `unregistered-java-hook` or `post-hook-failed`), lock wait notices (`lock.kind` and seconds only), an ignored
  untrusted `hgrc` (`kind=untrusted-config`), skipped pull-bundle manifest lines (`source=pullbundles`), clone-bundle
  check problems (`source=clonebundles`, `reason`), a malformed line of the `bookmarks` file (`source=bookmarks`), and a signature public key that could not be parsed
  (`source=signatures`). Configuration values are never put in the text or attributes, since a value may contain
  paths or secrets.
* The listener is called on the request's thread, without a repository lock, and must return quickly and be thread
  safe. An exception from it is ignored.

## OperationKind

`OperationKind` names the write that hook contexts and events refer to: `COMMIT`, `TAG`, `SIGN`, `MERGE`, `SQUASH`,
`GRAFT`, `UNBUNDLE`, `PUSHKEY`, `PUTLFILE`, `LFS_UPLOAD`, `REBUILD_FNCACHE`, `BOOKMARK`, `PHASE`, `PULL`, `RECOVER`,
`ROLLBACK`. The same command always maps to the same value: `unbundle` (file or received by the server) is
`UNBUNDLE`, a pull is `PULL`, bookmark set, delete and rename are `BOOKMARK`. `PUSHKEY`, `PUTLFILE` and `LFS_UPLOAD`
are requests the server receives. `fork` has no value: it fills a new repository and produces neither an event nor a
`PRE_TRANSACTION` hook.

## Notes

* **Obsolescence markers.** When a push, `pull` or `unbundle` with the evolution exchange on stores new markers, the hook
  variable `HG_NEW_OBSMARKERS` (the number of new markers of the transaction, duplicates not counted) is set for the hooks
  of that transaction, for example `pretxnclose` and `txnclose`. It is absent when no new marker arrived. A refusal by
  `ObsMarkerPolicy` or `PublishPolicy` comes before the hooks of the close.
* **Threads.** Hooks and the listener run on the thread that handles the request, so they should return quickly.
* **Repositories cannot add Java code.** A `java:name` entry in a settings file only selects a hook you registered;
  an unregistered name is rejected as invalid (or only warned about, for a post hook).
* **Shell hook environment.** The standard input of a shell hook is empty (EOF); standard output and error are
  merged. Cancellation, a deadline or a thread interrupt end the hook and its child processes. The `HG` variable comes
  from `HgEnvironment.hgExecutableForHooks`. A hook that can reject ends at once on cancellation (`CANCELLED`); one
  that cannot reject gets 5 seconds after the cancellation was seen and at least 1 second of its own run, then ends
  with a warning. A `python:` value is never run (rejection, or a warning for a post type), and neither is a hook
  defined only in an untrusted configuration file (for a hook type that can reject, this rejects the request with
  "untrusted hook <name> not executed"; for a post type only the `untrusted-hook` warning is emitted). `<name>:run-with-plain` (default true) sets `HGPLAIN=1`; `no` always sets `HGPLAIN` to an empty
  value, even if the server process has one; `auto` sets `1` when the server process has `HGPLAIN` or
  `HGPLAINEXCEPT` in its environment (even empty) and an empty value otherwise.
  `HG_PENDING` is passed to hooks that run before a transaction closes. With `push.pushvars.server=true`, pushvars
  become `HG_USERVAR_<KEY>`; a key that is not letters, digits and underscores is left out, and bytes of a value that are not
  valid UTF-8 are replaced with U+FFFD. If the output of the
  hooks exceeded the receiver's size limit, a point that can reject is rejected with
  `<type> hook output exceeds the limit`.
