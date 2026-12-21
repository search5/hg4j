# Serving repositories

hg4j can answer the Mercurial wire protocol, so a stock `hg` client can clone, pull and push against a
repository that your application hosts. There are two server objects, one per transport:

| Class | Transport | Use |
|---|---|---|
| `HgHttpServer` | HTTP(S), a `jakarta.servlet.http.HttpServlet` | web applications; also LFS batch API and objects |
| `HgSshServer` | stdio of an SSH session | the front end (your SSH server) calls `handle` once per connection |

Both share a [`HgServerPolicy`](#server-policy) (hooks and read-only mode) and the limits of the
[environment](configuration.md#limits). Creating a server object is cheap, and after `build()` it never changes,
so it is safe to create one per request or to keep one for the life of the application.

!!! note "The server does not authenticate"
    Authentication is done by your container or application. The HTTP server does not interpret
    `Authorization`, does not send `WWW-Authenticate` and uses no `HttpSession` or cookie. It only asks *who the
    remote user is* (a callback) and *whether this request is read-only* (another callback).

## HTTP server

```java
HgHttpServer server = HgHttpServer.builder(hg, HgServerPolicy.defaults())
        .basePath("/team/project")           // the repository address inside the servlet mapping
        .enforceWebPermissions(false)        // the application authorizes, not the web.* settings
        .remoteUser(req -> req.getRemoteUser())
        .readOnlyResolver(req -> false)
        .build();
```

The server never uses the `Hg` you pass for request processing; it opens the same repository anew for each
request. Keep your handle open as long as the server is used (the server never closes it). A handle whose scope
includes secret changesets is rejected with `IllegalArgumentException` because the wire exposes only the visible
scope.

You can install it as a servlet, or call it from your own servlet or filter after your authorization step:
`server.service(request, response)` is public and does not throw `ServletException`. An `IOException` is thrown
only for a broken response connection; if the reply of an already committed write cannot be sent, the call still
ends normally so that your after-push processing can run.

### A runnable example

The program below serves one repository on an embedded Tomcat (any Servlet 6 container works; Tomcat is used here
only to make the example self-contained) and prints the URL. Clone it with
`hg clone http://127.0.0.1:<port>/team/project`.

```java
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.catalina.Context;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;

public class ServeRepository {
    public static void main(String[] args) throws Exception {
        Path repoDir = Path.of(args[0]);
        Path tomcatBase = Files.createTempDirectory("tomcat");
        try (Hg hg = Hg.open(repoDir, OpenOptions.defaults().displayName("team/project"))) {
            HgHooks hooks = HgHooks.builder()
                    .onPostChangegroup(ctx -> System.out.println("received " + ctx.nodes().size() + " changesets"))
                    .build();
            HgHttpServer server = HgHttpServer.builder(hg, HgServerPolicy.builder().hooks(hooks).build())
                    .basePath("/team/project")
                    .enforceWebPermissions(false)
                    .build();

            Tomcat tomcat = new Tomcat();
            tomcat.setBaseDir(tomcatBase.toString());
            Connector connector = new Connector("HTTP/1.1");
            connector.setPort(0);                                   // any free port
            tomcat.getService().addConnector(connector);
            tomcat.setConnector(connector);
            Context context = tomcat.addContext("", tomcatBase.toString());
            Tomcat.addServlet(context, "hg", server).addMapping("/*");
            tomcat.start();
            System.out.println("serving on http://127.0.0.1:" + connector.getLocalPort() + "/team/project");
            System.in.read();                                       // run until standard input closes
            tomcat.stop();
        }
    }
}
```

With no authentication in front of it, anonymous clones and pulls work and a push is refused with `401`.

### How a request is decided

The first step that applies ends the request:

| # | Condition | Answer |
|---|---|---|
| 1 | repository address does not match `basePath` | `404` |
| 2 | `cmd` is ambiguous (duplicate or percent-encoded), a malformed percent encoding in the address, or a `cmd` on an LFS path | `400` |
| 3 | `cmd` missing on a wire address | `400` |
| 4 | method not allowed for the address (wire `GET`, `HEAD`, `POST`; LFS batch `POST`; LFS object `GET`, `PUT`) | `405` |
| 5 | LFS path while LFS is not served | `404` |
| 6 | web permissions on and read denied | `401` |
| 7 | unknown command | `400` |
| 8 | read request (a `batch` containing a write also takes this first): no request permit within `requestGateWait` | `503` with `Retry-After: 1` |
| 9 | write request: read-only | `403` (body `0\nrepository is read-only\n`) |
| 9 | write request: not `POST` | `405` |
| 9 | write request: TLS required (`web.push_ssl`) and not secure | `403` |
| 9 | write request: anonymous and anonymous push not allowed | `401` |
| 9 | write request: no write permission | `401` |
| 9 | a write inside `batch` that would be authorized as a read | `403` |
| 10 | write request: no write or upload permit within `requestGateWait` | `503` with `Retry-After: 1` |
| 11 | read request: no read permission | `401` |
| 12 | command execution | the command's answer |

Rows with the same number are checked in the listed order. Responses never contain server paths, exception names or stack
traces. An exception during handling becomes a status and is not thrown to the container.

If heap runs short while a request is being answered, the server answers `503` with `Retry-After: 1` when nothing
has been sent yet (LFS requests with an empty body, text replies with `0\nserver busy\n`), and drops the
connection when the body is already streaming, so that a half reply never looks like a normal ending. A push that
has already been applied is not reported as a rejection.

### Authorization

* `remoteUser(...)` returns the authenticated user name; `null` or empty means **anonymous**. It is called at most
  once per request. Without it the server uses the request's `getRemoteUser()`, so if your container does no
  authentication even a normal push gets `401`.
* `allowAnonymousPush(true)` allows anonymous writes (default `false`).
* `enforceWebPermissions` (default `true`, like Mercurial and stricter in places) applies the `web.allow-read`,
  `allow-pull`, `allow-push`, `deny-push` and `push_ssl` settings. An application that authorizes itself passes
  `false`.
* `readOnlyResolver(...)` decides per request whether it is read-only: a write then gets `403` and a `batch`
  containing any write is refused as a whole with nothing executed. If the callback throws, the request fails with
  `500` and nothing is written.
* `allowBatchedWrites` decides whether writes inside `batch` are allowed when web permissions are off and there is
  no read-only decision. The default is `false`: a server that leaves authorization to the application answers
  `403` to a write hidden inside a request that was authorized as a read.

`isWriteRequest(request)` answers "does this request change the repository?" using **the same interpretation as
execution**: `pushkey`, `unbundle` and `putlfile` are writes; for `batch` it is `true` if any write command is inside, if
`cmds` cannot be interpreted or if an argument exceeds the limit. Authorize with it (and with `readOnlyResolver`);
`WireCommands.requiresPush` alone would miss a write hidden in `batch`:

```java
void handle(HgHttpServer server, HttpServletRequest req, HttpServletResponse res, String user) throws IOException {
    boolean anonymous = user == null || user.isEmpty();
    if (server.isWriteRequest(req) && anonymous) { res.setStatus(401); return; }
    server.service(req, res);
}
```

`WireCommands.isKnownCommand(name)` is useful for metric tags: pass it the `cmd` value you extracted from the
query string yourself. (The server parses the query string from its raw text and never calls `getParameter*`.)

Calling `isWriteRequest` before `service`, or several times, gives the same `service` result; when it has to read a
`batch` body argument it keeps what it read in a request attribute that `service` reuses.

### Wire commands

`WireCommands.isKnownCommand(name)` recognizes exactly these 25 names (case sensitive, no surrounding whitespace):
`hello`, `capabilities`, `heads`, `branchmap`, `lookup`, `known`, `between`, `branches`, `listkeys`, `pushkey`,
`getbundle`, `changegroup`, `changegroupsubset`, `stream_out`, `clonebundles`, `clonebundles_manifest`,
`get_cached_bundle_inline`, `batch`, `protocaps`, `debugwireargs`, `unbundle`, `lheads`, `statlfile`, `getlfile` and
`putlfile`. `WireCommands.requiresPush` is `true` only for `pushkey`, `unbundle` and `putlfile`.

### Receiving pushes

One `unbundle` request is one transaction (named `serve`). The body is first received completely into a temporary
file and only then is the repository lock taken, so a slow upload does not block other pushes. Parts are processed in
the order received; if any part is rejected everything before it is rolled back. On a *publishing* server every
phase becomes public; on a non-publishing server new changesets become draft (a secret changeset the client proved
stays draft). Bookmarks go through the same decision callback and hooks in the `bookmarks` and `pushkey` parts and in
the `pushkey` command. A pre hook that rejects cancels the whole request and its reason reaches the client as an
error part (see [Hooks and events](hooks.md)).

### LFS over HTTP

The batch endpoint is `<repository>/.git/info/lfs/objects/batch` (a read request) and objects are
`<repository>/.hg/lfs/objects/<oid>` (`GET` is a read, `PUT` a write; chunked bodies are accepted). `lfsServing(...)`
chooses the mode:

| `LfsServing` | Effect |
|---|---|
| `FOLLOW_CONFIG` (default) | serve if the `lfs` extension or requirement exists and `experimental.lfs.serve` is not false |
| `ENABLED` | serve even if the configuration says no |
| `DISABLED` | do not serve; the two LFS paths answer `400` or `404` |

The links in a batch answer use the scheme of the request and its `Host` header (as Mercurial does; `X-Forwarded-*` is not
read), so allowing only known hosts is up to your application (a proxy, the container or a filter).

The advertisement (`lfs`, `lfs-serve`, `streamreqs`) does not change with this value. A body above
`uploadObjectMaxBytes` is answered `413` without being read.

## SSH server

A front end (for example Apache MINA SSHD, which hg4j itself uses for its client) interprets
`hg -R <path> serve --stdio`, authenticates, opens the repository and calls `handle` once per connection:

```java
HgSshServer ssh = HgSshServer.builder(hg, HgServerPolicy.defaults())
        .remoteAddress("203.0.113.5")                 // appears in HG_URL of hooks
        .build();
ssh.handle(in, out, err, /* readOnly */ false);       // returns when the client ends the session
```

* The object sends nothing first (no banner), reads command lines and answers. A blank line or end of input ends the
  session. An unknown command is answered `0\n` and the session continues.
* `in`, `out` and `err` are never closed; `out` and `err` are flushed before `handle` returns. `err` may be `null`.
* The server opens the repository per connection and never closes the handle you pass. A handle that includes
  secret changesets is rejected with `IllegalArgumentException`.
* A failure that prevents any reply (an unreadable argument, an unknown node in `getbundle`, a lock failure, a hook
  failure, a limit violation) **sends no reply and ends the session**, writes `abort: <text without internal
  information>` to `err` when there is one, and `handle` still **returns normally**. It throws `IOException` only for
  an I/O error of the streams themselves, so your after-push processing is not skipped.
* If the policy or the `readOnly` argument is true, `unbundle` and `putlfile` answer `23\nrepository is read-only`,
  `pushkey` answers `2\n0\n`, reads keep working and the session continues. HTTP refuses the whole `batch` instead;
  this is an intentional transport difference.
* To refuse a connection with a reason (for example failed authentication) without a repository, use
  `HgSshServer.reject(in, out, err, "permission denied")`: it answers the greeting commands and answers any other
  first command with the reason. With an error channel the reason goes there only (the client shows it as
  `remote: ...`) and the normal output gets an empty line; without one, the reason is written as one line to the
  normal output. Its argument limits are the defaults of `HgLimits`, not those of your environment.
* Concurrency permits are held **while one command runs**, not for the connection. Reads, applying writes and
  `putlfile` uploads are counted in their own pools (`maxConcurrentRequests`, `maxConcurrentWriteRequests`,
  `maxConcurrentUploadRequests`), and there is no anonymous share (the front end already authenticated). If no permit comes within `requestGateWait`, no
  reply is sent, the session ends and `abort: server busy` goes to `err`.

## Server policy

`HgServerPolicy` is shared by both transports: `hooks(HgHooks)` (merged with the environment's hooks; on the same
name the request's hook wins) and `readOnly(boolean)`. When read-only, every request that would change the repository
(also phase only, marker only, and stream) is refused before it is applied; no hook is called and the repository is
unchanged.

## Notes

* **Header limit.** A large `getbundle` argument arrives as many `X-HgArg-N` headers, so raise your container's
  request header limit and header count.
* **Limits.** Write requests are bounded by `pushBodyMaxBytes`, `inflatedMaxBytes`, `revisionMaxBytes`, the bundle
  part limits and `requestArgumentMaxBytes`; see the [limits table](configuration.md#limits). Permit counts
  (`maxConcurrentRequests` 32, `maxConcurrentWriteRequests` 16, `maxConcurrentUploadRequests` 64,
  `maxConcurrentAnonymousRequests` 8) bound total memory in proportion to the number of permits.
* **Bookmark exclusion.** The environment's `bookmarkExclusion` predicate makes a name absent in read responses and
  forbids creating, moving or deleting it in writes, for HTTP and SSH alike. If the predicate throws, the request fails
  and nothing is written.
* **Files you place in the repository.** Pull bundles, inline bundles in `bundle-cache` and the text of the
  manifest are sent as they are without inspection; do not place files that contain secret or hidden changesets.
  Malformed manifest lines, and lines pointing outside `.hg`, are skipped and reported as a `WARNING` event.


## Evolution exchange (obsolescence markers)

Off by default. `HgServerPolicy.builder().evolutionExchange(true)` (HTTP and SSH alike) makes the server

* advertise `obsmarkers=V0,V1` and the `obsolete` listkeys namespace;
* accept `obsmarkers` parts in a push (mandatory or advisory), store the new markers in the same transaction as the
  changesets, answer with `REPLY:OBSMARKERS` (`new=<count>`) and print `N new obsolescence markers` and
  `obsoleted M changesets`; the hook variable `HG_NEW_OBSMARKERS` is set for `pretxnclose` and `txnclose`;
* send, with `getbundle`, the markers that concern the changesets the client receives, in the highest version the client names.

```java
HgServerPolicy policy = HgServerPolicy.builder()
        .evolutionExchange(true)
        .obsMarkerPolicy((markers, count, ctx) ->
                ctx.remoteUser() == null ? Decision.reject("markers need a signed-in user") : Decision.allow())
        .build();
```

Rules worth knowing:

* A malformed part, a marker the file version cannot hold, or a request over `maxObsMarkerBytes` or
  `maxObsMarkerRecords` is refused as a whole with `error:abort`; the repository is unchanged.
* Markers that name a secret, archived or internal changeset are never sent. After a secret changeset is made draft the
  markers are sent. A client that already has the precursor cannot learn of a replacement by a secret successor.
* `M` in `obsoleted M changesets` counts only changesets the server shows (not public, not secret, not obsolete before the
  request, once per changeset), so the line does not reveal whether a secret changeset exists.
* **A user who may push can hide other users' drafts with a marker.** Do not switch this on together with anonymous push;
  refuse requests with `HgServerPolicy.Builder.obsMarkerPolicy(...)`, which is called once per request with the new
  markers (a one-pass `Iterable`), the request's read-only repository view (scope `INCLUDING_SECRET`; do not put what is read through its hidden-scope sibling into the
  answer) and the remote user, and answers
  `Decision.allow()` or `Decision.reject(text)`.
* `pushkey obsolete` is always refused; stream clones of a repository with markers stay refused.

## Topic list commands

Off by default. `HgServerPolicy.builder().topicSupport(true)` (independent of `evolutionExchange`) lets a client of the
Mercurial `topic` extension push a new topic head without `-f`. The server never runs the extension; it only stores the
`topic` key of a changeset's extra (without checking the name) and offers the following over HTTP and over SSH alike (an SSH
client sends `tns_heads` with the argument line `namespaces 2` followed by `2a`). When the switch is off, both transports answer
the two commands as unknown commands (`0\n` over SSH):

* the capability words `topics`, `topics-namespaces`, `ext-topics-tns-heads` and `ext-topics-publish=none|all` (by
  `phases.publish`);
* the wire commands `branchmaptns` (one line per group, `<branch>[//<topic>] <head>...`, no final newline) and
  `tns_heads` (only `namespaces=2a`, that is `*`, and it may be one command of a `batch`; the same heads as `heads`; any other value or
  a missing argument is refused with a clean error, and so is `branchmaptns` inside a `batch`);
* a wider `check:updated-heads`: a node passes when it is the head of its group, not only when it has no descendant on its
  branch. `check:heads` is unchanged.

A group is (branch, topic) for a draft changeset that has a non-empty `topic`, and (branch, no name) for the rest. Lines are
ordered by the smallest revision of each group. Names are percent-encoded; a `/` that touches another `/` or the end of a name
is encoded as `%2F` so that `//` stays the only separator. Changesets that are secret, hidden or obsolete (unless they are a
head) are not members. `heads` and `branchmap` are not changed and still show every topic head.

`HgLimits.maxTopicEntries` (default 100,000; `null` for none) bounds the sum of heads and lines of one answer; the answer
is refused as a whole, never cut. With the switch off both commands are unknown commands.

## Publishing pushes

Two independent options of `HgServerPolicy` look at a push that turns draft changesets public on a server that does not
publish by itself (through a `phase-heads` part or `pushkey phases`, also for changesets that arrive in the same request):

```java
HgServerPolicy policy = HgServerPolicy.builder()
        .rejectPublishCreatingHeads(true)
        .publishPolicy((summary, ctx) -> summary.branches().size() > 1
                ? Decision.reject("publish one branch at a time") : Decision.allow())
        .build();
```

* `rejectPublishCreatingHeads(true)` refuses the request when, on some branch, the number of heads without a topic grows.
  The text is `push creates new heads on branch '<branch>': <12 hex digits> ...` (at most 100 heads, the branch whose new
  head has the smallest revision) and nothing changes. A refusal text longer than 255 bytes (also one from a policy callback)
  is cut in the abort message and sent whole as a line of output too. The client is not asked; `-f` does not help. Mercurial itself has no
  such check.
* `publishPolicy(PublishPolicy)` is called for every such request with a `PublishSummary` (per branch: the changesets that
  become public, the head counts before and after, the new heads) and the `RequestContext`. It is not called when the
  built-in check has refused, and not for pushes that publish nothing. Order: `ObsMarkerPolicy`, the built-in check,
  `PublishPolicy`, then the hooks.
