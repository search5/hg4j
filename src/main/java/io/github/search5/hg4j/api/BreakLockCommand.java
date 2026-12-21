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
import io.github.search5.hg4j.model.BreakLockResult;
import io.github.search5.hg4j.model.LockState;

/**
 * Breaks a stale lock, but only if it still matches what an operator observed. Obtained with {@code hg.breakLock()}.
 *
 * <p>Intended for cases such as a container restart, where host or pid namespaces changed and the library cannot recognize a
 * stale lock itself (there is no automatic release). The operator takes a {@link LockState} reported by {@code HealthCommand} and
 * passes it unchanged to {@link #setExpected}.
 *
 * @apiNote If the current lock differs from the expected one (owner changed or lock already gone), nothing is broken and
 * {@code HgRejectedException(CONCURRENT)} is thrown. The library writes no log or event for the call, so the application should record it. Without an
 * expected value {@code HgRejectedException(USAGE)} is thrown. Other error: {@code HgRepositoryException(IO)}.
 */
public interface BreakLockCommand extends HgCommand<BreakLockResult> {

    /**
     * Sets the lock state to break (required).
     *
     * @param expected an entry of {@code RepositoryHealth.locks()}
     * @return this command
     */
    BreakLockCommand setExpected(LockState expected);

    @Override
    BreakLockResult call() throws HgRejectedException, HgRepositoryException;
}
