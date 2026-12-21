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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** The time to receive a bookmark part with many entries into a repository with many bookmarks does not grow with their product. */
class ManyBookmarkEntriesTest {
    private static final int STORED = 40_000;
    private static final int ENTRIES = 20_000;

    @Test
    void manyCheckedAndMovedBookmarksAreHandledInLinearTime() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("manybm-");
        try {
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("f"), "x\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "c", "-d", "0 0").rc()).isZero();
            String node = TestHg.run(repo, "-R", repo.toString(), "log", "-T", "{node}", "-r", "0").out().trim();
            StringBuilder file = new StringBuilder();
            for (int i = 0; i < STORED; i++) {
                file.append(node).append(String.format(" b%06d%n", i));
            }
            Files.writeString(repo.resolve(".hg/bookmarks"), file);
            byte[] n = HexFormat.of().parseHex(node);
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            for (int i = STORED - ENTRIES; i < STORED; i++) {
                byte[] name = String.format("b%06d", i).getBytes(StandardCharsets.US_ASCII);
                payload.writeBytes(n);
                payload.write(0);
                payload.write(name.length);
                payload.writeBytes(name);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
                w.writePart("REPLYCAPS", List.of(), "HG20\npushkey".getBytes(StandardCharsets.ISO_8859_1));
                w.writePart("CHECK:BOOKMARKS", List.of(), payload.toByteArray());
                w.writePart("BOOKMARKS", List.of(), payload.toByteArray());
                w.finish();
            }
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            long start = System.nanoTime();
            PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(out.toByteArray())));
            Duration took = Duration.ofNanos(System.nanoTime() - start);
            System.out.println("many bookmarks push: " + took.toMillis() + " ms");
            assertThat(r.rejected()).isFalse();
            assertThat(took).isLessThan(Duration.ofSeconds(15));
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
