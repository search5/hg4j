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
package io.github.search5.hg4j;

import org.jspecify.annotations.Nullable;

/**
 * One bookmark move made by a request; used in hook contexts and write results.
 *
 * @param name bookmark name; two names are the same only if their bytes are equal
 * @param oldNode the previous target, or {@code null} if the bookmark is created
 * @param newNode the new target, or {@code null} if the bookmark is deleted
 */
public record BookmarkMove(String name, @Nullable NodeId oldNode, @Nullable NodeId newNode) {}
