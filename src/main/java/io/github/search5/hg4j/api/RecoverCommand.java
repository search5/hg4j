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

import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.RecoverResult;

/**
 * Rolls back a leftover transaction ({@code journal}). Obtained with {@code hg.recover()}.
 *
 * <p>The library never rolls back a leftover transaction automatically: writes are rejected with {@code ABANDONED}, and an
 * operator looks at the state with {@code HealthCommand} and then calls this command. It takes the repository lock. If there is no
 * leftover transaction, nothing is done ({@link RecoverResult#recovered()} is {@code false}) and an interrupted-rollback marker is
 * left alone. Otherwise the transaction is rolled back, and on success the interrupted-rollback marker is removed too. The command
 * takes no input.
 *
 * @apiNote Cancellation: the rollback always runs to the end, even on failures and thread interrupts, so this is not a
 * {@link CancellableCommand}.
 * @apiNote Errors: {@code HgRepositoryException} with {@code LOCKED} (lock wait exceeded), {@code CORRUPT} (a {@code journal}
 * that cannot be rolled back; the repository stays unchanged or keeps the {@code journal}), {@code ROLLBACK_INCOMPLETE} (the
 * rollback could not be completed) or {@code IO}.
 */
public interface RecoverCommand extends HgCommand<RecoverResult> {

    /**
     * Recovers the repository.
     *
     * @return what was done
     * @throws HgRepositoryException on lock failure, corruption, an incomplete rollback or I/O failure
     */
    @Override
    RecoverResult call() throws HgRepositoryException;
}
