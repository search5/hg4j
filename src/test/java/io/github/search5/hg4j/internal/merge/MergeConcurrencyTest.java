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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 17.3(재생기 밖): 같은 JVM 에서 병합이 동시에 돌아도 결과가 틀리지 않는다. 서로 다른 저장소 넷에서 동시에, 한 저장소에서 서로 다른 쌍 넷을 동시에(저장소
 * 잠금이 차례로 세운다), 한 저장소에서 같은 쌍을 동시에(새로 쓴 쪽과 이미 있던 개정을 답한 쪽, node 는 같다, X-10). 모두 실제 hg {@code verify} 가 깨끗하다.
 */
@Tag("slow")
class MergeConcurrencyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    /** 뿌리 하나에서 갈라진 head {@code pairs * 2} 개: 쌍 i 의 두 head 는 서로 다른 파일 {@code f<i>a}, {@code f<i>b} 를 더한다. 반환: 쌍마다 {ours, theirs}. */
    private static List<String[]> heads(Hg hg, int pairs) throws Exception {
        String base = MergeV21RulesTest.commit(hg, new ParentSpec.Root(), "base", "base.txt", "0\n");
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < pairs; i++) {
            String a = MergeV21RulesTest.commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "a" + i, "f" + i + "a", "a\n");
            String b = MergeV21RulesTest.commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "b" + i, "f" + i + "b", "b\n");
            out.add(new String[] {a, b});
        }
        return out;
    }

    private static MergeOutcome merge(Hg hg, String[] pair) throws Exception {
        return hg.merge().setP1(NodeId.fromHex(pair[0])).setP2(NodeId.fromHex(pair[1])).setUser(USER).setMessage("m").setDate(WHEN).call();
    }

    private static <T> List<T> together(List<Callable<T>> jobs) throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(jobs.size());
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> fs = new ArrayList<>();
            for (Callable<T> j : jobs) {
                fs.add(ex.submit(() -> {
                    go.await();
                    return j.call();
                }));
            }
            go.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : fs) {
                out.add(f.get());
            }
            return out;
        } finally {
            ex.shutdownNow();
        }
    }

    @Test
    void 서로_다른_저장소_넷의_병합이_동시에_돌아도_모두_맞다() throws Exception {
        Path work = SafeFiles.newTempDir("v21cc");
        List<Hg> hgs = new ArrayList<>();
        List<String[]> pairs = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                Hg hg = Hg.init().setDirectory(work.resolve("r" + i)).setOptions(MergeV21RulesTest.options()).call();
                hgs.add(hg);
                pairs.add(heads(hg, 1).get(0));
            }
            List<Callable<MergeOutcome>> jobs = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                int k = i;
                jobs.add(() -> merge(hgs.get(k), pairs.get(k)));
            }
            for (MergeOutcome o : together(jobs)) {
                assertThat(o).isInstanceOf(MergeOutcome.Created.class);
                assertThat(((MergeOutcome.Created) o).written()).isTrue();
            }
            for (int i = 0; i < 4; i++) {
                assertThat(MergePublicApiTest.hg(work.resolve("r" + i), "verify", "-q")).endsWith("#0");
            }
        } finally {
            for (Hg h : hgs) {
                h.close();
            }
        }
        SafeFiles.deleteTree(work);
    }

    @Test
    void 한_저장소에서_서로_다른_쌍_넷을_동시에_병합하면_잠금이_차례로_세운다() throws Exception {
        Path work = SafeFiles.newTempDir("v21cc");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(MergeV21RulesTest.options()).call()) {
            List<String[]> pairs = heads(hg, 4);
            List<Callable<MergeOutcome>> jobs = new ArrayList<>();
            for (String[] p : pairs) {
                jobs.add(() -> merge(hg, p));
            }
            for (MergeOutcome o : together(jobs)) {
                assertThat(o).isInstanceOf(MergeOutcome.Created.class);
                assertThat(((MergeOutcome.Created) o).written()).isTrue();
            }
        }
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        // 병합 개정 넷이 모두 있다: 뿌리 1 + head 8 + 병합 4
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "log", "-T", "x")).isEqualTo("xxxxxxxxxxxxx#0");
        SafeFiles.deleteTree(work);
    }

    @Test
    void 한_저장소에서_같은_쌍을_동시에_병합하면_한_쪽만_쓰고_node_가_같다() throws Exception {
        Path work = SafeFiles.newTempDir("v21cc");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(MergeV21RulesTest.options()).call()) {
            String[] pair = heads(hg, 1).get(0);
            List<Callable<MergeOutcome>> jobs = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                jobs.add(() -> merge(hg, pair));
            }
            List<MergeOutcome> outs = together(jobs);
            long written = outs.stream().filter(o -> ((MergeOutcome.Created) o).written()).count();
            assertThat(written).as("새로 쓴 요청 수").isEqualTo(1);
            assertThat(outs.stream().map(o -> ((MergeOutcome.Created) o).node().toHex()).distinct()).hasSize(1);
        }
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "verify", "-q")).endsWith("#0");
        assertThat(MergePublicApiTest.hg(work.resolve("r"), "log", "-T", "x")).isEqualTo("xxxx#0");
        SafeFiles.deleteTree(work);
    }
}
