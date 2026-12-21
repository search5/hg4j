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
package io.github.search5.hg4j.query;

/**
 * Status of a diff file entry. Copies and renames appear only when {@link DiffOptions#git()} is on.
 */
public enum DiffStatus {
    /** Added. */
    ADDED,
    /** Modified, including a change of kind. */
    MODIFIED,
    /** Deleted. */
    DELETED,
    /** Copied (the source remains in B). */
    COPIED,
    /** Renamed (the source disappears from B); if one source was copied to several targets, only the first target in path order. */
    RENAMED
}
