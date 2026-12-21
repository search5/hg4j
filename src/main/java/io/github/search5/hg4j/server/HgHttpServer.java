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

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.spi.ReadOnlyResolver;
import io.github.search5.hg4j.spi.RemoteUserResolver;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * Servlet that serves wire commands, push receiving, stream clone, inline clone bundles, and the LFS batch API
 * and objects over HTTP.
 *
 * <p>It can be placed in a servlet container, or, as a filter would, the caller can invoke
 * {@code service(request, response)} directly; it also works on an object whose {@code init} was never called.
 * {@code jakarta.servlet} is a compile-only dependency that the calling side supplies.
 *
 * <p>Request processing runs through these steps; the first one that applies ends the request:
 * <ol>
 *   <li>repository address ({@link Builder#basePath}) does not match: {@code 404};</li>
 *   <li>ambiguous or malformed {@code cmd} (duplicate or percent-encoded), a {@code cmd} on an LFS path, or a missing
 *       {@code cmd} on a wire address: {@code 400};</li>
 *   <li>method not allowed for the kind of address (wire: {@code GET}, {@code HEAD}, {@code POST}; LFS batch: {@code POST};
 *       LFS object: {@code GET}, {@code PUT}): {@code 405};</li>
 *   <li>LFS address while LFS is not served: {@code 404};</li>
 *   <li>web permissions on and read denied: {@code 401};</li>
 *   <li>unknown command: {@code 400};</li>
 *   <li>no read permit within the wait (any request except a plain write; see the concurrency note below): {@code 503};</li>
 *   <li>for a write request: read-only {@code 403}, not {@code POST} ({@code PUT} for an LFS object) {@code 405}, TLS required
 *       {@code 403}, <b>anonymous while anonymous push is not allowed {@code 401}</b>, no write permission {@code 401},
 *       and {@code 403} for a configuration that would authorize a write inside {@code batch} as a read
 *       without any permission check; then, if no write or upload permit is obtained within the wait: {@code 503};</li>
 *   <li>for a read request: no read permission {@code 401};</li>
 *   <li>command execution.</li>
 * </ol>
 *
 * <p>Push receiving: one {@code unbundle} request is one transaction named {@code serve}. The body is first
 * received completely into a temporary file and only then is the repository lock taken, so a slow upload does
 * not block other pushes. Parts are processed in the order received, and if any part is rejected everything
 * before it is rolled back. On a publishing server every phase becomes public; on a non-publishing server new
 * changesets become draft (an exception: a secret changeset the client proved stays draft). Bookmarks go through
 * the same decision callback and hooks in the {@code bookmarks} and {@code pushkey} parts and in the
 * {@code pushkey} command.
 *
 * <p>LFS: the batch endpoint is {@code <repository>/.git/info/lfs/objects/batch} (a read request), and objects are
 * {@code <repository>/.hg/lfs/objects/<oid>} ({@code GET} is a read, {@code PUT} a write request; chunked
 * bodies are accepted). Whether LFS is served is set by {@link Builder#lfsServing}.
 *
 * @apiNote Lifecycle and threads: creating a server per request is cheap. After {@link Builder#build()}, several
 *     threads may call {@code service} and {@code isWriteRequest} concurrently (when installed as a servlet there is
 *     one object). The server does <b>not use the given {@code Hg} for request processing</b>; it opens the same
 *     repository anew for each request. The caller keeps the given {@code Hg} open as long as the server is used,
 *     and the server never closes it. A handle whose scope includes secret or hidden changesets is rejected
 *     with {@code IllegalArgumentException}, because the wire only exposes the served (visible) scope.
 * @apiNote Authentication is not done by the server (the container or the application does it): the server does
 *     not interpret {@code Authorization}, does not send {@code WWW-Authenticate}, and uses no {@code HttpSession}
 *     or cookie. The query string is parsed from the raw text and {@code getParameter*} is never called.
 * @apiNote Responses never contain server file paths, exception names or stack traces. An exception during request
 *     handling is turned into a status and is not thrown to the container; only an {@code IOException} from a broken
 *     response connection can be thrown. <b>If the reply of a committed write cannot be sent, the call still ends
 *     normally</b>, because yona runs its after-push processing after {@code service} returns.
 * @apiNote A large {@code getbundle} argument arrives as many {@code X-HgArg-N} headers, so the container's request
 *     header limit must be raised.
 * @apiNote Hooks and exclusion: the environment's bookmark exclusion predicate ({@code HgEnvironment.bookmarkExclusion},
 *     the same for HTTP and SSH) makes a name absent in read responses and forbids creating, moving or deleting it
 *     in writes. If the predicate throws, the request fails and nothing is written. A pre hook that rejects cancels the
 *     whole request and its reason text reaches the client as it is. A post hook receives the node list of the new
 *     changesets and the moved bookmarks after the transaction is closed, and is not run for a cancelled request.
 *     A rejection reply is an error part such as {@code error:abort} without server paths or exception names.
 * @apiNote Limits: sizes and lengths of write requests are bounded by the environment's {@code HgLimits}
 *     ({@code pushBodyMaxBytes}, {@code inflatedMaxBytes}, {@code revisionMaxBytes}, the part length fields and
 *     {@code requestArgumentMaxBytes}). For LFS, {@code lfsBatchBodyMaxBytes} bounds the batch body and
 *     {@code uploadObjectMaxBytes} bounds a {@code PUT} (when exceeded the body is not read and the answer is 413).
 * @apiNote Concurrency: inside the environment's {@code maxConcurrentRequests}, anonymous requests (no remote user,
 *     or an empty one) may use {@code maxConcurrentAnonymousRequests}. If a permit is not obtained within
 *     {@code requestGateWait}, the answer is {@code 503} with {@code Retry-After: 1}, which corresponds to
 *     the kind {@code BUSY} (no exception is raised). Writes are counted apart: apply requests by
 *     {@code maxConcurrentWriteRequests}, object uploads by {@code maxConcurrentUploadRequests}; these permits
 *     are taken after authorization, before the body is read, and before the repository lock. Memory per admitted
 *     request has an upper bound, so total memory is bounded in proportion to the number of permits.
 * @apiNote The links in an LFS batch answer are built from the scheme of the request and its {@code Host} header (as
 *     Mercurial does; {@code X-Forwarded-*} headers are not read). Checking that the host is an allowed one is the task of the
 *     application (a proxy, the container or a filter).
 * @apiNote Files the application placed in the repository (pull bundles, inline bundles of {@code bundle-cache},
 *     the text of the manifest) are sent as they are without inspection, so do not place files that contain secret
 *     or hidden changesets. Malformed lines of the pull bundle manifest, and lines that point outside {@code .hg},
 *     are skipped and reported as an {@code HgEvent} warning.
 */
public abstract class HgHttpServer extends HttpServlet {

    private static final long serialVersionUID = 1L;

    HgHttpServer() {}

    /**
     * Creates a server configuration builder.
     *
     * @param repository the repository to serve; keep it open while the server is used (the server never closes it)
     * @param policy the request policy (hooks, read-only)
     * @return a new builder
     */
    public static Builder builder(Hg repository, HgServerPolicy policy) {
        return new HgHttpServerImpl.BuilderImpl(repository, policy);
    }

    /**
     * Tells whether this request is a write request that changes the repository.
     *
     * <p>{@code pushkey}, {@code unbundle} and {@code putlfile} give {@code true}. For {@code batch} the answer
     * uses <b>the same interpretation as execution</b>: {@code true} if any write command is inside, if
     * {@code cmds} cannot be interpreted, or if an argument exceeds the limit. An ambiguous request, and a method
     * other than {@code GET} on an LFS object path, also give {@code true}. LFS batch and object {@code GET}, read
     * commands and unknown commands give {@code false}.
     *
     * @apiNote It does not change the repository and does not depend on settings (read-only, permissions), but it
     *     applies {@code basePath}. If a {@code batch} body argument has to be read, what was read is kept in a
     *     <b>request attribute</b> that {@code service} of the same {@code request} (also of another server
     *     object) reuses. The bodies of {@code unbundle} and similar are not read. Calling it before {@code service},
     *     or several times, gives the same {@code service} result. yona authorizes with this and
     *     {@link Builder#readOnlyResolver}; looking only at {@code WireCommands.requiresPush} would miss writes
     *     hidden in {@code batch}.
     * @param request the request
     * @return {@code true} if the request changes the repository
     * @throws IOException if reading the request body fails
     */
    public abstract boolean isWriteRequest(HttpServletRequest request) throws IOException;

    /**
     * Handles one request, following the steps and response rules described for the class.
     *
     * @apiNote Unlike the container's {@code service}, it is {@code public} and does not throw
     *     {@code ServletException}. Apart from an {@code IOException} of a broken response, nothing is thrown.
     * @param request the request
     * @param response the response
     * @throws IOException if the response connection broke and no write was committed
     */
    @Override
    public abstract void service(HttpServletRequest request, HttpServletResponse response) throws IOException;

    /**
     * Builder for {@link HgHttpServer}. After {@link #build()} the server object does not change.
     */
    public interface Builder {
        /**
         * Sets the remote user decision. A {@code null} or empty result means anonymous. It is called at most once
         * per request. The value is used for web permissions, for {@code HG_URL=remote:http:<address>:<user or
         * empty>} of hooks, and for the anonymous share of request permits.
         *
         * @apiNote If not set, the request's {@code getRemoteUser()} is used, so when the container does no
         *     authentication even a normal push gets {@code 401}.
         * @param resolver the decision callback
         * @return this builder
         */
        Builder remoteUser(RemoteUserResolver<HttpServletRequest> resolver);

        /**
         * Sets the read-only decision for one request. It is called at most once per request, before writing.
         * When it returns {@code true}, a write request gets {@code 403}, and a {@code batch} containing any write is
         * refused as a whole with nothing executed. Read requests are not affected.
         *
         * @apiNote If the callback throws, the request fails with {@code 500} and nothing is written.
         * @param resolver the decision callback
         * @return this builder
         */
        Builder readOnlyResolver(ReadOnlyResolver<HttpServletRequest> resolver);

        /**
         * Sets the leading part of the repository address (together with the servlet mapping).
         *
         * @param path the path prefix; the default is the whole request path
         * @return this builder
         */
        Builder basePath(String path);

        /**
         * Sets whether LFS is served.
         *
         * @param serving the mode; the default is {@link LfsServing#FOLLOW_CONFIG}
         * @return this builder
         */
        Builder lfsServing(LfsServing serving);

        /**
         * Sets whether web permissions ({@code web.allow-read}, {@code allow-pull}, {@code allow-push},
         * {@code deny-push}, {@code push_ssl}) are applied.
         *
         * @apiNote The default is <b>{@code true}</b>, which matches Mercurial and is stricter in places. yona
         *     authorizes in the application, so it passes {@code false}.
         * @param enforce {@code true} to apply them
         * @return this builder
         */
        Builder enforceWebPermissions(boolean enforce);

        /**
         * Allows anonymous writes.
         *
         * @apiNote The default is {@code false}: an anonymous write gets {@code 401}. It does not matter for a
         *     request whose user decision is not anonymous.
         * @param allow {@code true} to allow anonymous push
         * @return this builder
         */
        Builder allowAnonymousPush(boolean allow);

        /**
         * Decides whether writes inside {@code batch} are allowed when web permission checks are off
         * ({@code enforceWebPermissions(false)}) and there is no read-only decision.
         *
         * @apiNote The default is {@code false}: a server that leaves authorization to the application refuses
         *     with {@code 403} a write inside a request that was authorized as a read.
         * @param allow {@code true} to allow them
         * @return this builder
         */
        Builder allowBatchedWrites(boolean allow);

        /**
         * Finishes the configuration and creates the server.
         *
         * @return the server object
         */
        HgHttpServer build();
    }
}
