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

import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.RollbackResult;

/**
 * Undoes the last successful transaction. Obtained with {@code hg.rollback()}. Discouraged, as in Mercurial.
 *
 * <p>Because every server write leaves a correct undo record, one rollback undoes a whole request. Only one step can be undone.
 *
 * @apiNote Crash safety: the undo record is first converted into a leftover transaction and then applied, so a crash in the
 * middle can be finished with {@code recover}. A leftover transaction that already exists is rejected with {@code ABANDONED}.
 * @apiNote Dry run: {@link #setDryRun} only reports what would be undone and changes nothing. The lock and lock hooks run as in
 * Mercurial. The result has the same shape; only {@link RollbackResult#applied()} is {@code false}.
 * @apiNote No undo: if there is nothing to undo, the call is rejected with {@code NOCHANGE} (message
 * {@code no rollback information available}), also in a dry run, after the lock hooks have run.
 * @apiNote Cancellation: the rollback runs to the end even on interrupts, so this is not a {@link CancellableCommand}.
 * @apiNote Errors: {@code HgRepositoryException} ({@code LOCKED}, {@code ABANDONED}, {@code ROLLBACK_INCOMPLETE},
 * {@code IO}); {@code HgRejectedException} with {@code NOCHANGE} (nothing to undo) or {@code USAGE} (the setting
 * {@code ui.rollback} is off; message {@code rollback is disabled because it is unsafe}; rejected before the lock, also in a
 * dry run). {@code ROLLBACK_INCOMPLETE} applies when the interrupted-rollback marker exists.
 */
public interface RollbackCommand extends HgCommand<RollbackResult> {

    /**
     * Selects a preview.
     *
     * @param dryRun {@code true} to report without changing anything; default {@code false}
     * @return this command
     */
    RollbackCommand setDryRun(boolean dryRun);

    /**
     * Rolls back the last transaction.
     *
     * @return what was (or would be) undone
     * @throws HgRepositoryException on lock failure, an abandoned transaction or I/O failure
     * @throws HgRejectedException if there is nothing to undo or rollback is disabled
     */
    @Override
    RollbackResult call() throws HgRepositoryException, HgRejectedException;
}
