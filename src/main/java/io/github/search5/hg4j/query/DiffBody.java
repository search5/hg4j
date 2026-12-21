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
package io.github.search5.hg4j.query;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.model.LfsObjectRef;
import java.util.List;

/**
 * Content of one diff file entry. It is a normal result for one entry, not an error. Use a {@code switch} over
 * the five shapes.
 */
public sealed interface DiffBody
        permits DiffBody.Text, DiffBody.Binary, DiffBody.TooLarge, DiffBody.ObjectMissing, DiffBody.Skipped {

    /**
     * Text comparison. There may be no hunk (only the mode changed, only the name changed, an empty file); such
     * entries exist only when {@code git} is on.
     *
     * @param hunks the hunks
     * @param added number of added lines, not counting {@code \ No newline} lines, and counted on the hunks
     *     after the whitespace options were applied
     * @param removed number of removed lines
     */
    record Text(List<Hunk> hunks, int added, int removed) implements DiffBody {}

    /** Binary (NUL on the A or B side). There is no hunk and the statistics are 0 and 0. LFS is judged by the real content. */
    record Binary() implements DiffBody {}

    /**
     * Too large: a limit was exceeded, so only this file is skipped and the diff continues with the next file.
     * The entry itself still carries the path, status, kind and copy source.
     *
     * @param limit which limit was exceeded
     * @param limitValue value of the exceeded limit (bytes or lines); 0 for {@code HEAP}
     * @param binary {@code false} when the limit is {@code RESULT_BYTES} or {@code RESULT_LINES} (the file was compared as
     *     text); {@code null} (unknown) for every other limit, including {@code HEAP}
     */
    record TooLarge(DiffLimitKind limit, long limitValue, @Nullable Boolean binary) implements DiffBody {}

    /**
     * An LFS object is not in this repository, so the content cannot be compared. No substitute content is given
     * and the other files continue.
     *
     * @apiNote The object is not fetched from a remote, and the user cache is not read. The text outputs
     *     ({@code writeText}, {@code copyTo}) contain no text for this file.
     * @param missing the missing objects (two if both sides are missing)
     */
    record ObjectMissing(List<MissingObject> missing) implements DiffBody {}

    /** A file after the total limit for the whole request was exceeded: it is not read, and only its path, status and kind are reported. */
    record Skipped() implements DiffBody {}

    /**
     * One missing object.
     *
     * @param side the side (A or B) the object belongs to
     * @param object path, oid and size, read from the pointer
     */
    record MissingObject(DiffSide side, LfsObjectRef object) {}
}
