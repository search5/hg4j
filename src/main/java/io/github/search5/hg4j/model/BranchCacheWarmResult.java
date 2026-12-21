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
 * Result of {@code WarmBranchCacheCommand}.
 *
 * @param state what happened to the cache file ({@code .hg/cache/hg4j-branchcache})
 */
public record BranchCacheWarmResult(State state) {

    /** What happened to the cache file. */
    public enum State {
        /** The file was missing (or unusable), so everything was computed and written. */
        CREATED,
        /** A stale file was updated incrementally or recomputed. */
        UPDATED,
        /** A file matching the current state already existed; nothing was written. */
        UNCHANGED,
        /** The cache cannot be used for this repository (small inline index, a transaction in progress, size limit exceeded, atomic replace impossible). Nothing was written. */
        UNAVAILABLE
    }
}
