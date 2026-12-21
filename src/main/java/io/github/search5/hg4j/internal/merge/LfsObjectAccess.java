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

import io.github.search5.hg4j.internal.common.DeclaredBuffer;
import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.IOException;
import io.github.search5.hg4j.internal.lfs.LfsContent;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.lfs.ObjectStoreException;
import io.github.search5.hg4j.internal.lfs.PointerFormatException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Access to LFS objects for a merge.
 *
 * @apiNote Only the object directory of this repository is consulted; the user cache and the network are not. A missing or
 *     corrupt object is reported as a {@link MergeModel.Refused} of kind {@code LFS_MISSING}.
 */
public interface LfsObjectAccess {
    /**
     * Returns the object size named by a pointer.
     *
     * @param pointer pointer text
     * @return the size in the pointer, or the pointer's own length when it cannot be parsed
     */
    long size(byte[] pointer);

    /**
     * Reads the whole content of an object.
     *
     * @param path file path, used in error reports
     * @param pointer pointer text
     * @return the object content
     * @throws IOException on read failure
     * @throws MergeModel.Refused ({@code LFS_MISSING}) when the pointer has no oid, the object is missing or corrupt;
     *     ({@code TOO_LARGE}) when the object does not fit in an array
     */
    byte[] read(String path, byte[] pointer) throws IOException;

    /**
     * Opens the object content as a stream, without collecting it on the heap.
     *
     * @param path file path, used in error reports
     * @param pointer pointer text
     * @return an input stream over the content; the caller closes it
     * @throws IOException on read failure
     * @throws MergeModel.Refused ({@code LFS_MISSING}) when the object is missing or corrupt
     * @implSpec The default wraps the result of {@link #read}.
     */
    default InputStream open(String path, byte[] pointer) throws IOException {
        return new java.io.ByteArrayInputStream(read(path, pointer));
    }

    /**
     * Checks whether the object a pointer names exists, without reading it.
     *
     * @param path file path, used in the report
     * @param pointer pointer text
     * @return what is missing, or {@code null} when the object file exists
     */
    MergeModel.Refused.@org.jspecify.annotations.Nullable Missing probe(String path, byte[] pointer);

    /**
     * Creates an implementation that reads only the object directory of the repository.
     *
     * @param objectsDir the {@code .hg/store/lfs/objects} directory
     * @return the access object
     */
    static LfsObjectAccess local(Path objectsDir) {
        LfsObjectDir dir = LfsObjectDir.at(objectsDir);
        return new LfsObjectAccess() {
            @Override
            public long size(byte[] pointer) {
                try {
                    return LfsPointer.parse(pointer).size();
                } catch (PointerFormatException e) {
                    return pointer.length;
                }
            }

            @Override
            public MergeModel.Refused.@org.jspecify.annotations.Nullable Missing probe(String path, byte[] pointer) {
                try {
                    LfsPointer p = LfsPointer.parse(pointer);
                    return Files.isRegularFile(dir.path(p.oid())) ? null : new MergeModel.Refused.Missing(path, p.oid(), p.size());
                } catch (PointerFormatException e) {
                    return new MergeModel.Refused.Missing(path, null, -1);
                }
            }

            @Override
            public InputStream open(String path, byte[] pointer) throws IOException {
                LfsPointer p = parse(path, pointer);
                String oid = p.oid();
                if (!Files.isRegularFile(dir.path(oid))) {
                    throw missing(path, p);
                }
                try {
                    return LfsContent.open(dir, oid, p.size());
                } catch (ObjectStoreException e) {
                    throw corrupt(path, p);
                }
            }

            private LfsPointer parse(String path, byte[] pointer) {
                try {
                    return LfsPointer.parse(pointer);
                } catch (PointerFormatException e) {
                    MergeModel.Refused r = new MergeModel.Refused(HgErrorKind.LFS_MISSING, "lfs pointer without object id");
                    r.paths().add(path);
                    r.missing().add(new MergeModel.Refused.Missing(path, null, -1));
                    throw r;
                }
            }

            private MergeModel.Refused missing(String path, LfsPointer p) {
                MergeModel.Refused r = new MergeModel.Refused(HgErrorKind.LFS_MISSING, "lfs object is missing: " + p.oid() + " (" + path + ")");
                r.paths().add(path);
                r.missing().add(new MergeModel.Refused.Missing(path, p.oid(), p.size()));
                return r;
            }

            private MergeModel.Refused corrupt(String path, LfsPointer p) {
                MergeModel.Refused r = new MergeModel.Refused(HgErrorKind.LFS_MISSING, "lfs object is corrupt: " + p.oid() + " (" + path + ")");
                r.paths().add(path);
                r.missing().add(new MergeModel.Refused.Missing(path, p.oid(), p.size()));
                return r;
            }

            /**
             * Reads exactly {@code size} bytes of an object.
             *
             * @implNote The size in the pointer only pre-sizes the buffer (it still grows by what is actually read), so a correct
             *     size avoids holding two copies of the text while copying. An object that ends early or has extra bytes is
             *     reported as corrupt; a size that is negative or above the array limit is refused as {@code TOO_LARGE}.
             */
            private byte[] readExactly(InputStream in, long size, String path, LfsPointer p) throws IOException {
                if (size < 0 || size > Integer.MAX_VALUE - 8) {
                    MergeModel.Refused r = new MergeModel.Refused(HgErrorKind.TOO_LARGE, "lfs object is too large to merge: " + p.oid() + " (" + path + ")");
                    r.paths().add(path);
                    throw r;
                }
                DeclaredBuffer out = new DeclaredBuffer(size);
                byte[] chunk = new byte[1 << 16];
                long left = size;
                while (left > 0) {
                    int n = in.read(chunk, 0, (int) Math.min(chunk.length, left));
                    if (n < 0) {
                        throw corrupt(path, p);
                    }
                    out.write(chunk, 0, n);
                    left -= n;
                }
                if (in.read() >= 0) {
                    throw corrupt(path, p);
                }
                return out.toByteArray();
            }

            @Override
            public byte[] read(String path, byte[] pointer) throws IOException {
                LfsPointer p;
                try {
                    p = LfsPointer.parse(pointer);
                } catch (PointerFormatException e) {
                    MergeModel.Refused r = new MergeModel.Refused(HgErrorKind.LFS_MISSING, "lfs pointer without object id");
                    r.paths().add(path);
                    r.missing().add(new MergeModel.Refused.Missing(path, null, -1));
                    throw r;
                }
                String oid = p.oid();
                if (!Files.isRegularFile(dir.path(oid))) {
                    MergeModel.Refused r = new MergeModel.Refused(HgErrorKind.LFS_MISSING, "lfs object is missing: " + oid + " (" + path + ")");
                    r.paths().add(path);
                    r.missing().add(new MergeModel.Refused.Missing(path, oid, p.size()));
                    throw r;
                }
                try (InputStream in = LfsContent.open(dir, oid, p.size())) {
                    return readExactly(in, p.size(), path, p);
                } catch (ObjectStoreException e) {
                    MergeModel.Refused r = new MergeModel.Refused(HgErrorKind.LFS_MISSING, "lfs object is corrupt: " + oid + " (" + path + ")");
                    r.paths().add(path);
                    r.missing().add(new MergeModel.Refused.Missing(path, oid, p.size()));
                    throw r;
                }
            }
        };
    }
}
