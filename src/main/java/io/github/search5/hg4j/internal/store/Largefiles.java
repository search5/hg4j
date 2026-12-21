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
package io.github.search5.hg4j.internal.store;

import io.github.search5.hg4j.internal.lfs.LargefileDir;
import java.nio.file.Path;

/**
 * Location of largefile content: {@code <.hg>/largefiles/<40-character hash>}, stored uncompressed and unchanged.
 * The path rules live in {@link LargefileDir}.
 */
public final class Largefiles {
    private Largefiles() {}

    /**
     * Returns the file location for a content hash; the file need not exist.
     *
     * @param layout the repository layout
     * @param sha1Hex the 40-character hexadecimal SHA-1 of the content
     * @return the path of the content file
     * @throws IllegalArgumentException when {@code sha1Hex} is malformed
     * @apiNote For a shared repository the directory of the source repository's {@code .hg} is used, as resolved by
     *     {@link LargefileDir}.
     */
    public static Path file(RepoLayout layout, String sha1Hex) {
        return LargefileDir.of(layout).path(sha1Hex);
    }
}
