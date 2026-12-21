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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Derives the permissions of newly created files and directories from the permissions of the {@code store} directory.
 *
 * <p>A new file gets the store mode with the execute bits removed ({@code mode & 0666}); a new directory gets the store mode
 * unchanged, including the setgid and sticky bits. The process umask is ignored. Files and directories that already existed
 * are never touched.
 *
 * @apiNote On a file system whose permissions cannot be read or changed (non-POSIX), every operation is a no-op.
 * @implNote Modes are read and written through the {@code unix:mode} attribute without following links. A failure to change
 *     a mode is swallowed because the content written is still correct.
 */
public final class CreateModes {
    private static final String MODE = "unix:mode";
    private static final int PERMISSION_BITS = 07777;

    private final int mode;

    private CreateModes(int mode) {
        this.mode = mode;
    }

    /**
     * Reads the permissions of the store directory.
     *
     * @param storeDir the {@code store} directory
     * @return the mode source, or {@code null} when the permissions cannot be read (callers then skip all adjustments)
     */
    public static CreateModes of(Path storeDir) {
        Integer m = read(storeDir);
        return m == null ? null : new CreateModes(m & PERMISSION_BITS);
    }

    /** Returns the {@code unix:mode} of {@code p} without following links, or {@code null} when it is unavailable. */
    static Integer read(Path p) {
        try {
            return (Integer) Files.getAttribute(p, MODE, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return null;
        }
    }

    /** Sets the permission bits of {@code p}; a failure is ignored. */
    static void set(Path p, int mode) {
        try {
            Files.setAttribute(p, MODE, mode & PERMISSION_BITS, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            // the content is correct even when the mode cannot be changed
        }
    }

    /** Returns the mode for a new file: the store mode without execute bits. */
    int fileMode() {
        return mode & 0666;
    }

    /** Returns the mode for a new directory: the store mode unchanged. */
    int dirMode() {
        return mode;
    }

    /**
     * Gives a newly created file the new-file mode; does nothing when the file is gone or already has that mode.
     *
     * @param f the new file
     */
    public void applyFile(Path f) {
        Integer cur = read(f);
        if (cur != null && (cur & PERMISSION_BITS) != fileMode()) {
            set(f, fileMode());
        }
    }

    /**
     * Gives a newly created directory the new-directory mode; does nothing when it already has that mode.
     *
     * @param d the new directory
     */
    public void applyDir(Path d) {
        Integer cur = read(d);
        if (cur != null && (cur & PERMISSION_BITS) != dirMode()) {
            set(d, dirMode());
        }
    }

    /** Copies the mode of the existing file {@code from} to {@code to}, the file that is about to replace it. */
    static void copy(Path from, Path to) {
        Integer m = read(from);
        if (m != null) {
            set(to, m);
        }
    }
}
