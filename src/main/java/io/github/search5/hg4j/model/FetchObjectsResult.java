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

import java.util.List;

/**
 * Result of {@code FetchObjectsCommand}. Immutable.
 *
 * @apiNote Only object files were added; changesets, phases, bookmarks, the transaction log and undo information
 *     are unchanged. Repeating the command gives the same result.
 * @param fetchedCount number of objects received and stored this time
 * @param fetchedBytes number of bytes received
 * @param unfetchedObjects objects still missing, with the reasons; the failure of one object does not cancel the
 *     operation
 */
public record FetchObjectsResult(long fetchedCount, long fetchedBytes, List<UnfetchedObject> unfetchedObjects) {}
