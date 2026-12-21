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
package io.github.search5.hg4j.internal.query;

import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * Test hook that throws {@code OutOfMemoryError} at a named point, as if the heap were exhausted.
 *
 * <p>Nothing happens while {@link #at} is {@code null} (the default). Point names: {@code cat.copy}, {@code archive.member},
 * {@code cursor.next}, {@code annotate.read}, {@code read.tags}, {@code read.branches}, {@code read.changesets},
 * {@code read.status}.
 *
 * @implNote Not for production use; the field is volatile so a test can install the predicate from another thread.
 */
public final class HeapInjection {
    private HeapInjection() {}

    /** Predicate deciding whether a named point fails; {@code null} disables injection. */
    public static volatile @Nullable Predicate<String> at;

    /**
     * Throws {@code OutOfMemoryError} if {@link #at} is set and accepts {@code name}.
     *
     * @param name point name
     */
    public static void point(String name) {
        Predicate<String> p = at;
        if (p != null && p.test(name)) {
            throw new OutOfMemoryError("injected at " + name);
        }
    }
}
