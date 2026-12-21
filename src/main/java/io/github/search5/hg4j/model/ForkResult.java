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
 * Result of {@code ForkCommand}. Immutable.
 *
 * @param hardLinked whether the revlogs of the store were hard-linked. It is {@code false} if the filesystems
 *     differ or linking is impossible (the files are copied), and also if the source has any invisible changeset
 *     (only the visible ones are moved)
 * @param changesetCount number of changesets in the target (visible ones only)
 * @param unfetchedObjects objects missing in the source that were skipped; the fork still succeeds
 */
public record ForkResult(boolean hardLinked, long changesetCount, List<UnfetchedObject> unfetchedObjects) {}
