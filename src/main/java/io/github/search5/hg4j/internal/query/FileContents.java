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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.lfs.LargefileDir;
import io.github.search5.hg4j.internal.lfs.LfsContent;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.lfs.ObjectDir;
import io.github.search5.hg4j.internal.lfs.ObjectStoreException;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.lfs.PointerFormatException;
import io.github.search5.hg4j.internal.lfs.Standin;
import io.github.search5.hg4j.internal.revlog.Filelog;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.util.HexFormat;
import java.util.List;

/**
 * Reads file content: filelog revisions, LFS objects and largefiles.
 *
 * <p>Everything is verified while it is read. Only the repository's own object directories are consulted; the user cache is
 * never read and nothing is written.
 *
 * @implNote Content is streamed, so heap use does not grow with file size (except {@link #bytes}, which allocates the declared
 *     length once).
 */
final class FileContents {
    private FileContents() {}

    /** Oid and size read from an LFS pointer (a largefile uses its hash as {@code oid} and -1 as {@code size}). */
    record Pointer(String oid, long size) {}

    /** Streams the content of one file revision to {@code out}; {@code path} is used in error messages. Returns the byte count. */
    static long copy(RepoState st, byte[] storedPath, String nodeHex, byte[] path, OutputStream out) throws IOException {
        Filelog fl = st.filelog(storedPath);
        int frev = fl.revlog().find(HexFormat.of().parseHex(nodeHex));
        if (frev < 0) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, "a file revision named by a manifest is missing");
        }
        return copyRevision(st, fl, frev, path, out);
    }

    /**
     * Collects the same content as {@link #copy} into a byte array.
     *
     * @implNote The buffer is allocated once with the declared length, which avoids the copies of a buffer that grows by
     *     doubling from 256 bytes and the final extra copy (peak heap and time matter for a 16 MB text).
     */
    static byte[] bytes(RepoState st, byte[] storedPath, String nodeHex) throws IOException {
        Filelog fl = st.filelog(storedPath);
        int frev = fl.revlog().find(HexFormat.of().parseHex(nodeHex));
        if (frev < 0) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, "a file revision named by a manifest is missing");
        }
        io.github.search5.hg4j.internal.common.DeclaredBuffer out =
                new io.github.search5.hg4j.internal.common.DeclaredBuffer(fl.revlog().fullLength(frev));
        copyRevision(st, fl, frev, storedPath, out);
        return out.toByteArray();
    }

    /** Content of one filelog revision; an LFS pointer is replaced by streaming the object it names. */
    static long copyRevision(RepoState st, Filelog fl, int frev, byte[] path, OutputStream out) throws IOException {
        if (isLfs(st, fl.revlog(), frev)) {
            Pointer p = pointer(fl.revlog(), frev, path);
            return copyObject(LfsObjectDir.of(st.repo().layout()), p, path, false, out);
        }
        return fl.content(frev, out);
    }

    /** Tells whether the repository requires {@code lfs} and the external-storage flag is set on the revision. */
    static boolean isLfs(RepoState st, Revlog fileLog, int frev) {
        return st.repo().requirements().contains("lfs") && (fileLog.flags(frev) & Revlog.FLAG_EXTSTORED) != 0;
    }

    /**
     * Parses the LFS pointer stored in the revision.
     *
     * @throws RepoFormatException with {@code CORRUPT} if the pointer is too long or malformed
     */
    static Pointer pointer(Revlog fileLog, int frev, byte[] path) throws IOException {
        // Check the length first so that an arbitrarily long stored text from someone else is never collected whole.
        if (fileLog.fullLength(frev) > LfsPointer.MAX_TEXT_BYTES) {
            throw corrupt(path);
        }
        try {
            LfsPointer p = LfsPointer.parse(fileLog.rawText(frev));
            return new Pointer(p.oid(), p.size());
        } catch (PointerFormatException e) {
            throw corrupt(path);
        }
    }

    private static RepoFormatException corrupt(byte[] path) {
        return new RepoFormatException(HgErrorKind.CORRUPT, "corrupted LFS pointer for "
                + io.github.search5.hg4j.internal.common.TextDecoding.decode(path, java.nio.charset.StandardCharsets.ISO_8859_1));
    }

    /**
     * Returns the hash named by a largefile standin (its content: 40 lowercase hex digits with surrounding ASCII whitespace
     * removed). A malformed standin raises {@code CORRUPT} without building a file path.
     */
    static String standinHash(RepoState st, Filelog standinLog, int frev, byte[] path) throws IOException {
        String hash;
        if (isLfs(st, standinLog.revlog(), frev)) {
            // A standin stored through LFS is the content of the object; a missing object is reported as such.
            Pointer p = pointer(standinLog.revlog(), frev, path);
            try {
                hash = Standin.readStoredHash(LfsObjectDir.of(st.repo().layout()), p.oid(), p.size());
            } catch (NoSuchFileException e) {
                throw missing(path, p.oid(), p.size(), false);
            }
        } else {
            hash = Standin.readHash(standinLog, frev);
        }
        if (hash == null) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, "malformed largefile standin for "
                    + io.github.search5.hg4j.internal.common.TextDecoding.decode(path, java.nio.charset.StandardCharsets.ISO_8859_1));
        }
        return hash;
    }

    /** Streams largefile content; the hash comes from the standin and the content is verified with SHA-1. */
    static long copyLargefile(RepoState st, byte[] standinPath, String standinNodeHex, byte[] shownPath, OutputStream out)
            throws IOException {
        Filelog fl = st.filelog(standinPath);
        int frev = fl.revlog().find(HexFormat.of().parseHex(standinNodeHex));
        if (frev < 0) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, "a file revision named by a manifest is missing");
        }
        String hash = standinHash(st, fl, frev, shownPath);
        return copyObject(LargefileDir.of(st.repo().layout()), new Pointer(hash, -1), shownPath, true, out);
    }

    /** Size of a largefile (its file length); a missing object raises the missing-object error. */
    static long largefileSize(RepoState st, byte[] standinPath, String standinNodeHex, byte[] shownPath) throws IOException {
        Filelog fl = st.filelog(standinPath);
        int frev = fl.revlog().find(HexFormat.of().parseHex(standinNodeHex));
        if (frev < 0) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, "a file revision named by a manifest is missing");
        }
        String hash = standinHash(st, fl, frev, shownPath);
        try {
            return Files.size(LargefileDir.of(st.repo().layout()).path(hash));
        } catch (NoSuchFileException e) {
            throw missing(shownPath, hash, -1, true);
        }
    }

    private static QueryException missing(byte[] path, String oid, long size, boolean largefile) {
        String shown = io.github.search5.hg4j.internal.common.TextDecoding.decode(path, java.nio.charset.StandardCharsets.ISO_8859_1);
        return new QueryException((largefile ? "large file" : "LFS object") + " is not in this repository: " + shown + " " + oid,
                List.of(new QueryException.MissingObject(shown, oid, size, largefile)));
    }

    private static long copyObject(ObjectDir dir, Pointer p, byte[] path, boolean largefile, OutputStream out) throws IOException {
        long n = 0;
        try (InputStream in = LfsContent.open(dir, p.oid(), p.size())) {
            byte[] buf = new byte[64 << 10];
            int r;
            // The stream must be read to the end: length and hash are verified there and a mismatch throws at the end, so short
            // or wrong content never ends as a success.
            while ((r = in.read(buf)) > 0) {
                out.write(buf, 0, r);
                n += r;
            }
        } catch (NoSuchFileException e) {
            throw missing(path, p.oid(), p.size(), largefile);
        } catch (ObjectStoreException e) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, (largefile ? "large file" : "LFS object")
                    + " content does not match its hash: " + io.github.search5.hg4j.internal.common.TextDecoding.decode(path, java.nio.charset.StandardCharsets.ISO_8859_1));
        }
        return n;
    }

    /**
     * Content length of a plain filelog revision: the index length minus the metadata header length.
     *
     * @implNote The body is not read; only the beginning is probed for the header. A censored revision is measured from its
     *     content instead.
     */
    static long plainSize(Filelog fl, int frev) throws IOException {
        Revlog rl = fl.revlog();
        long full = rl.fullLength(frev);
        if ((rl.flags(frev) & Revlog.FLAG_CENSORED) != 0) {
            return fl.content(frev).length;
        }
        if (full < 2) {
            return full;
        }
        HeadProbe probe = new HeadProbe();
        try {
            Filelog.probeHead(rl, frev, probe);
        } catch (HeadProbe.Done done) {
            // the header length is known
        }
        return full - probe.headerLength();
    }

    /**
     * Determines the length of a {@code \1\n ... \1\n} metadata header from the beginning of the content, then stops with
     * {@link Done} instead of reading on. A header longer than 16 MiB or unterminated within 16 MiB is {@code CORRUPT}.
     */
    private static final class HeadProbe extends OutputStream {
        static final class Done extends IOException {
            private static final long serialVersionUID = 1L;

            Done() {
                super("probe done");
            }
        }

        private byte[] buf = new byte[256];
        private int len;
        private int header = -1;

        int headerLength() {
            return header < 0 ? 0 : header;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int n) throws IOException {
            if (len + n > buf.length) {
                buf = java.util.Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
            }
            System.arraycopy(b, off, buf, len, n);
            len += n;
            if (len >= 2 && !(buf[0] == 1 && buf[1] == '\n')) {
                header = 0;
                throw new Done();
            }
            for (int i = 2; i + 1 < len; i++) {
                if (buf[i] == 1 && buf[i + 1] == '\n') {
                    if (i + 2 > (16 << 20)) {
                        throw new RepoFormatException(HgErrorKind.CORRUPT, "filelog metadata header is too long");
                    }
                    header = i + 2;
                    throw new Done();
                }
            }
            if (len > (16 << 20)) {
                throw new RepoFormatException(HgErrorKind.CORRUPT, "filelog metadata header is unterminated");
            }
        }
    }
}
