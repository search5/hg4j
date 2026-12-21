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
import io.github.search5.hg4j.model.ForkResult;
import java.nio.file.Path;

/**
 * Clones a repository inside the server without a working copy, visible changesets only, with hard links and objects. Obtained
 * with {@code hg.fork()}.
 *
 * <p>The repository of this open handle is the source; the target is {@link #setDestination}. The reference behavior is
 * {@code hg clone -U <source> <target>}. Deleting the folder after a failure is the application's job.
 *
 * @apiNote Target: must not exist or must be an empty directory, otherwise {@code HgRepositoryException(ALREADY_EXISTS)}. After a
 * failure or abort nothing is left in the target (an originally empty directory stays empty). Error text carries only the display
 * name given by the application.
 * @apiNote Visibility: only what is visible in the source is copied. Secret and hidden changesets, manifest and filelog entries
 * that belong only to them, and bookmarks pointing at them appear in no file of the target (secret changesets of the source,
 * pull-request references included, must not reach a fork). If nothing is invisible the store revlogs are hard-linked (copied if
 * the file systems differ or linking fails); otherwise nothing is linked and only visible data is moved. Writing to or rolling
 * back one side never changes the other's bytes.
 * @apiNote Phases and refs: for a publishing source all target changesets become public, otherwise phases are kept. All visible
 * bookmarks are copied except names excluded from exchange. Tags follow through {@code .hgtags}.
 * @apiNote LFS and largefiles: only objects referenced by file revisions of the copied changesets are provided (objects referenced
 * only by invisible changesets or by no changeset are not copied, to avoid leaking content). Objects missing at the source are
 * skipped, the fork succeeds and the result lists them; user caches are never used.
 * @apiNote Not copied: the source's {@code .hg/hgrc} (hooks, permissions, {@code paths}, extensions; the application writes
 * settings with {@link ConfigureCommand}), dirstate, working files, {@code journal} and {@code undo}. A {@code share} source
 * becomes an independent repository.
 * @apiNote Consistency: the target is a single point-in-time state even if pushes hit the source concurrently. If the source has
 * a leftover transaction or rollback marker nothing is created and the call is rejected with {@code ABANDONED}.
 * @apiNote Hooks: the source repository's hooks run ({@code prelock}, {@code preoutgoing}, {@code outgoing}; {@code HG_SOURCE=clone}).
 * If {@code prelock} or {@code preoutgoing} rejects, the fork fails with {@code HOOK} and nothing is left in the target. The
 * target has no hooks.
 * @apiNote Errors: {@code HgRepositoryException} ({@code ALREADY_EXISTS}, {@code ABANDONED}, {@code ROLLBACK_INCOMPLETE},
 * {@code LOCKED}, {@code IO}, {@code CORRUPT}, {@code CONFIG} for an invalid {@code phases.publish} in the source); {@code HgRejectedException(HOOK)}; {@code HgCancelledException}.
 */
public interface ForkCommand extends HgCommand<ForkResult>, CancellableCommand<ForkCommand>, HookedCommand<ForkCommand> {

    /**
     * Sets the target directory (required).
     *
     * @param destination file system path used literally (a {@code #} fragment is not interpreted)
     * @return this command
     */
    ForkCommand setDestination(Path destination);

    /**
     * Sets the display name of the target used in error messages.
     *
     * @param displayName display name, not a path; when unset the message names only the kind
     * @return this command
     */
    ForkCommand setDestinationName(String displayName);

    @Override
    ForkResult call() throws HgRepositoryException, HgRejectedException, HgCancelledException;
}
