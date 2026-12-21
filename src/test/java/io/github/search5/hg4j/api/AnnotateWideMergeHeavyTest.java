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
import io.github.search5.hg4j.model.AnnotatedFile;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * annotate 의 힙은 이력 길이에 비례하지 않는다(S11 AN-16; {@code -Xmx256m}). 곁가지를 첫째 부모로, 줄기를 둘째 부모로 잇는
 * 병합이 이어진 이력에서, 부모를 아무 순서로나 따라가면 곁가지의 글이 병합 수만큼 한꺼번에 남는다.
 */
@Tag("heavy")
class AnnotateWideMergeHeavyTest {
    private static final int LINES = 40_000;
    private static final int BRANCHES = 90;

    /** {@code changed} 에 든 줄을 {@code "changed "} 로 시작하게 바꾼 약 3 MiB 글(줄마다 다름). */
    private static byte[] text(java.util.Set<Integer> changed) {
        StringBuilder b = new StringBuilder(LINES * 80);
        for (int i = 0; i < LINES; i++) {
            b.append(changed.contains(i) ? "changed " : "initial ").append(i).append(" 0123456789012345678901234567890123456789012345678901234567\n");
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static NodeId commit(Hg hg, ParentSpec parent, byte[] text) throws Exception {
        return hg.commit().setParent(parent).setUser(new HgUser("a")).setMessage("c").addChange(new FileChange.Put("f", FileContent.of(text), null))
                .call().node();
    }

    @Test
    void sideBranchesAsFirstParentDoNotPileUpTexts() throws Exception {
        Path work = SafeFiles.newTempDir("annotate-wide");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).call()) {
            NodeId base = commit(hg, new ParentSpec.Root(), text(java.util.Set.of()));
            NodeId trunk = base;
            java.util.Set<Integer> merged = new java.util.HashSet<>();
            for (int i = 0; i < BRANCHES; i++) {
                NodeId side = commit(hg, new ParentSpec.Node(base), text(java.util.Set.of(i * 100)));
                if (i == 0) {
                    trunk = side;
                } else {
                    MergeOutcome o = hg.merge().setP1(side).setP2(trunk).setUser(new HgUser("a")).setMessage("m").call();
                    trunk = ((MergeOutcome.Created) o).node();
                }
                merged.add(i * 100);
            }
            AnnotatedFile f = hg.annotate().setRevision(trunk).setPath("f").call();
            assertThat(f.lineCount()).isEqualTo(LINES);
            for (int i : merged) {
                assertThat(new String(f.lineBytes(i), StandardCharsets.UTF_8)).startsWith("changed " + i + " ");
                assertThat(f.origin(i).rev()).as("줄 %d", i).isPositive();
            }
            assertThat(f.origin(1).rev()).isZero();
        }
        SafeFiles.deleteTree(work);
    }
}
