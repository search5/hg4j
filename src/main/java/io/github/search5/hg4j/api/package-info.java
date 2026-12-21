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
 * Entry points of the library: {@code Hg}, the command interfaces obtained from it, and their shared base types.
 *
 * <p>Commands are single-use and confined to the thread that created them. All types are non-null by default; only places that
 * accept or return {@code null} are marked {@code @Nullable} (jspecify).
 */
@NullMarked
package io.github.search5.hg4j.api;

import org.jspecify.annotations.NullMarked;
