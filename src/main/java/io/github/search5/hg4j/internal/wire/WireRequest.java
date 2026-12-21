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

import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.push.PushOrigin;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * The meaning of a wire request, independent of how it was carried: the command name, the arguments (name and byte value; a
 * repeated name keeps the last value), the body stream ({@code unbundle}, {@code putlfile}), the transport kind, the protocol
 * capabilities announced by the peer (for example {@code partial-pull} and {@code comp=...}), where the request came from, and
 * the hooks of the request.
 *
 * <p>The transport layer decodes how arguments were carried and any escaping, and fills them in through the fluent setters.
 *
 * @apiNote Not thread safe; a request belongs to one handling thread.
 */
public final class WireRequest {
    /** The transport kind; it matters only where the capability advertisement and some responses differ. */
    public enum Transport { /** HTTP transport. */ HTTP, /** SSH transport, with an optional error channel. */ SSH }

    private final String command;
    private final Transport transport;
    private final Map<String, byte[]> args = new LinkedHashMap<>();
    private @Nullable InputStream body;
    private long bodyLength = -1;
    private Set<String> peerCaps = Set.of();
    private boolean errorChannel;
    private PushOrigin origin;
    private @Nullable HgHooks hooks;
    private BooleanSupplier cancelled = () -> false;

    private WireRequest(String command, Transport transport) {
        this.command = command;
        this.transport = transport;
        this.origin = new PushOrigin(transport == Transport.SSH ? "ssh" : "http", "", null);
    }

    /**
     * Creates a request for {@code command}; the origin defaults to an anonymous {@code ssh} or {@code http} one.
     *
     * @param command the command name
     * @param transport the transport kind
     * @return the new request
     */
    public static WireRequest of(String command, Transport transport) {
        return new WireRequest(command, transport);
    }

    /**
     * Sets one argument; a later value replaces an earlier one of the same name. The value is copied.
     *
     * @param name the argument name
     * @param value the argument bytes
     * @return this request
     */
    public WireRequest arg(String name, byte[] value) {
        args.put(name, value.clone());
        return this;
    }

    /**
     * Sets one argument from text, stored as ISO-8859-1 bytes.
     *
     * @param name the argument name
     * @param value the argument text
     * @return this request
     */
    public WireRequest arg(String name, String value) {
        return arg(name, value.getBytes(StandardCharsets.ISO_8859_1));
    }

    /**
     * Sets the body stream, or {@code null} for none.
     *
     * @param body the body stream, or {@code null}
     * @return this request
     */
    public WireRequest body(@Nullable InputStream body) {
        this.body = body;
        return this;
    }

    /**
     * Sets the declared body length (the HTTP {@code Content-Length}; {@code -1} when unknown or chunked). The size-limit check uses it before the body is read.
     *
     * @param length the declared length, or {@code -1} when unknown
     * @return this request
     */
    public WireRequest bodyLength(long length) {
        this.bodyLength = length;
        return this;
    }

    /**
     * Sets the protocol capability words the peer announced (the SSH {@code protocaps} command or the HTTP {@code X-HgProto-<N>} headers).
     *
     * @param words the capability words
     * @return this request
     */
    public WireRequest peerCaps(Collection<String> words) {
        this.peerCaps = Set.copyOf(words);
        return this;
    }

    /**
     * Tells whether an SSH error channel exists. If so, hook output and notice lines go there and are not repeated as an
     * {@code output} part of a bundle2 response. HTTP never has one.
     *
     * @param present whether an error channel exists
     * @return this request
     */
    public WireRequest errorChannel(boolean present) {
        this.errorChannel = present;
        return this;
    }

    /**
     * Returns whether an error channel exists.
     *
     * @return whether an error channel exists
     */
    public boolean errorChannel() {
        return errorChannel;
    }

    /**
     * Sets where the request came from, for hooks and logs.
     *
     * @param origin where the request came from
     * @return this request
     */
    public WireRequest origin(PushOrigin origin) {
        this.origin = origin;
        return this;
    }

    /**
     * Sets the hooks that apply to this request, or {@code null} for none.
     *
     * @param hooks the hooks, or {@code null}
     * @return this request
     */
    public WireRequest hooks(@Nullable HgHooks hooks) {
        this.hooks = hooks;
        return this;
    }

    /**
     * Sets the cancellation check that a write request polls while it waits for the repository lock; when it turns true the wait
     * stops and the request is refused. The transport layer defines it: whether the request-handling thread was interrupted (a
     * container or the application interrupting the request thread is the cancellation signal). The default is never cancelled.
     *
     * @param cancelled the check, true when the request is cancelled
     * @return this request
     */
    public WireRequest cancelled(BooleanSupplier cancelled) {
        this.cancelled = cancelled;
        return this;
    }

    /**
     * Returns the cancellation check.
     *
     * @return the check
     */
    public BooleanSupplier cancelled() {
        return cancelled;
    }

    /**
     * Returns the command name.
     *
     * @return the command name
     */
    public String command() {
        return command;
    }

    /**
     * Returns the transport kind.
     *
     * @return the transport kind
     */
    public Transport transport() {
        return transport;
    }

    /**
     * Returns the live argument map in the order the arguments were set; callers must not modify it.
     *
     * @return the argument map
     */
    public Map<String, byte[]> args() {
        return args;
    }

    /**
     * Returns the value of an argument, or {@code null} when it was not sent.
     *
     * @param name the argument name
     * @return the value, or {@code null}
     */
    public @Nullable byte[] arg(String name) {
        return args.get(name);
    }

    /**
     * Returns the body stream, or {@code null} when the request has none.
     *
     * @return the body stream, or {@code null}
     */
    public @Nullable InputStream body() {
        return body;
    }

    /**
     * Returns the declared body length, or {@code -1} when unknown.
     *
     * @return the declared length, or {@code -1}
     */
    public long bodyLength() {
        return bodyLength;
    }

    /**
     * Returns the capability words announced by the peer.
     *
     * @return the capability words
     */
    public Set<String> peerCaps() {
        return peerCaps;
    }

    /**
     * Returns where the request came from.
     *
     * @return the origin
     */
    public PushOrigin origin() {
        return origin;
    }

    /**
     * Returns the hooks of the request, or {@code null}.
     *
     * @return the hooks, or {@code null}
     */
    public @Nullable HgHooks hooks() {
        return hooks;
    }
}
