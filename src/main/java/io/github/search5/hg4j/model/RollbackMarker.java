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

import java.time.Instant;

/**
 * Half-rolled-back marker: the content of the marker file that the library leaves when it notices a repository
 * whose rollback was left unfinished, and refuses to write.
 *
 * @apiNote A person clears it with {@code ClearRollbackMarkerCommand.setExpected(marker)}; it is removed only if it
 *     still equals what the person saw.
 * @param createdAt time the marker was left
 * @param detectedBy which check noticed it (text, for example a stale lock compared with the undo length)
 */
public record RollbackMarker(Instant createdAt, String detectedBy) {}
