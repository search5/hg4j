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

import io.github.search5.hg4j.NodeId;

/**
 * One bookmark.
 *
 * @apiNote Two names are the same only if their bytes are equal; lists are in byte order of the name. Names
 *     excluded from exchange still appear in the local list.
 * @param name the name
 * @param node the node it points to; may be the zero node
 */
public record BookmarkInfo(String name, NodeId node) {}
