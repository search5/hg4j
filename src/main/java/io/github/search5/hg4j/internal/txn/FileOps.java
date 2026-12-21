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
package io.github.search5.hg4j.internal.txn;

import io.github.search5.hg4j.internal.common.FileLinks;
import io.github.search5.hg4j.internal.common.ReplacementFiles;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Low-level helpers that change files for the transaction and recovery code.
 *
 * <p>Truncating or appending never happens in place on a file that has more than one hard link: the link is broken first by
 * writing a replacement file and renaming it over the original, so other names of the same inode keep their content.
 *
 * @implNote Only {@link java.io.RandomAccessFile} and plain streams are used, never {@code FileChannel}, because a channel is
 *     closed when the thread is interrupted and that would abort a rollback half way.
 */
final class FileOps {
    private static final int BUF = 64 * 1024;

    private FileOps() {}

    static boolean exists(Path p) {
        return Files.exists(p, LinkOption.NOFOLLOW_LINKS);
    }

    static long size(Path p) throws IOException {
        return Files.size(p);
    }

    /** Returns {@code target} plus {@code suffix} as a sibling path, deleting a leftover with that name first. */
    static Path tempSibling(Path target, String suffix) throws IOException {
        Path t = target.resolveSibling(target.getFileName() + suffix);
        Files.deleteIfExists(t);
        return t;
    }

    /**
     * Replaces {@code to} with {@code from} by renaming, atomically when the file system supports it.
     *
     * @implNote The mtime of the new file is first raised with {@link ReplacementFiles#raiseMtime} when it is not later than the
     *     mtime of the file it replaces, for long-lived processes that detect change by file status. The adjustment is best
     *     effort. When atomic move is unsupported, a plain replacing move is used.
     */
    static void move(Path from, Path to) throws IOException {
        ReplacementFiles.raiseMtime(from, to);
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Copies the first {@code length} bytes of {@code src} into the new file {@code dst}.
     *
     * @throws IOException if {@code src} is shorter than {@code length} or on any I/O failure
     */
    static void copyPrefix(Path src, Path dst, long length) throws IOException {
        byte[] buf = new byte[BUF];
        try (InputStream in = Files.newInputStream(src); OutputStream out = Files.newOutputStream(dst)) {
            long left = length;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) {
                    throw new IOException("unexpected end of file");
                }
                out.write(buf, 0, n);
                left -= n;
            }
        }
    }

    /**
     * Restores {@code target} from the backup file {@code backup}.
     *
     * <p>The content is placed under a temporary name and renamed over the target; the target is never truncated in place.
     *
     * @implNote The temporary name is a hard link to the backup, so no data is written and the restore works on a full disk;
     *     a copy is made only when the link cannot be created. When the target is already the same file as the backup (an
     *     earlier attempt stopped before the rename completed), nothing is created at all, so the restore also works when the
     *     file system has run out of inodes.
     */
    static void restoreFrom(Path backup, Path target) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = tempSibling(target, ".restore~");
        if (exists(target) && !Files.isSymbolicLink(target) && Files.isSameFile(backup, target)) {
            return;
        }
        try {
            Files.createLink(tmp, backup);
        } catch (IOException | UnsupportedOperationException e) {
            copyPrefix(backup, tmp, Files.size(backup));
        }
        move(tmp, target);
    }

    /**
     * Breaks hard links of {@code p}: when the link count is two or more, the content is copied to a new file that replaces it
     * (mode preserved). Does nothing for a missing file or a symbolic link.
     */
    static void unlinkIfShared(Path p) throws IOException {
        if (exists(p) && !Files.isSymbolicLink(p) && FileLinks.isShared(p)) {
            Path tmp = tempSibling(p, ".unlink~");
            copyPrefix(p, tmp, Files.size(p));
            copyMode(p, tmp);
            move(tmp, p);
        }
    }

    /**
     * Truncates {@code p} to {@code length} bytes; a length of zero deletes the file.
     *
     * @implNote A file with more than one hard link is not truncated in place: its prefix is copied to a new file that is
     *     renamed over it, so the other links keep the old content. A file already of the requested size is left alone. A
     *     length larger than the current size is not an intended input: a shared file fails with an {@code IOException} in
     *     the copy, while an unshared file is extended by {@code setLength}.
     */
    static void truncate(Path p, long length) throws IOException {
        if (length == 0) {
            Files.deleteIfExists(p);
            return;
        }
        long cur = Files.size(p);
        if (cur == length) {
            return;
        }
        if (FileLinks.isShared(p)) {
            Path tmp = tempSibling(p, ".trunc~");
            copyPrefix(p, tmp, length);
            copyMode(p, tmp);
            move(tmp, p);
            return;
        }
        try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "rw")) {
            f.setLength(length);
        }
    }

    /**
     * Truncates {@code p}, which was just restored by {@link #restoreFrom}, to {@code length} bytes.
     *
     * @implNote When the only two names of the inode are {@code p} and the backup, the truncation is done in place: the backup
     *     is about to be deleted anyway, and if the process dies and the step is applied again the backup is never shorter
     *     than the recorded length. Otherwise this behaves like {@link #truncate}.
     */
    static void truncateRestored(Path p, Path backup, long length) throws IOException {
        if (length == 0 || FileLinks.count(p) != 2 || !Files.isSameFile(p, backup)) {
            truncate(p, length);
        } else if (Files.size(p) != length) {
            try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "rw")) {
                f.setLength(length);
            }
        }
    }

    /** Copies the POSIX permissions of {@code from} to {@code to}; a failure is ignored. */
    static void copyMode(Path from, Path to) {
        try {
            Files.setPosixFilePermissions(to, Files.getPosixFilePermissions(from));
        } catch (IOException | UnsupportedOperationException e) {
            // the content is correct even when the mode cannot be copied
        }
    }
}
