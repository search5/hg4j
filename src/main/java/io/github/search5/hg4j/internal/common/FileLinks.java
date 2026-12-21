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
package io.github.search5.hg4j.internal.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Hard-link count of a file.
 *
 * <p>A file with two or more links is not modified in place, because that would change other repositories sharing it.
 */
public final class FileLinks {
    private FileLinks() {}

    /**
     * Returns the number of links to {@code p}, without following a symbolic link.
     *
     * @param p file to inspect
     * @return the link count, or 2 when the file system does not report it (for example on Windows) or the attribute cannot
     *     be read
     * @implNote The fallback of 2 is deliberate: appending to a file that may have other names could alter a hard-link clone,
     *     so an unknown count selects the copy-then-replace path.
     */
    public static int count(Path p) {
        try {
            Object n = Files.getAttribute(p, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            return n instanceof Integer i ? i : 2;
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return 2;
        }
    }

    /**
     * Tells whether the file has another name (link count of 2 or more).
     *
     * @param p file to inspect
     * @return {@code true} if the count is at least 2 or unknown
     */
    public static boolean isShared(Path p) {
        return count(p) > 1;
    }
}
