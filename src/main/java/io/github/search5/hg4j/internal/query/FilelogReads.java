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
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.internal.revlog.Filelog;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Entry point for other packages (signature reading and signing) to read the visible content of a filelog revision with the same
 * rules as {@code cat}.
 *
 * <p>A revision stored through LFS yields the content of the object, not the pointer. A missing object raises
 * {@link QueryException}; corruption raises {@link io.github.search5.hg4j.internal.error.RepoFormatException}.
 */
public final class FilelogReads {
    private FilelogReads() {}

    /**
     * Tells whether the revision is stored as an LFS pointer (the repository requires {@code lfs} and the external-storage
     * flag is set on the revision).
     *
     * @param st repository state
     * @param fl filelog of the file
     * @param frev filelog revision number
     * @return {@code true} if the content must be fetched from the LFS store
     */
    public static boolean isLfs(RepoState st, Filelog fl, int frev) {
        return FileContents.isLfs(st, fl.revlog(), frev);
    }

    /**
     * Streams the visible content of the revision to {@code out}.
     *
     * @param st repository state
     * @param fl filelog of the file
     * @param frev filelog revision number
     * @param path repository path, used only in error messages
     * @param out destination; not closed
     * @return number of bytes written
     * @throws IOException on read failure, a missing LFS object ({@link QueryException}) or corruption
     */
    public static long copy(RepoState st, Filelog fl, int frev, byte[] path, OutputStream out) throws IOException {
        return FileContents.copyRevision(st, fl, frev, path, out);
    }
}
