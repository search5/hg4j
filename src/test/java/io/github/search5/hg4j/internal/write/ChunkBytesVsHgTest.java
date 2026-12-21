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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 8.5 P-1, P-1a, P-1b (test items): commits the same content as one file and compares, byte for byte, the first chunk real hg 7.2 stored
 * with the chunk this library stored. zlib uses the bytes of level 6 (P-1a); for zstd the frame header carries the content length when the
 * content is at most 1,000,000 bytes and does not when it is 1,000,001 bytes or more (P-1b, frame header descriptor {@code 60}/{@code a0}/{@code 00}).
 */
class ChunkBytesVsHgTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    /** Prose-like text (ordinary compressible text). */
    private static byte[] prose(int n) {
        String[] w = {"the", "server", "reads", "a", "revision", "from", "store", "and", "writes", "chunk", "with", "delta",
            "of", "manifest", "changelog", "hash"};
        Random r = new Random(n);
        StringBuilder sb = new StringBuilder();
        while (sb.length() < n) {
            sb.append(w[r.nextInt(w.length)]).append(r.nextInt(8) == 0 ? "\n" : " ");
        }
        return sb.substring(0, n).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] repeated(int n) {
        byte[] b = new byte[n];
        byte[] unit = "abcdefghijklmnopqrstuvwxyz0123456789 hello zstd frame\n".getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < n; i++) {
            b[i] = unit[i % unit.length];
        }
        return b;
    }

    /** The chunk of the first file revision of a new repository, exactly as stored. */
    private static byte[] firstChunk(Path repo) throws IOException {
        Path i = repo.resolve(".hg/store/data/f.txt.i");
        byte[] idx = Files.readAllBytes(i);
        int header = ByteBuffer.wrap(idx).getInt(0);
        int len = ByteBuffer.wrap(idx).getInt(8);
        if ((header & 0x10000) != 0) {
            return Arrays.copyOfRange(idx, 64, 64 + len);
        }
        byte[] d = Files.readAllBytes(repo.resolve(".hg/store/data/f.txt.d"));
        return Arrays.copyOf(d, len);
    }

    private static byte[] viaHg(Path work, String comp, byte[] content, String name) throws Exception {
        TestHg.Out o = TestHg.run(work, "init", "--config", "format.revlog-compression=" + comp, name);
        assertThat(o.rc()).as(o.out()).isZero();
        Path repo = work.resolve(name);
        Files.write(repo.resolve("f.txt"), content);
        o = TestHg.run(repo, "add", "f.txt");
        assertThat(o.rc()).as(o.out()).isZero();
        o = TestHg.run(repo, "commit", "-m", "m");
        assertThat(o.rc()).as(o.out()).isZero();
        return firstChunk(repo);
    }

    private static byte[] viaLib(Path work, String comp, byte[] content, String name) throws Exception {
        TestHg.Out o = TestHg.run(work, "init", "--config", "format.revlog-compression=" + comp, name);
        assertThat(o.rc()).as(o.out()).isZero();
        Path repo = work.resolve(name);
        OpenOptions opts = OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        try (Hg hg = Hg.open(repo, opts)) {
            hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put("f.txt", FileContent.of(content), null)).call();
        }
        TestHg.Out v = TestHg.run(repo, "verify", "-q");
        assertThat(v.rc()).as(v.out()).isZero();
        return firstChunk(repo);
    }

    private void same(String comp, byte[] content, String label) throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("chunkvs");
        try {
            byte[] want = viaHg(work, comp, content, "h");
            byte[] got = viaLib(work, comp, content, "l");
            assertThat(got).as(label + " 조각 길이 hg=" + want.length).isEqualTo(want);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void P_1a_zlib_수준_6_바이트가_hg_와_같다() throws Exception {
        for (int n : new int[] {173, 636, 3388, 13382}) {
            same("zlib", prose(n), "문서 글 " + n);
        }
        byte[] z = new byte[201];
        Arrays.fill(z, (byte) 'a');
        z[0] = 0;
        same("zlib", z, "0x00 + a x200");
    }

    @Test
    void P_1_짧은_내용_경계는_hg_와_같다() throws Exception {
        for (int n : new int[] {43, 44, 45}) {
            byte[] a = new byte[n];
            Arrays.fill(a, (byte) 'a');
            same("zlib", a, "zlib a x" + n);
        }
        for (int n : new int[] {49, 50, 51}) {
            byte[] a = new byte[n];
            Arrays.fill(a, (byte) 'a');
            same("zstd", a, "zstd a x" + n);
        }
    }

    @Test
    void P_1b_zstd_프레임_서술자는_내용_길이_100만_경계로_갈린다() throws Exception {
        String[] want = {"60", "a0", "a0", "a0", "00", "00"};
        int[] sizes = {1000, 100000, 999999, 1000000, 1000001, 1500000};
        for (int k = 0; k < sizes.length; k++) {
            byte[] content = repeated(sizes[k]);
            Assumptions.assumeTrue(TestHg.available());
            Path work = SafeFiles.newTempDir("chunkvs");
            try {
                byte[] hg = viaHg(work, "zstd", content, "h");
                byte[] lib = viaLib(work, "zstd", content, "l");
                assertThat(hg[0] & 0xff).isEqualTo(0x28);
                assertThat(String.format("%02x", hg[4])).as("hg 서술자 " + sizes[k]).isEqualTo(want[k]);
                assertThat(String.format("%02x", lib[4])).as("우리 서술자 " + sizes[k]).isEqualTo(want[k]);
                assertThat(lib).as("조각 바이트 " + sizes[k] + " hg 길이 " + hg.length).isEqualTo(hg);
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }
}
