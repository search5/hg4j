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

import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.RebuildFncacheResult;

/**
 * Rebuilds the {@code fncache} from the history. Obtained with {@code hg.rebuildFncache()}.
 *
 * <p>Call it when verify warns about files missing from the fncache; a stream clone does not send a file whose line is missing.
 * The targets are the filelogs of files named in the history (changelog and manifest). Missing lines are added, and lines whose
 * file does not exist and blank lines are removed.
 *
 * @apiNote Locking and transaction: if anything must change, the command takes the repository lock and writes in one
 * transaction that leaves an undo record; if nothing must change, nothing is written. If the repository has no {@code fncache}
 * requirement, nothing is done.
 * @apiNote Differences from Mercurial: a leftover transaction or an interrupted rollback is rejected with {@code ABANDONED}
 * (a deliberate difference).
 * @apiNote Cancellation and hooks: the command can run long, so it is a {@link CancellableCommand}; cancelling changes nothing.
 * Lock hooks and, only when something changes, transaction hooks are supplied through {@link HookedCommand} (operation kind
 * {@code OperationKind.REBUILD_FNCACHE}).
 * @apiNote Resources: heap use is proportional to the number of files.
 * @apiNote Errors: {@code HgRepositoryException} ({@code LOCKED}, {@code ABANDONED}, {@code ROLLBACK_INCOMPLETE},
 * {@code CORRUPT}, {@code IO}), {@code HgRejectedException} ({@code HOOK}), {@code HgCancelledException}.
 */
public interface RebuildFncacheCommand
        extends HgCommand<RebuildFncacheResult>, CancellableCommand<RebuildFncacheCommand>,
                HookedCommand<RebuildFncacheCommand> {

    /**
     * Rebuilds the fncache.
     *
     * @return the number of lines added and removed
     * @throws HgRepositoryException on lock failure, an abandoned transaction, corruption or I/O failure
     * @throws HgRejectedException if a hook rejects the transaction
     * @throws HgCancelledException on cancellation or timeout
     */
    @Override
    RebuildFncacheResult call() throws HgRepositoryException, HgRejectedException, HgCancelledException;
}
