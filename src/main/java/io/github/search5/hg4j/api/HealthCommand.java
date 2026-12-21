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
import io.github.search5.hg4j.model.RepositoryHealth;

/**
 * Reports locks, leftover transactions and rollback markers. Obtained with {@code hg.health()}; it takes no input.
 *
 * <p>Lets an operator see what a container restart left behind without knowing file paths. The result can be passed unchanged to
 * {@code BreakLockCommand.setExpected(lockState)} or {@code ClearRollbackMarkerCommand.setExpected(marker)} so that they act only
 * when the state still matches.
 *
 * @apiNote Read-only: nothing is written to the repository, stale locks are not broken, no marker is left and no lock is taken.
 * @apiNote Error: {@code HgRepositoryException(IO)} when the timestamp of the rollback marker cannot be read; an unreadable
 * {@code journal.desc} only leaves the interrupted-transaction name empty.
 */
public interface HealthCommand extends HgCommand<RepositoryHealth> {

    @Override
    RepositoryHealth call() throws HgRepositoryException;
}
