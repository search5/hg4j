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
 * The local side of LFS and largefiles: pointer text, object storage and verification, user cache rules, the rules that decide
 * what is stored as LFS, and standins. Internal; not part of the public API.
 *
 * <p>The only thing written inside the repository is object files; none of it involves changesets or transactions.
 */
@NullMarked
package io.github.search5.hg4j.internal.lfs;

import org.jspecify.annotations.NullMarked;
