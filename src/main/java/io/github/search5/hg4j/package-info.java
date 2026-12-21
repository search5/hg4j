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
 * Public API of hg4j: value types, environment and limits, and the shared building blocks of the other
 * public packages.
 *
 * <p>Everything in this package is non-null by default; places that accept or return {@code null} are marked
 * {@code @Nullable} ({@code org.jspecify}).
 *
 * <p><b>Supported surface.</b> Packages with {@code internal} in their name (below
 * {@code io.github.search5.hg4j.internal}) are not supported API. Even if their types are visible in the jar,
 * they may change or disappear in any release without notice and are not part of this documentation.
 *
 * <p><b>Installation requirements.</b>
 * <ul>
 *   <li>{@code java.io.tmpdir} must be writable, have free space and allow execution (not mounted
 *       {@code noexec}). The zstd-jni dependency extracts its native library there; if it cannot be loaded,
 *       the operation fails with an {@code HgRepositoryException} of kind {@code IO}.</li>
 *   <li>The number of concurrent pushes is bounded by the write limit (default 16) and the upload limit
 *       (default 64) of {@link io.github.search5.hg4j.HgLimits}.</li>
 * </ul>
 */
@NullMarked
package io.github.search5.hg4j;

import org.jspecify.annotations.NullMarked;
