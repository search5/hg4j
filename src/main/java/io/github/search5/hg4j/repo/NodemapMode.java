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
package io.github.search5.hg4j.repo;

/**
 * Use of persistent-nodemap for a repository to be created ({@code format.use-persistent-nodemap}). It decides
 * whether {@code persistent-nodemap} is added to {@code requires}.
 *
 * @apiNote The default is {@link #OFF}. Mercurial's Rust build turns it on, but this library chose off.
 * @apiNote How a corrupt nodemap is handled when reading is not decided here but by the environment's
 *     {@code strictNodemap}.
 */
public enum NodemapMode {
    /** The default. A nodemap only matters for large repositories. */
    OFF,
    /** {@code persistent-nodemap}: a node index file that reduces the startup cost of a large repository. */
    PERSISTENT
}
