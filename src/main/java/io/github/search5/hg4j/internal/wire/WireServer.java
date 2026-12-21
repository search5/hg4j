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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.internal.config.Extensions;
import io.github.search5.hg4j.internal.config.RepoFacts;
import io.github.search5.hg4j.internal.config.ServerCapabilities;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.push.PushReceiver;
import io.github.search5.hg4j.internal.push.PushResponse;
import io.github.search5.hg4j.internal.push.PushkeyRequest;
import io.github.search5.hg4j.internal.push.UnbundleRequest;
import io.github.search5.hg4j.internal.query.BranchCache;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.wire.WireResponse.Kind;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import io.github.search5.hg4j.internal.query.SecretObjects;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The wire command handler of one repository.
 *
 * <p>Independent of the transport (HTTP servlet or SSH stream), it takes a command name, arguments and a body, and returns the
 * response kind and a streamed body. Refusals and failures are returned as response kinds; only I/O failures are exceptions, and
 * no internal information (paths, exception names) is put into a response.
 *
 * <p>Write commands ({@code unbundle}, {@code pushkey}, {@code putlfile}) are delegated to {@link PushReceiver}; this class only
 * does the request framing: reading arguments, passing the {@code heads} confirmation value, and mapping response kinds.
 * Whether a {@code batch} contains a write can be learned before execution with {@link #batchHasWrite}; the HTTP transport
 * treats a {@code batch} that cannot be parsed as a write. In read-only mode ({@code WireOptions.push.readOnly}) a
 * {@code batch} that contains a write is refused as a whole with {@code FAIL} over HTTP, while over SSH the reads are answered
 * and only the writes inside answer failure ({@code 0}).
 *
 * @apiNote Thread safe: the repository state is read anew for every request, and per-connection state (the SSH
 *     {@code protocaps}) is passed in by the caller with {@link WireRequest#peerCaps}. A read command writes nothing to the
 *     repository and takes no lock, except the short store lock of a stream clone.
 * @implNote Heap exhaustion inside one request is answered as a failed request ({@code FAIL} marked busy) instead of being
 *     thrown to the servlet or SSH session. Commands that only need the branch heads are answered from {@link BranchmapMemo}
 *     without reading the whole repository state.
 */
public final class WireServer {
    private static final System.Logger LOG = System.getLogger("io.github.search5.hg4j.wire");
    private static final Set<String> BATCHABLE = Set.of("heads", "branchmap", "capabilities", "hello", "between", "branches",
            "known", "lookup", "listkeys", "debugwireargs", "clonebundles", "clonebundles_manifest", "protocaps", "lheads",
            "statlfile", "pushkey", "tns_heads");

    private final OpenRepo repo;
    private final WireOptions options;
    private final PushReceiver receiver;
    private final BundleCommands bundles;

    /**
     * Creates a handler.
     *
     * @param repo the open repository
     * @param options the application decisions (push policy and the like)
     */
    public WireServer(OpenRepo repo, WireOptions options) {
        this.repo = repo;
        this.options = options;
        this.receiver = new PushReceiver(repo, options.push);
        this.bundles = new BundleCommands(repo, options);
    }

    /**
     * Tells whether this repository handles the name as a command.
     *
     * <p>Largefiles commands are unknown commands when largefiles is not enabled, except {@code lheads} over SSH, which answers
     * with an empty text. The SSH transport uses this to filter out unknown commands before it reads the argument lines.
     *
     * @return {@code true} if the command is handled
     * @param command the command name
     * @param transport the transport kind
     * @throws IOException if the configuration cannot be read
     */
    public boolean handles(String command, WireRequest.Transport transport) throws IOException {
        if (!WireNames.isKnown(command)) {
            return false;
        }
        if (WireNames.topicOnly(command)) {
            return options.push.topicSupport;
        }
        return !WireNames.largefilesOnly(command) || largefiles()
                || command.equals("lheads") && transport == WireRequest.Transport.SSH;
    }

    /**
     * Tells whether the name is a known command name, independent of the repository; see {@link WireNames#isKnown}.
     *
     * @param command the command name
     * @return {@code true} for a known name
     */
    public static boolean isKnownCommand(String command) {
        return WireNames.isKnown(command);
    }

    /**
     * Tells whether the command writes and so needs push permission; see {@link WireNames#requiresPush}.
     *
     * @param command the command name
     * @return {@code true} for a writing command
     */
    public static boolean requiresPush(String command) {
        return WireNames.requiresPush(command);
    }

    /**
     * Executes one request.
     *
     * @param request the request
     * @return the response; a refusal with text is {@code ERR}, a malformed request or an unexpected failure is {@code FAIL}, a
     *     rejection by a read hook is {@code FAIL} with the hook output as diagnostic, and an unknown command is {@code UNKNOWN}
     * @throws IOException only for I/O failure
     * @apiNote A request that runs out of heap is answered with a {@code FAIL} marked busy; other failures are logged at debug level
     *     and answered with a plain {@code FAIL}.
     */
    public WireResponse execute(WireRequest request) throws IOException {
        String cmd = request.command();
        if (!WireNames.isKnown(cmd) || (WireNames.largefilesOnly(cmd) && !largefiles())
                || WireNames.topicOnly(cmd) && !options.push.topicSupport) {
            if (cmd.equals("lheads") && request.transport() == WireRequest.Transport.SSH) {
                return WireResponse.of(Kind.TEXT, new byte[0]); // over SSH, lheads answers with empty text even when largefiles is off (observed with Mercurial 7.2)
            }
            return WireResponse.unknown();
        }
        try {
            io.github.search5.hg4j.internal.query.HeapInjection.point("wire.dispatch");
            return dispatch(cmd, request);
        } catch (Refusal r) {
            return WireResponse.of(Kind.ERR, r.text());
        } catch (BadRequest e) {
            return WireResponse.fail();
        } catch (HookRefused e) {
            byte[] output = e.output();
            return WireResponse.fail().diagnostic(output).failMessage(String.valueOf(e.getMessage()));
        } catch (RepoFormatException e) {
            LOG.log(System.Logger.Level.DEBUG, "wire command failed", e);
            return WireResponse.fail();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "wire command failed", e);
            return WireResponse.fail();
        } catch (OutOfMemoryError e) {
            // low heap in one request is answered as that request's failure, not thrown to the servlet or SSH session
            LOG.log(System.Logger.Level.WARNING, "wire command failed: not enough memory");
            return WireResponse.fail().busy();
        }
    }

    /**
     * Parses the {@code cmds} argument of a {@code batch} with the same parser that execution uses and tells whether it contains a
     * write command.
     *
     * @param cmds the raw {@code cmds} argument, or {@code null} when it was not sent
     * @return {@code true} when a write is present, {@code false} when not, and {@code null} when it cannot be parsed (missing,
     *     empty, or malformed)
     */
    public static @org.jspecify.annotations.Nullable Boolean batchHasWrite(byte @org.jspecify.annotations.Nullable [] cmds) {
        if (cmds == null) {
            return null;
        }
        try {
            boolean write = false;
            for (Inner i : parseBatch(cmds)) { // parse to the end so that a malformed item is judged before a write
                write |= WireNames.requiresPush(i.name);
            }
            return write;
        } catch (BadRequest e) {
            return null;
        }
    }

    // ---- dispatch ----

    /** Tells whether largefiles is enabled by the extension setting or by the repository requirement. */
    private boolean largefiles() throws RepoFormatException {
        return Extensions.resolve(repo.config().toConfigSet()).isEnabled("largefiles")
                || repo.requirements().contains("largefiles");
    }

    /** Tells whether the command can be answered from the memo or the cache without reading the repository state ({@code heads} is excluded for a largefiles repository, where it is refused). */
    private boolean cachedAnswer(String cmd) {
        return cmd.equals("branchmap") || cmd.equals("lheads") || cmd.equals("heads") && !repo.requirements().contains("largefiles");
    }

    /** Reads the repository state afresh and returns the served view. */
    private Served served() throws IOException {
        Served s = new Served(repo, options.push.bookmarkExcluded);
        s.evolution = options.push.evolutionExchange;
        return s;
    }

    /** Returns a required argument; a missing one is a {@link BadRequest}. */
    private static byte[] need(WireRequest r, String name) {
        byte[] v = r.arg(name);
        if (v == null) {
            throw new BadRequest("missing argument " + name);
        }
        return v;
    }

    /**
     * Routes a known command to its implementation.
     *
     * @implNote For {@code unbundle} the body is wrapped so that, if the receiver rejects it, the first bytes can be examined and
     *     the same message that Mercurial 7.2 prints for a body that is not a bundle can be sent on the SSH error channel. A
     *     rejection text over SSH goes to the error channel with an {@code abort: } prefix and the standard output carries the
     *     result {@code 0}. Output of the {@code listkeys} post hook is attached as trailing diagnostic text.
     */
    private WireResponse dispatch(String cmd, WireRequest r) throws IOException {
        switch (cmd) {
            case "unbundle" -> {
                NonBundleBody.Peek peek = new NonBundleBody.Peek(body(r));
                PushResponse p = receiver.unbundle(new UnbundleRequest(peek).headsArg(new String(need(r, "heads"),
                        StandardCharsets.ISO_8859_1)).origin(r.origin()).hooks(r.hooks()).outputToChannel(r.errorChannel())
                        .cancelled(r.cancelled()));
                if (p.kind() == PushResponse.Kind.ERR && r.transport() == WireRequest.Transport.SSH) {
                    // SSH writes the refusal text on the error channel and the result 0 on standard output
                    return WireResponse.of(Kind.PUSH, Served.ascii("0\n")).diagnostic(abortLine(p.bodyBytes()));
                }
                WireResponse resp = fromPush(p);
                if (r.errorChannel() && p.kind() == PushResponse.Kind.PUSH && p.rejected()) {
                    String notBundle = peek.diagnose(); // a body that is not a bundle: the error channel text depends on its shape and replaces the receiver's text
                    if (notBundle != null) {
                        return WireResponse.of(Kind.PUSH, Served.ascii("0\n")).diagnostic(NonBundleBody.bytes(notBundle));
                    }
                }
                return p.hasChannelOutput() ? resp.diagnosticOutput(p::writeChannelOutput) : resp;
            }
            case "putlfile" -> {
                return fromPush(receiver.putlfile(new String(need(r, "sha"), StandardCharsets.ISO_8859_1), body(r), r.bodyLength(), r.hooks(), r.origin()));
            }
            case "batch" -> {
                return batch(r);
            }
            case "getbundle" -> {
                return bundles.getbundle(served(), r);
            }
            case "changegroup" -> {
                return bundles.changegroup(r, served(), need(r, "roots"));
            }
            case "changegroupsubset" -> {
                return bundles.changegroupsubset(r, served(), need(r, "bases"), need(r, "heads"));
            }
            case "stream_out" -> {
                return bundles.streamOut(served(), r);
            }
            case "getlfile" -> {
                return LargefileCommands.get(repo, need(r, "sha"));
            }
            case "get_cached_bundle_inline" -> {
                return CloneBundleCommands.inline(repo, r, need(r, "path"));
            }
            case "listkeys" -> {
                // output of the post listkeys hook goes to the SSH error channel after the response; HTTP does not send it
                java.io.ByteArrayOutputStream tail = new BoundedOutput();
                byte[] body = KeyCommands.listkeys(served(), need(r, "namespace"),
                        io.github.search5.hg4j.internal.write.WriteSupport.runner(repo, r.hooks()).withCancel(r.cancelled()), tail);
                return WireResponse.of(Kind.TEXT, body).trailingDiagnostic(tail::writeTo);
            }
            default -> {
                return WireResponse.of(Kind.TEXT, simple(cmd, r, null));
            }
        }
    }

    /** Returns the request body, or an empty stream when there is none. */
    private static InputStream body(WireRequest r) {
        InputStream b = r.body();
        return b == null ? new ByteArrayInputStream(new byte[0]) : b;
    }

    /** Builds the refusal text for the SSH error channel by prefixing {@code abort: }, as Mercurial 7.2 prints it. */
    private static byte[] abortLine(byte[] text) {
        byte[] prefix = "abort: ".getBytes(StandardCharsets.US_ASCII);
        byte[] all = java.util.Arrays.copyOf(prefix, prefix.length + text.length);
        System.arraycopy(text, 0, all, prefix.length, text.length);
        return all;
    }

    /** Maps a push receiver result to a response; a bundle2 answer is a raw stream, and a small fallback body is kept for the case that building the answer runs out of heap after the write was applied. */
    private static WireResponse fromPush(PushResponse p) throws IOException {
        Kind k = switch (p.kind()) {
            case BUNDLE2 -> Kind.RAWSTREAM;
            case PUSH -> Kind.PUSH;
            case FAIL -> Kind.FAIL;
            case ERR -> Kind.ERR;
            case TEXT -> Kind.TEXT;
        };
        WireResponse resp = WireResponse.of(k, p::writeTo);
        PushResponse.Bytes small = p.fallbackBody();
        return small == null ? resp : resp.fallback(WireResponse.of(k, small::writeTo));
    }

    /**
     * Answers the commands whose answer is a text; {@code batch} uses it for its items too.
     *
     * @param shared the served view shared inside a {@code batch}, or {@code null} to read a fresh one
     * @throws BadRequest for a missing argument or an unknown or non-text command
     * @implNote Without a shared view, {@code branchmap} and {@code heads} are answered from {@link BranchmapMemo}, so an
     *     unchanged repository is not re-read. {@code debugwireargs} echoes the four arguments, writing {@code None} for absent
     *     {@code three} and {@code four} and always a trailing {@code None}. A {@code pushkey} that the receiver reports as failed
     *     becomes a bad request.
     */
    private byte[] simple(String cmd, WireRequest r, Served shared) throws IOException {
        Served s = shared;
        switch (cmd) {
            case "hello" -> {
                return Served.ascii("capabilities: " + capabilities(s != null ? s : served(), r.transport()) + "\n");
            }
            case "capabilities" -> {
                return Served.ascii(capabilities(s != null ? s : served(), r.transport()));
            }
            case "protocaps" -> {
                need(r, "caps");
                return Served.ascii("OK");
            }
            case "debugwireargs" -> {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                out.writeBytes(need(r, "one"));
                out.write(' ');
                out.writeBytes(need(r, "two"));
                for (String n : new String[] {"three", "four"}) {
                    out.write(' ');
                    byte[] v = r.arg(n);
                    out.writeBytes(v != null ? v : Served.ascii("None"));
                }
                out.writeBytes(Served.ascii(" None"));
                return out.toByteArray();
            }
            case "clonebundles_manifest" -> {
                return CloneBundleCommands.manifestText(repo.layout().hgDir());
            }
            case "clonebundles" -> {
                return CloneBundleCommands.oldClonebundles(repo.layout().hgDir());
            }
            case "statlfile" -> {
                return LargefileCommands.stat(repo, need(r, "sha"), SecretObjects.largefiles(repo));
            }
            case "pushkey" -> {
                PushResponse p = receiver.pushkey(new PushkeyRequest(new String(need(r, "namespace"), StandardCharsets.ISO_8859_1),
                        need(r, "key"), new String(need(r, "old"), StandardCharsets.UTF_8), newValue(r))
                        .origin(r.origin()).hooks(r.hooks()).cancelled(r.cancelled())
                        .unknownKeyNote(r.transport() != WireRequest.Transport.SSH));
                if (p.kind() == PushResponse.Kind.FAIL) {
                    throw new BadRequest("pushkey failed");
                }
                return p.bodyBytes();
            }
            default -> { }
        }
        if (s == null && cachedAnswer(cmd)) {
            // an unchanged repository is answered from the memo or the writer's cache without reading the whole state again
            return BranchmapMemo.get(repo, cmd.equals("branchmap") ? "branchmap" : "heads", () -> BranchCache.compute(served().st));
        }
        if (s == null) {
            s = served();
        }
        return switch (cmd) {
            case "heads" -> SearchCommands.heads(s, repo.requirements().contains("largefiles"));
            case "lheads" -> SearchCommands.lheads(s);
            case "branchmap" -> SearchCommands.branchmap(s);
            case "lookup" -> SearchCommands.lookup(s, need(r, "key"));
            case "known" -> SearchCommands.known(s, need(r, "nodes"));
            case "branchmaptns" -> TopicCommands.branchmaptns(s, repo.environment().limits().maxTopicEntries());
            case "tns_heads" -> TopicCommands.tnsHeads(s, r.arg("namespaces"), repo.environment().limits().maxTopicEntries());
            case "between" -> SearchCommands.between(s, need(r, "pairs"));
            case "branches" -> SearchCommands.branches(s, need(r, "nodes"));
            case "listkeys" -> KeyCommands.listkeys(s, need(r, "namespace"),
                    io.github.search5.hg4j.internal.write.WriteSupport.runner(repo, r.hooks()).withCancel(r.cancelled()));
            default -> throw new BadRequest("not a text command");
        };
    }

    /**
     * Returns the {@code new} value of a {@code pushkey}. For the {@code bookmarks} namespace a value that is not 40 hexadecimal
     * characters is resolved to a node first.
     *
     * @throws BadRequest when it cannot be resolved; only {@code tip}, {@code .} and {@code null} are accepted as names, which
     *     matches what was observed with Mercurial 7.2 (where {@code tip} resolves)
     */
    private String newValue(WireRequest r) throws IOException {
        byte[] v = need(r, "new");
        String s = new String(v, StandardCharsets.UTF_8);
        if (!new String(need(r, "namespace"), StandardCharsets.ISO_8859_1).equals("bookmarks") || v.length == 0
                || (v.length == 40 && s.matches("[0-9a-fA-F]{40}"))) {
            return s;
        }
        if (!s.equals("tip") && !s.equals(".") && !s.equals("null")) {
            throw new BadRequest("not a node");
        }
        io.github.search5.hg4j.internal.query.Query q = io.github.search5.hg4j.internal.query.Query.of(served().st, io.github.search5.hg4j.HgScope.VISIBLE);
        try {
            return Served.hex(q.resolve(s).node());
        } catch (io.github.search5.hg4j.internal.query.QueryException e) {
            throw new BadRequest("unknown revision");
        }
    }

    /**
     * Builds the capability advertisement for the transport from the configuration and the repository facts: requirements,
     * whether secret or internal changesets exist, whether obsolescence markers exist, and whether a clone bundle manifest
     * exists.
     */
    private String capabilities(Served s, WireRequest.Transport transport) throws IOException {
        boolean secret = false;
        boolean internal = false;
        for (byte p : s.st.phases()) {
            secret |= p == 2;
            internal |= p == 32 || p == 96;
        }
        boolean obs = false;
        try {
            obs = Files.size(repo.layout().storeDir().resolve("obsstore")) > 0;
        } catch (NoSuchFileException e) {
            // no obsolescence markers
        }
        boolean manifest = Files.isRegularFile(repo.layout().hgDir().resolve("clonebundles.manifest"));
        RepoFacts facts = new RepoFacts(repo.requirements(), secret, obs, internal, manifest);
        return ServerCapabilities.body(repo.config().toConfigSet(), facts,
                transport == WireRequest.Transport.SSH ? ServerCapabilities.Transport.SSH : ServerCapabilities.Transport.HTTP,
                options.push.evolutionExchange, options.push.topicSupport);
    }

    // ---- batch ----

    /** One command of a {@code batch}: its name and arguments. */
    private record Inner(String name, Map<String, byte[]> args) {}

    /**
     * Parses the {@code cmds} of a {@code batch} lazily, item by item.
     *
     * @throws BadRequest for empty input; a malformed item throws when it is reached
     * @implNote The number of items grows with the request size (an 11-byte item gives about three million items in 32 MiB), so
     *     all items are never held as objects at once. Because a malformed item is only reported when it is reached,
     *     {@code batch} walks the whole list once before it runs anything, and the execution pass parses again with the same
     *     parser.
     */
    private static Iterable<Inner> parseBatch(byte[] cmds) {
        if (cmds.length == 0) {
            throw new BadRequest("empty batch");
        }
        return () -> new java.util.Iterator<>() {
            private int start = 0;

            @Override
            public boolean hasNext() {
                return start <= cmds.length;
            }

            @Override
            public Inner next() {
                int end = start;
                while (end < cmds.length && cmds[end] != ';') {
                    end++;
                }
                Inner inner = parseItem(cmds, start, end);
                start = end + 1;
                return inner;
            }
        };
    }

    /**
     * Parses one item {@code name arg=value,arg=value}: the name is separated from the arguments by one space, arguments by
     * commas, names and values from each other by {@code =}, and names and values are unescaped with {@link Escapes}. Leading and
     * trailing commas and empty arguments are skipped wherever they are.
     *
     * @throws BadRequest for an empty item, an item without a space, or an argument without {@code =}
     */
    private static Inner parseItem(byte[] cmds, int start, int end) {
        byte[] item = java.util.Arrays.copyOfRange(cmds, start, end);
        int sp = -1;
        for (int j = 0; j < item.length; j++) {
            if (item[j] == ' ') {
                sp = j;
                break;
            }
        }
        if (item.length == 0 || sp < 0) {
            throw new BadRequest("bad batch item");
        }
        String name = new String(Escapes.unescape(java.util.Arrays.copyOfRange(item, 0, sp)), StandardCharsets.ISO_8859_1);
        byte[] rest = java.util.Arrays.copyOfRange(item, sp + 1, item.length);
        Map<String, byte[]> args = new LinkedHashMap<>();
        int a = 0;
        int b = rest.length;
        while (a < b && rest[a] == ',') {
            a++;
        }
        while (b > a && rest[b - 1] == ',') {
            b--;
        }
        if (a < b) {
            int from = a;
            for (int j = a; j <= b; j++) {
                if (j < b && rest[j] != ',') {
                    continue;
                }
                byte[] arg = java.util.Arrays.copyOfRange(rest, from, j);
                from = j + 1;
                if (arg.length == 0) {
                    continue; // empty arguments are skipped wherever they are (an empty command item fails instead)
                }
                int eq = -1;
                for (int k = 0; k < arg.length; k++) {
                    if (arg[k] == '=') {
                        eq = k;
                        break;
                    }
                }
                if (eq < 0) {
                    throw new BadRequest("argument without =");
                }
                args.put(new String(Escapes.unescape(java.util.Arrays.copyOfRange(arg, 0, eq)), StandardCharsets.ISO_8859_1),
                        Escapes.unescape(java.util.Arrays.copyOfRange(arg, eq + 1, arg.length)));
            }
        }
        return new Inner(name, args);
    }

    /**
     * Runs a {@code batch}: the commands of {@code cmds} one after the other, with the answers escaped and joined by
     * semicolons.
     *
     * @throws BadRequest for a malformed list, a command that may not be used in a batch, a write in read-only mode over HTTP, or
     *     an answer that grows beyond the configured maximum size of a batch answer
     * @implNote The list is checked in two full passes before anything runs (the items are discarded at once so they do not pile
     *     up in the heap): first the shape, then whether each command is allowed, so a malformed item is refused before a
     *     disallowed command. One served view is shared by the read commands. A write ends the sharing, and the secret-object
     *     scan shared by {@code statlfile} items is reset, because a {@code pushkey} can change phases. Inner requests copy
     *     the peer capabilities, origin, hooks and cancellation check of the outer request, but not its error-channel flag or
     *     body length. A {@code pushkey} in a batch therefore stops waiting for the repository lock when the request is
     *     cancelled, and the hooks of a {@code listkeys} in a batch see the cancellation. The error-channel flag and body length are not used by
     *     the commands allowed in a batch.
     */
    private WireResponse batch(WireRequest r) throws IOException {
        byte[] cmds = need(r, "cmds");
        // validate with two full passes before running: shape first, then whether allowed
        for (Inner ignored : parseBatch(cmds)) {
            // only the shape is checked
        }
        for (Inner i : parseBatch(cmds)) {
            if (!BATCHABLE.contains(i.name) || (WireNames.largefilesOnly(i.name) && !largefiles())
                    || WireNames.topicOnly(i.name) && !options.push.topicSupport) {
                throw new BadRequest("command not allowed in batch");
            }
            if (options.push.readOnly && WireNames.requiresPush(i.name) && r.transport() != WireRequest.Transport.SSH) {
                throw new BadRequest("read-only");
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Served shared = null;
        SecretObjects secrets = null; // shared by the statlfile items so that one request scans the secret history only once
        int n = -1;
        for (Inner i : parseBatch(cmds)) {
            n++;
            WireRequest sub = WireRequest.of(i.name, r.transport()).peerCaps(r.peerCaps()).origin(r.origin()).hooks(r.hooks())
                    .cancelled(r.cancelled());
            i.args.forEach(sub::arg);
            boolean write = WireNames.requiresPush(i.name);
            if (shared == null && !write && !cachedAnswer(i.name)) {
                shared = served(); // heads and branchmap can be answered from the cache without reading the state, so they do not trigger this
            }
            // SSH read-only: reads are answered and only the write commands inside are not executed but answered with failure (0)
            byte[] result;
            if (i.name.equals("statlfile")) {
                if (secrets == null) {
                    secrets = SecretObjects.largefiles(repo);
                }
                result = LargefileCommands.stat(repo, need(sub, "sha"), secrets);
            } else {
                result = write && options.push.readOnly ? Served.ascii("0\n") : simple(i.name, sub, write ? null : shared);
            }
            if (write) {
                shared = null;
                secrets = null; // pushkey may change phases
            }
            if (n > 0) {
                out.write(';');
            }
            out.writeBytes(Escapes.escape(result));
            if (out.size() > repo.environment().limits().batchResponseMaxBytes()) {
                throw new BadRequest("batch answer too large");
            }
        }
        return WireResponse.of(Kind.TEXT, out.toByteArray());
    }
}
