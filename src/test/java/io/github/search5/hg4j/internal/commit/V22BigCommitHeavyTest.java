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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** V22(S14 M-3, 정답 big 의 many-files): 2 GiB 한계 양쪽의 파일 커밋과 파일 20000개 커밋(-Xmx256m). */
@Tag("heavy")
class V22BigCommitHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** {@code size} 바이트의 0 을 흘리는 입력(압축이 잘 되어 디스크를 아낀다). */
    private static FileContent zeros(long size) {
        return () -> new InputStream() {
            private long left = size;

            @Override
            public int read() {
                return left-- > 0 ? 0 : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (left <= 0) {
                    return -1;
                }
                int n = (int) Math.min(len, left);
                java.util.Arrays.fill(b, off, off + n, (byte) 0);
                left -= n;
                return n;
            }
        };
    }

    @Test
    void 파일_20000개를_한_커밋에_담고_하나만_고친_다음_커밋을_만든다() throws Exception {
        Path work = SafeFiles.newTempDir("v22big");
        try {
            Path dir = work.resolve("r");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            try (Hg hg = Hg.open(dir, options())) {
                var c = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("many").setDate(WHEN);
                for (int i = 0; i < 20000; i++) {
                    c.addChange(new FileChange.Put("d" + (i % 100) + "/f" + i, FileContent.of(("content " + i + "\n").getBytes(StandardCharsets.UTF_8)), null));
                }
                long t0 = System.nanoTime();
                NodeId first = c.call().node();
                long ms = (System.nanoTime() - t0) / 1_000_000;
                System.out.println("many-files 20000 commit ms=" + ms);
                var second = hg.commit().setParent(new ParentSpec.Node(first)).setUser(USER).setMessage("one").setDate(WHEN)
                        .addChange(new FileChange.Put("d7/f7", FileContent.of("changed\n".getBytes(StandardCharsets.UTF_8)), null)).call();
                assertThat(second.node()).isNotEqualTo(first);
            }
            if (TestHg.available()) {
                // 같은 입력을 실제 hg 가 작업 사본에서 커밋하면 같은 changeset node 여야 한다(S14 기준)
                Path ref = work.resolve("ref");
                Files.createDirectories(ref);
                assertThat(TestHg.run(ref, "init", ".").rc()).isZero();
                for (int i = 0; i < 20000; i++) {
                    Path f = ref.resolve("d" + (i % 100) + "/f" + i);
                    Files.createDirectories(f.getParent());
                    Files.writeString(f, "content " + i + "\n");
                }
                assertThat(TestHg.run(ref, "add", "-q", ".").rc()).isZero();
                TestHg.Out c = TestHg.run(ref, "commit", "-m", "many", "-u", "t <t@x>", "-d", "1700000000 0");
                assertThat(c.rc()).as(c.out()).isZero();
                String expected = TestHg.run(ref, "log", "-r", "0", "-T", "{node}").out();
                assertThat(TestHg.run(dir, "log", "-r", "0", "-T", "{node}").out()).as("hg 가 만든 node 와 같다").isEqualTo(expected);
                assertThat(TestHg.run(dir, "verify", "-q").rc()).isZero();
                String files = TestHg.run(dir, "files", "-r", "0").out();
                assertThat(files.lines().count()).isEqualTo(20000);
                assertThat(TestHg.run(dir, "cat", "-r", "1", "d7/f7").out()).isEqualTo("changed\n");
                assertThat(TestHg.run(dir, "log", "-r", "1", "-T", "{files}").out()).isEqualTo("d7/f7");
                assertThat(TestHg.run(dir, "log", "-r", "0", "-T", "{files|count}").out()).isEqualTo("20000");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 이_GiB_한계_직전은_성공하고_직후는_toobig_이며_저장소를_바꾸지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("v22big");
        try {
            Path dir = work.resolve("r");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            try (Hg hg = Hg.open(dir, options())) {
                Path cl = dir.resolve(".hg/store/00changelog.i");
                long before = Files.exists(cl) ? Files.size(cl) : 0;
                for (long size : new long[] {Integer.MAX_VALUE, (long) Integer.MAX_VALUE + 1, (1L << 31) + 4096}) {
                    assertThatThrownBy(() -> hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("big").setDate(WHEN)
                            .addChange(new FileChange.Put("big", zeros(size), null)).call()).as("size " + size)
                            .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.TOO_BIG));
                    assertThat(Files.exists(cl) ? Files.size(cl) : 0).isEqualTo(before);
                    assertThat(Files.exists(dir.resolve(".hg/store/journal"))).isFalse();
                    try (var s = Files.list(dir.resolve(".hg"))) {
                        assertThat(s.map(p -> p.getFileName().toString()).filter(x -> x.startsWith("scratch-")).toList()).isEmpty();
                    }
                }
                // 직전: 줄지 않는 글에 붙는 u 한 바이트까지 32비트 안에 든다
                var ok = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("big").setDate(WHEN)
                        .addChange(new FileChange.Put("big", zeros(Integer.MAX_VALUE - 1L), null)).call();
                assertThat(ok.node()).isNotNull();
                assertThat(hg.verify().call().ok()).isTrue();
            }
            if (TestHg.available()) {
                assertThat(TestHg.run(dir, "verify", "-q").rc()).isZero();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** 같은 씨앗의 난수 {@code size} 바이트(줄지 않아 저장 조각에 {@code u} 가 붙는 글). */
    private static FileContent noise(long size) {
        return () -> new InputStream() {
            private final java.util.SplittableRandom random = new java.util.SplittableRandom(8012);
            private long left = size;

            @Override
            public int read() {
                byte[] b = new byte[1];
                return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (left <= 0) {
                    return -1;
                }
                int n = (int) Math.min(len, left);
                // 8바이트씩 꽉 찬 난수(바이트마다 256가지라 압축되지 않는다)
                for (int i = 0; i < n; i += 8) {
                    long v = random.nextLong();
                    for (int k = i; k < Math.min(n, i + 8); k++, v >>>= 8) {
                        b[off + k] = (byte) v;
                    }
                }
                left -= n;
                return n;
            }
        };
    }

    /**
     * 줄지 않는 2 GiB 직전 글은 {@code u} 를 붙여 저장하고 라이브러리 verify 가 통과한다. 실제 hg {@code verify} 는 2 GiB 에서
     * {@code ulimit -v 4000000} 안에 들지 못해 같은 모양의 1 GiB 글로 견준다.
     */
    @Test
    void 줄지_않는_이_GiB_직전_글도_저장한다() throws Exception {
        for (long size : new long[] {1L << 30, Integer.MAX_VALUE - 1L}) {
            Path work = SafeFiles.newTempDir("v22noise");
            try {
                Path dir = work.resolve("r");
                Hg.init().setDirectory(dir).setOptions(options()).call().close();
                try (Hg hg = Hg.open(dir, options())) {
                    hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("noise").setDate(WHEN)
                            .addChange(new FileChange.Put("big", noise(size), null)).call();
                    assertThat(hg.verify().call().ok()).isTrue();
                }
                try (var s = Files.walk(dir.resolve(".hg/store/data"))) {
                    // 저장 조각이 글보다 작지 않다(압축하지 않고 u 를 붙임)
                    assertThat(s.filter(Files::isRegularFile).mapToLong(f -> f.toFile().length()).sum()).isGreaterThan(size);
                }
                if (size == 1L << 30 && TestHg.available()) {
                    TestHg.Out o = TestHg.run(dir, "verify", "-q");
                    assertThat(o.rc()).as(o.out()).isZero();
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    @SuppressWarnings("unused")
    private static void unused() {
        Assumptions.assumeTrue(true);
    }
}
