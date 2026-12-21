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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleException;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.exchange.PartPayloads;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Receives the data sent by a remote into a temporary bundle2 file.
 *
 * <p>For a bundle2 answer only the changegroup parts are copied into the new bundle2 file; phase and bookmark parts are
 * collected in memory (within the exchange limits). A headerless changegroup 01 answer from an old server is wrapped into one
 * {@code CHANGEGROUP} part of version 01. Part payloads are streamed and never collected on the heap.
 *
 * @implNote Changegroup payloads are transferred straight from the reader to the writer. Phase heads that arrive before the
 *     first changegroup are kept separately, because they can only refer to nodes the repository already had. Unknown part
 *     kinds are rejected as {@code BAD_BUNDLE}; {@code hgtagsfnodes} and {@code cache:rev-branch-cache} are read and dropped.
 *     Both entry points are single-use and not thread-safe.
 */
final class Intake {
    /** What was received besides the changegroup data. */
    static final class Result {
        final List<PartPayloads.PhaseHead> phaseHeads = new ArrayList<>();
        /** Phase-heads entries that came before the first changegroup part; they can only point at nodes the repository already had (observed Mercurial behavior). */
        final List<PartPayloads.PhaseHead> phaseHeadsEarly = new ArrayList<>();
        /** Remote bookmarks: name to 20-byte node; an empty array marks an entry whose node was invalid. */
        final Map<String, byte[]> bookmarks = new LinkedHashMap<>();
        boolean bookmarksSeen;
        int changegroups;
    }

    private Intake() {}

    /** Receiver of a {@code STREAM2} part; supplied only when the application enabled stream clones. */
    @FunctionalInterface
    interface StreamSink {
        void accept(Part stream2) throws IOException;
    }

    /**
     * Receives a bundle2 answer (HG20) and copies its changegroup parts to {@code w}; a {@code stream2} part is rejected.
     *
     * @param in the answer stream
     * @param w destination of the changegroup parts
     * @param limits limits applied while reading
     * @param watchdog checked between parts for deadline and cancellation
     * @return phase and bookmark data and the number of changegroups received
     * @throws IOException on a read failure, an unexpected part ({@code BAD_BUNDLE}), or a remote error part
     *     ({@code TRANSPORT})
     */
    static Result bundle2(InputStream in, Bundle2Writer w, ExchangeLimits limits, Watchdog watchdog) throws IOException {
        return bundle2(in, w, limits, watchdog, null, line -> { });
    }

    /**
     * Like {@link #bundle2(InputStream, Bundle2Writer, ExchangeLimits, Watchdog)}, but hands a {@code STREAM2} part to
     * {@code sink} when one is given (at most one per answer) and relays {@code output} parts.
     *
     * @param sink receiver of the {@code STREAM2} part, or {@code null} to reject such a part
     * @param output receives the remote's output text, one {@code remote: } line at a time
     * @return phase and bookmark data and the number of changegroups received
     * @throws IOException as for the shorter overload
     */
    static Result bundle2(InputStream in, Bundle2Writer w, ExchangeLimits limits, Watchdog watchdog, @Nullable StreamSink sink,
            Consumer<String> output) throws IOException {
        return bundle2(in, w, limits, watchdog, sink, output, false);
    }

    /**
     * Like the shorter overload; with {@code evolution} an {@code obsmarkers} part is copied to {@code w} so that the applier
     * receives it; otherwise a mandatory one is refused and an advisory one is dropped.
     */
    static Result bundle2(InputStream in, Bundle2Writer w, ExchangeLimits limits, Watchdog watchdog, @Nullable StreamSink sink,
            Consumer<String> output, boolean evolution) throws IOException {
        Result res = new Result();
        boolean sawStream = false;
        try (BundleReader r = BundleReader.open(in, limits)) {
            r.onInterrupt(p -> {
                if (p.kind().equals("error:abort")) {
                    throw remoteAbort(p);
                }
            });
            Part p;
            while ((p = r.nextPart()) != null) {
                watchdog.check();
                switch (p.kind()) {
                    case "changegroup" -> {
                        if (p.param("treemanifest") != null) {
                            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "treemanifest is not supported");
                        }
                        List<PartParam> params = new ArrayList<>(p.params());
                        try (OutputStream o = w.beginPart(p.mandatory() ? "CHANGEGROUP" : "changegroup", params)) {
                            p.payload().transferTo(o);
                        }
                        res.changegroups++;
                    }
                    case "stream2" -> {
                        if (sink == null || sawStream) {
                            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "unexpected bundle part stream2");
                        }
                        sawStream = true;
                        sink.accept(p);
                    }
                    case "phase-heads" -> {
                        List<PartPayloads.PhaseHead> entries = PartPayloads.decodePhases(p.payloadBytes());
                        for (PartPayloads.PhaseHead e : entries) {
                            if (e.phase() < 0 || e.phase() > 2) {
                                throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the remote sent a phase-heads entry with an unknown phase");
                            }
                        }
                        (res.changegroups == 0 ? res.phaseHeadsEarly : res.phaseHeads).addAll(entries);
                    }
                    case "bookmarks" -> {
                        res.bookmarksSeen = true;
                        res.bookmarks.clear();
                        for (PartPayloads.BookmarkEntry e : PartPayloads.decodeBookmarks(p.payloadBytes())) {
                            res.bookmarks.put(name(e.name()), e.node());
                        }
                    }
                    case "listkeys" -> {
                        byte[] ns = p.param("namespace");
                        byte[] body = p.payloadBytes();
                        if (ns != null && new String(ns, StandardCharsets.ISO_8859_1).equals("bookmarks") && !res.bookmarksSeen) {
                            res.bookmarksSeen = true;
                            res.bookmarks.putAll(bookmarksFromKeys(PartPayloads.decodeKeys(body)));
                        }
                    }
                    case "error:abort" -> throw remoteAbort(p);
                    case "error:unsupportedcontent", "error:pushraced", "error:pushkey" ->
                            throw new RemoteException(HgErrorKind.TRANSPORT, "remote error: " + p.kind());
                    case "output" -> relay(p.payload(), output, watchdog);
                    case "hgtagsfnodes", "cache:rev-branch-cache" -> {
                        // read and dropped; the reader skips the remaining payload
                    }
                    case "obsmarkers" -> {
                        if (evolution) {
                            try (OutputStream o = w.beginPart(p.mandatory() ? "OBSMARKERS" : "obsmarkers", new ArrayList<>(p.params()))) {
                                p.payload().transferTo(o);
                            }
                        } else if (p.mandatory()) {
                            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "unexpected bundle part obsmarkers");
                        }
                    }
                    default -> throw new RemoteException(HgErrorKind.BAD_BUNDLE, "unexpected bundle part " + p.kind());
                }
            }
            r.verifyEnd();
        }
        return res;
    }

    private static void relay(InputStream payload, Consumer<String> output, Watchdog watchdog) throws IOException {
        RemoteLines lines = new RemoteLines();
        byte[] buf = new byte[8192];
        for (int n; (n = payload.read(buf)) >= 0;) {
            watchdog.check();
            lines.add(buf, n);
        }
        lines.finish();
        lines.deliver(output);
    }

    private static RemoteException remoteAbort(Part p) {
        byte[] m = p.param("message");
        byte[] hint = p.param("hint");
        return new RemoteException(HgErrorKind.TRANSPORT, "remote error: " + (m == null ? "" : new String(m, StandardCharsets.UTF_8))
                + (hint == null ? "" : " (" + new String(hint, StandardCharsets.UTF_8) + ")"));
    }

    /** Decodes a remote name as UTF-8, or byte by byte (Latin-1) if that fails, so that different names never collapse into one. */
    private static String name(byte[] raw) {
        return io.github.search5.hg4j.internal.common.TextDecoding.decode(raw, StandardCharsets.ISO_8859_1);
    }

    /** Converts listkeys {@code name -> 40 hex digits} entries into a bookmark table; a name with an invalid node maps to an empty array. */
    static Map<String, byte[]> bookmarksFromKeys(List<PartPayloads.Key> keys) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (PartPayloads.Key k : keys) {
            byte[] v = k.value();
            byte[] node = v.length == 40 ? hex(v) : null;
            out.put(name(k.key()), node != null ? node : new byte[0]); // invalid values are skipped later and reported
        }
        return out;
    }

    /** Decodes hexadecimal text; returns {@code null} if it contains a non-hex character. */
    static byte @org.jspecify.annotations.Nullable [] hex(byte[] text) {
        byte[] out = new byte[text.length / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit((char) text[2 * i], 16);
            int lo = Character.digit((char) text[2 * i + 1], 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) (hi << 4 | lo);
        }
        return out;
    }

    /**
     * Wraps a headerless changegroup 01 answer (old servers) into one {@code CHANGEGROUP} part of version 01.
     *
     * @param in the answer stream
     * @param w destination writer
     * @param watchdog checked between chunks
     * @return a result with {@code changegroups == 1}
     * @throws IOException on a read failure, a truncated stream, or a bad chunk length
     * @implNote The chunks of the changelog and manifest groups are copied, then each file group (a length-prefixed name
     *     followed by chunks) until the zero-length terminator.
     */
    static Result changegroup01(InputStream in, Bundle2Writer w, Watchdog watchdog) throws IOException {
        Result res = new Result();
        try (OutputStream out = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "01")))) {
            copyGroup(in, out, watchdog);
            copyGroup(in, out, watchdog);
            while (true) {
                long len = u32(in);
                writeU32(out, len);
                if (len == 0) {
                    break;
                }
                skipCopy(in, out, len - 4);
                copyGroup(in, out, watchdog);
            }
            res.changegroups = 1;
        }
        return res;
    }

    private static void copyGroup(InputStream in, OutputStream out, Watchdog watchdog) throws IOException {
        while (true) {
            watchdog.check();
            long len = u32(in);
            writeU32(out, len);
            if (len == 0) {
                return;
            }
            if (len < 4) {
                throw new BundleException(BundleException.Reason.FORMAT, "bad chunk length");
            }
            skipCopy(in, out, len - 4);
        }
    }

    private static void skipCopy(InputStream in, OutputStream out, long n) throws IOException {
        byte[] buf = new byte[1 << 16];
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) {
                throw new EOFException("the changegroup ended early");
            }
            out.write(buf, 0, r);
            left -= r;
        }
    }

    private static long u32(InputStream in) throws IOException {
        byte[] b = in.readNBytes(4);
        if (b.length < 4) {
            throw new EOFException("the changegroup ended early");
        }
        return ((long) (b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16) | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
    }

    private static void writeU32(OutputStream out, long v) throws IOException {
        out.write((int) (v >>> 24) & 0xff);
        out.write((int) (v >>> 16) & 0xff);
        out.write((int) (v >>> 8) & 0xff);
        out.write((int) v & 0xff);
    }
}
