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
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.PhaseResult;
import java.util.Collection;

/**
 * Raises or lowers the local phase of changesets. Obtained with {@code hg.phase()}.
 *
 * <p>This is a write command: it takes only the store lock (not the working-directory lock; only the {@code prelock} hook runs, not {@code prewlock}) and runs one transaction (named {@code phase}) that changes only
 * {@code phaseroots}. Hooks such as {@code pretxnclose-phase} are supplied with {@code setHooks}. It is separate from the
 * {@code setPhase} input of commit and tag, which sets the phase of a new commit, and from phase changes brought in by exchange
 * (pull, unbundle, push).
 *
 * @apiNote Moves: there are two kinds, for a target set T and new phase p. Lowering: every changeset in T and its ancestors
 * whose phase is higher than p is set to p; this always works. Raising: every changeset in T and its descendants whose phase is
 * lower than p is set to p; this happens only with {@link #setForce}{@code (true)}. Without force, targets that would have to be
 * raised count as "not moved" and stay unchanged (the lowering of the others still happens). Unmoved targets are not an
 * exception; see {@link PhaseResult}.
 * @apiNote Scope: targets are resolved in the scope of the handle. A secret target needs a handle from
 * {@code hg.includingSecret()}; naming the node does not count as including secret changesets. A hidden target is always rejected,
 * with no option to allow it; if one of several targets is hidden, all are rejected and nothing changes. A visible obsolete
 * changeset can be moved.
 * @apiNote Errors: {@code HgLookupException(UNKNOWN | HIDDEN)}; {@code HgRejectedException} with {@code NULL} (the null node
 * as target: {@code cannot change null revision phase}), {@code EMPTY} (no targets) or {@code HOOK};
 * {@code HgRepositoryException(LOCKED | ABANDONED | ROLLBACK_INCOMPLETE | IO)}; {@code HgCancelledException}. After every
 * rejection {@code phaseroots} is byte-for-byte unchanged.
 */
public interface PhaseCommand
        extends HgCommand<PhaseResult>, CancellableCommand<PhaseCommand>, HookedCommand<PhaseCommand> {

    /**
     * Sets the target changesets (required).
     *
     * @param revisions one or more nodes
     * @return this command
     */
    PhaseCommand setRevisions(Collection<NodeId> revisions);

    /**
     * Sets the new phase (required).
     *
     * @param phase {@code PUBLIC}, {@code DRAFT} or {@code SECRET}
     * @return this command
     */
    PhaseCommand setPhase(Phase phase);

    /**
     * Allows raising phases.
     *
     * @param force {@code true} to also raise targets and their descendants; default {@code false}
     * @return this command
     */
    PhaseCommand setForce(boolean force);

    /**
     * Moves the phases.
     *
     * @return the changesets that changed and those that could not be moved
     * @throws HgLookupException if a target is unknown or hidden
     * @throws HgRejectedException if the target set is empty or contains the null node, or a hook rejects
     * @throws HgRepositoryException on lock failure, an abandoned transaction or I/O failure
     * @throws HgCancelledException on cancellation or timeout
     */
    @Override
    PhaseResult call() throws HgLookupException, HgRejectedException, HgRepositoryException, HgCancelledException;
}
