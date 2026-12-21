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
 * Read-only queries over a repository: name resolution, manifests and file content, history, status, tags, branches, bookmarks,
 * phases, obsolescence markers, diff, annotate and archive, plus the read side of exchange (hidden-object filtering and
 * large-file object fetching). Nothing here writes to the repository except the private branch cache and the copying of
 * large-file objects. The commands of the public API ({@code api} package) delegate to this package. This package is internal
 * and not part of the API.
 *
 * <p>It reads from {@code common}, {@code store}, {@code revlog}, {@code changelog}, {@code format}, {@code config} and
 * {@code dirstate}.
 */
package io.github.search5.hg4j.internal.query;
