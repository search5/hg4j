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

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.lfs.LfsObjectState;

/**
 * One file stored with LFS and its pointer. It is created even when the object is missing.
 *
 * @param path the path
 * @param oid object name (64-digit SHA-256), or {@code null} for a deleted file
 * @param size size from the pointer, or {@code null} for a deleted file
 * @param deleted an LFS file deleted in that changeset (no pointer); listed only with
 *     {@code setIncludeDeleted(true)}
 * @param objectState state of the object in this repository; {@code NOT_CHECKED} unless
 *     {@code setCheckObjects(true)} was used
 */
public record LfsFile(String path, @Nullable String oid, @Nullable Long size, boolean deleted, LfsObjectState objectState) {}
