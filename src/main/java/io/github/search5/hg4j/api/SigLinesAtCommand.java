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

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.SigLine;

/**
 * Reads the lines of the {@code .hgsigs} file as visible at one revision. Obtained with {@code hg.sigLinesAt()}.
 *
 * <p>Unlike {@link SignaturesCommand}, which reads the heads of the {@code .hgsigs} filelog, this reads the one {@code .hgsigs}
 * content found in the manifest of the given revision (read like {@link CatCommand}) and splits it into lines. A caller can use it
 * to find the signature of an ancestor commit in the {@code .hgsigs} of a descendant of the signed commit. Lines are returned
 * through a streaming {@link HgCursor}. The command writes nothing and takes no lock.
 *
 * @apiNote No verification: signatures are not judged and no time or key list is accepted. Whether the node exists in the
 * repository or is hidden is not checked either; the application passes each entry's {@code signingText} and {@code signature}
 * to its own verifier. A malformed line only marks its own entry through {@code state}; the remaining lines are read normally.
 * If the revision has no {@code .hgsigs}, the result is empty; if the file is censored, it is a single entry with state
 * {@code CENSORED}.
 * @apiNote Errors: {@code HgLookupException} with {@code UNKNOWN} (naming a secret revision on a default handle is the same as
 * a missing one), {@code HIDDEN} or {@code LFS_MISSING} (a missing stored object, as for cat), and
 * {@code HgRepositoryException} with {@code IO} or {@code CORRUPT}.
 */
public interface SigLinesAtCommand extends HgCommand<HgCursor<SigLine>> {

    /**
     * Sets the revision to read (required).
     *
     * @param revision revision selector
     * @return this command
     */
    SigLinesAtCommand setRevision(RevisionSelector revision);

    /**
     * Reads the lines.
     *
     * @return the lines of {@code .hgsigs} at the revision, streamed
     * @throws HgLookupException if the revision cannot be resolved or a stored object is missing
     * @throws HgRepositoryException on corruption or I/O failure
     */
    @Override
    HgCursor<SigLine> call() throws HgLookupException, HgRepositoryException;
}
