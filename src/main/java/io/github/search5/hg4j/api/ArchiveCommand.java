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
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.ArchiveResult;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.io.OutputStream;
import java.nio.file.Path;

/**
 * Streams the files of a revision into a zip, a tar variant or a directory. Obtained with {@code hg.archive()}.
 *
 * <p>Example: {@code hg.archive().setRevision(node).setDestination(Path.of("out.tar.gz")).call()}.
 *
 * <p>Destination (exactly one, required): {@link #setDestination} (a file, or a directory for the {@code files} format; format and
 * prefix can be derived from the name) or {@link #setOutput} (a caller stream; it has no name, so the format must be given and no
 * default prefix exists). Members are written one by one, in the order {@code .hg_archival.txt} first, then by path bytes.
 *
 * @apiNote No temporary file is used; members are streamed. LFS and largefile entries are archived as their real content.
 * {@code [decode]} filters and {@code eol} conversion are not applied (by design, no filters).
 * @apiNote Prefix: set with {@link #setPrefix}. For a destination file the default is the file name without the format suffix
 * ({@code a.zip} gives {@code a/}); {@code "."} means no prefix. {@code %%}, {@code %H}, {@code %h}, {@code %R} and {@code %r} are
 * expanded in the prefix and destination name; {@code %b}, {@code %m} and unknown directives are errors. A prefix of {@code ..} or
 * an absolute path is rejected. The metadata file {@code .hg_archival.txt} (repo, node, branch, tag or latesttag lines) can be
 * removed with {@link #setMeta}; the setting {@code ui.archivemeta} is honored too.
 * @apiNote Patterns: {@link #addInclude} and {@link #addExclude} take file patterns; objects of excluded files need not be
 * present. If pattern evaluation exceeds its step limit the whole request fails with {@code HgLimitException(RESOURCE)}
 * (only the file name is reported, never content).
 * @apiNote Pattern limits: pattern files ({@code listfile:}, {@code include:} and similar) are read only if they are regular
 * files under the repository, with at most 1 MiB per file, nesting depth 16, 1000 files and 100000 patterns per request. A
 * regular expression may have at most 65536 characters, nesting 256 and 10^8 matching steps. A {@code set:} expression may
 * nest 1000 deep, and {@code grep} reads files over 32 MiB in overlapping 32 MiB windows (a single match longer than 1 MiB may
 * be missed). Exceeding a limit raises kind {@code RESOURCE}.
 * @apiNote Failure handling: a failed call removes a partially written destination file. A caller stream cannot be cleaned, so the
 * trailer (zip central directory, tar end marker, compression end) is not written and the output does not look like a valid
 * archive. A dangerous path, a file/directory conflict or a file below a symlink among the entries fails the call without leaving
 * anything. The caller stream is never closed.
 * @apiNote Errors: {@code HgLookupException} with {@code UNKNOWN}, {@code HIDDEN}, {@code LFS_MISSING} (carries the full list of
 * missing objects) or {@code CENSORED}; {@code HgRejectedException} with {@code USAGE} (unknown format, directive, no matching
 * file, prefix) or {@code PATH} (dangerous path); {@code HgRepositoryException} with {@code CORRUPT} or {@code IO} (including
 * caller stream errors); {@code HgCancelledException}.
 */
public interface ArchiveCommand extends HgCommand<ArchiveResult>, CancellableCommand<ArchiveCommand> {

    /**
     * Sets the revision to archive (required; a server repository has no working copy, so no default).
     *
     * @param revision revision selector; wrap user text in {@code new RevisionSelector.Any(text)}
     * @return this command
     */
    ArchiveCommand setRevision(RevisionSelector revision);

    /**
     * Sets the revision to archive (required).
     *
     * @param revision resolved node
     * @return this command
     */
    ArchiveCommand setRevision(NodeId revision);

    /**
     * Sets the archive format.
     *
     * @param format format; may be omitted when the destination file name implies it ({@code uzip} must be explicit); required for stream output
     * @return this command
     */
    ArchiveCommand setFormat(ArchiveFormat format);

    /**
     * Sets the destination.
     *
     * @param destination target file, or a directory for the {@code files} format
     * @return this command
     */
    ArchiveCommand setDestination(Path destination);

    /**
     * Writes directly to a caller stream.
     *
     * @param out target stream; not closed by the command
     * @return this command
     */
    ArchiveCommand setOutput(OutputStream out);

    /**
     * Sets the member path prefix.
     *
     * @param prefix prefix with expansion rules described on the type; {@code null} selects the default
     * @return this command
     */
    ArchiveCommand setPrefix(@Nullable String prefix);

    /**
     * Chooses whether {@code .hg_archival.txt} is included.
     *
     * @param meta {@code true} (default) includes it
     * @return this command
     */
    ArchiveCommand setMeta(boolean meta);

    /**
     * Adds an include pattern.
     *
     * @param pattern file pattern; with no include pattern, all files are archived
     * @return this command
     */
    ArchiveCommand addInclude(String pattern);

    /**
     * Adds an exclude pattern.
     *
     * @param pattern file pattern
     * @return this command
     */
    ArchiveCommand addExclude(String pattern);

    @Override
    ArchiveResult call() throws HgLookupException, HgRejectedException, HgRepositoryException, HgLimitException,
            HgCancelledException;
}
