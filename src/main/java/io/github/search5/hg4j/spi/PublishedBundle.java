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
package io.github.search5.hg4j.spi;

import org.jspecify.annotations.Nullable;
import io.github.search5.hg4j.NodeId;
import java.nio.file.Path;

/**
 * Information about a clone bundle, given to the publish and withdraw callbacks. Immutable.
 *
 * @apiNote The file name carries the format, the changeset count, the revision range and the creation time, and
 *     contains no path separator and no {@code ..}.
 * @param repositoryDisplayName repository display name (not a path)
 * @param path path of the bundle file, or {@code null} if it no longer exists when withdrawing
 * @param fileName file name (basename)
 * @param format format (bundlespec text, for example {@code gzip-v2})
 * @param sizeBytes size in bytes
 * @param changesetCount number of changesets in it (visible changesets only)
 * @param firstVisible node of the first visible revision in it; the zero node if empty
 * @param lastVisible node of the last visible revision in it; the zero node if empty
 * @param listedUrl only when withdrawing: the address that was put in the list when publishing (made from
 *     {@code clone-bundles.url-template}); {@code null} when publishing
 */
public record PublishedBundle(String repositoryDisplayName, @Nullable Path path, String fileName, String format,
                              long sizeBytes, long changesetCount, NodeId firstVisible, NodeId lastVisible,
                              @Nullable String listedUrl) {}
