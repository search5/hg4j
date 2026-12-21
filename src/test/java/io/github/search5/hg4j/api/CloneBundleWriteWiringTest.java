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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S05 G-5 (b): the check driven by {@code clone-bundles.auto-generate.on-change} also runs after a merge, graft, signed commit, and pull
 * (every write succeeds through the single {@code markWritten} point, so this is verified end to end by checking that the publish callback is invoked). Each scene builds a baseline before enabling the check,
 * performs one write, and waits for a new bundle to be published. Rollback and recover go through the same path, but they only shrink the repository content, so no new bundle is created
 * and they are not covered here (operation kinds and events are in {@code OperationKindEventTest}). breakLock and configure do not change repository content and are designed not to trigger the check, so they are not covered either.
 */
class CloneBundleWriteWiringTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String HGRC = "[extensions]\nclonebundles=\n[clone-bundles]\nauto-generate.formats=gzip-v2\n"
            + "auto-generate.on-change=true\ntrigger.revs=1\nurl-template=https://cdn.example/{basename}\n";

    private final AtomicInteger published = new AtomicInteger();

    private HgEnvironment env() {
        return HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build())
                .cloneBundlePublisher(CloneBundlePublisher.of(b -> published.incrementAndGet(), b -> { })).build();
    }

    private static NodeId commit(Hg hg, NodeId parent, String name) throws Exception {
        return hg.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent)).setUser(USER).setMessage(name)
                .setDate(WHEN).addChange(new FileChange.Put(name, FileContent.of((name + "\n").getBytes(StandardCharsets.UTF_8)), null))
                .call().node();
    }

    private void awaitPublished(int atLeast, String what) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (published.get() < atLeast && System.nanoTime() < end) {
            Thread.sleep(50);
        }
        assertThat(published.get()).as(what).isGreaterThanOrEqualTo(atLeast);
    }

    @Test
    void mergeGraftAndPullEachTriggerTheCheck() throws Exception {
        Path work = SafeFiles.newTempDir("cbwire");
        try {
            Path repo = work.resolve("r");
            NodeId a;
            NodeId b;
            NodeId c;
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env())).call()) {
                NodeId base = commit(hg, null, "base");
                a = commit(hg, base, "a");
                b = commit(hg, base, "b");
                c = commit(hg, base, "c");
            }
            Files.writeString(repo.resolve(".hg/hgrc"), HGRC);
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env()))) {
                assertThat(published.get()).isZero();
                hg.merge().setP1(a).setP2(b).setUser(USER).setMessage("m").setDate(WHEN).call();
                awaitPublished(1, "병합 뒤");
                int n = published.get();
                hg.graft().setDestination(a).setSources(List.of(c)).setUser(USER).setDate(WHEN).call();
                awaitPublished(n + 1, "graft 뒤");
            }
            // pull: fetch new changesets from another repository that diverged from the same root
            Path src = work.resolve("s");
            S08VectorTest.hg(work, List.of("clone", "-q", "-r", "0", repo.toString(), src.toString()));
            try (Hg s = Hg.open(src, OpenOptions.defaults().environment(env()))) {
                commit(s, s.tip().call(), "other");
            }
            int before = published.get();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env()))) {
                hg.pull().setSource(src.toString()).call();
                awaitPublished(before + 1, "pull 뒤");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aSignCommitTriggersTheCheck() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Map<?, ?> v = null;
        for (Object o : (List<?>) Vectors.json("S12", "sign.json.xz")) {
            if ("multi".equals(((Map<?, ?>) o).get("id"))) {
                v = (Map<?, ?>) o;
            }
        }
        Map<?, ?> vec = v;
        Path root = Vectors.bundle("S12", "repos.tar.xz").freshCopy((String) vec.get("repo"));
        try {
            Path repo = root.resolve((String) vec.get("repo"));
            Files.writeString(repo.resolve(".hg/hgrc"), HGRC, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env()))) {
                List<NodeId> targets = new java.util.ArrayList<>();
                for (Object t : (List<?>) vec.get("targets")) {
                    targets.add(NodeId.fromHex((String) t));
                }
                List<byte[]> sigs = new java.util.ArrayList<>();
                for (Object s : (List<?>) vec.get("sigs")) {
                    sigs.add(Base64.getDecoder().decode((String) s));
                }
                hg.sign().setParent(new ParentSpec.Node(NodeId.fromHex((String) vec.get("parent")))).setUser(new HgUser((String) vec.get("user")))
                        .setDate(OffsetDateTime.ofInstant(java.time.Instant.ofEpochSecond(((Number) vec.get("time")).longValue()),
                                ZoneOffset.ofTotalSeconds(-((Number) vec.get("tz")).intValue())))
                        .setTargets(targets).setSignatures(sigs).call();
                awaitPublished(1, "서명 커밋 뒤");
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
