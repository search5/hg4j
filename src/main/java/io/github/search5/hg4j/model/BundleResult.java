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

import io.github.search5.hg4j.transport.BundleSpec;

/**
 * Result of {@code BundleCommand}. Immutable.
 *
 * @param spec the spec actually used: a version the repository cannot produce is raised, and a request without
 *     a version is filled with the version the repository chose. If no file was created ({@code written=false})
 *     it is the requested value as given. Use it for {@code BUNDLESPEC} in a clone bundle manifest or for
 *     guidance to the receiving side
 * @param written {@code false} if there was nothing to bundle, so no file was created and nothing was written to
 *     {@code setSink} (Mercurial's {@code no changes found})
 * @param changesetCount number of changesets bundled, including the ancestors that the selection pulls in (selecting
 *     only revision 2 of a linear history 0, 1, 2 gives 3); 0 if {@code written=false}
 * @param sizeBytes number of bytes written; 0 if {@code written=false}
 */
public record BundleResult(BundleSpec spec, boolean written, long changesetCount, long sizeBytes) {}
