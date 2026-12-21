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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Heavy tests run with {@code -Xmx256m}: concurrent web commits, heap usage after repeated server requests, and server
 * responses for a repository with a very large {@code phaseroots} file. The number of {@code phaseroots} lines is
 * raised with {@code -Dphaseroots.count} (default 20000).
 */
@Tag("heavy")
class ServerRepeatAndPhaseRootsHeavyTest {
    private static long used() {
        System.gc();
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    private static NodeId commit(Hg hg, ParentSpec parent, String name) throws Exception {
        return hg.commit().setParent(parent).setUser(new HgUser("t <t@x>")).setMessage(name)
                .setDate(OffsetDateTime.of(2023, 11, 14, 0, 0, 0, 0, ZoneOffset.UTC))
                .addChange(new FileChange.Put(name, FileContent.of((name + "\n").getBytes(StandardCharsets.UTF_8)), null)).call().node();
    }

    @Test
    void concurrentWebCommitsAndRepeatedRequestsKeepTheHeapFlat() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("srrep-");
        try {
            Path repo = work.resolve("r");
            Hg.init().setDirectory(repo).call().close();
            NodeId base;
            try (Hg hg = Hg.open(repo)) {
                base = commit(hg, new ParentSpec.Root(), "base");
            }
            var pool = Executors.newFixedThreadPool(8);
            List<Future<?>> all = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                int thread = t;
                all.add(pool.submit(() -> {
                    try (Hg hg = Hg.open(repo)) {
                        NodeId at = base;
                        for (int i = 0; i < 40; i++) {
                            at = commit(hg, new ParentSpec.Node(at), "t" + thread + "-" + i);
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : all) {
                f.get();
            }
            pool.shutdown();
            assertThat(TestHg.run(repo, "verify", "-q").rc()).isZero();
            assertThat(TestHg.run(repo, "log", "-T", "x").out()).hasSize(321);
            try (Hg hg = Hg.open(repo);
                    MiniContainer c = new MiniContainer(HgHttpServer.builder(hg, HgServerPolicy.defaults()).build()::service)) {
                long first = 0;
                for (int i = 0; i < 600; i++) {
                    for (String q : List.of("/?cmd=heads", "/?cmd=listkeys&namespace=phases", "/?cmd=getbundle")) {
                        assertThat(RawHttp.get(c.port(), q).status()).isEqualTo(200);
                    }
                    if (i == 99) {
                        first = used();
                    }
                }
                long last = used();
                System.out.println("[Repeat] heap " + first / 1024 + " -> " + last / 1024 + " KiB");
                assertThat(last - first).isLessThan(16L << 20);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aVeryLongPhaseRootsFileIsServed() throws Exception {
        assumeTrue(TestHg.available());
        int count = Integer.getInteger("phaseroots.count", 20_000);
        Path work = SafeFiles.newTempDir("srroots-");
        try {
            Path repo = work.resolve("r");
            assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
            assertThat(TestHg.run(repo, "debugbuilddag", "+" + count).rc()).isZero();
            StringBuilder roots = new StringBuilder();
            for (String n : TestHg.run(repo, "log", "-T", "{node}\n").out().split("\n")) {
                roots.append("1 ").append(n).append('\n');
            }
            Files.writeString(repo.resolve(".hg/store/phaseroots"), roots);
            Files.writeString(repo.resolve(".hg/hgrc"), "[phases]\npublish=false\n");
            try (Hg hg = Hg.open(repo);
                    MiniContainer c = new MiniContainer(HgHttpServer.builder(hg, HgServerPolicy.defaults()).build()::service)) {
                for (String q : List.of("/?cmd=heads", "/?cmd=listkeys&namespace=phases", "/?cmd=getbundle", "/?cmd=capabilities")) {
                    var r = RawHttp.get(c.port(), q);
                    assertThat(r.status()).as(q).isEqualTo(200);
                    assertThat(r.truncated()).as(q).isFalse();
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
