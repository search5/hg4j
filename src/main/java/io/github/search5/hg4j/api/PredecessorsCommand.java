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
import io.github.search5.hg4j.model.PredecessorsResult;

/**
 * Looks up what a changeset replaced. Obtained with {@code hg.predecessors()}.
 *
 * @apiNote Same target rules, limits and secret handling as {@link SuccessorsCommand}: a marker that mentions a secret changeset
 *     the scope does not show is left out and not followed. There is no {@code fate} because a predecessor has none.
 */
public interface PredecessorsCommand extends HgCommand<PredecessorsResult> {

    /**
     * Sets the target by node.
     *
     * @param revision the target
     * @return this command
     */
    PredecessorsCommand setRevision(NodeId revision);

    /**
     * Sets the target by selector.
     *
     * @param revision the target
     * @return this command
     */
    PredecessorsCommand setRevision(RevisionSelector revision);

    /**
     * Sets the largest number of items the result may hold; exceeding it throws, no partial result.
     *
     * @param limit a positive number; the default is {@code HgLimits.maxSuccessorResults()}
     * @return this command
     */
    PredecessorsCommand setLimit(int limit);

    /**
     * Sets a deadline for the call.
     *
     * @param timeout positive duration; there is no deadline by default
     * @return this command
     */
    PredecessorsCommand setTimeout(java.time.Duration timeout);

    @Override
    PredecessorsResult call() throws HgLookupException, HgLimitException, HgRepositoryException;
}
