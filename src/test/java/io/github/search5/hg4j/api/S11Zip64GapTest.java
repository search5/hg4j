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
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S11 M-2 (T-2): a zip with more than 65535 members is written as zip64. It has over 60,000 members and takes long, so it runs only when the
 * environment variable {@code HG4J_ZIP64=1} is set.
 */
class S11Zip64GapTest {
    /** Commits {@code count} files in one changeset, archives it as a zip and returns (commit ms, archive ms, file count, whether a zip64 locator precedes the end record). */
    static long[] zipOfMany(int count) throws Exception {
        Path work = SafeFiles.newTempDir("s11m2");
        try {
            Path dir = work.resolve("r");
            try (Hg hg = Hg.init().setDirectory(dir).call()) {
                var c = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@x>")).setMessage("many")
                        .setDate(OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC));
                for (int i = 0; i < count; i++) {
                    c.addChange(new FileChange.Put("d" + (i % 64) + "/f" + i, FileContent.of(new byte[] {(byte) ('a' + i % 26)}), null));
                }
                long t0 = System.nanoTime();
                NodeId node = c.call().node();
                long t1 = System.nanoTime();
                Path zip = work.resolve("many.zip");
                hg.archive().setRevision(new RevisionSelector.Any(node.toHex())).setDestination(zip).setMeta(false).call();
                long t2 = System.nanoTime();
                try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(zip.toFile())) {
                    assertThat(z.size()).isEqualTo(count);
                }
                byte[] bytes = Files.readAllBytes(zip);
                String tail = new String(bytes, Math.max(0, bytes.length - 200), Math.min(200, bytes.length), StandardCharsets.ISO_8859_1);
                return new long[] {(t1 - t0) / 1_000_000, (t2 - t1) / 1_000_000, count, tail.contains("PK\u0006\u0007") ? 1 : 0};
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    // ---- S11 M-2: a zip with more than 65535 members is written as zip64 (only with HG4J_ZIP64=1)
    @Test
    void m2ZipWithMoreThan65535MembersIsWrittenAsZip64() throws Exception {
        assumeTrue("1".equals(System.getenv("HG4J_ZIP64")), "HG4J_ZIP64=1 일 때만(약 15분)");
        long[] r = zipOfMany(65_540);
        System.out.println("M2 commitMs=" + r[0] + " archiveMs=" + r[1] + " count=" + r[2] + " zip64=" + r[3]);
        assertThat(r[3]).as("끝 표시 앞에 zip64 끝 위치 기록(PK 0607)").isEqualTo(1);
    }
}
