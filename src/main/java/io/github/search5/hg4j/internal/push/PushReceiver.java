/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.internal.push;

import io.github.search5.hg4j.internal.config.ServerSettings;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.exchange.apply.ApplyJob;
import io.github.search5.hg4j.internal.exchange.apply.ApplyResult;
import io.github.search5.hg4j.internal.exchange.apply.ChangeApplier;
import io.github.search5.hg4j.internal.exchange.apply.PushJob;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.hooks.HookPoint;
import io.github.search5.hg4j.hooks.PushkeyContext;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.hooks.HookRunner;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.txn.TxnHooks;
import io.github.search5.hg4j.internal.write.BookmarkWriter;
import io.github.search5.hg4j.internal.write.Pushkey;
import io.github.search5.hg4j.internal.write.WriteSupport;
import io.github.search5.hg4j.internal.query.QueryException;
import io.github.search5.hg4j.internal.txn.Recovery;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Processes push requests for one repository: each {@code unbundle} or {@code pushkey} request runs as one transaction.
 *
 * <p>A transport builds an {@link UnbundleRequest} or {@link PushkeyRequest} from what it read, calls this class, and chooses the
 * response framing with {@link PushResponse#kind()}. A refusal is not an exception but a response for which
 * {@link PushResponse#rejected()} is true; only I/O failures raise {@link IOException}.
 *
 * @apiNote Thread safe: every request has its own state, and the repository lock serializes the application of changes. The
 *     repository lock is taken only while the change is applied, never while the request body is being received. Unexpected
 *     internal failures are answered with a content-free {@link PushResponse.Kind#FAIL}; details go to the log only.
 * @implNote Receiving works in three steps. The body is first spooled to a temporary file (the spool file stays locked so that
 *     the cleanup of stale spool files does not delete it while it is written). The format is detected from the first bytes
 *     ({@code HG20} for bundle2, {@code HG10} plus a two-letter compression code for bundle1). Then the change applier runs the
 *     transaction. Heap use is bounded because neither the body nor the hook output is collected unboundedly: the body goes to
 *     disk, the hook output is limited to 16 MiB.
 */
public final class PushReceiver {
    private static final HexFormat HEX = HexFormat.of();
    private static final String BUNDLE1_REFUSED =
            "incompatible Mercurial client; bundle2 required\n(see https://www.mercurial-scm.org/wiki/IncompatibleClient)\n";
    private static final int OUTPUT_LIMIT = 16 << 20;
    private static final System.Logger LOG = System.getLogger("io.github.search5.hg4j.push");

    private final OpenRepo repo;
    private final PushPolicy policy;

    /**
     * Creates a receiver.
     *
     * @param repo the open repository that receives the changes
     * @param policy the decisions and limits of the application; read at every request
     */
    public PushReceiver(OpenRepo repo, PushPolicy policy) {
        this.repo = repo;
        this.policy = policy;
    }

    // ---- unbundle ----

    /**
     * Processes an {@code unbundle} request.
     *
     * @param request the request: body, {@code heads} value, origin, hooks and cancellation probe
     * @return the response; refusals are responses with {@link PushResponse#rejected()} true
     * @throws IOException if reading the body or spooling it fails
     * @apiNote Refusals and their form: a read-only policy gives a plain failure; a {@code heads} mismatch gives {@code 0} with
     *     "repository changed while preparing changes - please try again"; a body above {@link PushPolicy#maxBodyBytes} gives
     *     an error text and the rest of the body is not read; an unknown header, an empty body or a body shorter than four bytes
     *     gives result {@code 0} with no output; bundle1 is refused with "bundle2 required" when {@code server.bundle1.push} (or
     *     its siblings) forbids it. The {@code preTransaction} hook runs once before anything is changed. After the commit point a
     *     failure never turns an applied push into a refusal: the response then reports success without the change lists. An
     *     {@code OutOfMemoryError} before the commit rolls the transaction back and is answered as a {@code RESOURCE} refusal.
     * @implNote A body that starts with a zero byte is a headerless changegroup, as sent over SSH by Mercurial's legacy bundle1
     *     exchange; it is spooled with an {@code HG10UN} header put in front. The repository state caches are invalidated after
     *     every attempt, successful or not.
     */
    public PushResponse unbundle(UnbundleRequest request) throws IOException {
        if (policy.readOnly) {
            drain(request);
            return PushResponse.fail();
        }
        ServerSettings settings = new ServerSettings(repo.config().toConfigSet());
        try {
            if (request.headsArg != null && !HeadsCheck.matches(repo, request.headsArg)) {
                drain(request);
                return PushResponse.rejected(PushResponse.Kind.PUSH,
                        "0\nrepository changed while preparing changes - please try again\n".getBytes(StandardCharsets.UTF_8));
            }
        } catch (IllegalArgumentException e) {
            drain(request);
            return PushResponse.fail();
        }
        Recovery.removeStalePushSpools(repo.layout());
        try (Recovery.PushSpool spool = Recovery.openPushSpool(repo.layout())) {
            FileChannel hold = spool.channel(); // written through the locked channel so that the stale-spool cleanup cannot delete a file being received
            byte[] buf = new byte[1 << 16];
            int n;
            long total = 0;
            while ((n = request.body.read(buf)) > 0) {
                total += n;
                if (policy.maxBodyBytes > 0 && total > policy.maxBodyBytes) {
                    return PushResponse.text(PushResponse.Kind.ERR, "request body is too large\n", true);
                }
                if (total == n && buf[0] == 0) {
                    // headerless changegroup (first byte 0), sent over SSH by Mercurial's legacy bundle1 exchange; treated as HG10UN
                    byte[] magic = "HG10UN".getBytes(StandardCharsets.US_ASCII);
                    hold.write(java.nio.ByteBuffer.wrap(magic));
                }
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf, 0, n);
                while (bb.hasRemaining()) {
                    hold.write(bb);
                }
            }
            hold.force(false);
            if (total < 4) {
                // a body shorter than 4 bytes is no bundle even if it starts with 0 (observed on Mercurial 7.2)
                return PushResponse.rejected(PushResponse.Kind.PUSH, "0\n".getBytes(StandardCharsets.US_ASCII));
            }
            return apply(request, spool.path(), settings);
        }
    }

    /** Reads and discards the rest of the body of a refused request, so that the response reaches the client. */
    private static void drain(UnbundleRequest request) throws IOException {
        request.body.transferTo(java.io.OutputStream.nullOutputStream());
    }

    private PushResponse apply(UnbundleRequest request, Path spool, ServerSettings settings) throws IOException {
        byte[] head = new byte[6];
        int got;
        try (InputStream in = Files.newInputStream(spool)) {
            got = in.readNBytes(head, 0, head.length);
        }
        String magic = new String(head, 0, Math.min(got, 4), StandardCharsets.ISO_8859_1);
        boolean bundle2 = magic.equals("HG20");
        boolean bundle1 = magic.equals("HG10") && got >= 6;
        if (!bundle2 && !bundle1) {
            // unknown header, empty body or a body that is no bundle: result 0 with empty output
            return PushResponse.rejected(PushResponse.Kind.PUSH, "0\n".getBytes(StandardCharsets.US_ASCII));
        }
        try {
            if (bundle1 && !settings.acceptsLegacyBundle(true, repo.layout().has("generaldelta"))) {
                return PushResponse.text(PushResponse.Kind.ERR, BUNDLE1_REFUSED, true);
            }
            PushJob pj = new PushJob();
            pj.bundle2 = bundle2;
            pj.publishing = settings.phasesPublish();
            pj.bookmarksPushkeyCompat = settings.bookmarksPushkeyCompat();
            pj.pushvarsServer = settings.pushvarsServer();
            pj.lfsServing = policy.lfs;
            ResponseOutput out = new ResponseOutput();
            pj.out = out;
            pj.outputPart = out::part;
            pj.outputToChannel = request.outputToChannel;
            String url = request.origin.hookUrl();
            ApplyJob job = new ApplyJob(repo, spool);
            job.limits = io.github.search5.hg4j.internal.exchange.ExchangeLimits.forPush(repo.environment().limits());
            job.txnName = bundle2 ? "serve" : "serve\n" + url;
            job.hookSource = "serve";
            job.hookUrl = url;
            job.hooks = request.hooks;
            job.lockWaitMillis = policy.lockWaitMillis > 0 ? policy.lockWaitMillis : settings.lockWaitMillis(policy.lockTimeout);
            job.cancelled = request.cancelled;
            job.phaseMode = ApplyJob.PhaseMode.PUSH;
            job.bookmarkExcluded = policy.bookmarkExcluded;
            job.push = pj;
            job.evolutionExchange = policy.evolutionExchange;
            job.obsMarkerPolicy = policy.obsMarkerPolicy;
            job.topicSupport = policy.topicSupport;
            job.rejectPublishCreatingHeads = policy.rejectPublishCreatingHeads;
            job.publishPolicy = policy.publishPolicy;
            job.remoteUser = request.origin.user();
            if (PreTransactionGate.rejected(repo, request.hooks, io.github.search5.hg4j.OperationKind.UNBUNDLE, url)) {
                return PushResponses.reject(new io.github.search5.hg4j.internal.txn.TxnException(
                        io.github.search5.hg4j.errors.HgErrorKind.HOOK, "pretxnopen hook failed"), bundle2, pj, out);
            }
            ApplyResult r;
            try {
                r = ChangeApplier.apply(job);
            } catch (IOException | RuntimeException e) {
                if (job.committed) {
                    return PushResponses.applied(pj, out, bundle2);
                }
                return PushResponses.reject(e, bundle2, pj, out);
            } catch (OutOfMemoryError e) {
                if (job.committed) {
                    return PushResponses.applied(pj, out, bundle2);
                }
                // the transaction is already rolled back; answer as a resource refusal, like merge and queries do
                LOG.log(System.Logger.Level.WARNING, "unbundle request failed: not enough memory");
                return PushResponses.reject(new io.github.search5.hg4j.internal.txn.TxnException(
                        io.github.search5.hg4j.errors.HgErrorKind.RESOURCE, "not enough memory to finish the request"),
                        bundle2, pj, out);
            } finally {
                repo.invalidateState();
            }
            return PushResponses.success(r, pj, out, bundle2);
        } catch (RepoFormatException e) {
            LOG.log(System.Logger.Level.WARNING, "unbundle request failed", e);
            return PushResponse.fail();
        }
    }

    // ---- pushkey ----

    /**
     * Processes a {@code pushkey} request.
     *
     * @param request the request: namespace, key, old and new value, origin, hooks and cancellation probe
     * @return the text response: {@code 1} when the change was made, {@code 0} when it was not, followed by the hook output
     * @throws IOException declared for symmetry; I/O failures inside are logged and answered as a plain failure
     * @apiNote Supported namespaces are {@code bookmarks} and {@code phases}; any other namespace still runs the
     *     {@code prepushkey} and {@code pushkey} hooks and answers {@code 0}, as Mercurial 7.2 does. A value that contains a NUL
     *     byte, or an excluded bookmark, is answered {@code 0}. A malformed request (a bookmark target that is not a 40-digit hex
     *     node, a phase key that is not a node, an empty phase value, a phase number that is not an integer) is a plain failure.
     *     A rejection by {@code preTransaction} or {@code prepushkey} is answered {@code 0} with the hook output and a final
     *     reason line. The post hook runs after the change; its failure does not change the answer.
     * @implNote The bookmark key is decoded as text and stored as UTF-8, and the hooks and the exclusion test also see the
     *     decoded name (observed on Mercurial 7.2). Phase values are parsed with Python {@code int()} semantics: surrounding
     *     whitespace, a sign, underscores and arbitrarily large numbers are accepted, and numbers beyond 64 bits are saturated to
     *     a value that matches no phase number. A bookmark that is a divergent name is refused by the writer after the hooks have
     *     run, as Mercurial does. The phase key of 40 {@code f} digits is the virtual working-copy revision: it is accepted and
     *     changes nothing. The hooks of this command do not see {@code HG_SOURCE} and {@code HG_URL} in a shell environment; a
     *     Java hook context receives them.
     */
    public PushResponse pushkey(PushkeyRequest request) throws IOException {
        if (policy.readOnly) {
            return PushResponse.fail();
        }
        ResponseOutput out = new ResponseOutput();
        try {
            ServerSettings settings = new ServerSettings(repo.config().toConfigSet());
            long wait = policy.lockWaitMillis > 0 ? policy.lockWaitMillis : settings.lockWaitMillis(policy.lockTimeout);
            String ns = request.namespace;
            if (ns.indexOf('\0') >= 0 || request.oldValue.indexOf('\0') >= 0 || request.newValue.indexOf('\0') >= 0
                    || hasNul(request.key)) {
                return rejectedText("0\n"); // a value that cannot go into a hook environment is refused without running hooks
            }
            // an unknown namespace (foo, namespaces, obsolete ...) still runs prepushkey and pushkey hooks (post hook with HG_RET=0) and answers 0, as Mercurial does
            boolean known = ns.equals("bookmarks") || ns.equals("phases");
            String url = request.origin.hookUrl();
            HookRunner runner = WriteSupport.runner(repo, request.hooks).withCancel(request.cancelled);
            // the hooks of the pushkey command have no HG_SOURCE and HG_URL in their environment
            Map<String, String> common = new java.util.LinkedHashMap<>();
            TxnHooks hooks = new TxnHooks(runner, common, out).withCancel(request.cancelled);
            // the received name is decoded, stored as UTF-8, and hooks and the exclusion test use the decoded name
            String key = io.github.search5.hg4j.internal.common.TextDecoding.decode(request.key,
                    io.github.search5.hg4j.internal.query.Bookmarks.fallbackOf(repo));
            String oldV = request.oldValue;
            String newV = request.newValue;
            if (ns.equals("bookmarks")) {
                if (!newV.isEmpty() && !isHex40(newV)) {
                    return PushResponse.fail();
                }
                // an excluded or divergent name answers 0, hooks included, as Mercurial does
                if (policy.bookmarkExcluded.test(key) || excludedBody(key)) {
                    return PushResponse.text(PushResponse.Kind.TEXT, "0\n", true);
                }
            } else if (known) {
                if (!isHex40(key) || oldV.isEmpty() || newV.isEmpty()) {
                    return PushResponse.fail();
                }
            }
            Map<String, String> env = new java.util.LinkedHashMap<>(common);
            env.put("HG_NAMESPACE", ns);
            env.put("HG_KEY", key);
            env.put("HG_OLD", oldV);
            env.put("HG_NEW", newV);
            if (PreTransactionGate.rejected(repo, request.hooks, io.github.search5.hg4j.OperationKind.PUSHKEY, url)) {
                return rejectedText("0\n");
            }
            HookResult pre;
            try (var view = runner.view(false)) {
                pre = runner.run("prepushkey", env, pushkeyContext(HookPoint.PRE_PUSHKEY, withOrigin(env, url), view::hg), out);
            }
            if (!pre.rejected() && out.exceeded()) {
                // pre-hook output over the limit refuses the request before the change
                return refusedPushkey(out, "abort: prepushkey hook output exceeds the limit\n");
            }
            if (pre.rejected()) {
                String why = pre.reason() != null ? pre.reason() : String.valueOf(pre.message());
                return refusedPushkey(out, "pushkey-abort: " + why + "\n");
            }
            boolean ok;
            try {
                if (ns.equals("obsolete") && request.unknownKeyNote && !new String(request.key, StandardCharsets.ISO_8859_1).startsWith("dump")) {
                    out.write(("unknown key: " + pyBytesRepr(request.key)).getBytes(StandardCharsets.US_ASCII));
                }
                if (!known) {
                    ok = false;
                } else if (ns.equals("phases") && key.equals("f".repeat(40))) {
                    ok = true; // the virtual working-copy revision: nothing is changed
                } else if (ns.equals("bookmarks")) {
                    ok = Pushkey.bookmark(repo, hooks, wait, true, request.key, oldV, newV);
                } else {
                    // old and new are read like Python int(): whitespace, sign, underscores and huge numbers are accepted
                    java.math.BigInteger o = io.github.search5.hg4j.internal.txn.PyInt.parse(oldV);
                    java.math.BigInteger n = io.github.search5.hg4j.internal.txn.PyInt.parse(newV);
                    if (o == null || n == null) {
                        return PushResponse.fail();
                    }
                    ok = Pushkey.phase(repo, hooks, wait, true, HEX.parseHex(key), saturate(o), saturate(n));
                }
            } catch (QueryException e) {
                return PushResponse.fail();
            } catch (TxnException e) {
                if (e.kind() != io.github.search5.hg4j.errors.HgErrorKind.HOOK) {
                    return PushResponse.fail();
                }
                // rejection by a pre-close or lock hook is a normal answer: 0, the hook output and a reason line
                return refusedPushkey(out, "abort: " + e.getMessage() + "\n");
            } finally {
                repo.invalidateState();
            }
            byte[] head = (ok ? "1\n" : "0\n").getBytes(StandardCharsets.US_ASCII);
            PushResponse answer = new PushResponse(PushResponse.Kind.TEXT, o -> {
                o.write(head);
                out.writeAll(o);
                o.write(PushResponses.truncationNotice(out));
            }, !ok, List.of(), List.of(), List.of());
            if (ok) {
                answer.fallback(o -> o.write(head));
            }
            boolean applied = ok;
            // this hook runs after the change: its failure does not change the answer
            io.github.search5.hg4j.internal.txn.Transaction.committedStep(() -> {
                Map<String, String> post = new java.util.LinkedHashMap<>(env);
                post.put("HG_RET", applied ? "1" : "0");
                try (var view = runner.view(false)) {
                    runner.run("pushkey", post, applied ? pushkeyContext(HookPoint.POST_PUSHKEY, withOrigin(post, url), view::hg) : null, out, applied);
                }
            });
            return answer;
        } catch (RepoFormatException e) {
            return PushResponse.fail();
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "pushkey request failed", e);
            return PushResponse.fail();
        }
    }

    /** The answer of a refused {@code pushkey}: {@code 0}, the hook output and a final reason line. */
    private static PushResponse refusedPushkey(ResponseOutput out, String line) {
        byte[] last = line.getBytes(StandardCharsets.UTF_8);
        return new PushResponse(PushResponse.Kind.TEXT, o -> {
            o.write("0\n".getBytes(StandardCharsets.US_ASCII));
            out.writeAll(o);
            o.write(PushResponses.truncationNotice(out));
            o.write(last);
        }, true, List.of(), List.of(), List.of());
    }

    // ---- putlfile ----

    /**
     * Stores a largefiles object for the {@code putlfile} command, but only when the SHA-1 of the body equals {@code sha}.
     *
     * @param sha the expected SHA-1 of the body, as 40 hex digits
     * @param body the object contents
     * @return {@code 0} when stored; {@code 1} and a reason line when the hash differs or {@code sha} is malformed, in which
     *     case nothing is written
     * @throws IOException if reading the body fails because the connection broke
     * @implNote The object is stored content-addressed, outside any transaction. The body is streamed to a temporary file and
     *     never collected on the heap.
     */
    public PushResponse putlfile(String sha, InputStream body) throws IOException {
        return putlfile(sha, body, null, PushOrigin.LOCAL);
    }

    /**
     * Like {@link #putlfile(String, InputStream)} with the hooks and origin of the request: the {@code preTransaction} hook runs once before the object is stored.
     *
     * @param sha the expected SHA-1 of the body, as 40 hex digits
     * @param body the object contents
     * @param hooks the application's hooks, or {@code null}
     * @param origin where the request came from
     * @return the response, as for {@link #putlfile(String, InputStream)}
     * @throws IOException if reading the body fails because the connection broke
     */
    public PushResponse putlfile(String sha, InputStream body, @Nullable HgHooks hooks, PushOrigin origin) throws IOException {
        return putlfile(sha, body, -1, hooks, origin);
    }

    /**
     * Full form of {@code putlfile}.
     *
     * @param sha the expected SHA-1 of the body, as 40 hex digits
     * @param body the object contents
     * @param declaredLength the body length declared by the request (HTTP {@code Content-Length}), or -1 when unknown
     * @param hooks the application's hooks, or {@code null}
     * @param origin where the request came from
     * @return the response, as for {@link #putlfile(String, InputStream)}
     * @throws IOException if reading the body fails because the connection broke
     * @apiNote When {@code HgLimits.uploadObjectMaxBytes} is set, a declared length above it is refused without reading the
     *     body, and a body is read only up to the limit; either way no object file is created, the temporary file is removed
     *     and the answer has the same {@code 1} form as for a wrong hash. A rejection by {@code preTransaction} answers
     *     {@code 1} with "pretxnopen hook failed"; the unread body is discarded up to the limit. An I/O failure while storing is
     *     also answered as a failure, but a failure while reading the body is rethrown so that the transport ends the request.
     */
    public PushResponse putlfile(String sha, InputStream body, long declaredLength, @Nullable HgHooks hooks, PushOrigin origin)
            throws IOException {
        if (policy.readOnly) {
            return PushResponse.fail();
        }
        if (PreTransactionGate.rejected(repo, hooks, io.github.search5.hg4j.OperationKind.PUTLFILE, origin.hookUrl())) {
            Long cap = repo.environment().limits().uploadObjectMaxBytes();
            if (cap == null) {
                body.transferTo(java.io.OutputStream.nullOutputStream());
            } else if (declaredLength < 0 || declaredLength <= cap) {
                byte[] sink = new byte[1 << 16];
                long left = cap + 1; // discard no more than the limit allows
                int n;
                while (left > 0 && (n = body.read(sink, 0, (int) Math.min(sink.length, left))) >= 0) {
                    left -= n;
                }
            }
            return PushResponse.rejected(PushResponse.Kind.PUSH, "1\npretxnopen hook failed\n".getBytes(StandardCharsets.UTF_8));
        }
        Long limit = repo.environment().limits().uploadObjectMaxBytes();
        ReadFailure source = new ReadFailure(body);
        try {
            io.github.search5.hg4j.internal.lfs.LargefileDir.of(repo.layout()).put(sha, source, declaredLength, limit == null ? -1 : limit);
            return PushResponse.text(PushResponse.Kind.PUSH, "0\n", false);
        } catch (io.github.search5.hg4j.internal.lfs.ObjectStoreException e) {
            return putFailure(sha, e.reason() == io.github.search5.hg4j.internal.lfs.ObjectStoreException.Reason.TOO_LARGE
                    ? "largefile exceeds the size limit" : "largefile contents do not match hash");
        } catch (IllegalArgumentException e) {
            return putFailure(sha, "largefile contents do not match hash");
        } catch (IOException e) {
            if (source.failure != null) {
                throw source.failure; // the body ended abnormally (connection lost, input ended inside a chunk): nothing is stored, the transport ends the request
            }
            LOG.log(System.Logger.Level.WARNING, "putlfile could not store the object", e);
            return putFailure(sha, "could not store the largefile");
        }
    }

    /** Remembers an I/O error raised while reading the body, to tell it from a disk write error. */
    private static final class ReadFailure extends java.io.FilterInputStream {
        @Nullable IOException failure;

        ReadFailure(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            try {
                return in.read();
            } catch (IOException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                return in.read(b, off, len);
            } catch (IOException e) {
                failure = e;
                throw e;
            }
        }
    }

    private static PushResponse putFailure(String sha, String reason) {
        return PushResponse.rejected(PushResponse.Kind.PUSH,
                ("1\nlargefiles: failed to put " + sha + " into store: " + reason + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static boolean hasNul(byte[] b) {
        for (byte x : b) {
            if (x == 0) {
                return true;
            }
        }
        return false;
    }

    /** Python's {@code repr} form of a bytes value ({@code b'...'}). */
    private static String pyBytesRepr(byte[] b) {
        StringBuilder sb = new StringBuilder("b'");
        for (byte x : b) {
            int c = x & 0xff;
            if (c == '\\' || c == '\'') {
                sb.append('\\').append((char) c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else if (c < 0x20 || c >= 0x7f) {
                sb.append(String.format("\\x%02x", c));
            } else {
                sb.append((char) c);
            }
        }
        return sb.append('\'').toString();
    }

    private static PushResponse rejectedText(String text) {
        return PushResponse.text(PushResponse.Kind.TEXT, text, true);
    }

    private boolean excludedBody(String name) {
        return io.github.search5.hg4j.internal.write.BookmarkWriter.excluded(policy.bookmarkExcluded, name);
    }

    /** A number beyond {@code long} becomes an extreme value that differs from every phase number (-1, 0, 1, 2). */
    private static long saturate(java.math.BigInteger v) {
        return v.bitLength() < 64 ? v.longValue() : v.signum() < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    }

    private static boolean isHex40(String s) {
        if (s.length() != 40) {
            return false;
        }
        for (int i = 0; i < 40; i++) {
            char c = s.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F')) {
                return false;
            }
        }
        return true;
    }

    /** Adds the request origin ({@code HG_SOURCE}, {@code HG_URL}) for the context of application (Java) hooks; a shell hook's environment does not have them. */
    private static Map<String, String> withOrigin(Map<String, String> env, String url) {
        Map<String, String> c = new java.util.LinkedHashMap<>(env);
        c.put("HG_SOURCE", "serve");
        c.put("HG_URL", url);
        return c;
    }

    private static PushkeyContext pushkeyContext(HookPoint point, Map<String, String> env,
            java.util.function.Supplier<io.github.search5.hg4j.api.Hg> repository) {
        return io.github.search5.hg4j.internal.exchange.apply.PushkeyContexts.of(point, env, repository);
    }
}
