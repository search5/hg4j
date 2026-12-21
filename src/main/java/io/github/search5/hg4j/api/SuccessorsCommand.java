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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.SuccessorsResult;

/**
 * Looks up what replaced a changeset. Obtained with {@code hg.successors()}.
 *
 * @apiNote The target must be visible in the handle's scope, so a hidden changeset can only be asked about through
 *     {@code hg.includingSecretAndHidden()}; in the default scope a {@code HIDDEN} error already names the final replacement.
 *     The result always has a value: a changeset no marker applies to has {@code fate NONE} and empty lists.
 * @apiNote The final sets and {@code fate} follow the markers to the end, like the text of a {@code HIDDEN} error. They differ
 *     from Mercurial's {@code {obsfate}}, which shows only the nearest replacement.
 * @apiNote <strong>Secret changesets (limit).</strong> A marker that mentions a secret changeset the scope does not show is
 *     never listed and never followed, and it is not counted. In the default scope, a changeset that is itself the precursor
 *     of such a marker is reported as {@code PRUNED} with every list empty. In the middle of a chain such a marker counts as a
 *     prune. The consequence: {@code PRUNED} with an empty {@code markers} list means a secret successor exists (a real prune has
 *     a marker with no successors in {@code markers}). The marker content, node and number are not disclosed. The text of a
 *     {@code HIDDEN} error (which goes through secret changesets) therefore differs from this lookup. The scopes that include
 *     secret changesets follow every marker.
 * @apiNote Limits: {@link #setLimit} and {@code HgLimits.maxSuccessorResults()} bound what is returned; the lookup never
 *     truncates but throws. {@code HgLimits.maxSuccessorVisits()} bounds the nodes visited. A server that lets users trigger
 *     this call should also set {@link #setTimeout} and a low limit.
 * @apiNote Naming: a marker calls the replaced changeset {@code precursor}; the paired command is called {@code predecessors}.
 */
public interface SuccessorsCommand extends HgCommand<SuccessorsResult> {

    /**
     * Sets the target by node.
     *
     * @param revision the target
     * @return this command
     */
    SuccessorsCommand setRevision(NodeId revision);

    /**
     * Sets the target by selector.
     *
     * @param revision the target
     * @return this command
     */
    SuccessorsCommand setRevision(RevisionSelector revision);

    /**
     * Sets the largest number of items the result may hold (markers; markers' successor and parent entries up to ten times;
     * immediate and all; the members of all final sets together). Exceeding it throws, no partial result.
     *
     * @param limit a positive number; the default is {@code HgLimits.maxSuccessorResults()}
     * @return this command
     * @apiNote Unlike {@code LogCommand.setMaxCount}, this does not cut the result off.
     */
    SuccessorsCommand setLimit(int limit);

    /**
     * Sets a deadline for the call.
     *
     * @param timeout positive duration; there is no deadline by default
     * @return this command
     */
    SuccessorsCommand setTimeout(java.time.Duration timeout);

    @Override
    SuccessorsResult call() throws HgLookupException, HgLimitException, HgRepositoryException;
}
