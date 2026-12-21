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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Checks that the {@code 0x0800} flag of a copy revision written by the large-file streaming path in a delta-info repository, and the bytes including
 * the index header after a transaction that switched from inline to split is rejected and rolled back, stay intact.
 */
@Tag("heavy")
class LargeRevisionHeaderHeavyTest {
    private static final OpenOptions OPTIONS = OpenOptions.defaults().environment(HgEnvironment.builder()
            .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 0, 0, 0, 0, ZoneOffset.UTC);

    private static FileContent random(int size) {
        return () -> new InputStream() {
            private final Random r = new Random(size);
            private int left = size;

            @Override
            public int read() {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (left == 0) {
                    return -1;
                }
                int n = Math.min(Math.min(len, left), 4096);
                byte[] x = new byte[n];
                r.nextBytes(x);
                System.arraycopy(x, 0, b, off, n);
                left -= n;
                return n;
            }
        };
    }

    @Test
    void largeCopyKeepsTheMetaBitAndARejectedSplitRestoresTheIndex() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lrh");
        try {
            assertThat(TestHg.run(work, "init", "--config", "format.use-delta-info-flags=yes", "r").rc()).isZero();
            Path dir = work.resolve("r");
            NodeId one;
            try (Hg hg = Hg.open(dir, OPTIONS)) {
                one = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("1").setDate(WHEN)
                        .addChange(new FileChange.Put("f", FileContent.of(new byte[] {'a', '\n'}), null)).call().node();
            }
            // Rejected after the switch to split
            byte[] before = Files.readAllBytes(dir.resolve(".hg/store/data/f.i"));
            assertThat(ByteBuffer.wrap(before).getInt(0)).isEqualTo(0x000f0001);
            Files.writeString(dir.resolve(".hg/hgrc"), "[hooks]\npretxnclose.no = false\n");
            try (Hg hg = Hg.open(dir, OPTIONS)) {
                var c = hg.commit().setParent(new ParentSpec.Node(one)).setUser(USER).setMessage("2").setDate(WHEN)
                        .addChange(new FileChange.Put("f", random(300 << 10), null));
                assertThatThrownBy(c::call).isInstanceOf(HgException.class);
            }
            assertThat(Files.readAllBytes(dir.resolve(".hg/store/data/f.i"))).isEqualTo(before);
            assertThat(dir.resolve(".hg/store/data/f.d")).doesNotExist();
            Files.delete(dir.resolve(".hg/hgrc"));
            // A large copy revision (over 32 MiB: the streaming path)
            try (Hg hg = Hg.open(dir, OPTIONS)) {
                hg.commit().setParent(new ParentSpec.Node(one)).setUser(USER).setMessage("3").setDate(WHEN)
                        .addChange(new FileChange.Copy("f", "g",
                                random(40 << 20), null))
                        .call();
            }
            byte[] g = Files.readAllBytes(dir.resolve(".hg/store/data/g.i"));
            assertThat(ByteBuffer.wrap(g).getShort(6) & 0x0800).isNotZero();
            assertThat(TestHg.run(dir, "verify", "-q").rc()).isZero();
            assertThat(TestHg.run(dir, "debugrename", "-r", "tip", "g").out()).contains("g renamed from f:");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
