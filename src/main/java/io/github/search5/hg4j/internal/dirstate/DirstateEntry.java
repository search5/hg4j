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
package io.github.search5.hg4j.internal.dirstate;

/**
 * One dirstate entry, in the format-independent form produced for both dirstate v1 and v2.
 *
 * @param path repository path bytes
 * @param wdirTracked whether the path is tracked in the working directory
 * @param p1Tracked whether the path exists in the first parent
 * @param p2Info whether there is information that came from the second parent
 * @param copySource copy source path bytes, or {@code null} when the entry is not a copy
 */
public record DirstateEntry(byte[] path, boolean wdirTracked, boolean p1Tracked, boolean p2Info,
        byte @org.jspecify.annotations.Nullable [] copySource) {
    /**
     * Renders the three flags as a bit string, in the order working-directory tracked, p1 tracked, p2 info.
     *
     * @return three characters, each {@code 0} or {@code 1}
     */
    public String bits() {
        return (wdirTracked ? "1" : "0") + (p1Tracked ? "1" : "0") + (p2Info ? "1" : "0");
    }
}
