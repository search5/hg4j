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
package io.github.search5.hg4j.internal.http;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.Extensions;
import io.github.search5.hg4j.internal.config.ServerCapabilities;
import io.github.search5.hg4j.internal.config.ServerSettings;
import io.github.search5.hg4j.internal.config.WebPermissions;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.push.PushOrigin;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.serve.RequestGate;
import io.github.search5.hg4j.internal.serve.WireSetup;
import io.github.search5.hg4j.internal.wire.WireNames;
import io.github.search5.hg4j.internal.wire.WireRequest;
import io.github.search5.hg4j.internal.wire.WireResponse;
import io.github.search5.hg4j.internal.wire.WireServer;
import io.github.search5.hg4j.server.LfsServing;
import io.github.search5.hg4j.spi.ReadOnlyResolver;
import io.github.search5.hg4j.spi.RemoteUserResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Handles one HTTP request of the Mercurial wire protocol (and the LFS paths). The {@code service} and {@code isWriteRequest}
 * methods of the servlet object call it.
 *
 * <p>The decisions are made in a fixed order: repository address, ambiguous request, {@code cmd} and method, read denial (web
 * permissions), unknown command, the refusals for write requests, the permission of read requests, and finally execution.
 *
 * @apiNote This class does not authenticate; the user is whatever the {@link RemoteUserResolver} (or the container's remote
 *     user) reports. The raw query string is parsed directly, {@code getParameter*} is never called, and no session or cookie is
 *     used. The object holds only configuration, so several threads may call it at the same time; every request opens the
 *     repository anew and closes it at the end.
 *     <p>Error mapping: an address outside the repository is 404; a malformed percent encoding, an ambiguous query, a missing
 *     {@code cmd}, an unknown command or bad arguments is 400; a method that the request kind does not allow is 405; permission
 *     refusals come from {@link WebPermissions} (401, 403, 405); a read-only repository and batched writes that are not allowed
 *     are 403; a lack of a request permit and a shortage of heap before anything was sent are 503 with {@code Retry-After: 1};
 *     any other server-side failure before the response is committed is 500. A failure after the response was committed is
 *     rethrown as {@link IOException} so that the container drops the connection instead of ending the body normally; only the
 *     answer of an already applied write may be lost without an error.
 * @implNote Read and write permits are taken from the {@link RequestGate}. A read permit is taken before the request is
 *     classified as a write; a write permit is taken after the write checks passed and before the body is read, and replaces the
 *     read permit (for a {@code batch} that contains a write the read permit is released only after the write permit was
 *     obtained). Text answers are written twice, first to count their length and then to send, so that large hook output is not
 *     copied on the heap.
 */
public final class HttpWire {
    private static final System.Logger LOG = System.getLogger("io.github.search5.hg4j.http");

    /** Server settings. The fields are plain and should be set before the {@link HttpWire} is created; they are treated as immutable afterwards. */
    public static final class Settings {
        /** The repository address path, or {@code null} to use the servlet's context path plus servlet path. */
        public @Nullable String basePath;
        /** Whether the {@code [web]} permission settings are enforced; default true. */
        public boolean enforce = true;
        /** Whether an anonymous user may push; default false. */
        public boolean allowAnonymousPush;
        /** Whether a {@code batch} that contains a write is allowed when {@code [web]} permissions are not enforced and no read-only resolver is set; default false. */
        public boolean allowBatchedWrites;
        /** Whether LFS is served: follow the configuration, always, or never. */
        public LfsServing lfs = LfsServing.FOLLOW_CONFIG;
        /** The server policy; {@code null} means the defaults. */
        public io.github.search5.hg4j.server.@Nullable HgServerPolicy serverPolicy;
        /** Decides the authenticated user of a request; {@code null} uses the container's remote user. */
        public @Nullable RemoteUserResolver<HttpServletRequest> remoteUser;
        /** Decides per request whether the repository is read-only; {@code null} for never. */
        public @Nullable ReadOnlyResolver<HttpServletRequest> readOnly;
        /** The LFS server; {@code null} uses {@link LfsHttpEndpoint#INSTANCE}. */
        public @Nullable LfsEndpoint lfsEndpoint;
        /** The repository display name that goes into events. */
        public @Nullable String displayName;
    }

    private final Path root;
    private final HgEnvironment env;
    private final HgHooks hooks;
    private final boolean serverReadOnly;
    private final Settings settings;
    private final RequestGate gate;

    /**
     * Creates the handler.
     *
     * @param root the repository root directory
     * @param env the environment (limits, environment variables, event sink)
     * @param hooks the application's hooks
     * @param serverReadOnly whether the whole server is read-only
     * @param settings the server settings
     */
    public HttpWire(Path root, HgEnvironment env, HgHooks hooks, boolean serverReadOnly, Settings settings) {
        this.root = root;
        this.env = env;
        this.hooks = hooks;
        this.serverReadOnly = serverReadOnly;
        this.settings = settings;
        this.gate = RequestGate.of(env);
    }

    // ---- request head ----

    private enum Outcome { OK, OUTSIDE, BAD_PERCENT, AMBIGUOUS, NO_CMD }

    /** The result of the parse that does not read the body: address, cmd and method. */
    private record Head(Outcome outcome, RepoAddress.Kind kind, @Nullable String oid, @Nullable String cmd, String method,
            CmdQuery query) {
        boolean lfs() {
            return kind == RepoAddress.Kind.LFS_BATCH || kind == RepoAddress.Kind.LFS_OBJECT;
        }
    }

    private String base(HttpServletRequest req) {
        String b = settings.basePath;
        if (b != null && !b.isEmpty() && !b.equals("/")) {
            return b;
        }
        return nullToEmpty(req.getContextPath()) + nullToEmpty(req.getServletPath());
    }

    private static String nullToEmpty(@Nullable String s) {
        return s == null ? "" : s;
    }

    private Head head(HttpServletRequest req) {
        String method = nullToEmpty(req.getMethod());
        RepoAddress.Match m;
        try {
            m = RepoAddress.match(nullToEmpty(req.getRequestURI()), base(req));
        } catch (BadPercentException e) {
            return new Head(Outcome.BAD_PERCENT, RepoAddress.Kind.OUTSIDE, null, null, method, CmdQuery.parse(null));
        }
        if (m.kind() == RepoAddress.Kind.OUTSIDE) {
            return new Head(Outcome.OUTSIDE, m.kind(), null, null, method, CmdQuery.parse(null));
        }
        CmdQuery q = CmdQuery.parse(req.getQueryString());
        boolean lfs = m.kind() != RepoAddress.Kind.WIRE;
        if (lfs ? q.cmd() != null : q.ambiguous()) {
            return new Head(Outcome.AMBIGUOUS, m.kind(), m.oid(), q.cmd(), method, q);
        }
        if (!lfs && (q.cmd() == null || q.cmd().isEmpty())) {
            return new Head(Outcome.NO_CMD, m.kind(), null, q.cmd(), method, q);
        }
        return new Head(Outcome.OK, m.kind(), m.oid(), q.cmd(), method, q);
    }

    /** Tells whether the method is allowed for this kind of request: wire GET, HEAD or POST; LFS batch POST; LFS object GET or PUT. */
    private static boolean methodAllowed(Head h) {
        return switch (h.kind()) {
            case WIRE -> h.method().equals("GET") || h.method().equals("HEAD") || h.method().equals("POST");
            case LFS_BATCH -> h.method().equals("POST");
            case LFS_OBJECT -> h.method().equals("GET") || h.method().equals("PUT");
            case OUTSIDE -> false;
        };
    }

    // ---- arguments ----

    /** Returns the parsed arguments, reusing the result kept in the request attribute when present. */
    private Map<String, byte[]> args(HttpServletRequest req, CmdQuery q) throws HttpArgs.Failure, IOException {
        Object kept = req.getAttribute(HttpArgs.ATTRIBUTE);
        HttpArgs.Outcome p = kept instanceof HttpArgs.Outcome o ? o : HttpArgs.parse(req, q, env.limits().requestArgumentMaxBytes());
        if (p.failure() != null) {
            throw p.failure();
        }
        return p.args();
    }

    /** Keeps the arguments that {@code isWriteRequest} read in the same request object, so that they are parsed once. */
    private void keepArgs(HttpServletRequest req, CmdQuery q) throws IOException {
        if (req.getAttribute(HttpArgs.ATTRIBUTE) == null) {
            req.setAttribute(HttpArgs.ATTRIBUTE, HttpArgs.parse(req, q, env.limits().requestArgumentMaxBytes()));
        }
    }

    // ---- write request detection ----

    /**
     * Tells whether a request is a write request. The decision does not touch the repository and does not depend on the
     * configuration.
     *
     * @param req the request
     * @return true for commands that require push, an LFS object request that is not {@code GET}, an ambiguous request, and a
     *     {@code batch} that contains a write command or whose arguments cannot be read; false for everything else, including
     *     addresses outside the repository
     * @throws IOException if reading the arguments of a {@code batch} fails
     * @apiNote The parsed arguments are kept in a request attribute and reused by {@link #service}. Treating an ambiguous request
     *     as a write is the stricter reading.
     */
    public boolean isWriteRequest(HttpServletRequest req) throws IOException {
        Head h = head(req);
        switch (h.outcome()) {
            case OUTSIDE, BAD_PERCENT -> {
                return false;
            }
            case AMBIGUOUS -> {
                return true;
            }
            case NO_CMD -> {
                return false;
            }
            default -> { }
        }
        if (h.kind() == RepoAddress.Kind.LFS_OBJECT) {
            return !h.method().equals("GET");
        }
        if (h.lfs()) {
            return false;
        }
        return isWrite(req, h);
    }

    private boolean isWrite(HttpServletRequest req, Head h) throws IOException {
        String cmd = nullToEmpty(h.cmd());
        if (WireNames.requiresPush(cmd)) {
            return true;
        }
        if (!cmd.equals("batch")) {
            return false;
        }
        keepArgs(req, h.query());
        try {
            Boolean w = WireServer.batchHasWrite(args(req, h.query()).get("cmds"));
            return w == null || w;
        } catch (HttpArgs.Failure f) {
            return true;
        }
    }

    // ---- service ----

    /**
     * Handles one request.
     *
     * @param req the servlet request
     * @param res the servlet response
     * @throws IOException only when the response was already committed and cannot be completed; nothing else is thrown
     */
    public void service(HttpServletRequest req, HttpServletResponse res) throws IOException {
        Call c = new Call(req, res);
        try {
            c.run();
        } catch (IOException e) {
            if (!c.committed()) {
                LOG.log(System.Logger.Level.WARNING, "request failed", e);
                reply(res, 500, "0\ninternal error\n");
                return;
            }
            throw e;
        } catch (RuntimeException | OutOfMemoryError e) {
            // a shortage of heap is not thrown at the container either: before sending it is 503, other failures 500; after sending the connection is dropped so that it does not look like a normal end
            LOG.log(System.Logger.Level.WARNING, "request failed", e);
            if (c.committed()) {
                throw new IOException("response aborted");
            }
            if (e instanceof OutOfMemoryError) {
                replyBusy(res);
            } else {
                reply(res, 500, "0\ninternal error\n");
            }
        } finally {
            c.close();
        }
    }

    private static void reply(HttpServletResponse res, int status, String text) throws IOException {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        res.setStatus(status);
        res.setContentType("application/mercurial-0.1");
        res.setContentLength(b.length);
        OutputStream out = res.getOutputStream();
        out.write(b);
        out.flush();
    }

    /** Answers 503 {@code server busy} with {@code Retry-After: 1}, for a request permit that could not be had in time or a refusal because the heap is short. */
    private static void replyBusy(HttpServletResponse res) throws IOException {
        res.setHeader("Retry-After", "1");
        reply(res, 503, "0\nserver busy\n");
    }

    private static void replyNone(HttpServletResponse res, int status) throws IOException {
        res.setStatus(status);
        res.setContentLength(0);
        res.getOutputStream().flush();
    }

    /** The state of one request. */
    private final class Call {
        private final HttpServletRequest req;
        private final HttpServletResponse res;
        private @Nullable OpenRepo repo;
        private boolean userResolved;
        private @Nullable String user;
        private RequestGate.@Nullable Permit permit;
        private boolean committed;

        Call(HttpServletRequest req, HttpServletResponse res) {
            this.req = req;
            this.res = res;
        }

        boolean committed() {
            return committed;
        }

        void close() {
            if (permit != null) {
                permit.close();
            }
            if (repo != null) {
                repo.close();
            }
        }

        private OpenRepo repo() throws IOException {
            if (repo == null) {
                repo = WireSetup.open(root, env, settings.displayName);
            }
            return repo;
        }

        private @Nullable String user() {
            if (!userResolved) {
                String u = settings.remoteUser != null ? settings.remoteUser.remoteUser(req) : req.getRemoteUser();
                user = u == null || u.isEmpty() ? null : u;
                userResolved = true;
            }
            return user;
        }

        private boolean deny(WebPermissions.@Nullable Denial d) throws IOException {
            if (d == null) {
                return false;
            }
            reply(res, d.status(), d.body());
            return true;
        }

        void run() throws IOException {
            Head h = head(req);
            switch (h.outcome()) {
                case OUTSIDE -> {
                    reply(res, 404, "0\nNot Found\n");
                    return;
                }
                case BAD_PERCENT, AMBIGUOUS, NO_CMD -> {
                    reply(res, 400, "0\nbad request\n");
                    return;
                }
                default -> { }
            }
            if (!methodAllowed(h)) {
                reply(res, 405, "0\nmethod not allowed\n");
                return;
            }
            boolean lfsRequest = h.lfs();
            if (lfsRequest && !lfsEnabled()) {
                reply(res, 404, "0\nNot Found\n");
                return;
            }
            String cmd = nullToEmpty(h.cmd());
            boolean pureWrite = lfsRequest ? h.kind() == RepoAddress.Kind.LFS_OBJECT && !h.method().equals("GET")
                    : WireNames.requiresPush(cmd);
            ConfigSet cfg = null;
            try {
                if (settings.enforce) {
                    cfg = repo().config().toConfigSet();
                    if (deny(WebPermissions.checkRead(cfg, user()))) {
                        return;
                    }
                }
                if (!lfsRequest && !WireNames.isKnown(cmd)) {
                    reply(res, 400, "0\nunknown command\n");
                    return;
                }
                if (!pureWrite && !admit(RequestGate.Kind.READ)) {
                    return;
                }
                boolean write = lfsRequest ? pureWrite : isWrite(req, h);
                if (write) {
                    // the write permit is taken after the write checks and before the body is read
                    boolean upload = lfsRequest || cmd.equals("putlfile");
                    if (denyWrite(h, cfg, cmd) || !admit(upload ? RequestGate.Kind.UPLOAD : RequestGate.Kind.WRITE)) {
                        return;
                    }
                } else if (settings.enforce && deny(WebPermissions.checkPull(cfg))) {
                    return;
                }
                if (lfsRequest) {
                    serveLfs(h);
                    return;
                }
                execute(h, cmd, write);
            } catch (RepoFormatException e) {
                LOG.log(System.Logger.Level.WARNING, "repository or configuration unusable", e);
                if (!committed) {
                    reply(res, 500, "0\ninternal error\n");
                }
            }
        }

        /** Takes a permit and replaces the previous one with it. When no permit can be had it answers 503 and returns false. */
        private boolean admit(RequestGate.Kind kind) throws IOException {
            RequestGate.Permit next;
            try {
                next = gate.acquire(kind, user() == null);
            } catch (RequestGate.BusyException e) {
                replyBusy(res);
                return false;
            }
            if (permit != null) {
                permit.close(); // a batch that contains a write: the read permit is released after the write permit was obtained
            }
            permit = next;
            return true;
        }

        /**
     * Applies the refusals that only concern writes and sends the answer when one applies.
     *
     * @implNote In order: a read-only server or resolver (403), a method other than {@code POST} ({@code PUT} for an LFS object)
     *     (405), {@code push_ssl} (403), an anonymous user when anonymous pushes are not allowed (401), the push lists (401),
     *     and finally a {@code batch} that contains a write when permissions are not enforced and the application gave no
     *     read-only resolver (403). Returns true when it refused.
     */
        private boolean denyWrite(Head h, @Nullable ConfigSet cfg, String cmd) throws IOException, RepoFormatException {
            boolean ro = serverReadOnly;
            if (!ro && settings.readOnly != null) {
                ro = settings.readOnly.isReadOnly(req);
            }
            if (ro) {
                reply(res, 403, "0\nrepository is read-only\n");
                return true;
            }
            String need = h.kind() == RepoAddress.Kind.LFS_OBJECT ? "PUT" : "POST";
            if (!h.method().equals(need)) {
                reply(res, 405, "0\npush requires POST request\n");
                return true;
            }
            if (settings.enforce && deny(WebPermissions.checkSsl(cfg, req.isSecure()))) {
                return true;
            }
            if (user() == null && !settings.allowAnonymousPush) {
                reply(res, 401, "0\npush not authorized\n");
                return true;
            }
            if (settings.enforce && deny(WebPermissions.checkPush(cfg, user()))) {
                return true;
            }
            if (!settings.enforce && cmd.equals("batch") && settings.readOnly == null && !settings.allowBatchedWrites) {
                reply(res, 403, "0\nbatched writes are not allowed\n");
                return true;
            }
            return false;
        }

        private boolean lfsEnabled() throws IOException {
            if (settings.lfs == LfsServing.DISABLED) {
                return false;
            }
            if (settings.lfs == LfsServing.ENABLED) {
                return true;
            }
            // a malformed value does not silently become the default: the request fails
            OpenRepo r = repo();
            ConfigSet c = r.config().toConfigSet();
            boolean on = Extensions.resolve(c).isEnabled("lfs") || r.requirements().contains("lfs");
            return on && new ServerSettings(c).lfsServe();
        }

        private void serveLfs(Head h) throws IOException {
            LfsEndpoint ep = settings.lfsEndpoint != null ? settings.lfsEndpoint : LfsHttpEndpoint.INSTANCE;
            committed = true;
            ep.serve(new LfsEndpoint.Call(h.kind() == RepoAddress.Kind.LFS_BATCH, h.oid(), req, res, repo(), hooks, user()));
        }

        // ---- execution and response ----

        private void execute(Head h, String cmd, boolean write) throws IOException, RepoFormatException {
            Map<String, byte[]> args;
            try {
                args = args(req, h.query());
            } catch (HttpArgs.Failure f) {
                reply(res, f.status, "0\nbad arguments\n");
                return;
            }
            OpenRepo r = repo();
            String words = new String(HttpArgs.protoHeaders(req), StandardCharsets.ISO_8859_1);
            Set<String> peer = Negotiation.words(words);
            WireRequest wr = WireRequest.of(cmd, WireRequest.Transport.HTTP).peerCaps(peer)
                    .origin(new PushOrigin("http", nullToEmpty(req.getRemoteAddr()), user())).hooks(hooks)
                    .cancelled(() -> Thread.currentThread().isInterrupted());
            args.forEach(wr::arg);
            if (cmd.equals("unbundle") || cmd.equals("putlfile")) {
                wr.body(req.getInputStream()).bodyLength(declaredLength(req));
            }
            WireResponse resp = new WireServer(r, WireSetup.options(r, false, settings.lfs, settings.serverPolicy)).execute(wr);
            try {
                send(h, cmd, resp, peer, write, r);
            } finally {
                resp.close();
            }
        }

        private void send(Head h, String cmd, WireResponse resp, Set<String> peer, boolean write, OpenRepo r)
                throws IOException, RepoFormatException {
            boolean head = h.method().equals("HEAD");
            switch (resp.kind()) {
                case UNKNOWN -> reply(res, 400, "0\nunknown command\n");
                case FAIL -> {
                    if (resp.isBusy()) {
                        replyBusy(res);
                    } else {
                        reply(res, 500, "0\nrequest failed\n");
                    }
                }
                case TEXT, PUSH, ERR -> {
                    // the body is written twice (counting the length, then sending), so no copy of large hook output is made on the heap
                    WireResponse answer = resp;
                    long length;
                    try {
                        length = answer.length();
                    } catch (OutOfMemoryError e) {
                        WireResponse small = resp.fallback();
                        if (small == null) {
                            throw e;
                        }
                        answer = small;
                        length = answer.length();
                    }
                    String ct = resp.kind() == WireResponse.Kind.ERR ? "application/hg-error" : "application/mercurial-0.1";
                    try {
                        res.setStatus(200);
                        res.setContentType(ct);
                        res.setContentLengthLong(length);
                        committed = true;
                        if (!head) {
                            answer.writeTo(res.getOutputStream());
                        }
                        res.getOutputStream().flush();
                    } catch (IOException e) {
                        if (!write) {
                            throw e;
                        }
                        LOG.log(System.Logger.Level.DEBUG, "response was not delivered after the write was applied");
                    } catch (OutOfMemoryError e) {
                        // the heap ran short while writing the body. If nothing has gone out yet (the response is not committed) refuse
                        // with 503 and Retry-After: 1; otherwise drop the connection so that it does not look like a normal end (service
                        // turns the error of a committed response into an IOException). An already applied write is not reported as a
                        // refusal: the small answer is sent when there is one.
                        if (res.isCommitted()) {
                            throw e;
                        }
                        LOG.log(System.Logger.Level.WARNING, "request failed", e);
                        res.resetBuffer();
                        if (!write) {
                            committed = false;
                            replyBusy(res);
                        } else {
                            WireResponse small = resp.fallback();
                            if (small == null) {
                                throw e;
                            }
                            res.setStatus(200);
                            res.setContentType(ct);
                            res.setContentLengthLong(small.length());
                            if (!head) {
                                small.writeTo(res.getOutputStream());
                            }
                            res.getOutputStream().flush();
                        }
                    }
                }
                case RAWSTREAM, STREAM -> {
                    ServerSettings ss = new ServerSettings(r.config().toConfigSet());
                    Negotiation.Choice choice = null;
                    if (resp.kind() == WireResponse.Kind.STREAM) {
                        choice = cmd.equals("get_cached_bundle_inline") || resp.isErrorBundle() ? Negotiation.inline(peer)
                                : Negotiation.choose(peer, ServerCapabilities.engines(ss.compressionEngines()));
                    }
                    streamOut(resp, choice, ss, head, write);
                }
                default -> reply(res, 500, "0\nrequest failed\n");
            }
        }

        private void streamOut(WireResponse resp, Negotiation.@Nullable Choice choice, ServerSettings ss, boolean head,
                boolean write) throws IOException, RepoFormatException {
            // a malformed level setting fails only when that compression is used (Mercurial 7.2: zliblevel=99 still serves a comp=zstd
            // request). The levels are read before anything is sent so that a failure gives a 500; RepoFormatException is an
            // IOException, so reading inside the try below would count as a response that was already started.
            int zlibLevel = choice != null && choice.engine().equals("zlib") ? (int) ss.zlibLevel() : -1;
            int zstdLevel = choice != null && choice.engine().equals("zstd") ? (int) ss.zstdLevel() : 3;
            try {
                StreamReply.Outcome o = StreamReply.write(res, resp, choice, zlibLevel, zstdLevel, head,
                        write, StreamReply.DEFAULT_COMMIT_BUFFER);
                WireResponse small = resp.fallback();
                if (o.failedBeforeCommit() && small != null) {
                    // the answer of an applied push: the status was not sent yet, so build it again from the small answer
                    o = StreamReply.write(res, small, choice, zlibLevel, zstdLevel, head, write, StreamReply.DEFAULT_COMMIT_BUFFER);
                }
                if (o.failedBeforeCommit()) {
                    LOG.log(System.Logger.Level.DEBUG, "stream failed before any byte was sent");
                    if (o == StreamReply.Outcome.FAILED_BEFORE_COMMIT_HEAP) {
                        replyBusy(res);
                    } else {
                        reply(res, 500, "0\nrequest failed\n");
                    }
                    return;
                }
                committed = true;
            } catch (IOException e) {
                committed = true;
                throw e;
            }
        }
    }

    /** The body length declared by {@code Content-Length}; -1 when it is missing, malformed or negative, or when {@code Transfer-Encoding} is present (chunked). */
    static long declaredLength(HttpServletRequest req) {
        String te = req.getHeader("Transfer-Encoding");
        String cl = req.getHeader("Content-Length");
        if (cl == null || te != null) {
            return -1;
        }
        try {
            long n = Long.parseLong(cl.trim());
            return n >= 0 ? n : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
