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

/**
 * One line inside a hunk. The content is bytes; no encoding is applied, and guessing a character set is the
 * application's job.
 *
 * @param kind context, removed or added
 * @param content line content without the trailing {@code \n}; the {@code \r} of a {@code \r\n} line stays in the content
 * @param noNewlineAtEnd whether {@code \ No newline at end of file} follows this line (the last line has no line
 *     ending)
 */
public record DiffLine(Kind kind, byte[] content, boolean noNewlineAtEnd) {

    /** Kind of line (the one-character prefix is a space, {@code -} or {@code +}). */
    public enum Kind {
        /** Context (the same on both sides; with whitespace options, the text of side A). */
        CONTEXT,
        /** Removed (only in A). */
        REMOVED,
        /** Added (only in B). */
        ADDED
    }
}
