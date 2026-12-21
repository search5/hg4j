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

import org.jspecify.annotations.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The answer to a wire command.
 *
 * <p>The transport layer can wrap the answer by looking only at {@link #kind()}. The body is streamed by {@link #writeTo}, so
 * it is sent while it is produced. All checks that decide a refusal or a failure finish before this object is returned, so the
 * kind is final before {@code writeTo} is called. If streaming fails, {@link IOException} is thrown and the bytes written so far
 * cannot be used as a response.
 *
 * @apiNote Must be closed exactly once, whether or not the body was written, to release resources such as the hard links of a
 *     stream clone. {@link #writeTo} may be called only once for a streaming answer.
 */
public final class WireResponse implements AutoCloseable {
    /**
     * The kind of answer: plain text, a bundle stream (compressed or raw), the result of a push, a refusal that shows text to
     * the client ({@code ERR}), a failure without text ({@code FAIL}), or an unknown command.
     */
    public enum Kind { /** Plain text body. */ TEXT, /** A bundle stream, compressed as the transport negotiates. */ STREAM, /** A stream sent as it is, without transport compression. */ RAWSTREAM, /** The result of a push. */ PUSH, /** A refusal whose text is shown to the client. */ ERR, /** A failure without text. */ FAIL, /** An unknown command. */ UNKNOWN }

    /** Producer of a response body. */
    @FunctionalInterface
    public interface Body {
        /**
         * Writes the body.
         *
         * @param out the destination
         * @throws IOException if writing fails
         */
        void writeTo(OutputStream out) throws IOException;
    }

    private static final Body EMPTY = out -> { };

    private final Kind kind;
    private final Body body;
    private AutoCloseable onClose = () -> { };
    private Body diagnostic = EMPTY;
    private Body trailing = EMPTY;
    private boolean errorBundle;
    private @Nullable String failMessage;
    private boolean busy;
    private @Nullable WireResponse fallback;

    private WireResponse(Kind kind, Body body) {
        this.kind = kind;
        this.body = body;
    }

    /**
     * Creates a response of the given kind whose body is written by {@code body}.
     *
     * @param kind the response kind
     * @param body writes the body
     * @return the new response
     */
    public static WireResponse of(Kind kind, Body body) {
        return new WireResponse(kind, body);
    }

    /**
     * Creates a response of the given kind with fixed body bytes.
     *
     * @param kind the response kind
     * @param bytes the body bytes
     * @return the new response
     */
    public static WireResponse of(Kind kind, byte[] bytes) {
        return new WireResponse(kind, out -> out.write(bytes));
    }

    /**
     * Creates a {@code TEXT} response; the text is encoded as ISO-8859-1.
     *
     * @param s the text
     * @return the new response
     */
    public static WireResponse text(String s) {
        return of(Kind.TEXT, s.getBytes(StandardCharsets.ISO_8859_1));
    }

    /**
     * Creates a {@code FAIL} response with an empty body.
     *
     * @return the new response
     */
    public static WireResponse fail() {
        return new WireResponse(Kind.FAIL, EMPTY);
    }

    /**
     * Creates an {@code UNKNOWN} response (unknown command) with an empty body.
     *
     * @return the new response
     */
    public static WireResponse unknown() {
        return new WireResponse(Kind.UNKNOWN, EMPTY);
    }

    /** Sets the text that SSH sends on the error channel, separate from the body on standard output; it shows the client why a request was refused. The text is copied. */
    WireResponse diagnostic(byte[] text) {
        byte[] copy = text.clone();
        this.diagnostic = out -> out.write(copy);
        return this;
    }

    /** Same as {@link #diagnostic(byte[])} but streams the text without copying it, for large hook output. */
    WireResponse diagnosticOutput(Body text) {
        this.diagnostic = text;
        return this;
    }

    /**
     * Sets the text to send on the SSH error channel <b>after</b> the body has been written: the output of post hooks that run
     * while the response is written ({@code listkeys}, {@code outgoing}). HTTP does not send this text.
     */
    WireResponse trailingDiagnostic(Body text) {
        this.trailing = text;
        return this;
    }

    /**
     * Returns the text to send on the error channel after the body, empty if none. Call it only after the body was written.
     *
     * @return the text bytes
     */
    public byte[] trailingDiagnostic() {
        return collect(trailing);
    }

    /**
     * Writes the bytes of {@link #trailingDiagnostic()} to {@code out} without collecting them first.
     *
     * @param out the destination
     * @throws IOException if writing fails
     */
    public void writeTrailingDiagnostic(OutputStream out) throws IOException {
        trailing.writeTo(out);
    }

    /**
     * Returns the text the transport sends on the SSH error channel, empty if none.
     *
     * @return the text bytes
     */
    public byte[] diagnostic() {
        return collect(diagnostic);
    }

    /**
     * Writes the bytes of {@link #diagnostic()} to {@code out} without collecting them first.
     *
     * @param out the destination
     * @throws IOException if writing fails
     */
    public void writeDiagnostic(OutputStream out) throws IOException {
        diagnostic.writeTo(out);
    }

    /** Runs a body into memory. */
    private static byte[] collect(Body b) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            b.writeTo(out);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    /**
     * Marks this {@code FAIL} as a refusal caused by low heap, a clean refusal for lack of resources.
     *
     * @return this response
     * @apiNote HTTP answers it with status 503. SSH reports it with {@code abort: server busy}, the same text as a wait for a
     *     permit that ran out.
     */
    public WireResponse busy() {
        this.busy = true;
        this.failMessage = "server busy";
        return this;
    }

    /**
     * Tells whether this refusal was marked with {@link #busy()}.
     *
     * @return {@code true} if marked busy
     */
    public boolean isBusy() {
        return busy;
    }

    /** Sets the text SSH puts after {@code abort: } when it reports this {@code FAIL}; without it a generic text is used. */
    WireResponse failMessage(String message) {
        this.failMessage = message;
        return this;
    }

    /**
     * Returns the text set by {@link #failMessage(String)}, or {@code null}.
     *
     * @return the text, or {@code null}
     */
    public @Nullable String failMessage() {
        return failMessage;
    }

    /**
     * Marks this {@code STREAM} as a refusal bundle2 that consists of one {@code ERROR:ABORT} part only.
     *
     * @apiNote Over HTTP the compression of such a response is decided without negotiation, as for
     *     {@code get_cached_bundle_inline}: {@code none} when the peer announced bundle2 version 0.2, otherwise zlib of version
     *     0.1. This follows the behavior observed with Mercurial 7.2 for an error raised by a hook.
     */
    WireResponse errorBundle() {
        this.errorBundle = true;
        return this;
    }

    /**
     * Tells whether this is a refusal bundle2, see {@link #errorBundle()}.
     *
     * @return {@code true} for a refusal bundle2
     */
    public boolean isErrorBundle() {
        return errorBundle;
    }

    /** Sets the resource to release when the response was written or is dropped (such as the hard links of a stream clone). */
    WireResponse onClose(AutoCloseable c) {
        this.onClose = c;
        return this;
    }

    /** Sets the small answer to send if building this one runs out of heap after the write was already applied. */
    WireResponse fallback(WireResponse small) {
        this.fallback = small;
        return this;
    }

    /**
     * Returns the small answer to send instead when building this one runs out of heap after the write was already applied, or {@code null}.
     *
     * @return the fallback, or {@code null}
     */
    public @Nullable WireResponse fallback() {
        return fallback;
    }

    /** Releases the resources held by the response. Call once, whether or not the body was written; a failure of the release is ignored. */
    @Override
    public void close() {
        try {
            onClose.close();
        } catch (Exception e) {
            // a failed cleanup does not change the response
        }
    }

    /**
     * Returns the kind of the answer.
     *
     * @return the kind
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Writes the body to {@code out}. Call it only once; a streaming response is not rebuilt.
     *
     * @param out the destination
     * @throws IOException if writing fails; the bytes written so far are not a usable response
     */
    public void writeTo(OutputStream out) throws IOException {
        io.github.search5.hg4j.internal.query.HeapInjection.point("wire.body");
        body.writeTo(out);
        io.github.search5.hg4j.internal.query.HeapInjection.point("wire.body.end");
    }

    /**
     * Returns the length of the body in bytes. The body is written once into a counting sink instead of being collected; this
     * relies on the body producing the same bytes on every call.
     *
     * @return the number of body bytes
     * @throws IOException if the body cannot be produced
     */
    public long length() throws IOException {
        long[] n = {0};
        body.writeTo(new OutputStream() {
            @Override
            public void write(int b) {
                n[0]++;
            }

            @Override
            public void write(byte[] b, int off, int len) {
                n[0] += len;
            }
        });
        return n[0];
    }

    /**
     * Collects the body into memory. Meant for tests and short texts, not for streaming responses.
     *
     * @return the body bytes
     * @throws IOException if the body cannot be produced
     */
    public byte[] toBytes() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeTo(b);
        return b.toByteArray();
    }
}
