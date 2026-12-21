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

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** A revision holding one virtual file filled with zeros (streamed, never loaded into the heap), with {@code tail} appended at the end. */
final class VirtualRevision implements Filesets.Revision {
    private final long size;
    private final byte[] tail;

    VirtualRevision(long zeros, byte[] tail) {
        this.size = zeros + tail.length;
        this.tail = tail;
    }

    private long zeros() {
        return size - tail.length;
    }

    @Override
    public List<byte[]> paths() {
        return List.of("big".getBytes(StandardCharsets.ISO_8859_1));
    }

    @Override
    public String flag(byte[] path) {
        return "";
    }

    @Override
    public long size(byte[] path) {
        return size;
    }

    @Override
    public InputStream open(byte[] path) {
        return new InputStream() {
            private long pos;

            @Override
            public int read() {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= size) {
                    return -1;
                }
                int n = (int) Math.min(len, size - pos);
                for (int i = 0; i < n; i++) {
                    long p = pos + i;
                    b[off + i] = p < zeros() ? 0 : tail[(int) (p - zeros())];
                }
                pos += n;
                return n;
            }
        };
    }

    @Override
    public String contentId(byte[] path) {
        return "x";
    }

    @Override
    public byte[] copySource(byte[] path) {
        return null;
    }

    @Override
    public Filesets.Revision parent() {
        return FixtureRevision.EMPTY;
    }

    @Override
    public Filesets.Revision resolve(String name) {
        throw new HgInputException(HgInputException.Kind.INVALID_PATTERN, "unknown revision");
    }
}
