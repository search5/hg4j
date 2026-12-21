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
package io.github.search5.hg4j.internal.ssh;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.config.Extensions;
import io.github.search5.hg4j.internal.push.HeadsCheck;
import io.github.search5.hg4j.internal.push.PushOrigin;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.serve.RequestGate;
import io.github.search5.hg4j.internal.serve.WireSetup;
import io.github.search5.hg4j.internal.wire.HookRefused;
import io.github.search5.hg4j.internal.wire.WireNames;
import io.github.search5.hg4j.internal.wire.WireRequest;
import io.github.search5.hg4j.internal.wire.WireResponse;
import io.github.search5.hg4j.internal.wire.WireServer;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Serves one SSH (stdio) session of the Mercurial wire protocol. One connection is one {@link #run} call. The server sends
 * nothing at start; it reads a command line, accepts it only if it exactly equals a known command name, reads the declared
 * arguments by name, hands the request to the wire server and writes the response in the frame that fits its kind.
 *
 * @apiNote Thread safety: an instance holds no per-connection state, so one instance may serve several connections at once,
 *     each in its own {@link #run} call. Failures end the session without a response and {@code run} returns normally; an
 *     {@link IOException} escapes only for an I/O error of the connection stream itself, and not even then once this
 *     connection has committed a write to the repository (the client may already have a changed repository). Server-side
 *     failures show up on the error channel as {@code abort: request failed}; details go to the log, not to the client.
 *     Concurrency is limited by the request gate; a busy server answers {@code abort: server busy}. Read-only mode answers
 *     write commands with a fixed {@code repository is read-only} text instead of running them. Request sizes are limited by
 *     {@code requestArgumentMaxBytes} and {@code sshArgumentCountMax} of the environment's limits. There is no SSH server in
 *     this library: the embedding application passes the channel streams.
 */
public final class SshSession {
    private static final System.Logger LOG = System.getLogger("io.github.search5.hg4j.ssh");
    /** Maximum kept length of a command line; known names are shorter, so a longer line is an unknown command. */
    private static final int COMMAND_LINE_MAX = 64;
    private static final int ARGUMENT_LINE_MAX = 1024;
    private static final String READ_ONLY = "repository is read-only";

    /** Arguments a command declares: their names, and whether a {@code *} (extra named arguments) entry follows. */
    private record Spec(List<String> names, boolean star) {
        int entries() {
            return names.size() + (star ? 1 : 0);
        }
    }

    /** Argument names getbundle knows. Other names are ignored after a warning when the narrow extension is absent, as Mercurial 7.2 does. */
    private static final Set<String> GETBUNDLE_ARGUMENTS = Set.of("heads", "common", "bundlecaps", "listkeys", "cbattempted", "cg", "stream",
            "includepats", "excludepats", "bookmarks", "phases", "obsmarkers");

    private static final Map<String, Spec> SPECS = new LinkedHashMap<>();

    static {
        spec("hello");
        spec("capabilities");
        spec("heads");
        spec("branchmap");
        spec("lookup", false, "key");
        spec("known", true, "nodes");
        spec("between", false, "pairs");
        spec("branches", false, "nodes");
        spec("listkeys", false, "namespace");
        spec("pushkey", false, "namespace", "key", "old", "new");
        spec("getbundle", true);
        spec("changegroup", false, "roots");
        spec("changegroupsubset", false, "bases", "heads");
        spec("stream_out");
        spec("clonebundles");
        spec("clonebundles_manifest", true);
        spec("get_cached_bundle_inline", false, "path");
        spec("batch", true, "cmds");
        spec("protocaps", false, "caps");
        spec("debugwireargs", true, "one", "two");
        spec("unbundle", false, "heads");
        spec("lheads");
        spec("statlfile", false, "sha");
        spec("getlfile", false, "sha");
        spec("putlfile", false, "sha");
        spec("branchmaptns");
        spec("tns_heads", false, "namespaces");
    }

    private static void spec(String name, boolean star, String... names) {
        SPECS.put(name, new Spec(List.of(names), star));
    }

    private static void spec(String name) {
        spec(name, false);
    }

    private final Path root;
    private final HgEnvironment env;
    private final HgHooks hooks;
    private final boolean readOnly;
    private final String remoteAddress;
    private final RequestGate gate;

    private final io.github.search5.hg4j.server.LfsServing lfs;
    private io.github.search5.hg4j.server.@org.jspecify.annotations.Nullable HgServerPolicy policy;

    /**
     * Sets the server policy that carries evolution exchange and the callbacks.
     *
     * @param policy the policy
     * @return this session
     */
    public SshSession serverPolicy(io.github.search5.hg4j.server.HgServerPolicy policy) {
        this.policy = policy;
        return this;
    }
    private volatile @Nullable String displayName;

    /**
     * Sets the repository display name that is put into events.
     *
     * @param name the name used by the owning server object, or {@code null} for none
     * @return this session
     */
    public SshSession displayName(@Nullable String name) {
        this.displayName = name;
        return this;
    }

    /**
     * Creates a session whose LFS handling follows the repository configuration.
     *
     * @param root repository root directory
     * @param env environment: configuration, limits and gate settings
     * @param hooks hook callbacks of the application
     * @param readOnly whether every connection of this session is read-only
     * @param remoteAddress client address recorded as push origin
     */
    public SshSession(Path root, HgEnvironment env, HgHooks hooks, boolean readOnly, String remoteAddress) {
        this(root, env, hooks, readOnly, remoteAddress, io.github.search5.hg4j.server.LfsServing.FOLLOW_CONFIG);
    }

    /**
     * Creates a session with an explicit application switch for LFS handling; the receive checks over SSH follow it just as
     * over HTTP.
     *
     * @param root repository root directory
     * @param env environment: configuration, limits and gate settings
     * @param hooks hook callbacks of the application
     * @param readOnly whether every connection of this session is read-only
     * @param remoteAddress client address recorded as push origin
     * @param lfs whether LFS serving is forced on, forced off, or follows the configuration
     */
    public SshSession(Path root, HgEnvironment env, HgHooks hooks, boolean readOnly, String remoteAddress,
            io.github.search5.hg4j.server.LfsServing lfs) {
        this.lfs = lfs;
        this.root = root;
        this.env = env;
        this.hooks = hooks;
        this.readOnly = readOnly;
        this.remoteAddress = remoteAddress;
        this.gate = RequestGate.of(env);
    }

    /**
     * Error channel (stderr of the SSH session). The client splits each chunk it reads into lines and prefixes each with
     * {@code remote: }, so one write must end at a line break: complete lines are batched up to {@link #BATCH} bytes and an
     * unfinished line is held until a line break or {@link #commit()}. Only a single line longer than {@link #LINE_MAX} is
     * split. A failing write is logged and ignored; processing continues.
     *
     * @implNote When no error stream exists, hook output goes to the hook log instead.
     */
    private static final class Channel extends OutputStream {
        private static final int BATCH = 4096;
        private static final int LINE_MAX = 1 << 16;

        private final @Nullable OutputStream err;
        private byte[] held = new byte[BATCH];
        private int size;

        private final @Nullable OutputStream log;

        Channel(@Nullable OutputStream err) {
            this.err = err;
            this.log = err == null ? new io.github.search5.hg4j.internal.hooks.HookLog() : null; // no place to send it: log
        }

        boolean present() {
            return err != null;
        }

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b) {
            write(b, 0, b.length);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (log != null) {
                try {
                    log.write(b, off, len);
                } catch (IOException e) {
                    LOG.log(System.Logger.Level.DEBUG, "hook output could not be logged");
                }
                return;
            }
            while (err != null && len > 0) {
                if (size == held.length) {
                    held = java.util.Arrays.copyOf(held, LINE_MAX); // one line longer than a batch
                }
                int n = Math.min(len, held.length - size);
                System.arraycopy(b, off, held, size, n);
                size += n;
                off += n;
                len -= n;
                drain();
            }
        }

        /** When the held data reaches the batch size, sends the complete lines. */
        private void drain() {
            while (size >= BATCH) {
                int end = BATCH;
                while (end > 0 && held[end - 1] != '\n') {
                    end--;
                }
                if (end == 0) { // the first line is longer than a batch
                    end = BATCH;
                    while (end < size && held[end] != '\n') {
                        end++;
                    }
                    if (end < size) {
                        end++;
                    } else if (size < LINE_MAX) {
                        return;
                    }
                }
                send(end);
            }
        }

        private void send(int count) {
            try {
                err.write(held, 0, count);
                err.flush();
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "error channel write failed");
            }
            size -= count;
            System.arraycopy(held, count, held, 0, size);
        }

        /** Sends everything held. Called before anything is written to stdout and at the end of the session, which keeps error text ordered before the response bytes. */
        void commit() {
            if (err != null && size > 0) {
                send(size);
            }
        }

        /** Streams a large text without copying it. A failure while producing it is ignored, like a failed {@link #write(byte[])}. */
        void stream(WireResponse.Body text) {
            try {
                    text.writeTo(this);
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "error channel write failed");
            }
        }

        void write(String s) {
            write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Output stream that records whether a write to stdout failed, to tell a broken connection from a server-side read
     * failure. It also flushes the error channel before any response byte so error text arrives first.
     */
    private static final class Tracked extends FilterOutputStream {
        boolean failed;
        long written;

        private final Channel err;

        Tracked(OutputStream out, Channel err) {
            super(out);
            this.err = err;
        }

        @Override
        public void write(int b) throws IOException {
            err.commit();
            written++;
            try {
                out.write(b);
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            err.commit();
            written += len;
            try {
                out.write(b, off, len);
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }

        /** Closing only flushes: response writers (such as the bundle2 writer) may close it, but the connection stream stays open because the next command arrives on it. */
        @Override
        public void close() throws IOException {
            flush();
        }

        @Override
        public void flush() throws IOException {
            err.commit();
            try {
                out.flush();
            } catch (IOException e) {
                failed = true;
                throw e;
            }
        }
    }

    /** State of one running session: the wire reader, the output streams, read-only flag, peer capabilities, and whether a write was committed. */
    private final class Run {
        private final SshWire wire;
        private final Tracked out;
        private final Channel err;
        private final boolean ro;
        private Set<String> peerCaps = Set.of();
        private boolean wrote;

        Run(InputStream in, OutputStream out, @Nullable OutputStream err, boolean ro) {
            this.wire = new SshWire(in instanceof java.io.BufferedInputStream ? in : new java.io.BufferedInputStream(in, 65536));
            this.err = new Channel(err);
            this.out = new Tracked(out, this.err);
            this.ro = ro;
        }

        /** Command loop: reads command lines until end of input, an empty line, or a failed command. Unknown names get an empty answer ({@code 0\n}) and the loop continues. The argument lines of an unknown (or disabled) command are not read, so they are taken as command lines and answered with {@code 0\n} each, as Mercurial 7.2 does. */
        void loop() throws IOException {
            while (true) {
                SshWire.Line line = wire.readLine(COMMAND_LINE_MAX);
                if (line == null || line.bytes().length == 0 && !line.overflow()) {
                    return;
                }
                String cmd = line.overflow() ? "" : new String(line.bytes(), StandardCharsets.ISO_8859_1);
                if (!SPECS.containsKey(cmd) || !handled(cmd)) {
                    out.write(SshWire.ascii("0\n"));
                    out.flush();
                    continue;
                }
                if (!command(cmd)) {
                    return;
                }
            }
        }

        private boolean handled(String cmd) throws IOException {
            if (!WireNames.isKnown(cmd)) {
                return false;
            }
            if (!WireNames.largefilesOnly(cmd) && !WireNames.topicOnly(cmd)) {
                return true;
            }
            try (OpenRepoHolder h = new OpenRepoHolder(WireSetup.open(root, env, displayName))) {
                return new WireServer(h.repo, WireSetup.options(h.repo, ro, lfs, policy)).handles(cmd, WireRequest.Transport.SSH);
            } catch (IOException e) {
                return true; // repository cannot be opened: command handling meets the same failure and ends with an abort
            }
        }

        /**
         * Reads the arguments of a known command, applies read-only mode and the request gate, and runs it.
         *
         * @return {@code true} to continue the session
         */
        private boolean command(String cmd) throws IOException {
            Map<String, byte[]> args;
            try {
                args = readArgs(SPECS.get(cmd));
            } catch (SshWire.Violation v) {
                return fail("malformed request");
            }
            boolean write = WireNames.requiresPush(cmd);
            if (write && ro) {
                return readOnlyReply(cmd);
            }
            RequestGate.Permit permit;
            try {
                permit = gate.acquire(gateKind(cmd, args), false);
            } catch (RequestGate.BusyException e) {
                return fail("server busy"); // before the "send the body" answer is written
            }
            try {
                return execute(cmd, args, write);
            } finally {
                permit.close();
            }
        }

        private RequestGate.Kind gateKind(String cmd, Map<String, byte[]> args) {
            if (cmd.equals("putlfile")) {
                return RequestGate.Kind.UPLOAD;
            }
            boolean applies = WireNames.requiresPush(cmd)
                    || cmd.equals("batch") && Boolean.TRUE.equals(WireServer.batchHasWrite(args.get("cmds")));
            return applies ? RequestGate.Kind.WRITE : RequestGate.Kind.READ;
        }

        private boolean readOnlyReply(String cmd) throws IOException {
            if (cmd.equals("pushkey")) {
                out.write(SshWire.ascii("2\n0\n"));
            } else {
                SshWire.writeFrame(out, SshWire.ascii(READ_ONLY));
            }
            out.flush();
            return true;
        }

        private boolean serverFailure(IOException e) throws IOException {
            LOG.log(System.Logger.Level.WARNING, "request failed", e);
            return fail("request failed");
        }

        private boolean fail(String text) throws IOException {
            err.write("abort: " + text + "\n");
            out.flush();
            return false;
        }

        /**
         * Reads the declared arguments in the declared order. A {@code *} entry carries a count followed by that many
         * name/value pairs.
         *
         * @implNote The total of all values (and names inside {@code *}) is charged against {@code requestArgumentMaxBytes},
         *     the count of {@code *} pairs against {@code sshArgumentCountMax}; a violation ends the session. Names inside
         *     {@code *} are chosen by the client, so they count toward the budget. A declared argument wins over a
         *     {@code *} argument of the same name; among repeated names in {@code *} the later one wins.
         */
        private Map<String, byte[]> readArgs(Spec spec) throws IOException {
            HgLimits limits = env.limits();
            long budget = limits.requestArgumentMaxBytes();
            int starMax = limits.sshArgumentCountMax();
            Map<String, byte[]> args = new LinkedHashMap<>();
            boolean starSeen = false;
            Set<String> seen = new java.util.HashSet<>();
            for (int i = 0; i < spec.entries(); i++) {
                String[] head = argLine();
                if (head[0].equals("*")) {
                    if (!spec.star() || starSeen) {
                        throw new SshWire.Violation("unexpected star");
                    }
                    starSeen = true;
                    long count = Long.parseLong(head[1]);
                    if (count > starMax) {
                        throw new SshWire.Violation("too many arguments");
                    }
                    for (long k = 0; k < count; k++) {
                        String[] pair = argLine();
                        long len = Long.parseLong(pair[1]);
                        // names inside `*` are chosen by the client, so they count toward the budget
                        if (len > budget - pair[0].length()) {
                            throw new SshWire.Violation("arguments too large");
                        }
                        budget -= len + pair[0].length();
                        byte[] value = wire.readExactly(len);
                        if (!seen.contains(pair[0])) { // a declared argument wins; among equal names inside `*` the later wins
                            args.put(pair[0], value);
                        }
                    }
                } else {
                    if (!spec.names().contains(head[0]) || !seen.add(head[0])) {
                        throw new SshWire.Violation("unexpected argument");
                    }
                    long len = Long.parseLong(head[1]);
                    if (len > budget) {
                        throw new SshWire.Violation("arguments too large");
                    }
                    budget -= len;
                    args.put(head[0], wire.readExactly(len));
                }
            }
            return args;
        }

        /** Parses an {@code <name> <length>} line into the name and the length text (pure decimal). */
        private String[] argLine() throws IOException {
            SshWire.Line l = wire.readLine(ARGUMENT_LINE_MAX);
            if (l == null || l.overflow()) {
                throw new SshWire.Violation("bad argument line");
            }
            byte[] b = l.bytes();
            int sp = -1;
            for (int i = 0; i < b.length; i++) {
                if (b[i] == ' ') {
                    sp = i;
                    break;
                }
            }
            if (sp <= 0) {
                throw new SshWire.Violation("bad argument line");
            }
            long len = SshWire.decimal(b, sp + 1, b.length);
            return new String[] {new String(b, 0, sp, StandardCharsets.ISO_8859_1), Long.toString(len)};
        }

        private WireRequest request(String cmd, Map<String, byte[]> args) {
            WireRequest r = WireRequest.of(cmd, WireRequest.Transport.SSH).peerCaps(peerCaps).errorChannel(err.present())
                    .origin(new PushOrigin("ssh", remoteAddress, null)).hooks(hooks)
                    .cancelled(() -> Thread.currentThread().isInterrupted());
            args.forEach(r::arg);
            return r;
        }

        /** Ignores unknown getbundle arguments and writes one warning line to the error channel; names are joined by commas in the order sent, as Mercurial 7.2 does. */
        private void warnUnknownGetbundleArguments(Map<String, byte[]> args) {
            StringBuilder names = new StringBuilder();
            for (String name : args.keySet()) {
                if (!GETBUNDLE_ARGUMENTS.contains(name)) {
                    names.append(names.length() == 0 ? "" : ",");
                    for (int i = 0; i < name.length(); i++) {
                        char c = name.charAt(i);
                        names.append(c < 0x20 || c >= 0x7f ? '?' : c); // control and non-ASCII characters are not echoed (Mercurial echoes them as is)
                    }
                }
            }
            if (names.length() > 0) {
                err.write("warning: getbundle ignored unexpected arguments " + names + "\n");
            }
        }

        /**
         * Opens the repository, runs the command through the wire server and writes the response.
         *
         * @implNote A required extension that cannot be loaded makes every command fail, including requests that skipped
         *     {@code hello}. For {@code unbundle} the heads check runs first: a mismatch answers "repository changed while
         *     preparing changes" without reading the body. Both {@code unbundle} and {@code putlfile} then answer {@code 0\n}
         *     ("send the body") and stream the chunked body into the request. Once a write command may have changed the
         *     repository, a later stream error is not rethrown ({@link #wrote}). The repository is closed and the response
         *     released in all cases.
         */
        private boolean execute(String cmd, Map<String, byte[]> args, boolean write) throws IOException {
            if (cmd.equals("protocaps")) {
                peerCaps = Set.copyOf(java.util.Arrays.asList(new String(args.get("caps"), StandardCharsets.ISO_8859_1).trim().split("\\s+")));
            }
            if (cmd.equals("getbundle")) {
                warnUnknownGetbundleArguments(args);
            }
            WireRequest req = request(cmd, args);
            ChunkedBody body = null;
            OpenRepo repo;
            try {
                repo = WireSetup.open(root, env, displayName);
            } catch (IOException e) {
                return serverFailure(e);
            }
            try {
                try {
                    // A required extension that cannot be loaded blocks every command, even one that skipped hello.
                    Extensions.resolve(repo.config().toConfigSet());
                } catch (IOException e) {
                    return fail("request failed");
                }
                if (cmd.equals("unbundle") || cmd.equals("putlfile")) {
                    if (cmd.equals("unbundle")) {
                        boolean same;
                        try {
                            same = HeadsCheck.matches(repo, new String(args.get("heads"), StandardCharsets.ISO_8859_1));
                        } catch (IllegalArgumentException e) {
                            return fail("malformed request");
                        } catch (IOException e) {
                            return serverFailure(e);
                        }
                        if (!same) {
                            SshWire.writeFrame(out, SshWire.ascii("repository changed while preparing changes - please try again"));
                            out.flush();
                            return true;
                        }
                    }
                    out.write(SshWire.ascii("0\n"));
                    out.flush();
                    body = new ChunkedBody(wire);
                    req.body(body);
                }
                WireResponse resp;
                try {
                    resp = new WireServer(repo, WireSetup.options(repo, ro, lfs, policy)).execute(req);
                } catch (SshWire.Violation v) {
                    return fail("malformed request"); // body malformed or cut off: nothing is applied
                } catch (IOException e) {
                    if (body != null && body.streamFailed) {
                        throw e; // only errors of the connection stream itself reach the caller
                    }
                    return serverFailure(e);
                }
                try {
                    boolean writes = write || !ro && cmd.equals("batch") && Boolean.TRUE.equals(WireServer.batchHasWrite(args.get("cmds")));
                    if (writes && resp.kind() != WireResponse.Kind.FAIL) {
                        wrote = true; // the repository may have changed: later stream errors are no longer rethrown
                    }
                    boolean go = send(cmd, resp);
                    if (body != null && go) {
                        body.drain();
                    }
                    return go;
                } finally {
                    resp.close();
                }
            } finally {
                repo.close();
            }
        }

        /** For an already applied write that has a small fallback answer, failing to send the hook output is not a failure: the output is dropped. Otherwise the error is rethrown. */
        private void dropOutputOfAppliedWrite(WireResponse resp, OutOfMemoryError e) {
            if (resp.fallback() == null) {
                throw e;
            }
            LOG.log(System.Logger.Level.WARNING, "the push was applied, but sending the hook output failed: not enough memory");
        }

        private FirstLine writeSplit(WireResponse resp, byte[] tail) throws IOException {
            FirstLine split = new FirstLine(err, tail);
            try {
                resp.writeTo(split);
            } catch (OutOfMemoryError e) {
                WireResponse small = resp.fallback();
                if (small == null) {
                    throw e;
                }
                split = new FirstLine(err, tail);
                small.writeTo(split); // answer of the push that was already applied
            }
            split.finish();
            return split;
        }

        /**
         * Writes a response in the frame of its kind.
         *
         * @implNote Frames: {@code UNKNOWN} writes {@code 0\n}; {@code FAIL} sends diagnostics to the error channel and aborts;
         *     {@code ERR} sends the text to the error channel and an empty line to stdout; {@code TEXT} writes a length frame
         *     (for {@code pushkey} only the first line, the hook output goes to the error channel without a copy);
         *     {@code PUSH} writes hook output, an empty frame and the answer frame; {@code STREAM} and {@code RAWSTREAM}
         *     stream the body. A streaming failure that is not a stdout failure, or an out-of-memory error, ends the session
         *     with {@code abort: request failed}; if an out-of-memory error hits before any byte was written, the small
         *     fallback answer of an applied push is used. A hook refusal while writing the response is shown on the error
         *     channel.
         *
         * @return {@code true} to continue the session
         */
        private boolean send(String cmd, WireResponse resp) throws IOException {
            switch (resp.kind()) {
                case UNKNOWN -> {
                    out.write(SshWire.ascii("0\n"));
                }
                case FAIL -> {
                    err.stream(resp::writeDiagnostic);
                    String m = resp.failMessage();
                    return fail(m == null ? "request failed" : m);
                }
                case ERR -> {
                    // without an error channel the text only reaches the log
                    err.write(resp.toBytes());
                    err.write("\n-\n");
                    out.write(SshWire.ascii("\n"));
                }
                case TEXT -> {
                    if (cmd.equals("pushkey")) {
                        // The first line is the answer; the rest (hook output) is streamed to the error channel without a copy.
                        FirstLine split = writeSplit(resp, new byte[0]);
                        SshWire.writeFrame(out, split.frame(true));
                    } else {
                        SshWire.writeFrame(out, resp.toBytes());
                    }
                    err.stream(resp::writeDiagnostic);
                    err.stream(resp::writeTrailingDiagnostic);
                }
                case PUSH -> {
                    byte[] diag;
                    try {
                        diag = resp.diagnostic();
                    } catch (OutOfMemoryError e) {
                        dropOutputOfAppliedWrite(resp, e);
                        diag = new byte[0];
                    }
                    FirstLine split = writeSplit(resp, abortTail(diag));
                    err.write(diag); // the abort line of a rejection comes after the hook output; hook output of a successful push has no prefix
                    SshWire.writeFrame(out, new byte[0]);
                    SshWire.writeFrame(out, split.frame(false));
                }
                case STREAM, RAWSTREAM -> {
                    try {
                        err.stream(resp::writeDiagnostic);
                    } catch (OutOfMemoryError e) {
                        dropOutputOfAppliedWrite(resp, e);
                    }
                    long before = out.written;
                    try {
                        resp.writeTo(out);
                    } catch (OutOfMemoryError e) {
                        WireResponse small = resp.fallback();
                        if (small == null || out.written != before) {
                            LOG.log(System.Logger.Level.WARNING, "stream ended: not enough memory");
                            return fail("request failed");
                        }
                        small.writeTo(out); // answer of the push that was already applied
                    } catch (IOException e) {
                        if (out.failed) {
                            throw e;
                        }
                        LOG.log(System.Logger.Level.DEBUG, "stream ended by a server-side failure");
                        return fail("request failed");
                    } catch (HookRefused e) {
                        err.write(e.output()); // a prelistkeys hook refused while the response was being written
                        return fail(String.valueOf(e.getMessage()));
                    } catch (RuntimeException e) {
                        LOG.log(System.Logger.Level.DEBUG, "stream ended by a server-side failure", e);
                        return fail("request failed");
                    }
                    err.stream(resp::writeTrailingDiagnostic); // output of post hooks (listkeys, outgoing) that ran while the response was written
                }
                default -> {
                    return fail("request failed");
                }
            }
            out.flush();
            return true;
        }
    }

    /** The text to cut from the end of the response body when the error channel's abort line also appears there; empty when there is none. */
    private static byte[] abortTail(byte[] diag) {
        String d = new String(diag, StandardCharsets.UTF_8);
        return d.startsWith("abort: ") ? d.substring("abort: ".length()).getBytes(StandardCharsets.UTF_8) : new byte[0];
    }

    /**
     * Receives a response body as a stream: collects the first line and forwards the rest to the error channel at once, without
     * keeping a copy of the body. If the remainder ends with {@code tail} at a line boundary, that text is not forwarded, so the
     * abort line is shown only once. Only the last {@code tail.length + 1} bytes are held back to make that decision.
     */
    private static final class FirstLine extends OutputStream {
        private final Channel err;
        private final byte[] tail;
        private final java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
        private boolean newline;
        /** The end part not yet sent; never longer than {@code tail.length + 1}. */
        private byte[] held = new byte[0];

        FirstLine(Channel err, byte[] tail) {
            this.err = err;
            this.tail = tail;
        }

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            int from = off;
            int end = off + len;
            while (!newline && from < end) {
                if (b[from] == '\n') {
                    newline = true;
                } else {
                    line.write(b[from]);
                }
                from++;
            }
            int n = end - from;
            if (n == 0) {
                return;
            }
            int keep = tail.length == 0 ? 0 : tail.length + 1;
            if (n >= keep) {
                err.write(held, 0, held.length);
                err.write(b, from, n - keep);
                held = java.util.Arrays.copyOfRange(b, end - keep, end);
            } else {
                byte[] all = java.util.Arrays.copyOf(held, held.length + n);
                System.arraycopy(b, from, all, held.length, n);
                int out = Math.max(0, all.length - keep);
                err.write(all, 0, out);
                held = java.util.Arrays.copyOfRange(all, out, all.length);
            }
        }

        /** Sends the held end part, leaving out the text equal to the abort line. */
        void finish() {
            int keepUpTo = held.length;
            int at = held.length - tail.length;
            if (tail.length > 0 && at >= 0 && (at == 0 || held[at - 1] == '\n')
                    && java.util.Arrays.equals(held, at, held.length, tail, 0, tail.length)) {
                keepUpTo = at;
            }
            err.write(held, 0, keepUpTo);
            held = new byte[0];
        }

        /** The first line, with its line break when {@code withNewline} is set and one was seen. */
        byte[] frame(boolean withNewline) {
            byte[] head = line.toByteArray();
            if (!withNewline || !newline) {
                return head;
            }
            byte[] out = java.util.Arrays.copyOf(head, head.length + 1);
            out[head.length] = '\n';
            return out;
        }
    }

    /** Thin wrapper that lets try-with-resources close an {@link OpenRepo}. */
    private static final class OpenRepoHolder implements AutoCloseable {
        final OpenRepo repo;

        OpenRepoHolder(OpenRepo repo) {
            this.repo = repo;
        }

        @Override
        public void close() {
            repo.close();
        }
    }

    private static int indexOf(byte[] b, byte x) {
        for (int i = 0; i < b.length; i++) {
            if (b[i] == x) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Serves one connection until end of input or a failed command.
     *
     * @param in the client's input; not closed
     * @param out the response stream (stdout of the session); not closed, but flushed before returning
     * @param err the error channel (stderr), or {@code null} when there is none; not closed, but flushed before returning
     * @param connectionReadOnly whether this connection is read-only, in addition to the session's own setting
     * @throws IOException only for an I/O error of the connection stream, and only when no write was committed yet
     */
    public void run(InputStream in, OutputStream out, @Nullable OutputStream err, boolean connectionReadOnly) throws IOException {
        Run r = new Run(in, out, err, readOnly || connectionReadOnly);
        try {
            r.loop();
        } catch (SshWire.Violation v) {
            // input broke the rules (length line and so on): end without a response
        } catch (IOException e) {
            if (!r.wrote) {
                throw e;
            }
        } catch (RuntimeException | OutOfMemoryError e) {
            LOG.log(System.Logger.Level.WARNING, "session failed", e);
            r.err.write("abort: request failed\n");
        } finally {
            try {
                out.flush();
            } catch (IOException e) {
                // the stream is already broken
            }
            r.err.commit();
            if (err != null) {
                try {
                    err.flush();
                } catch (IOException e) {
                    // error channel failures are ignored
                }
            }
        }
    }

    // ---- connection rejection ----

    private static final String REJECT_CAPS = "batch branchmap changegroupsubset getbundle known lookup protocaps pushkey "
            + "unbundle=HG10GZ,HG10BZ,HG10UN unbundlehash bundle2=HG20";

    /**
     * Shows a client why it is refused, without opening a repository. Answers {@code hello} with a capability line and
     * {@code between} with an empty frame so that the client's handshake completes, then writes the reason on the first other
     * command and returns. With an error channel the reason goes there and stdout gets an empty line; without one it goes to
     * stdout.
     *
     * @param in the client's input; not closed
     * @param out the response stream; not closed, flushed before returning
     * @param err the error channel, or {@code null} when there is none
     * @param message the reason; line breaks become spaces, an empty text becomes {@code connection rejected}, and a text that
     *     reads as an integer gets the prefix {@code abort: }
     * @throws IOException on an I/O error of the connection stream
     * @implNote Argument sizes of {@code between} follow the default limits; exceeding them ends the call without more reading.
     */
    public static void reject(InputStream in, OutputStream out, @Nullable OutputStream err, String message) throws IOException {
        HgLimits limits = HgLimits.builder().build();
        String text = rejectText(message);
        SshWire wire = new SshWire(in instanceof java.io.BufferedInputStream ? in : new java.io.BufferedInputStream(in, 65536));
        try {
            while (true) {
                SshWire.Line line = wire.readLine(COMMAND_LINE_MAX);
                if (line == null || line.bytes().length == 0 && !line.overflow()) {
                    return;
                }
                String cmd = line.overflow() ? "" : new String(line.bytes(), StandardCharsets.ISO_8859_1);
                if (cmd.equals("hello")) {
                    SshWire.writeFrame(out, SshWire.ascii("capabilities: " + REJECT_CAPS + "\n"));
                    out.flush();
                } else if (cmd.equals("between")) {
                    skipArgs(wire, limits, 1);
                    SshWire.writeFrame(out, SshWire.ascii("\n"));
                    out.flush();
                } else {
                    if (err != null) {
                        try {
                            err.write((text + "\n").getBytes(StandardCharsets.UTF_8));
                            err.flush();
                        } catch (IOException e) {
                            LOG.log(System.Logger.Level.DEBUG, "error channel write failed");
                        }
                        out.write('\n');
                    } else {
                        out.write((text + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                    out.flush();
                    return;
                }
            }
        } catch (SshWire.Violation v) {
            // argument or line limit exceeded: return without reading more
        } finally {
            out.flush();
        }
    }

    /** Reads and discards {@code count} argument lines with their values, within the argument size limit. */
    private static void skipArgs(SshWire wire, HgLimits limits, int count) throws IOException {
        long budget = limits.requestArgumentMaxBytes();
        for (int i = 0; i < count; i++) {
            SshWire.Line l = wire.readLine(ARGUMENT_LINE_MAX);
            if (l == null || l.overflow()) {
                throw new SshWire.Violation("bad argument line");
            }
            byte[] b = l.bytes();
            int sp = indexOf(b, (byte) ' ');
            if (sp <= 0) {
                throw new SshWire.Violation("bad argument line");
            }
            long len = SshWire.decimal(b, sp + 1, b.length);
            if (len > budget) {
                throw new SshWire.Violation("arguments too large");
            }
            budget -= len;
            wire.readExactly(len);
        }
    }

    /**
     * Builds the reason text: line breaks become spaces, an empty text becomes {@code connection rejected}, and a text that
     * reads as an integer gets the prefix {@code abort: } (so a client does not take a bare number as a status).
     */
    static String rejectText(@Nullable String message) {
        String m = message == null ? "" : message.replace('\r', ' ').replace('\n', ' ');
        if (m.isEmpty()) {
            return "connection rejected";
        }
        if (readsAsInteger(m)) {
            return "abort: " + m;
        }
        return m;
    }

    private static boolean readsAsInteger(String m) {
        String t = m.strip();
        if (t.startsWith("+") || t.startsWith("-")) {
            t = t.substring(1);
        }
        if (t.isEmpty() || t.startsWith("_") || t.endsWith("_") || t.contains("__")) {
            return false;
        }
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (!(Character.isDigit(c) || c == '_')) {
                return false;
            }
        }
        return true;
    }
}
