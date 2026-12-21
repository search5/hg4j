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
import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.CommitResult;
import io.github.search5.hg4j.spi.ContentFilters;
import io.github.search5.hg4j.write.FileChange;

/**
 * Creates a changeset without a working copy. Obtained with {@code hg.commit()}.
 *
 * <p>User, message, parent and file changes are required; the rest comes from the shared inputs of
 * {@link ParentedWriteCommand} and the options below.
 * <ul>
 *   <li>Required: {@code setUser}, {@code setMessage}, a parent ({@code setParent}, or the target of {@code setBookmark}) and
 *       {@code addChange} (with no changes the call fails with {@code NOCHANGE} unless {@code setAllowEmpty} is set).</li>
 *   <li>Optional: expected parent, bookmark and expected target, {@code setBranch}, {@code setClose}, {@code setAllowEmpty},
 *       {@code setForceBranch}, {@code addExtra}, {@code setPhase}, {@code setContentFilters}, {@code setDate}.</li>
 * </ul>
 * Kotlin example: {@code hg.commit().setParent(ParentSpec.Bookmark("main")).setBookmark("main", BookmarkExpectation.At(seen))
 * .addChange(FileChange.Put("a.txt", FileContent { ... }, null)).setUser(user).setMessage("m").call()}.
 *
 * @apiNote Resource use: file content is a {@code FileContent} stream supplier and is never loaded whole into heap; processing is
 * linear in the number of files (tens of thousands are fine). LFS and largefile targets are decided by the library from
 * {@code .hglfs} in the resulting manifest, settings and path patterns, and only when the {@code lfs} or {@code largefiles}
 * extension is enabled or its requirement is present. With an {@code .hglfs} file in the resulting tree only its rules
 * apply; otherwise a file becomes an LFS object when {@code lfs.track} (default {@code none()}) matches or its size exceeds
 * {@code lfs.threshold} (a byte size such as {@code 10MB}; 0 means no size rule). A new largefile is a file that matches
 * {@code largefiles.patterns} or is at least {@code largefiles.minsize} MiB (default 10; 0 disables the size rule). A
 * malformed setting fails the commit with {@code CONFIG}. The user caches are not written by a commit: the LFS cache is
 * used only if {@code experimental.lfs.disableusercache=false} (folder {@code lfs.usercache}, else
 * {@code $XDG_CACHE_HOME/lfs}, else {@code ~/.cache/lfs}), and the largefiles cache only if {@code largefiles.usercache}
 * names an absolute path (a leading {@code ~} is expanded). Files larger than 2147483646 bytes (just under 2 GiB; except LFS or largefile targets)
 * raise {@code HgLimitException(TOO_BIG)}.
 * @apiNote Result: {@code CommitResult} (node, whether the commit already existed, moved bookmark). If a commit with the same input
 * exists, no revision is added, the call succeeds with that node, and hooks normally run as for a commit.
 * @apiNote Errors (none changes the repository; precedence: parent resolution, concurrency, the rest): {@code HgLookupException}
 * ({@code UNKNOWN}, {@code HIDDEN}, {@code LFS_MISSING}, {@code CENSORED}); {@code HgRejectedException} ({@code CONCURRENT},
 * {@code BOOKMARK}, {@code MISSING}, {@code CONFLICT}, {@code PATH}, {@code SYMLINK}, {@code MESSAGE}, {@code USER},
 * {@code DATE}, {@code EXTRA}, {@code BRANCH}, {@code CLOSEHEAD}, {@code NOCHANGE}, {@code HOOK}, {@code FILTER},
 * {@code USAGE}); {@code HgRepositoryException} ({@code CONFIG}: bad settings or an unparsable shape, condition or syntax in
 * {@code .hglfs}; {@code LOCKED}, {@code ABANDONED}, {@code ROLLBACK_INCOMPLETE}, {@code IO}); {@code HgLimitException}
 * ({@code TOO_BIG}; {@code RESOURCE}: a content filter pattern exceeds its limit); {@code HgCancelledException} (also honored while
 * hashing, compressing or storing a large file).
 */
public interface CommitCommand extends HgCommand<CommitResult>, ParentedWriteCommand<CommitCommand> {

    /**
     * Adds one file change; order has no meaning.
     *
     * @param change the change
     * @return this command
     */
    CommitCommand addChange(FileChange change);

    /**
     * Sets the named branch.
     *
     * @param branch branch name; surrounding whitespace is trimmed
     * @return this command
     * @apiNote Default is the parent's branch ({@code default} for the first commit). An empty name, {@code tip}, {@code null},
     * {@code .}, an integer (optionally signed) or a name containing {@code :}, a line break or NUL fails with {@code BRANCH};
     * surrounding whitespace is trimmed first. An existing branch name different from the
     * parent's branch also fails with {@code BRANCH} unless {@link #setForceBranch} is set.
     */
    CommitCommand setBranch(BranchName branch);

    /**
     * Makes this a commit that closes the branch (extra {@code close=1}).
     *
     * @param close {@code true} to close
     * @return this command
     * @apiNote The parent must be a head of that branch, otherwise {@code CLOSEHEAD}.
     */
    CommitCommand setClose(boolean close);

    /**
     * Allows a commit without file changes.
     *
     * @param allow {@code true} to allow; default {@code false}; equals the setting {@code ui.allowemptycommit=true}
     * @return this command
     */
    CommitCommand setAllowEmpty(boolean allow);

    /**
     * Allows switching to another existing branch name (Mercurial {@code branch -f}).
     *
     * @param force {@code true} to allow; default {@code false}
     * @return this command
     */
    CommitCommand setForceBranch(boolean force);

    /**
     * Adds an application extra entry.
     *
     * @apiNote The entry is checked when the command runs. The call fails with {@code EXTRA} and changes nothing if the key is
     *     empty, is {@code branch} or {@code close} (dedicated inputs exist), or contains {@code :}, a NUL byte or a newline, or if
     *     the value contains a NUL byte. Mercurial 7.2 accepts some of these but reads them back as a different entry; this
     *     library refuses them. Changesets that arrive by push or pull are stored as they are and are not checked this way.
     *
     * @param key extra key; keys are sorted and encoded
     * @param value the value bytes; must not contain a NUL byte
     * @return this command
     */
    CommitCommand addExtra(String key, byte[] value);

    /**
     * Sets content filters.
     *
     * @param filters filters, or {@code null} (default) to store received bytes unchanged
     * @return this command
     * @apiNote Called on the calling thread, once per matching rule for each file, while the commit holds the repository's
     * locks (they are held for the whole request).
     */
    CommitCommand setContentFilters(@Nullable ContentFilters filters);

    @Override
    CommitResult call() throws HgRepositoryException, HgLookupException, HgRejectedException, HgLimitException,
            HgCancelledException;
}
