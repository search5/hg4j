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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S11 M-2 measurement (GAP-J): prints the zip archive time per member count, the peak heap used (20 ms samples), and the SHA-256 of the
 * resulting zip (for comparing bytes before and after a change). The counts are chosen with the environment variable
 * {@code HG4J_SCALE_COUNTS} (comma separated, default 2000,4000,12000).
 */
@Tag("measure")
class S11ArchiveScaleMeasureTest {
    @Test
    void zipArchiveTimeAndHeapByMemberCount() throws Exception {
        String env = System.getenv("HG4J_SCALE_COUNTS");
        String[] counts = (env == null || env.isBlank() ? "2000,4000,12000" : env).split(",");
        for (String c : counts) {
            int n = Integer.parseInt(c.trim());
            Path work = SafeFiles.newTempDir("s11scale");
            try (io.github.search5.hg4j.api.Hg hg = Hg.init().setDirectory(work.resolve("r")).call()) {
                var cm = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@x>")).setMessage("many")
                        .setDate(OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC));
                for (int i = 0; i < n; i++) {
                    cm.addChange(new FileChange.Put("d" + (i % 64) + "/f" + i, FileContent.of(new byte[] {(byte) ('a' + i % 26)}), null));
                }
                NodeId node = cm.call().node();
                System.gc();
                AtomicLong peak = new AtomicLong();
                Runtime rt = Runtime.getRuntime();
                Thread sampler = new Thread(() -> {
                    while (!Thread.currentThread().isInterrupted()) {
                        peak.accumulateAndGet(rt.totalMemory() - rt.freeMemory(), Math::max);
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                });
                sampler.setDaemon(true);
                sampler.start();
                Path zip = work.resolve("many.zip");
                long t0 = System.nanoTime();
                hg.archive().setRevision(new RevisionSelector.Any(node.toHex())).setDestination(zip).setMeta(false).call();
                long ms = (System.nanoTime() - t0) / 1_000_000;
                sampler.interrupt();
                String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(zip)));
                System.out.println("SCALE n=" + n + " archiveMs=" + ms + " heapPeakMB=" + peak.get() / (1 << 20) + " zipBytes=" + Files.size(zip)
                        + " sha256=" + sha);
                assertThat(Files.size(zip)).isPositive();
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }
}
