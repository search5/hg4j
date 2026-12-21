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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.AnnotatedFile;

/**
 * Reports, for every line of one file, the changeset that last changed (or created) the line. Obtained with
 * {@code hg.annotate()}.
 *
 * <p>The result is a structure ({@link AnnotatedFile}) holding the line text, the origin changeset (node, number, author, date),
 * the origin path and the line number in the origin file. Mercurial's column-formatted output ({@code -n -u -d -c -f -l},
 * {@code -T}) is not produced; callers assemble it from the structure. Example:
 * {@code hg.annotate().setRevision(node).setPath("src/A.java").call()}.
 *
 * <p>Inputs: {@link #setRevision} and {@link #setPath} are required (there is no working copy, so no default revision). The path
 * names one file, not a pattern.
 *
 * @apiNote Defaults: copies are followed ({@link #setFollowCopies}, as in Mercurial), binary files are not treated as text.
 * @apiNote Origin rules match Mercurial 7.2: a line coming from one parent takes that parent's origin; a line present in both
 * parents takes the second parent's origin; a line in neither parent belongs to the changeset itself. Following copies or renames
 * can change the origin path.
 * @apiNote The four whitespace options only affect how lines are compared between changesets; the result text is the original text
 * of the revision. Mercurial's {@code --skip} (experimental) and JGit-style algorithm choices are not offered.
 * @apiNote Limits: file size and line count are bounded by {@code HgLimits.annotateFileMaxBytes} and
 * {@code annotateFileMaxLines} (defaults 32 MiB and 1,250,000 lines, the same as the diff side limits). Exceeding them, or running
 * out of heap, raises {@code HgLimitException(RESOURCE)} (an error, because there is no other file to report an item for). The
 * result stores line text as one byte block and shares one origin object per changeset.
 * @apiNote Cancellation: long histories take time, so the command is a {@link CancellableCommand}; the deadline, the monitor and
 * thread interrupts are checked while walking history and raise {@code HgCancelledException}. The command does not write and
 * takes no lock.
 * @apiNote Errors: {@code HgLookupException} with {@code UNKNOWN} (revision or file missing, deleted file, dangerous path shape),
 * {@code HIDDEN}, {@code AMBIGUOUS} or {@code NOT_A_FILE} (a directory); {@code HgLimitException(RESOURCE)};
 * {@code HgCancelledException}; {@code HgRepositoryException} with {@code CORRUPT} or {@code IO}. Error text does not include
 * path structure.
 */
public interface AnnotateCommand extends HgCommand<AnnotatedFile>, CancellableCommand<AnnotateCommand> {

    /**
     * Sets the revision to annotate (required).
     *
     * @param revision revision selector; wrap user text in {@code new RevisionSelector.Any(text)}
     * @return this command
     */
    AnnotateCommand setRevision(RevisionSelector revision);

    /**
     * Sets the revision to annotate (required).
     *
     * @param revision resolved node
     * @return this command
     */
    AnnotateCommand setRevision(NodeId revision);

    /**
     * Sets the file path (required).
     *
     * @param path repository path with {@code /} separators, used as is; not a pattern
     * @return this command
     */
    AnnotateCommand setPath(String path);

    /**
     * Sets the file path as raw bytes. Use either this or the string form.
     *
     * @param path repository path
     * @return this command
     */
    AnnotateCommand setPath(RepoPath path);

    /**
     * Chooses whether copies and renames are followed.
     *
     * @param follow {@code true} (default) follows them; {@code false} is Mercurial's {@code --no-follow} and stops at the changeset that created the file
     * @return this command
     */
    AnnotateCommand setFollowCopies(boolean follow);

    /**
     * Treats binary files as text (Mercurial {@code -a}).
     *
     * @param text {@code true} to split binary files into lines; default {@code false} (a binary file yields no lines and only {@code isBinary()} is true)
     * @return this command
     */
    AnnotateCommand setTreatAsText(boolean text);

    /**
     * Ignores all whitespace when comparing lines (Mercurial {@code -w}).
     *
     * @param v {@code true} to ignore; default {@code false}
     * @return this command
     */
    AnnotateCommand setIgnoreAllSpace(boolean v);

    /**
     * Ignores changes in the amount of whitespace (Mercurial {@code -b}).
     *
     * @param v {@code true} to ignore; default {@code false}
     * @return this command
     */
    AnnotateCommand setIgnoreSpaceChange(boolean v);

    /**
     * Ignores changes that only add or remove blank lines (Mercurial {@code -B}).
     *
     * @param v flag value
     * @return this command
     * @apiNote Like the other whitespace options it only affects how lines are compared between changesets: an unmatched region
     * that differs only in blank lines is paired up non-blank line by non-blank line.
     */
    AnnotateCommand setIgnoreBlankLines(boolean v);

    /**
     * Ignores whitespace changes at the end of a line (Mercurial {@code -Z}).
     *
     * @param v {@code true} to ignore; default {@code false}
     * @return this command
     */
    AnnotateCommand setIgnoreSpaceAtEol(boolean v);

    @Override
    AnnotatedFile call() throws HgLookupException, HgLimitException, HgCancelledException, HgRepositoryException;
}
