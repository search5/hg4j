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
 * Result of {@code ConfigureCommand}. Immutable.
 *
 * <p>It holds only keys whose value actually changed; writing the same value again is not a change.
 *
 * @param changedKeys the changed keys as {@code section.name}, in the order written; empty if nothing changed
 *     (the file is then not rewritten either)
 */
public record ConfigureResult(List<String> changedKeys) {}
