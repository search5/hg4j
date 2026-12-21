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
package io.github.search5.hg4j.model;

import io.github.search5.hg4j.HgCursor;

/**
 * Lazy stream of diff entries.
 *
 * <p>Each time the application takes an entry, the content of that file is read and compared; files that are not
 * taken are not read. Closing in the middle reads no further file and leaves no resources. It follows the
 * contract of {@link HgCursor}.
 *
 * @apiNote An error in the middle of the stream (corruption, a censored revision) is thrown as
 *     {@code HgCursorException} when the entry is requested.
 */
public interface DiffStream extends HgCursor<FileDiff> {

    /**
     * Returns the completion result (totals, truncation, list of missing objects).
     *
     * @return the summary
     * @throws IllegalStateException if the stream was not read to the end, or was closed early
     */
    DiffSummary summary();
}
