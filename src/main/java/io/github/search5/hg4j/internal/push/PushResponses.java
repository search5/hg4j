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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleException;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.exchange.apply.ApplyResult;
import io.github.search5.hg4j.internal.exchange.apply.PushJob;
import io.github.search5.hg4j.internal.exchange.apply.PushRejection;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Builds push responses: a success carries {@code reply:*} parts and the collected output, a refusal carries a single error
 * part. For bundle1 the body is {@code <result>\n<output>}.
 *
 * @implNote A response never contains server paths, exception class names or stack traces; details of internal failures go to
 *     the server log only. Bodies are produced lazily when they are written, so the hook output (up to 16 MiB per request) is
 *     not copied onto the heap a second time. The bundle writer is closed without closing the transport stream, because an
 *     SSH session continues after the reply.
 */
final class PushResponses {
    private static final System.Logger LOG = System.getLogger("io.github.search5.hg4j.push");

    private PushResponses() {}

    /**
     * Builds the response of an applied push.
     *
     * @param r the apply result
     * @param pj the push job with the replies and the part order
     * @param out the collected hook output
     * @param bundle2 whether the client speaks bundle2
     * @return the response, with a fallback body that omits the hook output
     * @throws IOException if building fails
     * @implNote For bundle2 each part contributes its {@code reply} part followed by its own {@code output} part; output that
     *     belongs to no part follows at the end without {@code in-reply-to}. With {@code outputToChannel} the output is not
     *     put into the bundle but is offered through the response's channel output.
     */
    static PushResponse success(ApplyResult r, PushJob pj, ResponseOutput out, boolean bundle2) throws IOException {
        List<PushResponse.BookmarkMove> moves = new ArrayList<>();
        for (ApplyResult.BookmarkChange m : r.bookmarkMoves()) {
            moves.add(new PushResponse.BookmarkMove(m.name(), m.oldNode(), m.newNode()));
        }
        byte[] notice = truncationNotice(out);
        PushResponse.Bytes outText = o -> {
            io.github.search5.hg4j.internal.query.HeapInjection.point("push.reply");
            out.writeAll(o);
            o.write(notice);
        };
        int outLength = out.size() + notice.length;
        if (!bundle2) {
            byte[] head = (pj.bundle1Result + "\n").getBytes(StandardCharsets.US_ASCII);
            PushResponse.Bytes body = o -> {
                o.write(head);
                outText.writeTo(o);
            };
            return new PushResponse(PushResponse.Kind.PUSH, body, false, r.newNodes(), pj.revealed, moves).fallback(o -> o.write(head));
        }
        // the body is built when it is sent, so the hook output (up to 16 MiB per request) is not copied on the heap again
        List<Long> order = new ArrayList<>(pj.partOrder);
        List<PushJob.Reply> allReplies = new ArrayList<>(pj.replies);
        boolean toChannel = pj.outputToChannel;
        PushResponse.Bytes body = b -> {
            try (Bundle2Writer w = Bundle2Writer.create(keepOpen(b), Bundle2Writer.Compression.NONE)) {
                // per part: its replies, then its output; output outside any part goes last without in-reply-to
                Map<Long, List<ResponseOutput.Range>> segments = toChannel ? new java.util.LinkedHashMap<>() : out.byPart();
                List<PushJob.Reply> replies = new ArrayList<>(allReplies);
                for (Long id : order) {
                    for (var it = replies.iterator(); it.hasNext();) {
                        PushJob.Reply rp = it.next();
                        if (rp.inReplyTo() == id) {
                            writeReply(w, rp);
                            it.remove();
                        }
                    }
                    writeOutput(w, id, out, segments.remove(id), new byte[0]);
                }
                for (PushJob.Reply rp : replies) {
                    writeReply(w, rp);
                }
                writeOutput(w, -1, out, segments.get(-1L), toChannel ? new byte[0] : notice);
                w.finish();
            }
        };
        return new PushResponse(PushResponse.Kind.BUNDLE2, body, false, r.newNodes(), pj.revealed, moves)
                .channelOutput(toChannel ? outLength : 0, outText)
                .fallback(b -> {
                    // reply without hook output: only the per-part results
                    try (Bundle2Writer w = Bundle2Writer.create(keepOpen(b), Bundle2Writer.Compression.NONE)) {
                        for (PushJob.Reply rp : allReplies) {
                            writeReply(w, rp);
                        }
                        w.finish();
                    }
                });
    }

    /** Used when building the full reply failed after the push was applied: answers success without the lists, because an applied push must never be reported as refused. */
    static PushResponse applied(PushJob pj, ResponseOutput out, boolean bundle2) throws IOException {
        LOG.log(System.Logger.Level.WARNING, "the push was applied, but building the full reply failed");
        return success(new ApplyResult(List.of(), List.of(), List.of(), List.of(), 0, false, false, List.of(), List.of()), pj, out,
                bundle2);
    }

    /**
     * Returns the one-line notice to append when the hook output exceeded the 16 MiB limit and was cut, or an empty array.
     * A newline is prepended when the output does not end with one.
     *
     * @implNote Mercurial 7.2 has no such limit, so the notice has no counterpart there.
     */
    static byte[] truncationNotice(ResponseOutput out) {
        if (!out.exceeded()) {
            return new byte[0];
        }
        int last = out.lastByte();
        return ((last >= 0 && last != '\n' ? "\n" : "") + TRUNCATED).getBytes(StandardCharsets.US_ASCII);
    }

    private static final String TRUNCATED = "warning: hook output truncated at 16 MiB\n";

    /** The body is written straight to the transport stream, so closing the bundle writer only flushes: the stream stays open (an SSH session continues). */
    private static java.io.OutputStream keepOpen(java.io.OutputStream out) {
        return new java.io.FilterOutputStream(out) {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                out.flush();
            }
        };
    }

    private static void writeReply(Bundle2Writer w, PushJob.Reply rp) throws IOException {
        String type = rp.mandatory() ? rp.type().toUpperCase(java.util.Locale.ROOT) : rp.type();
        String valueName = rp.type().equals("reply:obsmarkers") ? "new" : "return";
        w.writePart(type, List.of(PartParam.advisory("in-reply-to", String.valueOf(rp.inReplyTo())),
                PartParam.advisory(valueName, String.valueOf(rp.value()))), new byte[0]);
    }

    /** Writes the output of {@code ranges} and {@code suffix} as one {@code output} part; nothing is written when both are empty. */
    private static void writeOutput(Bundle2Writer w, long part, ResponseOutput out,
            @org.jspecify.annotations.Nullable List<ResponseOutput.Range> ranges, byte[] suffix) throws IOException {
        if (ranges == null && suffix.length == 0) {
            return;
        }
        try (java.io.OutputStream o = w.beginPart("output",
                part < 0 ? List.of() : List.of(PartParam.advisory("in-reply-to", String.valueOf(part))))) {
            if (ranges != null) {
                for (ResponseOutput.Range range : ranges) {
                    out.write(o, range);
                }
            }
            o.write(suffix);
        }
    }

    /**
     * Builds the response for a refused or failed push.
     *
     * @param e the cause
     * @param bundle2 whether the client speaks bundle2
     * @param pj the push job
     * @param out the collected hook output
     * @return the response
     * @throws IOException if building fails
     * @implNote Mapping to the error part type: a pushkey conflict is {@code ERROR:PUSHKEY}, or {@code ERROR:ABORT} when the
     *     client sent {@code replycaps} without {@code pushkey} in its {@code error=} list; a push race (also a
     *     {@code CONCURRENT} transaction error) is {@code ERROR:PUSHRACED}; unsupported parts and parameters are
     *     {@code ERROR:UNSUPPORTEDCONTENT}; everything else is {@code ERROR:ABORT}. A plain failure of the request and any
     *     unexpected exception become a generic {@link PushResponse#fail()} without details; the unexpected exception is logged
     *     only. For bundle1 a hook rejection and a truncated or malformed body send only the hook output and no reason text.
     *     The SSH error channel ends with an {@code abort:} line as Mercurial does, and HTTP does not send that line.
     */
    static PushResponse reject(Throwable e, boolean bundle2, PushJob pj, ResponseOutput out) throws IOException {
        String type = "ERROR:ABORT";
        List<PartParam> params = new ArrayList<>();
        String message;
        if (e instanceof PushRejection pr) {
            switch (pr.type()) {
                case FAIL -> {
                    LOG.log(System.Logger.Level.DEBUG, "push request refused: " + pr.getMessage());
                    return PushResponse.fail();
                }
                case PUSHRACED -> {
                    type = "ERROR:PUSHRACED";
                    message = pr.getMessage();
                }
                case PUSHKEY -> {
                    Map<String, String> m = pr.params(); // values are the received bytes written as ISO-8859-1
                    message = null;
                    // replycaps present but no pushkey in its error= list: reply with error:abort
                    if (bundle2 && pj.sawReplycaps && !pj.peerErrorKinds.contains("pushkey")) {
                        params.add(new PartParam(true, ascii("message"), failedUpdate(m)));
                    } else {
                        type = "ERROR:PUSHKEY";
                        params.add(new PartParam(true, ascii("in-reply-to"), raw(m, "in-reply-to")));
                        for (String name : new String[] {"namespace", "key", "new", "old"}) {
                            params.add(new PartParam(false, ascii(name), raw(m, name)));
                        }
                    }
                }
                default -> message = pr.getMessage();
            }
        } else if (e instanceof BundleException be) {
            switch (be.reason()) {
                case UNSUPPORTED_PART -> {
                    type = "ERROR:UNSUPPORTEDCONTENT";
                    params.add(PartParam.mandatory("parttype", be.detail()));
                    message = null;
                }
                case UNSUPPORTED_PARAM -> {
                    type = "ERROR:UNSUPPORTEDCONTENT";
                    String d = be.detail();
                    int sp = d.indexOf(' ');
                    params.add(PartParam.mandatory("params", sp < 0 ? "" : d.substring(sp + 1).replace(',', '\0')));
                    params.add(PartParam.mandatory("parttype", sp < 0 ? d : d.substring(0, sp)));
                    message = null;
                }
                case UNSUPPORTED_SPARAM -> {
                    type = "ERROR:UNSUPPORTEDCONTENT";
                    params.add(PartParam.mandatory("params", be.detail()));
                    message = null;
                }
                default -> message = be.detail().isEmpty() ? "invalid bundle" : be.detail();
            }
        } else if (e instanceof TxnException te) {
            message = te.getMessage();
            if (te.kind() == HgErrorKind.CONCURRENT) {
                type = "ERROR:PUSHRACED";
            }
        } else {
            LOG.log(System.Logger.Level.WARNING, "push request failed", e); // server log only
            return PushResponse.fail(); // internal error: no path or exception name in the response
        }
        if (message != null) {
            params.add(PartParam.mandatory("message", cleanMessage(message)));
        }
        if (!bundle2) {
            // bundle1: a hook rejection and a truncated or malformed body send the output but not the reason text
            boolean silent = e instanceof io.github.search5.hg4j.internal.txn.HookRejection
                    || e instanceof BundleException be && (be.reason() == BundleException.Reason.TRUNCATED
                            || be.reason() == BundleException.Reason.FORMAT);
            byte[] why = silent ? new byte[0]
                    : ((message == null ? "request rejected" : message) + "\n").getBytes(StandardCharsets.UTF_8);
            // built when sent: no second copy of the hook output on the heap
            PushResponse.Bytes text = o -> {
                o.write("0\n".getBytes(StandardCharsets.US_ASCII));
                out.writeAll(o);
                o.write(why);
            };
            // the last line of the SSH error channel is an abort line, as in Mercurial (also for a hook rejection); HTTP does not send it
            return new PushResponse(PushResponse.Kind.PUSH, text, true, List.of(), List.of(), List.of())
                    .channelOutput(("abort: " + (message == null ? "request rejected" : cleanMessage(message)) + "\n").getBytes(StandardCharsets.UTF_8));
        }
        String partType = type;
        List<PartParam> partParams = params;
        List<Long> order = new ArrayList<>(pj.partOrder);
        boolean toChannel = pj.outputToChannel;
        PushResponse.Bytes body = b -> {
            try (Bundle2Writer w = Bundle2Writer.create(keepOpen(b), Bundle2Writer.Compression.NONE)) {
                if (!toChannel) {
                    Map<Long, List<ResponseOutput.Range>> segments = out.byPart();
                    for (Long id : order) {
                        writeOutput(w, id, out, segments.remove(id), new byte[0]);
                    }
                    writeOutput(w, -1, out, segments.get(-1L), new byte[0]);
                }
                w.writePart(partType, partParams, new byte[0]);
                w.finish();
            }
        };
        return new PushResponse(PushResponse.Kind.BUNDLE2, body, true, List.of(), List.of(), List.of())
                .channelOutput(toChannel ? out.size() : 0, out::writeAll);
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] raw(Map<String, String> m, String name) {
        return m.getOrDefault(name, "").getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] failedUpdate(Map<String, String> m) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.writeBytes(ascii("failed to update value for \""));
        b.writeBytes(raw(m, "namespace"));
        b.write('/');
        b.writeBytes(raw(m, "key"));
        b.write('"');
        byte[] all = b.toByteArray();
        if (all.length <= 255) {
            return all;
        }
        int cut = 255;
        while (cut > 0 && (all[cut] & 0xC0) == 0x80) {
            cut--;
        }
        return java.util.Arrays.copyOf(all, cut);
    }

    /**
     * Limits a message to the 255 bytes that a bundle2 parameter value can carry.
     *
     * @implNote The cut is moved back to a character boundary so that the receiver never sees a UTF-8 sequence cut in the middle.
     *     Mercurial 7.2 fails on a hook message over about 250 bytes with a {@code struct.error} on the server and a broken stream (observed); this library cuts the message instead.
     */
    static String cleanMessage(String m) {
        byte[] b = m.getBytes(StandardCharsets.UTF_8);
        if (b.length <= 255) {
            return m;
        }
        int cut = 255;
        while (cut > 0 && (b[cut] & 0xC0) == 0x80) {
            cut--;
        }
        return new String(b, 0, cut, StandardCharsets.UTF_8);
    }
}
