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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.lfs.LfsFixture;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.spi.ContentFilters;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** S14 M-1: commits a 384 MiB LFS file and a 384 MiB largefile, and applies the built-in EOL conversion to a 300 MiB text, all by streaming under {@code -Xmx256m} without loading the content into the heap. Tagged {@code heavy}; needs hg for {@code verify}. */
class LfsCommitHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String digest(String algorithm, long size, long seed) throws Exception {
        MessageDigest md = MessageDigest.getInstance(algorithm);
        try (InputStream in = LfsFixture.generated(size, seed)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) >= 0) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static long storeSize(Path dir) throws Exception {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(p -> Files.isRegularFile(p) && !p.toString().contains("/lfs/")).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (java.io.IOException e) {
                    return 0;
                }
            }).sum();
        }
    }

    @Test
    @Tag("heavy")
    void 큰_LFS_파일은_흘려_객체로_두고_저장소에는_포인터만_쓴다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsh");
        try {
            Path dir = work.resolve("r");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n");
            long size = 384L << 20;
            try (Hg hg = Hg.open(dir, options())) {
                var r = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("big").setDate(WHEN)
                        .addChange(new FileChange.Put("big.bin", () -> LfsFixture.generated(size, 7), null)).call();
                assertThat(r.node()).isNotEqualTo(NodeId.zero());
            }
            String oid = digest("SHA-256", size, 7);
            Path obj = dir.resolve(".hg/store/lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2));
            assertThat(Files.size(obj)).isEqualTo(size);
            assertThat(storeSize(dir.resolve(".hg/store"))).as("저장소에는 포인터만 있다").isLessThan(1 << 20);
            assertThat(Files.readString(dir.resolve(".hg/store/requires"))).contains("lfs\n");
            TestHg.Out v = TestHg.run(dir, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    @Tag("heavy")
    void 큰_large_file_은_흘려_해시_이름_객체로_두고_standin_만_커밋한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path copy = Vectors.bundle("S14", "repos.tar.xz").freshCopy("large");
        try {
            Path dir = copy.resolve("large");
            Files.writeString(dir.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n[largefiles]\npatterns = *.big\nminsize = 1\n");
            String tip = TestHg.run(dir, "log", "-r", "tip", "-T", "{node}").out();
            long size = 384L << 20;
            try (Hg hg = Hg.open(dir, options())) {
                hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(tip))).setUser(USER).setMessage("big").setDate(WHEN)
                        .addChange(new FileChange.Put("huge.dat", () -> LfsFixture.generated(size, 9), null)).call();
            }
            String sha1 = digest("SHA-1", size, 9);
            assertThat(Files.size(dir.resolve(".hg/largefiles").resolve(sha1))).isEqualTo(size);
            TestHg.Out files = TestHg.run(dir, "log", "-r", "tip", "-T", "{files}");
            assertThat(files.out()).isEqualTo(".hglf/huge.dat");
            TestHg.Out v = TestHg.run(dir, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(copy);
        }
    }

    @Test
    @Tag("heavy")
    void 큰_글의_내장_eol_변환은_흘려_처리한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsh");
        try {
            Path dir = work.resolve("r");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            byte[] line = ("0123456789".repeat(7) + "ab\r\n").getBytes(StandardCharsets.ISO_8859_1); // 74 bytes per line
            long lines = (300L << 20) / line.length;
            FileContent crlf = () -> new InputStream() {
                long left = lines * line.length;
                long pos;

                @Override
                public int read() {
                    return left-- > 0 ? line[(int) (pos++ % line.length)] & 0xff : -1;
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    if (left <= 0) {
                        return -1;
                    }
                    int n = (int) Math.min(len, left);
                    for (int i = 0; i < n; i++) {
                        b[off + i] = line[(int) (pos++ % line.length)];
                    }
                    left -= n;
                    return n;
                }
            };
            try (Hg hg = Hg.open(dir, options())) {
                var r = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("eol").setDate(WHEN)
                        .addChange(new FileChange.Put(".hgeol", FileContent.of("[patterns]\n**.txt = LF\n".getBytes(StandardCharsets.ISO_8859_1)), null))
                        .addChange(new FileChange.Put("big.txt", crlf, null))
                        .setContentFilters(ContentFilters.builder().builtinEol(true).build()).call();
                assertThat(r.node()).isNotEqualTo(NodeId.zero());
            }
            Revlog fl = Revlog.open(dir.resolve(".hg/store/data/big.txt.i"), dir.resolve(".hg/store/data/big.txt.d"));
            assertThat(fl.fullLength(0)).isEqualTo(lines * (line.length - 1));
            try (Stream<Path> s = Files.list(dir.resolve(".hg"))) {
                assertThat(s.map(p -> p.getFileName().toString()).toList()).noneMatch(n -> n.startsWith("scratch-"));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
