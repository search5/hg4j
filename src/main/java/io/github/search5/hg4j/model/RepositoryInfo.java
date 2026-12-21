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

import org.jspecify.annotations.Nullable;
import java.nio.file.Path;
import java.util.Set;

/**
 * State and location of a repository. Immutable.
 *
 * <p>{@code Hg.inspect} answers with this even when the repository cannot be opened, and {@code hg.info()} uses
 * the same type. A read failure is not thrown but shown in {@code status}; the same failure when opening has an
 * exception kind.
 *
 * @apiNote The value contains paths, so it is <b>for the application's internal use</b> and must not appear in
 *     error messages or user screens. It is the only official way for an application to learn the {@code .hg}
 *     path, for example to handle the LFS object folder directly.
 * @param status the state
 * @param hgDir the {@code .hg} folder; {@code null} if {@code ABSENT}
 * @param storeDir the store folder ({@code hgDir} for the old layout); {@code null} if unknown
 * @param lfsObjectsDir the LFS object folder; {@code null} if {@code ABSENT} or the requirements lack {@code lfs}
 * @param largefilesDir the largefile object folder; {@code null} if {@code ABSENT} or the requirements lack
 *     {@code largefiles}
 * @param requirements names in {@code .hg/requires} (and the store requires of share-safe), as a sorted
 *     immutable set; empty if it could not be read
 * @param shareSourceDir the {@code .hg} of the share source; {@code null} if not a share
 */
public record RepositoryInfo(Status status, @Nullable Path hgDir, @Nullable Path storeDir, @Nullable Path lfsObjectsDir,
                             @Nullable Path largefilesDir, Set<String> requirements, @Nullable Path shareSourceDir) {

    /** State of the folder. */
    public enum Status {
        /** There is no {@code .hg}. */
        ABSENT,
        /** An empty or half-created {@code .hg}. The application deletes the folder and creates it again. */
        EMPTY_OR_PARTIAL,
        /** A repository that can be opened. */
        VALID,
        /** It cannot be opened because of an unsupported requirement such as a pending format; a share-safe marker mismatch counts too. */
        UNSUPPORTED,
        /** An unreadable repository: a malformed requires line, a wrong {@code sharedpath}, or a share of a share. Distinct from a pending format. */
        CORRUPT
    }
}
