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
package io.github.search5.hg4j.verify;

import org.jspecify.annotations.Nullable;

/**
 * One problem found by verification.
 *
 * @apiNote The description is human-readable text and contains no server file system path.
 * @param severity error or warning
 * @param target what is affected: {@code changelog}, {@code manifest}, or a file path in the repository (for an
 *     unreadable path, that path)
 * @param revision the revision number (within the repository) of the changeset concerned, or {@code null} if
 *     unknown
 * @param description the description
 */
public record VerifyProblem(Severity severity, String target, @Nullable Long revision, String description) {}
