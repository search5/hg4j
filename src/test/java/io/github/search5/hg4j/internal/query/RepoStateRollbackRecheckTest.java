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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S10 B-93, S02 A-87, R3b1-39: 읽는 도중 되돌리기가 changelog 를 줄이고 phaseroots 를 옛것으로 돌리면, 읽는 쪽은 옛 색인과 새
 * phaseroots 를 짝짓지 않고 처음부터 다시 읽는다. 읽기 도중의 되돌리기를 시험 고리({@code TEST_AFTER_CHANGELOG})로 결정적으로 만든다.
 */
class RepoStateRollbackRecheckTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private Path root;
    private Path repo;
    private NodeId base;

    private OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().build());
    }

    private NodeId commit(Hg hg, NodeId parent, String text, Phase phase) throws Exception {
        var c = hg.commit().setUser(USER).setMessage(text).setDate(WHEN).setPhase(phase)
                .addChange(new FileChange.Put(text + ".txt", FileContent.of((text + "\n").getBytes(StandardCharsets.UTF_8)), null));
        c.setParent(parent != null ? new ParentSpec.Node(parent) : new ParentSpec.Root());
        return c.call().node();
    }

    @BeforeEach
    void setUp() throws Exception {
        root = SafeFiles.newTempDir("rsr");
        repo = root.resolve("r");
        try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
            base = commit(hg, null, "a", Phase.PUBLIC);
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        RepoState.TEST_AFTER_CHANGELOG.set(null);
        SafeFiles.deleteTree(root);
    }

    @Test
    void 읽는_도중_secret_개정이_되돌려져도_공개로_보이지_않고_다시_읽는다() throws Exception {
        try (Hg hg = Hg.open(repo, options()).includingSecret()) {
            commit(hg, base, "s", Phase.SECRET);
            // 읽기가 changelog(개정 둘)를 읽은 직후에 되돌린다: 색인이 줄고 phaseroots 는 옛것(secret 뿌리 없음)이 된다
            java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
            RepoState.TEST_AFTER_CHANGELOG.set(() -> {
                try {
                    if (done.compareAndSet(false, true)) {
                        hg.rollback().call();
                    }
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
            assertThat(st.revlog().count()).as("다시 읽어 되돌린 뒤의 개정 수").isEqualTo(1);
        }
    }

    /** S02 A-87: bookmarks 를 changelog 보다 먼저 읽으므로, 읽는 도중 bookmark 가 새 changeset 으로 옮겨져도 잠깐 사라져 보이지 않는다(A-53). */
    @Test
    void 읽는_도중_bookmark_가_새_개정으로_옮겨져도_사라지지_않는다() throws Exception {
        Files.writeString(repo.resolve(".hg/bookmarks"), base.toHex() + " m\n");
        java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
        try (Hg hg = Hg.open(repo, options())) {
            RepoState.TEST_AFTER_CHANGELOG.set(() -> {
                try {
                    if (done.compareAndSet(false, true)) {
                        // 쓰는 쪽의 순서(changelog 를 먼저, bookmarks 를 나중에)를 그대로: 개정을 더하고 bookmark 를 새 node 로 옮긴다
                        NodeId moved = commit(hg, base, "b", Phase.DRAFT);
                        Files.writeString(repo.resolve(".hg/bookmarks"), moved.toHex() + " m\n");
                    }
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
            assertThat(done).isTrue();
            assertThat(st.bookmarks()).as("읽기 시작 때의 bookmark 가 남는다").hasSize(1);
            assertThat(new String(st.bookmarks().get(0).name(), StandardCharsets.UTF_8)).isEqualTo("m");
        }
    }

    @Test
    void 되돌림_없이_읽으면_한_번에_끝난다() throws Exception {
        RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
        assertThat(st.revlog().count()).isEqualTo(1);
        assertThat(st.revlog().lastEntryUnchanged()).isTrue();
    }

    @Test
    void 연_뒤에_뒤에_덧붙은_것은_상관없고_같은_길이로_바뀐_마지막_항목은_알아챈다() throws Exception {
        try (Hg hg = Hg.open(repo, options())) {
            RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
            commit(hg, base, "b", Phase.DRAFT);
            assertThat(st.revlog().lastEntryUnchanged()).as("덧붙임").isTrue();
        }
        RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
        Path idx = repo.resolve(".hg/store/00changelog.i");
        byte[] b = Files.readAllBytes(idx);
        // 마지막 항목의 node 한 바이트를 바꾼다(같은 길이로 다른 changeset 이 같은 자리에 온 모양)
        int nodeAt = b.length > 0 && st.revlog().inline() ? -1 : (st.revlog().count() - 1) * 64 + 32;
        if (nodeAt >= 0) {
            b[nodeAt] ^= 0x55;
            Files.write(idx, b);
            assertThat(st.revlog().lastEntryUnchanged()).isFalse();
        }
    }

    @Test
    void 읽을_때마다_마지막_항목이_바뀌면_상한_뒤_CONCURRENT_로_끝난다() throws Exception {
        Path idx = repo.resolve(".hg/store/00changelog.i");
        int[] calls = {0};
        RepoState.TEST_AFTER_CHANGELOG.set(() -> {
            try {
                calls[0]++;
                var rl = io.github.search5.hg4j.internal.revlog.Revlog.open(idx, repo.resolve(".hg/store/00changelog.d"));
                byte[] b = Files.readAllBytes(idx);
                int last = rl.count() - 1;
                int nodeAt = rl.inline() ? b.length - rl.storedLength(last) - 64 + 32 : last * 64 + 32;
                b[nodeAt] ^= 0x55;
                Files.write(idx, b);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
        assertThatThrownBy(() -> RepoState.of(open)).isInstanceOf(RepoFormatException.class)
                .satisfies(e -> assertThat(((RepoFormatException) e).kind()).isEqualTo(HgErrorKind.CONCURRENT));
        assertThat(calls[0]).isEqualTo(RepoState.READ_ATTEMPTS);
    }
}
