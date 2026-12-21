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
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;

/**
 * Tests whether one changeset is an ancestor of another, like Mercurial's {@code A and ::B}.
 *
 * <p>Usage: {@code hg.ancestry().setAncestor(a).setDescendant(b).call()}.
 *
 * @apiNote A changeset is an ancestor of itself, so equal inputs give {@code true}; this includes the null node with itself, but the null node is not counted as an ancestor of any other changeset (as Mercurial's {@code null and ::0} is empty). The check builds a bit set of all ancestors of the descendant
 * (one bit per revision number up to the descendant), so the cost grows linearly with the descendant's revision number. Both inputs are required; the visible range is that of the {@link Hg} handle.
 */
public interface AncestryCommand extends HgCommand<Boolean> {

    /**
     * Sets the candidate ancestor (required).
     *
     * @param ancestor candidate ancestor node
     * @return this command
     */
    AncestryCommand setAncestor(NodeId ancestor);

    /**
     * Sets the candidate descendant (required).
     *
     * @param descendant candidate descendant node
     * @return this command
     */
    AncestryCommand setDescendant(NodeId descendant);

    @Override
    Boolean call() throws HgLookupException, HgRepositoryException;

    /**
     * Sets a deadline for one call, measured from the start of {@code call()}.
     *
     * @param timeout positive duration
     * @return this command
     * @apiNote When the deadline passes, {@code call()} throws {@code HgLookupException(TIMEOUT)} and returns no partial result;
     * an interrupted thread yields {@code CANCELLED}. The default is no deadline (only interrupts are honored). The check runs
     * inside long loops, roughly every 1024 steps, as in {@link StatusCommand#setTimeout}.
     */
    AncestryCommand setTimeout(java.time.Duration timeout);
}
