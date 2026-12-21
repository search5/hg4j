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
package io.github.search5.hg4j.server;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.api.Hg;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Server object that does over SSH (stdio) the same work as {@link HgHttpServer}.
 *
 * <p>A front end (the SSH server) interprets {@code hg -R <path> serve --stdio}, authenticates, and calls
 * {@link #handle} once per connection. The object sends nothing first (no banner), reads command lines and
 * answers. A command line must match a known name exactly, and arguments are taken by name in any order.
 * A blank line or end of input ends the session and {@code handle} returns. An unknown command is answered with
 * {@code 0\n} and the session continues. {@code unbundle} and {@code putlfile} are two-step requests. The
 * repository is opened anew for each request.
 *
 * @apiNote Lifecycle and threads are the same as for the HTTP server: creating one per request is cheap, and after
 *     the configuration is finished several threads may call {@code handle} concurrently. The server does not use
 *     the given {@code Hg} directly; it opens the same repository anew for each request and never closes the given one. A
 *     handle that includes secret or hidden changesets is rejected with {@code IllegalArgumentException}.
 * @apiNote {@code in}, {@code out} and {@code err} are not closed; {@code out} and {@code err} are flushed before
 *     {@code handle} returns. Nothing outside the framing is written to standard output.
 * @apiNote Limits: the sum of arguments is {@code HgLimits.requestArgumentMaxBytes}, the number of name/value pairs
 *     in the {@code *} (extra arguments) entry is limited by {@code sshArgumentCountMax}, and lengths must be plain decimal numbers.
 * @apiNote Failure handling: a failure that prevents any reply ({@code fail}: an unreadable argument,
 *     {@code getbundle} given an unknown node, a lock failure, a write refused because of a remaining transaction or
 *     a half-rolled-back marker, a hook failure, a limit violation, a read failure in the middle of a streamed
 *     reply) <b>sends no reply and ends the session</b>, and writes {@code abort: <text without internal
 *     information>} when an error channel exists. {@code handle} still <b>returns normally</b>: it throws
 *     {@code IOException} only for an I/O error of the streams themselves (and not even for a stream error after
 *     a write was already committed on this connection), so yona's after-push processing is not skipped. A
 *     repository that cannot be opened (an unknown requirement and so on) fails earlier, in {@code Hg.open}.
 * @apiNote Read-only: if the policy's {@code readOnly} or the {@code readOnly} argument of {@code handle} is true,
 *     {@code unbundle} and {@code putlfile} answer {@code 23\nrepository is read-only} before the {@code heads}
 *     check, {@code pushkey} answers {@code 2\n0\n}, and {@code batch} answers read commands while a
 *     {@code pushkey} inside it answers {@code 0\n}. No hook is called, the repository is unchanged and the
 *     session continues. HTTP refuses a whole batch that contains writes with {@code 403}; this is an intentional
 *     transport difference.
 * @apiNote Hooks and output: hooks come from the policy's {@code HgHooks} and from configuration. With an error
 *     channel ({@code err}), the output of shell hooks, notice lines and {@code pushkey-abort:} lines are written
 *     there (also for a bundle2 push, and no duplicate {@code output} part is put in the reply bundle). Without it
 *     ({@code null}), a bundle2 push uses an {@code output} part, and if there is no place to put it, the log.
 *     A failing write to the error channel does not stop processing. The {@code HG_URL} of hooks is
 *     {@code remote:ssh:<remoteAddress up to its first space, or empty>}. The reason text of a push rejected by a hook reaches the client.
 *     The environment's bookmark exclusion predicate applies as in HTTP.
 * @apiNote Concurrency: the same environment counters as HTTP are used. A connection can stay open for a long time,
 *     so a permit is held not for the connection but <b>while one command runs</b>. Reads count against
 *     {@code maxConcurrentRequests}, applying writes ({@code unbundle}, {@code pushkey}, and a {@code batch} that contains
 *     a write) against {@code maxConcurrentWriteRequests}, and {@code putlfile} against
 *     {@code maxConcurrentUploadRequests}. A write command refused because of read-only mode is answered before any permit
 *     is taken. There is no user decision and the front end already authenticated, so requests are not counted in
 *     the anonymous share and only the overall limit of the pool applies (a choice of this implementation, not fixed by
 *     Mercurial). If a permit is not obtained within {@code requestGateWait}, no reply is sent, the session ends and
 *     {@code abort: server busy} is written to the error channel.
 * @apiNote Files the application placed in the repository (pull bundles, inline bundles of {@code bundle-cache},
 *     manifest text) are sent as they are, so do not place files that contain secret or hidden changesets.
 */
public abstract class HgSshServer {

    HgSshServer() {}

    /**
     * Creates a server configuration builder.
     *
     * @param repository the repository to serve; keep it open while the server is used (the server never closes it)
     * @param policy the request policy (hooks, read-only)
     * @return a new builder
     */
    public static Builder builder(Hg repository, HgServerPolicy policy) {
        return new HgSshServerImpl.BuilderImpl(repository, policy);
    }

    /**
     * Handles one connection and returns when the streams end.
     *
     * @param in the stream sent by the client; not closed
     * @param out the stream to the client; not closed, but flushed
     * @param err the error channel, or {@code null} if there is none
     * @param readOnly {@code true} to make this connection read-only (combined with the policy: read-only if
     *     either is true)
     * @throws IOException for an I/O error of the streams themselves; a failure the server decided ({@code fail}) is
     *     not thrown
     */
    public abstract void handle(InputStream in, OutputStream out, @Nullable OutputStream err, boolean readOnly) throws IOException;

    /**
     * Shows a client the reason for refusing a connection, without a repository.
     *
     * <p>It answers the greeting commands ({@code hello}, {@code between}) with a length line and the
     * advertisement, and when it reads <b>any other command line</b> it sends the reason, flushes and returns
     * (see the note below for where the reason goes). If the input ends before a command,
     * nothing more is sent. The repository is not touched. {@code in}, {@code out} and {@code err} are not closed.
     * The argument limits and the line limit are respected; they are the defaults of
     * {@code HgLimits.builder().build()}, not the limits of an environment.
     *
     * @apiNote Line breaks ({@code \r}, {@code \n}) in {@code message} are replaced with spaces; an empty message
     *     becomes {@code connection rejected}; a message that reads as an integer gets {@code abort: } in front.
     *     If {@code err} exists, the reason ({@code <message>\n}) is written <b>only</b> there (the client shows it as
     *     {@code remote: <message>}) and {@code out} receives just an empty line; if {@code err} is {@code null}, the
     *     reason goes to {@code out} as one line without {@code text} framing.
     * @param in the stream sent by the client
     * @param out the stream to the client
     * @param err the error channel, or {@code null}
     * @param message the reason, shown to the user as it is; it must not contain server paths
     * @throws IOException for an I/O error of the streams themselves
     */
    public static void reject(InputStream in, OutputStream out, @Nullable OutputStream err, String message)
            throws IOException {
        io.github.search5.hg4j.internal.ssh.SshSession.reject(in, out, err, message);
    }

    /**
     * Builder for {@link HgSshServer}. After {@link #build()} the server object does not change.
     */
    public interface Builder {
        /**
         * Sets the remote address text used in the {@code HG_URL} of hooks.
         *
         * @param address the address text; the default is empty
         * @return this builder
         */
        Builder remoteAddress(String address);

        /**
         * Sets whether LFS is served.
         *
         * @apiNote Over SSH no objects are served, so this only turns the check for missing objects on push on or
         *     off. It lets the same application setting be given to both transports.
         * @param serving the mode; the default is {@link LfsServing#FOLLOW_CONFIG}
         * @return this builder
         */
        Builder lfsServing(LfsServing serving);

        /**
         * Finishes the configuration and creates the server.
         *
         * @return the server object
         */
        HgSshServer build();
    }
}
