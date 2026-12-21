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
import io.github.search5.hg4j.model.ClearRollbackMarkerResult;
import io.github.search5.hg4j.model.RollbackMarker;

/**
 * Clears a leftover rollback marker, but only if it still matches what an operator observed. Obtained with
 * {@code hg.clearRollbackMarker()}.
 *
 * <p>Use it after an operator repaired the repository with Mercurial itself and only the marker remains. The library's own
 * {@code recover} and {@code rollback} clear the marker automatically on success. Pass the {@link RollbackMarker} reported by
 * {@code HealthCommand} to {@link #setExpected}.
 *
 * @apiNote If the current marker differs or is absent, nothing changes and {@code HgRejectedException(CONCURRENT)} is thrown. The
 * library writes no log or event for the call, so the application should record it. Without an expected value
 * {@code HgRejectedException(USAGE)} is thrown. Other error:
 * {@code HgRepositoryException(IO)}.
 */
public interface ClearRollbackMarkerCommand extends HgCommand<ClearRollbackMarkerResult> {

    /**
     * Sets the marker to clear (required).
     *
     * @param expected the value of {@code RepositoryHealth.rollbackMarker()}
     * @return this command
     */
    ClearRollbackMarkerCommand setExpected(RollbackMarker expected);

    @Override
    ClearRollbackMarkerResult call() throws HgRejectedException, HgRepositoryException;
}
