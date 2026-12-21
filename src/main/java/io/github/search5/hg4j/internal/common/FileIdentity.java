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
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import org.jspecify.annotations.Nullable;

/**
 * Identity of a file on disk.
 *
 * <p>On file systems that ignore case or Unicode normalization, differently spelled paths can name the same file, and
 * {@code toRealPath} may not correct the spelling. "Is this the same file" is therefore decided with this identity, not
 * by comparing path text.
 */
public final class FileIdentity {
    private FileIdentity() {}

    /**
     * Returns the identity of an existing file: the file system's {@code fileKey}, or the real path on file systems without one.
     *
     * @param file existing file
     * @return an object whose {@code equals} tells whether two files are the same
     * @throws IOException if the attributes cannot be read
     */
    public static Object of(Path file) throws IOException {
        Object key = Files.readAttributes(file, BasicFileAttributes.class).fileKey();
        return key != null ? key : file.toRealPath();
    }

    /**
     * Tells whether entry {@code name} of {@code dir} is the same entry as {@code dir/.hg}.
     *
     * <p>Links are not followed. The result is true even for a spelling the path rules do not know, as long as the file
     * system maps it to {@code .hg}.
     *
     * @param dir directory to look in
     * @param name entry name to test
     * @return {@code true} if it is the same entry as {@code .hg}
     * @throws IOException if an entry cannot be inspected
     */
    public static boolean isDotHg(Path dir, String name) throws IOException {
        @Nullable Object hg = entry(dir.resolve(".hg"));
        return hg != null && hg.equals(entry(dir.resolve(name)));
    }

    private static @Nullable Object entry(Path p) throws IOException {
        try {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Object key = a.fileKey();
            return key != null ? key : p.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
    }
}
