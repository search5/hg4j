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

/**
 * One remote bookmark that a pull skipped instead of applying. The pull goes on and the result reports it.
 *
 * @apiNote The name comes from the remote and may contain control characters, so the application must filter it
 *     before showing it.
 * @param name the name given by the remote
 * @param reason why it was skipped
 */
public record SkippedBookmark(String name, Reason reason) {

    /** Reason for skipping. */
    public enum Reason {
        /** The name is empty, or has leading or trailing whitespace, a line break or NUL. */
        INVALID_NAME,
        /** The value is not a 40-digit hex node. */
        INVALID_NODE,
        /** The name is excluded from exchange, or, for a diverged name {@code X@n}, the whole name or its body {@code X} is excluded. */
        EXCLUDED,
        /** All diverged numbers 1 to 99 are taken, so {@code X@n} was not stored; {@code name} is the remote name {@code X}. */
        DIVERGENT_NUMBER_EXHAUSTED
    }
}
