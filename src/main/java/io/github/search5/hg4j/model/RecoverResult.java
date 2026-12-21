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

/**
 * Result of {@code RecoverCommand}.
 *
 * @param recovered whether a remaining transaction was rolled back; {@code false} means "nothing to do" (there was
 *     no remaining transaction), which is not an error
 * @param markerCleared whether a half-rolled-back marker existed and was cleared too
 * @param markerKept whether such a marker existed but was not cleared because the undo length still looks
 *     half rolled back (it must be finished with the library's rollback)
 * @param bookmarksPreservedAs name of the file that keeps the content of the deleted bookmarks (the same as in
 *     {@code RollbackResult}), or {@code null}
 * @param bookmarksNotRolledBack whether bookmarks existed before the transaction, so the "file did not exist"
 *     entry was kept and not applied
 */
public record RecoverResult(boolean recovered, boolean markerCleared, boolean markerKept,
        @Nullable String bookmarksPreservedAs, boolean bookmarksNotRolledBack) {}
