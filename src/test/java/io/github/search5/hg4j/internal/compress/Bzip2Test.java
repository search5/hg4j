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
package io.github.search5.hg4j.internal.compress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/** 직접 구현한 bzip2 해제기와 압축기(S16 Z-4, Z-7; S04 E-7, E-78). 독립 검증에 시스템의 bzip2 프로그램을 쓴다. */
class Bzip2Test {
    private static byte[] compress(byte[] data, int level) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bzip2OutputStream out = new Bzip2OutputStream(bo, level)) {
            out.write(data);
        }
        return bo.toByteArray();
    }

    private static byte[] decompress(byte[] data) throws IOException {
        try (InputStream in = new Bzip2InputStream(new ByteArrayInputStream(data))) {
            return in.readAllBytes();
        }
    }

    private static byte[] sample(String kind, int n, long seed) {
        Random r = new Random(seed);
        byte[] b = new byte[n];
        switch (kind) {
            case "random" -> r.nextBytes(b);
            case "text" -> {
                String[] w = {"changegroup ", "manifest ", "delta ", "revision\n", "node ", "p1 ", "p2 "};
                int i = 0;
                while (i < n) {
                    byte[] x = w[r.nextInt(w.length)].getBytes();
                    int k = Math.min(x.length, n - i);
                    System.arraycopy(x, 0, b, i, k);
                    i += k;
                }
            }
            case "zeros" -> { }
            case "runs" -> {
                int i = 0;
                while (i < n) {
                    int len = 1 + r.nextInt(600);
                    byte v = (byte) r.nextInt(3);
                    for (int k = 0; k < len && i < n; k++) {
                        b[i++] = v;
                    }
                }
            }
            default -> throw new IllegalArgumentException(kind);
        }
        return b;
    }

    private static byte[] external(byte[] in, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(false).start();
        Thread t = new Thread(() -> {
            try (var o = p.getOutputStream()) {
                o.write(in);
            } catch (IOException ignored) {
                // 상대가 먼저 끝남
            }
        });
        t.start();
        byte[] out = p.getInputStream().readAllBytes();
        t.join();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(String.join(" ", cmd)).isZero();
        return out;
    }

    @Test
    void emptyStream() throws Exception {
        byte[] c = compress(new byte[0], 9);
        assertThat(c).startsWith('B', 'Z', 'h', '9');
        assertThat(decompress(c)).isEmpty();
    }

    @Test
    void roundTripVariousInputs() throws Exception {
        for (String kind : new String[] {"random", "text", "zeros", "runs"}) {
            for (int n : new int[] {1, 2, 3, 4, 5, 255, 256, 259, 260, 1000, 70000, 250000}) {
                for (int level : new int[] {1, 5, 9}) {
                    byte[] d = sample(kind, n, n * 31L + level);
                    assertThat(decompress(compress(d, level))).as(kind + " " + n + " level " + level).isEqualTo(d);
                }
            }
        }
    }

    @Test
    void multipleBlocksRoundTrip() throws Exception {
        byte[] d = sample("text", 450_000, 7);
        byte[] c = compress(d, 1); // 100k 블록 여러 개
        assertThat(decompress(c)).isEqualTo(d);
        assertThat(c.length).isLessThan(d.length / 4);
    }

    @Test
    void systemBzip2ReadsOurOutput() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/bzip2")));
        for (String kind : new String[] {"random", "text", "runs", "zeros"}) {
            byte[] d = sample(kind, 300_000, 11);
            byte[] c = compress(d, 2);
            assertThat(external(c, "/usr/bin/bzip2", "-dc")).as(kind).isEqualTo(d);
        }
    }

    @Test
    void weReadSystemBzip2Output() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/bzip2")));
        for (String kind : new String[] {"random", "text", "runs", "zeros"}) {
            for (String lv : new String[] {"-1", "-9"}) {
                byte[] d = sample(kind, 1_200_000, 13);
                byte[] c = external(d, "/usr/bin/bzip2", "-c", lv);
                assertThat(decompress(c)).as(kind + lv).isEqualTo(d);
            }
        }
    }

    @Test
    void readsBundleBzip2Body() throws Exception {
        Path dir = Vectors.bundle("S04", "files.tar.xz").master();
        byte[] bz = Files.readAllBytes(dir.resolve("f/main-bz-v1.hg"));
        byte[] un = Files.readAllBytes(dir.resolve("f/main-un-v1.hg"));
        assertThat(Arrays.copyOf(bz, 6)).isEqualTo("HG10BZ".getBytes());
        // 머리의 BZ 두 글자가 bzip2 흐름의 첫 두 글자다
        byte[] body = Arrays.copyOfRange(bz, 4, bz.length);
        assertThat(decompress(body)).isEqualTo(Arrays.copyOfRange(un, 6, un.length));
    }

    @Test
    void corruptionIsRejected() throws Exception {
        byte[] d = sample("text", 50_000, 3);
        byte[] c = compress(d, 9);
        for (int pos : new int[] {20, c.length / 2, c.length - 8}) {
            byte[] bad = c.clone();
            bad[pos] ^= 0x10;
            assertThatThrownBy(() -> decompress(bad)).isInstanceOf(IOException.class);
        }
        byte[] notBz = c.clone();
        notBz[0] = 'X';
        assertThatThrownBy(() -> decompress(notBz)).isInstanceOf(IOException.class);
        byte[] badLevel = c.clone();
        badLevel[3] = '0';
        assertThatThrownBy(() -> decompress(badLevel)).isInstanceOf(IOException.class);
    }

    @Test
    void truncationIsEof() throws Exception {
        byte[] c = compress(sample("text", 50_000, 4), 9);
        for (int cut : new int[] {2, 4, 10, c.length / 2, c.length - 1}) {
            byte[] part = Arrays.copyOf(c, cut);
            assertThatThrownBy(() -> decompress(part)).isInstanceOf(EOFException.class);
        }
    }

    @Test
    void stopsAtEndOfFirstStream() throws Exception {
        byte[] one = compress(sample("text", 1000, 5), 9);
        byte[] two = new byte[one.length * 2];
        System.arraycopy(one, 0, two, 0, one.length);
        System.arraycopy(one, 0, two, one.length, one.length);
        // 첫 흐름이 끝나면 더 풀지 않는다(S04 E-78)
        assertThat(decompress(two)).hasSize(1000);
    }

    /** S04 E-87: 무작위화 표시(옛 bzip2 0.9.0 이하가 쓴 블록 표시)가 켜진 블록도 libbz2 처럼 푼다. 벡터는 libbz2 로 원문이 나오는 것을 확인해 만든 5000바이트. */
    @Test
    void randomisedBlockIsDecodedLikeLibbz2() throws Exception {
        byte[] packed = java.util.Base64.getDecoder().decode(
                "QlpoOTFBWSZTWfinL0GAAwnJgAAQf+A////4MAD4AxhMTQYIxDIwmGMJiaDBGIZGEwKUqhoZNBpoA0GmJqqDjVXLKh0VBoiswo6cwXVkpZKsyI"
                + "66g01BqqDsqDXUGtQ2ZA7hDvEPClmFLYIaKg8albcqyoPKoPOoPSoPWoPaoPeoPioPmoN1QfVQfdQflQftQb6g/irhlGYpZUHGoOVQf4u5Ipwo"
                + "SHxTl6CA");
        String line = "abcdefghijklmnopqrstuvwxyz0123456789\n";
        byte[] want = line.repeat(160).substring(0, 5000).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        try (var in = new Bzip2InputStream(new java.io.ByteArrayInputStream(packed))) {
            org.assertj.core.api.Assertions.assertThat(in.readAllBytes()).isEqualTo(want);
        }
    }
}
