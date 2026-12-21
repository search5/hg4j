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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** S16 L-1, L-2: large inputs are processed as streams under a JVM with {@code -Xmx256m} (no OOM). */
@Tag("heavy")
class S16HeavyTest {
    private static final long MIB = 1L << 20;

    @Test
    void 이백오십육_MiB_파일의_grep_은_창으로_흘려_끝의_일치를_찾는다() throws Exception {
        VirtualRevision rev = new VirtualRevision(256 * MIB, "needle\n".getBytes(StandardCharsets.ISO_8859_1));
        FileMatcher m = Filesets.matcher("grep('needle$')", rev, null);
        assertThat(m.matches("big".getBytes(StandardCharsets.ISO_8859_1))).isTrue();
        FileMatcher none = Filesets.matcher("grep('absent')", rev, null);
        assertThat(none.matches("big".getBytes(StandardCharsets.ISO_8859_1))).isFalse();
        FileMatcher size = Filesets.matcher("size('>200m')", rev, null);
        assertThat(size.matches("big".getBytes(StandardCharsets.ISO_8859_1))).isTrue();
    }

    /** A virtual base filled with zeros. */
    private static final class ZeroBase implements DeltaCodec.BaseSource {
        private final long length;

        ZeroBase(long length) {
            this.length = length;
        }

        @Override
        public long length() {
            return length;
        }

        @Override
        public void readFully(long position, byte[] dst, int off, int len) {
            java.util.Arrays.fill(dst, off, off + len, (byte) 0);
        }
    }

    /** Only counts the bytes and checks the byte at the given position. */
    private static final class CheckingOut extends OutputStream {
        long count;
        long mismatches;
        private final long patchAt;
        private final byte[] patch;

        CheckingOut(long patchAt, byte[] patch) {
            this.patchAt = patchAt;
            this.patch = patch;
        }

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            for (int i = 0; i < len; i++) {
                long p = count + i;
                int expected = p >= patchAt && p < patchAt + patch.length ? patch[(int) (p - patchAt)] : 0;
                if (b[off + i] != expected) {
                    mismatches++;
                }
            }
            count += len;
        }
    }

    @Test
    void 삼백_MiB_바탕에_delta_를_적용해도_힙이_바탕_크기에_비례하지_않는다() throws Exception {
        long length = 300 * MIB;
        byte[] patch = "PATCHED".getBytes(StandardCharsets.ISO_8859_1);
        long at = 150 * MIB;
        ByteBuffer d = ByteBuffer.allocate(12 + patch.length);
        d.putInt((int) at).putInt((int) (at + 4)).putInt(patch.length).put(patch);
        CheckingOut out = new CheckingOut(at, patch);
        DeltaCodec.apply(new ZeroBase(length), new ByteArrayInputStream(d.array()), out);
        assertThat(out.count).isEqualTo(length - 4 + patch.length);
        // bytes after the patch are shifted by one, so only the part before the patch is checked (after it everything is zero and compares equal)
        assertThat(out.mismatches).isZero();
    }

    @Test
    void 백_MiB_0_압축_조각은_작은_한도에서_즉시_중단한다() {
        byte[] zeros = new byte[100 * (int) MIB];
        for (Chunks.Method m : Chunks.Method.values()) {
            byte[] chunk = Chunks.make(m, zeros, 3);
            assertThat(chunk.length).isLessThan(2_000_000);
            assertThatThrownBy(() -> Chunks.unchunk(chunk, 1 * MIB)).isInstanceOf(HgInputException.class);
        }
    }

    @Test
    void 큰_글_두_개의_delta_만들기는_힙이_입력의_몇_배_안이다() throws IOException {
        // change only a few places in a 40 MiB text (with line breaks)
        StringBuilder sb = new StringBuilder(41 << 20);
        for (int i = 0; sb.length() < (40 << 20); i++) {
            sb.append("line number ").append(i).append(" of the big manifest-like text\n");
        }
        byte[] base = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
        sb = null;
        byte[] text = base.clone();
        text[10_000_000] = 'X';
        text[30_000_000] = 'Y';
        byte[] delta = DeltaCodec.make(base, text, true);
        assertThat(delta.length).isLessThan(20_000);
        assertThat(DeltaCodec.apply(base, delta)).isEqualTo(text);
    }
}
