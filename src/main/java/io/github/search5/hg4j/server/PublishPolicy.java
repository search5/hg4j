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

/**
 * Decides, once per request, whether a push that makes draft changesets public may be applied.
 *
 * <p>Called only when the request changes at least one changeset from draft to public on a server that does not publish by
 * itself (through a {@code phase-heads} part or {@code pushkey phases}; changesets that arrive in the same request count). It is
 * not called for other pushes, nor on a publishing server. It is called whether or not
 * {@link HgServerPolicy#rejectPublishCreatingHeads()} is on, but not when that built-in check has already refused the request.
 * The order of judgements is: {@link ObsMarkerPolicy}, the built-in check, this policy, then the hooks. A refusal cancels the
 * whole request and the repository is unchanged.
 *
 * @apiNote Implementations must be thread safe: the server calls them on the thread of each request. The default policy allows
 *     everything.
 */
@FunctionalInterface
public interface PublishPolicy {
    /**
     * Judges one publishing request.
     *
     * <p>Called after the changesets and phases of the request are applied inside the transaction and before it closes, so
     * {@code context} shows them.
     *
     * @param summary what the request publishes; {@link PublishSummary#branches()} is not empty
     * @param context the request
     * @return the decision
     */
    Decision checkPublish(PublishSummary summary, RequestContext context);

    /**
     * Returns the policy that allows every request.
     *
     * @return the allowing policy
     */
    static PublishPolicy allowAll() {
        return (summary, ctx) -> Decision.allow();
    }
}
