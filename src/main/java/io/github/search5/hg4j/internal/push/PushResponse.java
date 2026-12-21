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

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The meaning and the bytes of the response to a push request.
 *
 * <p>The transport chooses the response framing with {@link #kind()} and writes the body with {@link #writeTo}. The changes that
 * were applied are read through {@link #newNodes()}, {@link #revealedNodes()} and {@link #bookmarkMoves()}; all of them are
 * empty for a refused or cancelled request.
 *
 * @implNote The body is a {@link Bytes} writer that builds the bytes on every call, so large hook output is streamed and not
 *     held twice. Hook output that is not part of the framed response is offered separately through the channel-output methods.
 */
public final class PushResponse {
    /** The response framing. */
    public enum Kind {
        /** A bundle2 response ({@code HG20}); the body is a raw stream. */
        BUNDLE2,
        /** The bundle1 push reply {@code <result>\n<output>}. */
        PUSH,
        /** A clean failure without content. */
        FAIL,
        /** An error text ({@code err}). */
        ERR,
        /** The text reply of the {@code pushkey} command. */
        TEXT
    }

    /**
     * An applied bookmark move.
     *
     * @param name the bookmark name
     * @param oldNode the node before the move, or {@code null} when the bookmark is new
     * @param newNode the node after the move, or {@code null} when the bookmark was deleted
     */
    public record BookmarkMove(String name, byte[] oldNode, byte[] newNode) {}

    /** Writes a body or an error channel text; every call writes the same bytes. */
    @FunctionalInterface
    public interface Bytes {
        /**
         * Writes the bytes.
         *
         * @param out the destination, which is not closed
         * @throws IOException if writing fails
         */
        void writeTo(OutputStream out) throws IOException;
    }

    private final Kind kind;
    private @org.jspecify.annotations.Nullable Bytes fallback;
    private final Bytes body;
    private final boolean rejected;
    private final List<byte[]> newNodes;
    private final List<byte[]> revealed;
    private final List<BookmarkMove> moves;
    private @Nullable Bytes channelOutput;

    PushResponse(Kind kind, byte[] body, boolean rejected, List<byte[]> newNodes, List<byte[]> revealed, List<BookmarkMove> moves) {
        this(kind, out -> out.write(body), rejected, newNodes, revealed, moves);
    }

    PushResponse(Kind kind, Bytes body, boolean rejected, List<byte[]> newNodes, List<byte[]> revealed, List<BookmarkMove> moves) {
        this.kind = kind;
        this.body = body;
        this.rejected = rejected;
        this.newNodes = newNodes;
        this.revealed = revealed;
        this.moves = moves;
    }

    static PushResponse rejected(Kind kind, byte[] body) {
        return new PushResponse(kind, body, true, List.of(), List.of(), List.of());
    }

    static PushResponse fail() {
        return rejected(Kind.FAIL, new byte[0]);
    }

    static PushResponse text(Kind kind, String text, boolean rejected) {
        return new PushResponse(kind, text.getBytes(StandardCharsets.UTF_8), rejected, List.of(), List.of(), List.of());
    }

    PushResponse channelOutput(byte[] output) {
        this.channelOutput = output.length == 0 ? null : out -> out.write(output);
        return this;
    }

    /** A {@code length} of 0 means there is no error channel text. */
    PushResponse channelOutput(int length, Bytes output) {
        this.channelOutput = length == 0 ? null : output;
        return this;
    }

    /**
     * Returns the hook output that is sent outside the response framing.
     *
     * @return the bytes; empty unless the request used {@code outputToChannel}
     */
    public byte[] channelOutput() {
        Bytes b = channelOutput;
        return b == null ? new byte[0] : collect(b);
    }

    /**
     * Tells whether {@link #channelOutput()} is not empty, without building the bytes.
     *
     * @return true when there is channel output
     */
    public boolean hasChannelOutput() {
        return channelOutput != null;
    }

    /**
     * Writes the bytes of {@link #channelOutput()} without making a copy.
     *
     * @param out the destination, which is not closed
     * @throws IOException if writing fails
     */
    public void writeChannelOutput(OutputStream out) throws IOException {
        Bytes b = channelOutput;
        if (b != null) {
            b.writeTo(out);
        }
    }

    private static byte[] collect(Bytes b) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try {
            b.writeTo(out);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    /**
     * Returns the response framing.
     *
     * @return the kind
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Tells whether the request was refused.
     *
     * @return true when refused; the repository is then unchanged
     */
    public boolean rejected() {
        return rejected;
    }

    /**
     * Writes the response body.
     *
     * @param out the destination, which is not closed
     * @throws IOException if writing fails
     */
    public void writeTo(OutputStream out) throws IOException {
        body.writeTo(out);
    }

    /** Sets a small body to send instead when the full reply of an already applied request cannot be built because the heap is short. */
    PushResponse fallback(Bytes small) {
        this.fallback = small;
        return this;
    }

    /**
     * Returns the small replacement body.
     *
     * @return the writer, or {@code null} when nothing was applied
     */
    public @org.jspecify.annotations.Nullable Bytes fallbackBody() {
        return fallback;
    }

    /**
     * Returns a copy of the response body, which holds all of it on the heap; meant for tests.
     *
     * @return the body bytes
     */
    public byte[] bodyBytes() {
        return collect(body);
    }

    /**
     * Returns the changesets that this request added.
     *
     * @return the nodes in revision order
     */
    public List<byte[]> newNodes() {
        return newNodes;
    }

    /**
     * Returns the existing changesets that this request made visible by moving them out of the secret phase.
     *
     * @return the nodes
     */
    public List<byte[]> revealedNodes() {
        return revealed;
    }

    /**
     * Returns the applied bookmark moves.
     *
     * @return the moves
     */
    public List<BookmarkMove> bookmarkMoves() {
        return moves;
    }
}
