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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Launcher that measures the S16 9.2 large-repository scenes in a separate JVM (not a test; {@code S16BigScenesHeavyTest} starts it).
 * Usage: {@code mgbuild dir groups} builds big-merge-graph (each group has a side branch of 50 and one of 49 revisions plus one merge, so 500
 * groups give about 50,000 revisions); {@code mgops dir tip otherHead} runs one merge, one squash and one graft (the old-revision argument
 * printed by {@code mgbuild} is not read); {@code bigfile dir MiB} commits a random large file and a second revision that differs by a single
 * byte in the middle block; {@code par source baseDir count} pulls into that many empty repositories concurrently. The last output line is
 * {@code RESULT ...}.
 */
public final class S16SceneBench {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private S16SceneBench() {}

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    private static NodeId commit(Hg hg, NodeId parent, String file, int i) throws Exception {
        return hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER).setMessage("c" + i)
                .setDate(WHEN).addChange(new FileChange.Put(file, FileContent.of(("v" + i + "\n").getBytes()), null)).call().node();
    }

    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a[1]);
        long t0 = System.nanoTime();
        String result;
        switch (a[0]) {
            case "mgbuild" -> {
                int groups = Integer.parseInt(a[2]);
                Hg.init().setDirectory(dir).setOptions(options()).call().close();
                try (Hg hg = Hg.open(dir, options())) {
                    NodeId base = commit(hg, null, "root", 0);
                    int n = 1;
                    NodeId old = null;
                    for (int g = 0; g < groups; g++) {
                        NodeId s = base;
                        NodeId l = base;
                        for (int i = 0; i < 50; i++) {
                            s = commit(hg, s, "s" + (g % 7), n++);
                        }
                        for (int i = 0; i < 49; i++) {
                            l = commit(hg, l, "l" + (g % 7), n++);
                        }
                        if (g == groups / 2) {
                            old = l;
                        }
                        base = ((MergeOutcome.Created) hg.merge().setP1(s).setP2(l).setUser(USER).setMessage("m" + g).setDate(WHEN).call()).node();
                        n++;
                    }
                    NodeId other = commit(hg, old, "x", n++);
                    result = "revs=" + n + " tip=" + base.toHex() + " other=" + other.toHex() + " old=" + old.toHex();
                }
            }
            case "mgops" -> {
                NodeId tip = NodeId.fromHex(a[2]);
                NodeId other = NodeId.fromHex(a[3]);
                try (Hg hg = Hg.open(dir, options())) {
                    long m0 = System.nanoTime();
                    hg.merge().setP1(tip).setP2(other).setUser(USER).setMessage("far").setDate(WHEN).call();
                    long m1 = System.nanoTime();
                    hg.squash().setP1(tip).setP2(other).setUser(USER).setMessage("sq").setDate(WHEN).call();
                    long m2 = System.nanoTime();
                    hg.graft().setDestination(tip).setSources(List.of(other)).setUser(USER).setDate(WHEN).call();
                    long m3 = System.nanoTime();
                    result = "mergeMs=" + (m1 - m0) / 1_000_000 + " squashMs=" + (m2 - m1) / 1_000_000 + " graftMs=" + (m3 - m2) / 1_000_000;
                }
            }
            case "bigfile" -> {
                int mib = Integer.parseInt(a[2]);
                Hg.init().setDirectory(dir).setOptions(options()).call().close();
                byte[] block = new byte[1 << 20];
                Random r = new Random(1);
                Path f1 = dir.resolveSibling(dir.getFileName() + "-1.bin");
                Path f2 = dir.resolveSibling(dir.getFileName() + "-2.bin");
                try (OutputStream o1 = Files.newOutputStream(f1); OutputStream o2 = Files.newOutputStream(f2)) {
                    for (int i = 0; i < mib; i++) {
                        r.nextBytes(block);
                        o1.write(block);
                        if (i == mib / 2) {
                            block[7] ^= 0x55; // flip one byte so the second revision differs only there
                        }
                        o2.write(block);
                    }
                }
                try (Hg hg = Hg.open(dir, options())) {
                    NodeId n1 = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("big1").setDate(WHEN)
                            .addChange(new FileChange.Put("big.bin", () -> Files.newInputStream(f1), null)).call().node();
                    hg.commit().setParent(new ParentSpec.Node(n1)).setUser(USER).setMessage("big2").setDate(WHEN)
                            .addChange(new FileChange.Put("big.bin", () -> Files.newInputStream(f2), null)).call();
                }
                Files.delete(f1);
                Files.delete(f2);
                result = "mib=" + mib;
            }
            case "par" -> {
                String source = a[1];
                Path base = Path.of(a[2]);
                int n = Integer.parseInt(a[3]);
                ExecutorService ex = Executors.newFixedThreadPool(n);
                List<Future<Integer>> fs = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    Path d = base.resolve("p" + i);
                    fs.add(ex.submit(() -> {
                        try (Hg h = Hg.init().setDirectory(d).setOptions(options()).call()) {
                            return h.pull().setSource(source).call().newNodes().size();
                        }
                    }));
                }
                int total = 0;
                for (Future<Integer> f : fs) {
                    total += f.get();
                }
                ex.shutdown();
                result = "pulls=" + n + " newNodesTotal=" + total;
            }
            default -> throw new IllegalArgumentException(a[0]);
        }
        System.out.println("RESULT " + result + " ms=" + (System.nanoTime() - t0) / 1_000_000);
    }
}
