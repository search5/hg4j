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
 * Write side of the store: adding revisions to revlogs, choosing delta or full storage, splitting inline revlogs, writing the
 * fncache and the persistent nodemap, and local phase and bookmark updates, all inside a transaction. Internal; not part of the
 * public API.
 */
@NullMarked
package io.github.search5.hg4j.internal.write;

import org.jspecify.annotations.NullMarked;
