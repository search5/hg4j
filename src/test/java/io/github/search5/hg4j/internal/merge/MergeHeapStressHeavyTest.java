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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Concurrent big merges, heap exhaustion at a late stage (where the pre-commit hook runs), and big hook output. In every case the
 * merge succeeds or is rejected, the repository stays intact with no journal or lock left, and the JVM goes on to the next task.
 */
@Tag("heavy")
class MergeHeapStressHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileContent lines(int size, String first, String last) {
        StringBuilder sb = new StringBuilder(size + 64).append(first).append('\n');
        for (int i = 0; sb.length() < size; i++) {
            sb.append("line ").append(i).append(" of a generated text file\n");
        }
        byte[] bytes = sb.append(last).append('\n').toString().getBytes(StandardCharsets.US_ASCII);
        return FileContent.of(bytes);
    }

    private record Heads(Path dir, NodeId ours, NodeId theirs) {}

    private static Heads make(Path dir, int size) throws Exception {
        Hg.init().setDirectory(dir).setOptions(options()).call().close();
        try (Hg hg = Hg.open(dir, options())) {
            NodeId base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("b").setDate(WHEN)
                    .addChange(new FileChange.Put("f", lines(size, "first", "last"), null)).call().node();
            NodeId ours = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("o").setDate(WHEN)
                    .addChange(new FileChange.Put("f", lines(size, "FIRST", "last"), null)).call().node();
            NodeId theirs = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("t").setDate(WHEN)
                    .addChange(new FileChange.Put("f", lines(size, "first", "LAST"), null)).call().node();
            return new Heads(dir, ours, theirs);
        }
    }

    private static MergeOutcome merge(Heads h, HgHooks hooks) throws Exception {
        try (Hg hg = Hg.open(h.dir(), options())) {
            var c = hg.merge().setP1(h.ours()).setP2(h.theirs()).setUser(USER).setMessage("m").setDate(WHEN);
            if (hooks != null) {
                c.setHooks(hooks);
            }
            return c.call();
        }
    }

    private static void intact(Heads h) throws Exception {
        assertThat(Files.exists(h.dir().resolve(".hg/store/journal"))).isFalse();
        assertThat(Files.exists(h.dir().resolve(".hg/store/lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(MergePublicApiTest.hg(h.dir(), "verify", "-q")).endsWith("#0");
    }

    @Test
    void 동시에_도는_큰_병합은_저마다_성공하거나_resource_거절이다() throws Exception {
        Path work = SafeFiles.newTempDir("mstress");
        try {
            List<Heads> repos = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                repos.add(make(work.resolve("r" + i), 12 << 20));
            }
            var pool = Executors.newFixedThreadPool(repos.size());
            try {
                List<Future<MergeOutcome>> results = new ArrayList<>();
                for (Heads h : repos) {
                    results.add(pool.submit(() -> merge(h, null)));
                }
                for (Future<MergeOutcome> f : results) {
                    try {
                        assertThat(f.get()).isInstanceOf(MergeOutcome.Created.class);
                    } catch (java.util.concurrent.ExecutionException e) {
                        assertThat(e.getCause()).isInstanceOfSatisfying(HgException.class,
                                x -> assertThat(x.kind()).isEqualTo(HgErrorKind.RESOURCE));
                    }
                }
            } finally {
                pool.shutdown();
            }
            for (Heads h : repos) {
                intact(h);
            }
            assertThat(merge(repos.get(0), null)).isNotNull();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 새_개정을_쓴_뒤_훅_자리의_힙_부족도_저장소를_되돌린다() throws Exception {
        Path work = SafeFiles.newTempDir("mstress");
        try {
            Heads h = make(work.resolve("r"), 1 << 16);
            long before = Files.size(h.dir().resolve(".hg/store/00changelog.i"));
            Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(() -> merge(h,
                    HgHooks.builder().onPreCommitChangeset(x -> {
                        throw new OutOfMemoryError("injected");
                    }).build()));
            assertThat(thrown).isNotNull();
            assertThat(Files.size(h.dir().resolve(".hg/store/00changelog.i"))).isEqualTo(before);
            intact(h);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 커밋_전_셸_훅의_큰_출력은_힙을_다_쓰지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("mstress");
        try {
            Heads h = make(work.resolve("r"), 1 << 16);
            Files.writeString(h.dir().resolve(".hg/hgrc"), "[hooks]\npretxncommit = head -c 600000000 /dev/zero\n");
            try {
                assertThat(merge(h, null)).isInstanceOf(MergeOutcome.Created.class);
            } catch (HgException e) {
                assertThat(e.kind()).isIn(HgErrorKind.RESOURCE, HgErrorKind.HOOK);
            }
            Files.delete(h.dir().resolve(".hg/hgrc"));
            intact(h);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
