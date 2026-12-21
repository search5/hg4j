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
package io.github.search5.hg4j.internal.lfs;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Builds test repositories: the filelog revision of the reference repository {@code plain} (a single file
 * {@code a}) is turned into an LFS pointer revision. The revision flag {@code 0x2000} is set, the stored text is
 * replaced by the pointer, and the {@code lfs} requirement is added. The node of that revision is left unchanged
 * because the LFS read layer does not verify the node (S01 F-24). No object file is created.
 */
public final class LfsFixture {
    private LfsFixture() {}

    /** Creates the repository directory {@code name} under {@code parent}; the path {@code a} in it is the pointer file. */
    public static Path pointerRepo(Path parent, String name, LfsPointer pointer) throws IOException {
        return rawRepo(parent, name, pointer.toBytes());
    }

    /** Same as above, but the stored text is supplied verbatim, which allows building an unreadable pointer. */
    public static Path rawRepo(Path parent, String name, byte[] text) throws IOException {
        Path copy = Vectors.bundle("S09", "repos.tar.xz").freshCopy("plain");
        Path repo = parent.resolve(name);
        Files.move(copy.resolve("plain"), repo);
        SafeFiles.deleteTree(copy);
        Files.writeString(repo.resolve(".hg/store/requires"), "lfs\n", StandardCharsets.ISO_8859_1, StandardOpenOption.APPEND);
        Path index = repo.resolve(".hg/store/data/a.i");
        byte[] old = Files.readAllBytes(index);
        byte[] out = new byte[64 + 1 + text.length];
        System.arraycopy(old, 0, out, 0, 64);
        out[6] = 0x20;
        out[7] = 0;
        ByteBuffer.wrap(out).putInt(8, 1 + text.length).putInt(12, text.length);
        out[64] = 'u';
        System.arraycopy(text, 0, out, 65, text.length);
        Files.write(index, out);
        return repo;
    }

    /** Returns a stream of {@code length} deterministic pseudo-random bytes; the same arguments always yield the same bytes. */
    public static InputStream generated(long length, long seed) {
        return new InputStream() {
            long served;
            long state = seed * 0x9E3779B97F4A7C15L + 1;
            final byte[] block = new byte[8];
            int at = 8;

            private int next() {
                if (at == 8) {
                    state ^= state << 13;
                    state ^= state >>> 7;
                    state ^= state << 17;
                    ByteBuffer.wrap(block).putLong(0, state);
                    at = 0;
                }
                return block[at++] & 0xff;
            }

            @Override
            public int read() {
                return served++ < length ? next() : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (served >= length) {
                    return -1;
                }
                int n = (int) Math.min(len, length - served);
                for (int i = 0; i < n; i++) {
                    b[off + i] = (byte) next();
                }
                served += n;
                return n;
            }
        };
    }
}
