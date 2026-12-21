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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S16 L-4, L-6: repeating the same operation 1000 times does not grow open file descriptors or the heap (small repository, configuration reads, shape and date parsing included). */
class RepeatResourceTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static long openFiles() throws Exception {
        try (var s = Files.list(Path.of("/proc/self/fd"))) {
            return s.count();
        }
    }

    private static long usedHeapAfterGc() {
        Runtime rt = Runtime.getRuntime();
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        return rt.totalMemory() - rt.freeMemory();
    }

    @Test
    void 열기_읽기_닫기를_천_번_되풀이해도_서술자와_힙이_늘지_않는다() throws Exception {
        assumeTrue(Files.isDirectory(Path.of("/proc/self/fd")), "리눅스 /proc 이 필요하다");
        Path work = SafeFiles.newTempDir("repeat");
        try {
            OpenOptions options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            Path repo = work.resolve("r");
            NodeId node;
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(options).call()) {
                node = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                        .addChange(new FileChange.Put("a.txt", FileContent.of("hello\n".getBytes(StandardCharsets.UTF_8)), null))
                        .call().node();
            }
            Files.writeString(repo.resolve(".hg/hgrc"), "[server]\nzliblevel = 6\n[ui]\nusername = x\n");
            // warm-up: subtract the one-time costs of the first iteration (class loading, caches) from the measured value
            round(repo, options, node);
            long fdBefore = openFiles();
            long heapBefore = usedHeapAfterGc();
            for (int i = 0; i < 1000; i++) {
                round(repo, options, node);
            }
            long fdAfter = openFiles();
            long heapAfter = usedHeapAfterGc();
            assertThat(fdAfter).as("서술자").isLessThanOrEqualTo(fdBefore + 2);
            assertThat(heapAfter - heapBefore).as("힙(GC 뒤 사용량 증가)").isLessThan(48L << 20);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void round(Path repo, OpenOptions options, NodeId node) throws Exception {
        try (Hg hg = Hg.open(repo, options)) {
            assertThat(hg.tip().call()).isEqualTo(node);
            assertThat(new String(hg.cat().setRevision(node).setPath("a.txt").call(), StandardCharsets.UTF_8)).isEqualTo("hello\n");
        }
    }

    @Test
    void 설정_읽기와_모양_날짜_해석을_천_번_되풀이해도_서술자가_늘지_않는다() throws Exception {
        assumeTrue(Files.isDirectory(Path.of("/proc/self/fd")), "리눅스 /proc 이 필요하다");
        Path work = SafeFiles.newTempDir("repeatcfg");
        try {
            Files.writeString(work.resolve("a.rc"), "[a]\nk=1\n%include b.rc\n");
            Files.writeString(work.resolve("b.rc"), "[b]\nk=2\n");
            Map<String, String> env = Map.of("HGRCPATH", work.resolve("a.rc").toString());
            long fdBefore = openFiles();
            for (int i = 0; i < 1000; i++) {
                assertThat(io.github.search5.hg4j.internal.config.ConfigLoader.load(env, null).config().get("b", "k")).isEqualTo("2");
                io.github.search5.hg4j.internal.common.PyRegex.compile("(a|b)+c\\d{2}");
                io.github.search5.hg4j.internal.common.HgDates.parse("2006-12-06 13:18:29 +0900", java.time.ZoneId.of("UTC"),
                        java.time.Instant.EPOCH);
            }
            assertThat(openFiles()).as("서술자").isLessThanOrEqualTo(fdBefore + 2);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
