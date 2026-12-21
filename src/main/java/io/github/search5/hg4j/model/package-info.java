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
/**
 * Immutable result and value types returned by commands and queries: changesets, manifest and tree entries,
 * diff and annotate results, bookmarks and tags, signatures, merge and graft outcomes, and the results of
 * write, exchange and maintenance commands.
 *
 * <p>Everything in this package is non-null by default; places that accept or return {@code null} are marked
 * {@code @Nullable} ({@code org.jspecify}).
 */
@NullMarked
package io.github.search5.hg4j.model;

import org.jspecify.annotations.NullMarked;
