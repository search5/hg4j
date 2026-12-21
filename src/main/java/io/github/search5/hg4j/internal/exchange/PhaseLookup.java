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
package io.github.search5.hg4j.internal.exchange;

import java.io.IOException;

/** Supplies the current phase of a changeset: 0 public, 1 draft, 2 secret. */
@FunctionalInterface
public interface PhaseLookup {
    /**
     * Returns the phase of a changeset.
     *
     * @param node the changeset node id
     * @return 0 for public, 1 for draft, 2 for secret
     * @throws IOException if the phase data cannot be read
     */
    int phase(byte[] node) throws IOException;
}
