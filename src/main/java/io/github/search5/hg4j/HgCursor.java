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
package io.github.search5.hg4j;

import java.util.List;

/**
 * Lazy sequence of results, returned for outputs whose size can grow with the repository (history, trees,
 * diffs, status).
 *
 * <p>Small results bounded by the input (for example a fixed set of names) are returned as a
 * {@code List}, and file contents as streams. From Kotlin, use {@code cursor.use { it.toBoundedList(20) }}.
 *
 * @apiNote Call {@link #iterator()} only once. The cursor returned by {@link #empty()} and {@link #of} throws
 *     {@link IllegalStateException} on a second call, but the cursors of the query commands (for example
 *     {@code log()}) do not: each call returns a new iterator over the same underlying position, so two iterators
 *     share their progress and neither starts again from the first item. Do not rely on either behavior.
 * @apiNote Not thread safe. Use a cursor only on the thread that created it and only while the {@code Hg}
 *     handle is open.
 * @apiNote Closing is idempotent and releases file handles and temporary files even if the cursor was not
 *     read to the end. Reading to the end also releases them, but always closing is recommended.
 * @apiNote A cursor holds no repository lock. A concurrent write by another process does not make the
 *     results inconsistent with the state at the time the cursor was opened.
 * @apiNote A failure while reading (corruption, a missing LFS object) is thrown as the unchecked
 *     {@link io.github.search5.hg4j.errors.HgCursorException}; the original checked exception is available
 *     through its {@code failure()}. Afterwards only {@link #close()} may be used. Failures known before the
 *     first item are thrown by the command's {@code call()} as checked exceptions instead.
 * @apiNote Exceptions thrown by a caller-supplied {@code OutputStream} are unrelated to this type.
 * @param <T> item type (an immutable result object)
 */
public interface HgCursor<T> extends Iterable<T>, AutoCloseable {

    /**
     * Returns a cursor without items, for test doubles or "no result" branches. It follows the same contract
     * (single {@code iterator()}, idempotent close).
     *
     * @param <T> item type
     * @return an empty cursor
     */
    static <T> HgCursor<T> empty() {
        return new ListCursor<>(List.of());
    }

    /**
     * Returns a cursor over a copy of the given items, for test doubles. It follows the same contract.
     *
     * @param <T> item type
     * @param items the items; copied, so later changes to the list have no effect
     * @return a cursor over the items
     */
    static <T> HgCursor<T> of(List<? extends T> items) {
        return new ListCursor<>(List.copyOf(items));
    }

    /** Releases resources without throwing. Does nothing if already closed. */
    @Override
    void close();

    /**
     * Collects up to {@code max} items from the front into a list. The rest of the cursor is not read.
     *
     * @apiNote Kotlin's {@code Iterable.toList()} extension reads everything without a limit, so this method
     *     has a different name.
     * @param max largest number of items to collect
     * @return the collected items, possibly fewer than {@code max}
     */
    List<T> toBoundedList(int max);
}
