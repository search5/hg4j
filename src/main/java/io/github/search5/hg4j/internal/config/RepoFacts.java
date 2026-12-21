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
package io.github.search5.hg4j.internal.config;

import java.util.Set;

/**
 * Repository state that influences the capability advertisement. The code that reads the repository fills it in.
 *
 * @param requires the names from {@code .hg/requires} and the store's requires, combined
 * @param hasSecret whether the repository has a secret changeset
 * @param hasObsMarkers whether a non-empty obsstore exists
 * @param hasInternalOrArchived whether a changeset in the internal or archived phase exists
 * @param cloneBundlesManifest whether the file {@code .hg/clonebundles.manifest} exists (an empty file counts)
 */
public record RepoFacts(Set<String> requires, boolean hasSecret, boolean hasObsMarkers, boolean hasInternalOrArchived,
        boolean cloneBundlesManifest) {
    /**
     * Creates the facts; {@code requires} is copied into an immutable set.
     */
    public RepoFacts {
        requires = Set.copyOf(requires);
    }
}
