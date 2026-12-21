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
package io.github.search5.hg4j.internal.merge;

/** Converts between merge path strings (bytes carried as ISO-8859-1 text) and raw bytes. */
public final class Fs {
    private Fs() {}

    /**
     * Returns the raw bytes of a path string.
     *
     * @param path path whose characters are ISO-8859-1 bytes
     * @return the path bytes
     */
    public static byte[] bytes(String path) {
        return Files.bytes(path);
    }

    /**
     * Returns the path text for public results.
     *
     * @param path path whose characters are ISO-8859-1 bytes
     * @return the path decoded as UTF-8 when the whole path is valid UTF-8, otherwise decoded as ISO-8859-1
     */
    public static String display(String path) {
        return io.github.search5.hg4j.internal.common.TextDecoding.decode(bytes(path), java.nio.charset.StandardCharsets.ISO_8859_1);
    }
}
