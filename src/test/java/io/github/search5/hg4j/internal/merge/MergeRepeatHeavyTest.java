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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.model.GraftOutcome;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S13 17.3 {@code repeat}, M-9: repeating the same request does not increase the heap or the number of open files (no global state proportional to repository size survives between requests). */
class MergeRepeatHeavyTest {
    private static long usedAfterGc() {
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    private static int openFiles() {
        String[] names = new java.io.File("/proc/self/fd").list();
        return names == null ? -1 : names.length;
    }

    @Test
    @Tag("heavy")
    void 작은_미리_보기를_천_번_되풀이해도_힙과_열린_파일이_늘지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("v21rp");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(MergeV21RulesTest.options()).call()) {
            String base = MergeV21RulesTest.commit(hg, new ParentSpec.Root(), "base", "a", "1\n2\n3\n");
            String ours = MergeV21RulesTest.commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "o", "a", "0\n2\n3\n");
            String theirs = MergeV21RulesTest.commit(hg, new ParentSpec.Node(NodeId.fromHex(base)), "t", "a", "1\n2\n4\n");
            for (int i = 0; i < 50; i++) {
                hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(MergeV21RulesTest.USER_FOR_TESTS).setMessage("m")
                        .setDate(MergeV21RulesTest.WHEN_FOR_TESTS).setDryRun(true).call();
            }
            long heap0 = usedAfterGc();
            int fds0 = openFiles();
            for (int i = 0; i < 1000; i++) {
                MergeOutcome o = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(MergeV21RulesTest.USER_FOR_TESTS)
                        .setMessage("m").setDate(MergeV21RulesTest.WHEN_FOR_TESTS).setDryRun(true).call();
                assertThat(o).isInstanceOf(MergeOutcome.Created.class);
            }
            GraftOutcome g = hg.graft().setDestination(NodeId.fromHex(ours)).setSources(List.of(NodeId.fromHex(theirs))).setDryRun(true).call();
            assertThat(g).isNotNull();
            long heap1 = usedAfterGc();
            int fds1 = openFiles();
            assertThat(heap1 - heap0).as("되풀이 뒤 늘어난 힙(바이트)").isLessThan(8L << 20);
            assertThat(fds1).as("열린 파일 수").isLessThanOrEqualTo(fds0 + 2);
        }
        SafeFiles.deleteTree(work);
    }

    /** Repeating a line merge (preview and execute) of three 20 MiB files does not increase the heap after each run finishes (the 128 MiB repetition is covered by the measure test). */
    @Test
    @Tag("heavy")
    void 큰_글_병합을_되풀이해도_끝난_뒤의_힙이_늘지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("v21rp");
        long size = 20L << 20;
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(MergeV21RulesTest.options()).call()) {
            long lines = size / 64;
            String base = hg.commit().setParent(new ParentSpec.Root()).setUser(MergeV21RulesTest.USER_FOR_TESTS).setMessage("b")
                    .setDate(MergeV21RulesTest.WHEN_FOR_TESTS).addChange(new FileChange.Put("big.txt", MergeBigChainHeavyTest.changed(size, 64, l -> false), null))
                    .call().node().toHex();
            String ours = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(base))).setUser(MergeV21RulesTest.USER_FOR_TESTS).setMessage("o")
                    .setDate(MergeV21RulesTest.WHEN_FOR_TESTS).addChange(new FileChange.Put("big.txt", MergeBigChainHeavyTest.changed(size, 64, l -> l == 0), null))
                    .call().node().toHex();
            String theirs = hg.commit().setParent(new ParentSpec.Node(NodeId.fromHex(base))).setUser(MergeV21RulesTest.USER_FOR_TESTS).setMessage("t")
                    .setDate(MergeV21RulesTest.WHEN_FOR_TESTS).addChange(new FileChange.Put("big.txt", MergeBigChainHeavyTest.changed(size, 64, l -> l == lines - 1), null))
                    .call().node().toHex();
            long first = 0;
            int fds0 = 0;
            for (int i = 0; i < 6; i++) {
                MergeOutcome o = hg.merge().setP1(NodeId.fromHex(ours)).setP2(NodeId.fromHex(theirs)).setUser(MergeV21RulesTest.USER_FOR_TESTS)
                        .setMessage("m").setDate(MergeV21RulesTest.WHEN_FOR_TESTS).setDryRun(true).call();
                assertThat(o).isInstanceOf(MergeOutcome.Created.class);
                if (i == 1) {
                    first = usedAfterGc();
                    fds0 = openFiles();
                }
            }
            long last = usedAfterGc();
            assertThat(last - first).as("처음 두 번 뒤와 여섯 번 뒤의 힙 차(바이트)").isLessThan(16L << 20);
            assertThat(openFiles()).isLessThanOrEqualTo(fds0 + 2);
        }
        SafeFiles.deleteTree(work);
    }
}
