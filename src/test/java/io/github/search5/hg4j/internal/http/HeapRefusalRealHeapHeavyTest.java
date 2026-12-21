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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S06 T-24d: without injecting anything, concurrent large getbundle requests against a server with a small {@code -Xmx} really exhaust the heap. The refusal is 503 rather than 500
 * (the body is {@code 0\nserver busy\n}, with no path or stack trace), and after the refusal the same JVM answers the next request normally.
 */
@Tag("heavy")
class HeapRefusalRealHeapHeavyTest {
    @Test
    void anExhaustedHeapIsRefusedWith503AndTheServerKeepsAnswering() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("hrr-");
        try {
            Path src = work.resolve("src");
            assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
            byte[] content = new byte[24 << 20];
            new Random(1).nextBytes(content);
            for (int i = 1; i <= 2; i++) {
                content[i] = (byte) i;
                Files.write(src.resolve("big"), content);
                assertThat(TestHg.run(src, "commit", "-A", "-q", "-m", "" + i, "-u", "t", "-d", "0 0").rc()).isZero();
            }
            List<String> seen = new ArrayList<>();
            int refusals = 0;
            for (String xmx : new String[] {"24m", "40m", "64m"}) {
                Path log = work.resolve("child" + xmx + ".log");
                Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx" + xmx,
                        "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"),
                        HeapRefusalRealHeapHeavyTest.class.getName(), src.toString())
                        .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                boolean done = p.waitFor(4, TimeUnit.MINUTES);
                p.destroyForcibly();
                String out = Files.readString(log);
                assertThat(done).as(xmx + ": " + out).isTrue();
                assertThat(p.exitValue()).as(xmx + ": " + out).isZero();
                seen.add(xmx + " " + out.strip());
                assertThat(out).as(xmx).doesNotContain("status500");
                if (out.contains("status503")) {
                    refusals++;
                }
            }
            System.out.println(String.join("\n", seen));
            assertThat(refusals).as(seen.toString()).isGreaterThan(0);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Separate JVM; the argument is the repository. Issues getbundle requests concurrently, counts the statuses and then checks that heads still works. */
    public static void main(String[] args) throws Exception {
        try (Hg hg = Hg.open(Path.of(args[0]))) {
            HgHttpServer server = HgHttpServer.builder(hg, HgServerPolicy.defaults()).build();
            try (MiniContainer c = new MiniContainer(server::service)) {
                List<String> zstd = List.of("X-HgProto-1: 0.1 0.2 comp=zstd");
                var pool = java.util.concurrent.Executors.newFixedThreadPool(16);
                var replies = new ArrayList<java.util.concurrent.Future<ServerRealHeapHeavyTest.Reply>>();
                for (int i = 0; i < 16; i++) {
                    replies.add(pool.submit(() -> ServerRealHeapHeavyTest.send(c.port(), "getbundle", zstd, null)));
                }
                java.util.TreeMap<Integer, Integer> counts = new java.util.TreeMap<>();
                for (var f : replies) {
                    try {
                        var r = f.get();
                        counts.merge(r.status(), 1, Integer::sum);
                        if (r.status() == 503) {
                            String head = r.head();
                            int body = head.indexOf("\r\n\r\n");
                            String text = body < 0 ? "" : head.substring(body + 4);
                            if (!text.equals("0\nserver busy\n") || !head.toLowerCase().contains("retry-after: 1")) {
                                throw new AssertionError("503 reply: " + head);
                            }
                        } else if (r.status() != 200 && r.status() != 0) {
                            counts.merge(-r.status(), 1, Integer::sum);
                        }
                    } catch (java.util.concurrent.ExecutionException e) {
                        counts.merge(0, 1, Integer::sum);
                    }
                }
                pool.shutdown();
                StringBuilder sb = new StringBuilder();
                counts.forEach((k, v) -> sb.append(k < 0 ? "status" + -k + "(unexpected)" : "status" + k).append('=').append(v).append(' '));
                if (counts.keySet().stream().anyMatch(k -> k == -500)) {
                    sb.append("status500 ");
                }
                ServerRealHeapHeavyTest.Reply heads = ServerRealHeapHeavyTest.send(c.port(), "heads", List.of(), null);
                if (heads.status() != 200) {
                    throw new AssertionError("heads after the burst: " + heads.status());
                }
                System.out.println(sb + "headsAfter=200");
            }
        }
        System.exit(0);
    }
}
