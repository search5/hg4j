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
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.TimeUnit;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Temporary files that are renamed over their target.
 *
 * <p>{@link Files#createTempFile} is not used because it creates files readable only by the owner (0600). A file made here
 * has the permissions of the target if it exists, otherwise the permissions that the umask gives.
 */
public final class ReplacementFiles {
    private static final SecureRandom RANDOM = new SecureRandom();

    private ReplacementFiles() {}

    /**
     * Creates an empty temporary file next to {@code target}, named {@code prefix}, 16 random hex digits, {@code suffix}.
     *
     * @param target file that will be replaced; its permissions are copied if it exists
     * @param directory directory of the new file
     * @throws IOException if the file cannot be created
     * @param prefix file name prefix
     * @param suffix file name suffix
     * @return the new empty file
     */
    public static Path createFor(Path target, Path directory, String prefix, String suffix) throws IOException {
        byte[] r = new byte[8];
        Path tmp;
        while (true) {
            RANDOM.nextBytes(r);
            tmp = directory.resolve(prefix + HexFormat.of().formatHex(r) + suffix);
            try {
                Files.createFile(tmp);
                break;
            } catch (FileAlreadyExistsException e) {
                // name taken, try another
            }
        }
        copyMode(target, tmp);
        return tmp;
    }

    /**
     * Creates {@code tmp}, whose name the caller chose, as an empty file with the same permissions as {@link #createFor} gives.
     *
     * @param target file that will be replaced
     * @param tmp temporary file
     * @throws IOException if the file cannot be created
     */
    public static void create(Path target, Path tmp) throws IOException {
        Files.createFile(tmp);
        copyMode(target, tmp);
    }

    /**
     * Raises the modification time of {@code from} just before it is renamed over {@code to}: if its second is not later than
     * that of {@code to}, it is set to the old second plus one.
     *
     * @implNote Meant for long-lived processes that detect changes from file status (size, mtime, inode). Failure to adjust
     *     is ignored, since the rename changes the inode anyway.
     * @param from file to adjust
     * @param to file that will be replaced
     */
    public static void raiseMtime(Path from, Path to) {
        try {
            if (!Files.isRegularFile(to, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(from)) {
                return;
            }
            long oldSecond = Files.getLastModifiedTime(to).to(TimeUnit.SECONDS);
            if (Files.getLastModifiedTime(from).to(TimeUnit.SECONDS) <= oldSecond) {
                Files.setLastModifiedTime(from, FileTime.from(oldSecond + 1, TimeUnit.SECONDS));
            }
        } catch (IOException | RuntimeException e) {
            // best effort
        }
    }

    private static void copyMode(Path target, Path tmp) throws IOException {
        try {
            Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(target));
        } catch (NoSuchFileException | UnsupportedOperationException e) {
            // new target, or a file system without POSIX permissions
        }
    }
}
