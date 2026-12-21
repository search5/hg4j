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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 F-24a for large files and F-24b for rollback of a split conversion: the path that does not load data into the heap
 * (receiving more than 32 MiB) also sets 0x0800 on a revision with a {@code \1\n} header, and rolling back a commit that
 * converted a revision from inline to split storage restores the inline header {@code 000f0001} and the original bytes.
 */
class GapDeltaInfoLargeTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static void ok(TestHg.Out o) {
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static List<Integer> flagsOf(Path index) throws Exception {
        byte[] b = Files.readAllBytes(index);
        boolean inline = (ByteBuffer.wrap(b).getInt(0) & 0x10000) != 0;
        List<Integer> out = new ArrayList<>();
        int off = 0;
        while (off + 64 <= b.length) {
            out.add(((b[off + 6] & 0xff) << 8) | (b[off + 7] & 0xff));
            off += 64 + (inline ? ByteBuffer.wrap(b).getInt(off + 8) : 0);
        }
        return out;
    }

    @Test
    @Tag("slow")
    void 큰_글의_받기_길도_0x0800_을_켠다() throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path work = SafeFiles.newTempDir("gap-dil");
        try {
            Path src = work.resolve("src");
            ok(TestHg.run(work, "init", src.toString()));
            try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(src.resolve("big")))) {
                byte[] line = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcde\n".getBytes(StandardCharsets.US_ASCII);
                for (int i = 0; i < (34 << 20) / 64; i++) {
                    o.write(line);
                }
            }
            ok(TestHg.run(src, "commit", "-Aqm", "1", "-d", "1700000000 0"));
            ok(TestHg.run(src, "copy", "big", "copied"));
            ok(TestHg.run(src, "commit", "-qm", "2", "-d", "1700000001 0"));
            Path bundle = work.resolve("b.hg");
            ok(TestHg.run(src, "bundle", "--all", "-t", "gzip-v2", bundle.toString()));
            Path dst = work.resolve("dst");
            ok(TestHg.run(work, "init", dst.toString(), "--config", "format.use-delta-info-flags=yes"));
            try (Hg h = Hg.open(dst, options())) {
                h.unbundle().setSource(bundle).call();
            }
            Path store = dst.resolve(".hg/store");
            assertThat(flagsOf(store.resolve("data/copied.i"))).as("복사 머리가 있는 큰 개정").containsExactly(0x0800);
            assertThat(flagsOf(store.resolve("data/big.i"))).allMatch(f -> (f & 0x0800) == 0);
            ok(TestHg.run(dst, "verify"));
            assertThat(TestHg.run(dst, "debugrename", "-r", "1", "copied").out()).contains("copied renamed from big:");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 분리_전환한_커밋의_rollback_은_inline_헤더와_바이트를_되돌린다() throws Exception {
        Path work = SafeFiles.newTempDir("gap-dir");
        try {
            Path repo = work.resolve("r");
            try (Hg h = Hg.init().setDirectory(repo).setOptions(options())
                    .setFormat(io.github.search5.hg4j.repo.RepositoryFormat.builder().deltaInfoFlags(true).build()).call()) {
                NodeId first = h.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("1").setDate(WHEN)
                        .addChange(new FileChange.Put("f", FileContent.of("small\n".getBytes()), null)).call().node();
                Path index = repo.resolve(".hg/store/data/f.i");
                byte[] before = Files.readAllBytes(index);
                assertThat(ByteBuffer.wrap(before).getInt(0)).isEqualTo(0x000f0001);
                byte[] noise = new byte[300_000];
                new Random(5).nextBytes(noise);
                h.commit().setParent(new ParentSpec.Node(first)).setUser(USER).setMessage("2").setDate(WHEN)
                        .addChange(new FileChange.Put("f", FileContent.of(noise), null)).call();
                assertThat(ByteBuffer.wrap(Files.readAllBytes(index)).getInt(0)).isEqualTo(0x000e0001);
                Path copy = work.resolve("copy");
                OperationRollbackTest.copyTree(repo, copy);
                assertThat(h.rollback().call().applied()).isTrue();
                assertThat(Files.readAllBytes(index)).as("라이브러리 rollback").isEqualTo(before);
                assertThat(Files.exists(repo.resolve(".hg/store/data/f.d"))).isFalse();
                if (TestHg.available()) {
                    ok(TestHg.run(copy, "rollback", "-f"));
                    assertThat(Files.readAllBytes(copy.resolve(".hg/store/data/f.i"))).as("실제 hg rollback").isEqualTo(before);
                    ok(TestHg.run(repo, "verify"));
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
