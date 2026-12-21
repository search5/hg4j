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
 * S05 G-5 (나), {@code clone-bundles.auto-generate.on-change} 의 점검이 병합, graft, 서명 커밋, pull 뒤에도 돈다
 * (모든 쓰기의 성공 지점이 {@code markWritten} 하나를 거치므로, 끝에서 끝까지 게시 콜백이 불리는지로 본다). 각 장면은 점검을 켜기
 * 전의 기준을 만든 뒤, 쓰기 하나를 하고 새 bundle 이 게시되는지 기다린다. rollback 과 recover 도 같은 길을 거치지만 저장소 내용만
 * 줄이는 것이라 새 bundle 이 만들어지지 않고, 이 시험은 다루지 않는다(작업 종류와 이벤트는 {@code OperationKindEventTest}). breakLock 과
 * configure 는 저장소 내용을 바꾸지 않아 점검을 켜지 않는 설계이며 이 시험은 다루지 않는다.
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
            // pull: 같은 뿌리에서 갈라진 다른 저장소의 새 changeset 을 가져온다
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
