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

import io.github.search5.hg4j.hooks.HgHooks;

/**
 * <b>Request policy</b> shared by the server objects (HTTP and SSH). It is given once when a server object is
 * created and does not change afterwards.
 *
 * <p>Things that depend on the request itself (a user decision with a request type that differs per transport,
 * the read-only decision) live on the server object. Concepts that exist only in HTTP (anonymous push, web
 * permissions, writes inside batch) are options of {@code HgHttpServer}.
 *
 * @apiNote Immutable and thread safe.
 * @apiNote Hooks are a policy of the request: {@link #hooks()} is merged with the environment's hooks, and on the
 *     same name the request's hook wins. At the same hook point shell hooks run first and must all succeed, then
 *     Java hooks run, on the thread that handles the request. Post hooks run even if the response cannot be sent
 *     (the connection dropped).
 */
public abstract class HgServerPolicy {

    HgServerPolicy() {}

    /**
     * Returns the default policy: no hooks, not read-only.
     *
     * @return the default policy
     */
    public static HgServerPolicy defaults() {
        return HgServerPolicyImpl.DEFAULTS;
    }

    /**
     * Returns a builder starting from the default policy.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new HgServerPolicyImpl.BuilderImpl();
    }

    /**
     * Returns the hooks to add for these requests.
     *
     * @return the hooks; an empty {@code HgHooks} if none
     */
    public abstract HgHooks hooks();

    /**
     * Tells whether the server is read-only.
     *
     * <p>When {@code true}, every request that would change the repository (also phase only, marker only, and
     * stream) is refused before it is applied.
     *
     * @apiNote HTTP answers {@code 403} with the body {@code 0\nrepository is read-only\n}. SSH answers reads
     *     and fails only writes; this is an intentional transport difference, since SSH has no status line. No
     *     hook is called and the repository is not changed. To set it per SSH connection, use the {@code readOnly}
     *     argument of {@code HgSshServer.handle} (read-only if either is true).
     * @return the setting; default {@code false}
     */
    public abstract boolean readOnly();

    /**
     * Tells whether obsolescence markers are exchanged (evolution exchange).
     *
     * <p>When on, the server advertises {@code obsmarkers} support, stores the markers that pushes carry, and sends the markers
     * that concern the changesets a client pulls. When off (the default) markers are read and hide changesets as before, but
     * are never exchanged.
     *
     * <p><b>Warning:</b> a user who may push may hide another user's draft changesets with a marker, and the server does not check who wrote a marker.
     * On a server that allows anonymous push (HTTP {@code allowAnonymousPush}) switching this on lets anonymous users hide every draft
     * changeset. Refuse such requests with {@link Builder#obsMarkerPolicy(ObsMarkerPolicy)} or switch anonymous push off.
     *
     * @return {@code true} if markers are exchanged; default {@code false}
     */
    public abstract boolean evolutionExchange();

    /**
     * Tells whether the topic list commands of the {@code topic} extension are offered.
     *
     * <p>When on, {@code capabilities} adds {@code topics}, {@code topics-namespaces}, {@code ext-topics-tns-heads} and
     * {@code ext-topics-publish=none|all}, the wire commands {@code branchmaptns} and {@code tns_heads} answer, and
     * {@code check:updated-heads} accepts a head of any topic group. A client of that extension can then push a new topic head
     * without {@code -f}. Independent of {@link #evolutionExchange()}. The sum of heads and lines of one answer is limited by
     * {@code HgLimits.maxTopicEntries}. The same applies over HTTP and over SSH ({@code HgHttpServer} and {@code HgSshServer}). When off,
     * the commands are unknown commands on both transports (over SSH they get the answer {@code 0\n}).
     *
     * @return {@code true} if topic support is on; default {@code false}
     */
    public abstract boolean topicSupport();

    /**
     * Tells whether a push that makes draft changesets public is refused when it raises the number of heads without a topic on
     * a branch.
     *
     * <p>Only a server that does not publish by itself is checked, whatever the client is and whether it sent {@code -f}. The
     * request is refused with {@code push creates new heads on branch '<branch>': <12 hex digits> ...} and nothing changes.
     * Independent of {@link #topicSupport()}. Mercurial itself has no such check.
     *
     * @return {@code true} if the check is on; default {@code false}
     */
    public abstract boolean rejectPublishCreatingHeads();

    /**
     * Returns the callback that judges every request that publishes changesets.
     *
     * @return the policy; by default one that allows everything
     */
    public abstract PublishPolicy publishPolicy();

    /**
     * Returns the callback that judges the new markers of every request.
     *
     * @return the policy; by default one that allows everything
     */
    public abstract ObsMarkerPolicy obsMarkerPolicy();

    /**
     * Builder for {@link HgServerPolicy}.
     */
    public interface Builder {
        /**
         * Sets the hooks of the request.
         *
         * @param hooks the hooks
         * @return this builder
         */
        Builder hooks(HgHooks hooks);

        /**
         * Sets read-only mode; see {@link HgServerPolicy#readOnly()}.
         *
         * @param readOnly {@code true} for read-only
         * @return this builder
         */
        Builder readOnly(boolean readOnly);

        /**
         * Sets the value returned by {@link HgServerPolicy#evolutionExchange()}.
         *
         * @param enabled {@code true} to exchange obsolescence markers
         * @return this builder
         */
        Builder evolutionExchange(boolean enabled);

        /**
         * Sets the value returned by {@link HgServerPolicy#topicSupport()}.
         *
         * @param enabled {@code true} to offer the topic list commands
         * @return this builder
         */
        Builder topicSupport(boolean enabled);

        /**
         * Sets the value returned by {@link HgServerPolicy#rejectPublishCreatingHeads()}.
         *
         * @param enabled {@code true} to refuse publishing pushes that raise the number of heads
         * @return this builder
         */
        Builder rejectPublishCreatingHeads(boolean enabled);

        /**
         * Sets the value returned by {@link HgServerPolicy#publishPolicy()}.
         *
         * @param policy the callback; not {@code null}
         * @return this builder
         */
        Builder publishPolicy(PublishPolicy policy);

        /**
         * Sets the value returned by {@link HgServerPolicy#obsMarkerPolicy()}.
         *
         * @param policy the callback; not {@code null}
         * @return this builder
         */
        Builder obsMarkerPolicy(ObsMarkerPolicy policy);

        /**
         * Creates the policy.
         *
         * @return a new immutable policy
         */
        HgServerPolicy build();
    }
}
