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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 Q-5, C-2: when real hg and this library store the same two revisions (a previous revision and an edited one), compares the storage size added
 * by the second revision. Passing means this library is at most 1.25 times hg plus 4096 bytes (a per-revlog criterion of Q-5). The measurement table goes
 * to standard output (tag measure, {@code gradlew measureTest --tests '*DeltaSizeVsHgTest'}).
 */
class DeltaSizeVsHgTest {
    private interface Edit {
        byte[] apply(byte[] a, Random r);
    }

    private static byte[] insert(byte[] t, int at, byte[] x) {
        byte[] r = new byte[t.length + x.length];
        System.arraycopy(t, 0, r, 0, at);
        System.arraycopy(x, 0, r, at, x.length);
        System.arraycopy(t, at, r, at + x.length, t.length - at);
        return r;
    }

    private static byte[] cut(byte[] t, int at, int len) {
        byte[] r = new byte[t.length - len];
        System.arraycopy(t, 0, r, 0, at);
        System.arraycopy(t, at + len, r, at, t.length - at - len);
        return r;
    }

    private static byte[] randomBytes(Random r, int n) {
        byte[] b = new byte[n];
        r.nextBytes(b);
        return b;
    }

    /** Text whose lines differ from one another (ordinary compressible text). */
    private static byte[] text(Random r, int bytes) {
        String[] words = {"alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta", "theta", "iota", "kappa", "lambda"};
        StringBuilder sb = new StringBuilder(bytes + 100);
        long n = 0;
        while (sb.length() < bytes) {
            sb.append("line ").append(n++).append(' ');
            for (int w = 0; w < 6; w++) {
                sb.append(words[r.nextInt(words.length)]).append(' ');
            }
            sb.append('\n');
        }
        return sb.substring(0, bytes).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static int lineStart(byte[] t, int at) {
        int i = at;
        while (i > 0 && t[i - 1] != '\n') {
            i--;
        }
        return i;
    }

    private static long dataSize(Path hgDir) throws IOException {
        try (Stream<Path> s = Files.walk(hgDir.resolve("store/data"))) {
            long t = 0;
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isRegularFile(p) && !p.getFileName().toString().startsWith("undo")) {
                    t += Files.size(p); // undo.* files are rollback backups, not stored size
                }
            }
            return t;
        }
    }

    private record Row(String name, long mib, long hg, long ours) {}

    private Row run(String name, int bytes, boolean textual, Edit edit) throws Exception {
        Random r = new Random(name.hashCode());
        byte[] a = textual ? text(r, bytes) : randomBytes(r, bytes);
        byte[] b = edit.apply(a, r);
        Path work = SafeFiles.newTempDir("dsz");
        try {
            Path fa = work.resolve("a.bin");
            Path fb = work.resolve("b.bin");
            Files.write(fa, a);
            Files.write(fb, b);
            // Real hg
            Path hr = work.resolve("hgrepo");
            assertThat(TestHg.run(work, "init", hr.toString()).rc()).isZero();
            Files.write(hr.resolve("f.bin"), a);
            assertThat(TestHg.run(hr, "commit", "-A", "-m", "a", "-d", "0 0").rc()).isZero();
            long hg0 = dataSize(hr.resolve(".hg"));
            Files.write(hr.resolve("f.bin"), b);
            assertThat(TestHg.run(hr, "commit", "-m", "b", "-d", "1 0").rc()).isZero();
            long hgGrowth = dataSize(hr.resolve(".hg")) - hg0;
            // This library
            RepoBuilder repo = new RepoBuilder();
            try {
                int r0 = repo.commitBigFile("f.bin", fa, a.length, -1, 1L);
                long o0 = dataSize(repo.hgDir());
                repo.commitBigFile("f.bin", fb, b.length, r0, 2L);
                long ourGrowth = dataSize(repo.hgDir()) - o0;
                TestHg.Out v = repo.hg("verify");
                assertThat(v.rc()).as(v.out()).isZero();
                return new Row(name, bytes >> 20, hgGrowth, ourGrowth);
            } finally {
                repo.cleanup();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    @Tag("measure")
    void 둘째_개정의_저장_증가를_hg_와_견준다() throws Exception {
        assumeTrue(TestHg.available());
        List<Row> rows = new ArrayList<>();
        for (int mib : new int[] {8, 48}) {
            int n = mib << 20;
            String sz = "[" + mib + "MiB]";
            rows.add(run("무작위 이진, 가운데 1000바이트 끼움" + sz, n, false, (a, r) -> insert(a, a.length / 2, randomBytes(r, 1000))));
            rows.add(run("무작위 이진, 가운데 100KB 지움" + sz, n, false, (a, r) -> cut(a, a.length / 3, 100_000)));
            rows.add(run("무작위 이진, 7바이트 바꿈" + sz, n, false, (a, r) -> {
                byte[] t = a.clone();
                for (int i = 0; i < 7; i++) {
                    t[a.length / 2 + i] ^= 0x5a;
                }
                return t;
            }));
            rows.add(run("글, 줄 50개 끼움" + sz, n, true, (a, r) -> insert(a, lineStart(a, a.length / 2), text(r, 3500))));
            rows.add(run("글, 줄 50개 지움" + sz, n, true, (a, r) -> {
                int s = lineStart(a, a.length / 2);
                int e = s;
                for (int k = 0; k < 50; k++) {
                    while (a[e] != '\n') {
                        e++;
                    }
                    e++;
                }
                return cut(a, s, e - s);
            }));
            rows.add(run("글, 20군데 한 줄씩 바꿈" + sz, n, true, (a, r) -> {
                byte[] t = a;
                for (int k = 1; k <= 20; k++) {
                    int s = lineStart(t, t.length / 21 * k);
                    int e = s;
                    while (t[e] != '\n') {
                        e++;
                    }
                    t = insert(cut(t, s, e - s), s, ("changed " + k + " line xyz").getBytes(StandardCharsets.ISO_8859_1));
                }
                return t;
            }));
            rows.add(run("글, 맨 뒤에 줄 추가" + sz, n, true, (a, r) -> insert(a, a.length, text(r, 200))));
        }
        StringBuilder sb = new StringBuilder("DELTA-VS-HG\n");
        for (Row w : rows) {
            sb.append(String.format("DELTA-VS-HG | %-48s | hg %9d | ours %9d | ratio %.2f%n", w.name(), w.hg(), w.ours(),
                    w.hg() == 0 ? 0.0 : (double) w.ours() / w.hg()));
        }
        System.out.println(sb);
        for (Row w : rows) {
            assertThat(w.ours()).as(w.name()).isLessThanOrEqualTo((long) (w.hg() * 1.25) + 4096);
        }
    }
}
