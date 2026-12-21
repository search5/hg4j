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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Answers four concurrent listkeys requests on a repository with 100,000 bookmarks under -Xmx256m. */
@Tag("heavy")
class ManyBookmarksListkeysHeavyTest {
    @Test
    void concurrentListkeys() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            String node = new String(run(f, "heads"), StandardCharsets.US_ASCII).substring(0, 40);
            StringBuilder marks = new StringBuilder();
            for (int i = 0; i < 100_000; i++) {
                marks.append(node).append(" feature/a-rather-long-name-").append(i).append('\n');
            }
            Files.writeString(f.repo.resolve(".hg/bookmarks"), marks);
            var pool = Executors.newFixedThreadPool(4);
            try {
                long start = System.nanoTime();
                var answers = new java.util.ArrayList<Future<byte[]>>();
                for (int i = 0; i < 4; i++) {
                    answers.add(pool.submit(() -> run(f, "listkeys")));
                }
                for (Future<byte[]> a : answers) {
                    assertThat(a.get(2, TimeUnit.MINUTES).length).isGreaterThan(100_000 * 40);
                }
                System.out.println("4 listkeys of 100k bookmarks: " + (System.nanoTime() - start) / 1_000_000 + " ms");
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static byte[] run(WireFixture f, String command) throws Exception {
        WireRequest r = WireRequest.of(command, WireRequest.Transport.SSH);
        if (command.equals("listkeys")) {
            r.arg("namespace", "bookmarks".getBytes(StandardCharsets.US_ASCII));
        }
        try (WireResponse resp = f.server().execute(r)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            resp.writeTo(o);
            return o.toByteArray();
        }
    }
}
