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

/**
 * Receives a part that interrupts another part's payload.
 *
 * @implNote The listener is called as soon as the interrupting part arrives. When it returns, the reader discards the rest of
 *     the interrupted payload.
 */
@FunctionalInterface
public interface InterruptListener {
    /**
     * Handles an interrupting part.
     *
     * @param part the interrupting part
     * @throws IOException if handling fails; the read is aborted
     */
    void interrupt(Part part) throws IOException;
}
