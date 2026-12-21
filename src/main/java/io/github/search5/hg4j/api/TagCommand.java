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

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.TagResult;
import java.util.List;

/**
 * Creates, moves or removes tags with one commit, including private tags. Obtained with {@code hg.tag()}.
 *
 * <p>Like {@code hg tag}, the result is one commit that appends lines to the parent's {@code .hgtags}. Parent, concurrency,
 * user, time, message and phase inputs come from {@link ParentedWriteCommand}. If the message is {@code null}, the default is
 * {@code Added tag <names> for changeset <first 12 digits of the target>}, or {@code Removed tag <names>} when removing; the
 * names are joined with {@code ", "}. Required input: {@code setNames} (one or more, ordered), {@code setUser} and a parent
 * ({@code setParent}, or else the target of {@code setBookmark}). Optional: {@code setTarget} (target of create and move;
 * default the parent), {@code setRemove}, {@code setForce} and the common inputs.
 *
 * @apiNote Names: only leading and trailing ASCII whitespace of the six usual kinds is trimmed. An empty name, {@code tip},
 * {@code .}, {@code null}, a decimal integer, a name containing {@code :}, a line break or NUL, a duplicate name in the list, an
 * empty list, or a name whose {@code .hgtags} line would exceed {@code HgLimits.hgtagsLineMaxBytes} (default 1 MiB) is rejected
 * with {@code TAGNAME}. With several names, all succeed or all are rejected.
 * @apiNote Phase and private tags: there are two separate inputs. {@code setPhase} is the phase of the <b>new tag commit</b>; if
 * the target is more hidden than that commit's phase (the more hidden of the requested phase and the parent's phase), the call
 * is rejected with {@code SECRET}. {@code hg.includingSecret()} is the <b>read scope</b>: it adds secret changesets to the
 * computation of current tag values, head checks, and parent and target lookup. A private tag is created with
 * {@code hg.includingSecret().tag().setNames(...).setTarget(secretNode).setPhase(SECRET)}, and removed with
 * {@code ...setRemove(true).setPhase(SECRET)}: a commit that removes a private value must be secret, otherwise it is rejected with
 * {@code SECRET}. Without the scope, only public values are removed. The application decides who may call
 * {@code includingSecret()}.
 * @apiNote Checks: create and move without force fail with {@code TAGEXISTS} if a current value exists; remove needs every name
 * to exist as a global tag, otherwise {@code TAGMISSING}; a parent that is not an open head of its branch fails with
 * {@code TAGHEAD} unless forced (also when removing); a symlink {@code .hgtags} in the parent gives {@code SYMLINK}, a folder gives {@code CONFLICT},
 * and a null-node target gives {@code NULL}. Local tags cannot be created. A tag commit and a signing commit are not combined in
 * one transaction. {@code .hgtags} is processed as a stream; lines longer than the limit above are discarded unread.
 * @apiNote Errors: those of {@code CommitCommand} plus the tag kinds above; the repository is unchanged on all of them. The
 * {@code pretag} and {@code tag} hooks run once per name.
 */
public interface TagCommand extends HgCommand<TagResult>, ParentedWriteCommand<TagCommand> {

    /**
     * Sets the tag names (required).
     *
     * @param names one or more names; the input order is the line order of {@code .hgtags} and the order in the default
     *        message
     * @return this command
     */
    TagCommand setNames(List<String> names);

    /**
     * Sets the target of create and move.
     *
     * @apiNote The null node gives {@code NULL} (also for the first tag of an empty repository); an unknown target gives
     * {@code UNKNOWN}, a hidden one {@code HIDDEN}, and a secret one {@code UNKNOWN} on a default handle.
     *
     * @param target target changeset, or {@code null} (default) for the parent
     * @return this command
     */
    TagCommand setTarget(@Nullable NodeId target);

    /**
     * Selects removal. The target is not used when removing.
     *
     * @param remove {@code true} to remove; default {@code false}
     * @return this command
     */
    TagCommand setRemove(boolean remove);

    /**
     * Allows moving an existing tag, and committing on a parent that is not an open head of its branch (also when removing).
     * It does not relax the {@code TAGMISSING} check of removal.
     *
     * @param force {@code true} to allow; default {@code false}
     * @return this command
     */
    TagCommand setForce(boolean force);

    /**
     * Writes the tag commit.
     *
     * @return the commit node, the tags changed and moved bookmarks
     * @throws HgRepositoryException on repository errors
     * @throws HgLookupException if the parent or target is unknown or hidden
     * @throws HgRejectedException if the input is rejected
     * @throws HgCancelledException on cancellation or timeout
     */
    @Override
    TagResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgCancelledException;
}
